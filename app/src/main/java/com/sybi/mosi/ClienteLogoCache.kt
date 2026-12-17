package com.sybi.mosi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.sybi.mosi.network.ApiGson
import com.sybi.mosi.network.LogoClienteDto
import com.sybi.mosi.network.LogoImagenDto
import com.sybi.mosi.network.RetrofitClient
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Logos y razón social del cliente (subrogado) para el encabezado y pie de
 * página del PDF de resultados, vía GET usuariosWeb/logosCliente.
 *
 * Las imágenes llegan como URLs https (no base64), así que se descargan y se
 * cachean en disco para no depender de internet en cada impresión. También
 * se cachea la respuesta (razón social/dirección) por si el cliente no tiene
 * red al momento de imprimir.
 *
 * Todo bloqueante: llamar siempre desde un hilo en segundo plano.
 */
object ClienteLogoCache {

    private const val TAG = "ClienteLogoCache"
    private const val PREFS = "ClienteLogoCache"
    private const val PREF_OVERRIDES_PURGADOS = "overridesHeredadosPurgados"

    data class Logos(
        val idCliente: Int?,
        val razonSocial: String?,
        val direccion: String?,
        val codigoPostal: String?,
        val estado: String?,
        val rfc: String?,
        val logoIzquierdoPath: String?,
        val logoDerechoPath: String?,
        val firmaPath: String?,
        val nombreFirma: String?,
        val puesto: String?
    )

    /** BLOQUEANTE. Devuelve null si el cliente no tiene logos (ni locales ni de servidor). */
    fun obtener(context: Context, idCliente: String): Logos? {
        if (idCliente.isBlank()) return null
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val dto: LogoClienteDto? = obtenerDto(prefs, idCliente)
        val dirLogos = File(ctx.cacheDir, "clienteLogos").apply { mkdirs() }

        // El servidor es la UNICA fuente de verdad de la imagen de cada slot. Antes un override
        // local ganaba siempre y de forma permanente, pero nada lo creaba ya (el selector de
        // archivos se quito) y no habia UI para borrarlo: en kioscos actualizados desde un APK
        // viejo el logo quedaba congelado sin que nadie pudiera destrabarlo.
        //
        // Esto NO hace que el logo dependa de tener red: si el servidor no responde,
        // obtenerDto cae al DTO cacheado e intentarDescargar devuelve la ultima copia buena
        // en disco. Y si aun asi no hay nada, LogoSyncHelper deja intacto el logo actual.
        val izq = descargarSiHaceFalta(dirLogos, idCliente, "izq", dto?.logoIzquierdo)
        val der = descargarSiHaceFalta(dirLogos, idCliente, "der", dto?.logoDerecho)
        val firma = descargarSiHaceFalta(dirLogos, idCliente, "firma", dto?.firma?.let { LogoImagenDto(url = it) })

        if (dto == null && izq == null && der == null && firma == null) return null

        return Logos(
            idCliente = dto?.idCliente ?: idCliente.toIntOrNull(),
            razonSocial = dto?.razonSocial,
            direccion = dto?.direccion,
            codigoPostal = dto?.codigoPostal,
            estado = dto?.estado,
            rfc = dto?.rfc,
            logoIzquierdoPath = izq,
            logoDerechoPath = der,
            firmaPath = firma,
            nombreFirma = dto?.nombreFirma,
            puesto = dto?.puesto
        )
    }

    /** Nombre + etiqueta de cada slot de imagen que puede tener un cliente. */
    val SLOTS: List<Pair<String, String>> = listOf(
        "izq" to "Logo izquierdo",
        "der" to "Logo derecho",
        "firma" to "Firma"
    )

    /**
     * Borra, una sola vez por instalación, los overrides locales que pudieran haber quedado de
     * versiones anteriores de la app. Esos archivos ganaban sobre el servidor de forma
     * permanente e invisible; ya no hay nada que los cree ni manera de quitarlos desde la UI,
     * así que en un kiosco actualizado desde un APK viejo congelaban el logo para siempre.
     *
     * Bloqueante (toca disco): llamar desde un hilo en segundo plano.
     */
    fun purgarOverridesHeredados(context: Context) {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(PREF_OVERRIDES_PURGADOS, false)) return
        try {
            val dir = File(ctx.filesDir, "clienteLogosOverride")
            if (dir.exists()) {
                val borrados = dir.listFiles()?.size ?: 0
                dir.deleteRecursively()
                Log.d(TAG, "Overrides heredados purgados ($borrados archivo(s))")
            }
            prefs.edit().putBoolean(PREF_OVERRIDES_PURGADOS, true).apply()
        } catch (e: Exception) {
            // Sin marcar la bandera: se reintenta en el proximo arranque.
            Log.w(TAG, "No se pudieron borrar los overrides heredados: ${e.message}")
        }
    }

    /**
     * Ruta de la imagen ACTUAL de un slot para previsualizar en ClienteSettingsActivity:
     * la última copia ya descargada del servidor, sin forzar una descarga nueva — eso lo hace
     * [obtener] cuando de verdad hace falta el logo.
     */
    fun rutaImagenSlotActual(context: Context, idCliente: String, slot: String): File? {
        val ctx = context.applicationContext
        val dirDescargas = File(ctx.cacheDir, "clienteLogos")
        // ".url" (el marcador de caché que guarda de qué URL vino la imagen, usado por
        // intentarDescargar para no redescargar si no cambió) comparte el mismo
        // nameWithoutExtension que la imagen real (p. ej. "155_izq.svg" y "155_izq.url" son
        // ambos "155_izq") — sin excluirlo, listFiles() podía devolver el marcador en vez de
        // la imagen según el orden del filesystem, y la miniatura se quedaba sin mostrar nada.
        return dirDescargas.listFiles { f ->
            f.nameWithoutExtension == "${idCliente}_$slot" && !f.extension.equals("url", ignoreCase = true)
        }?.firstOrNull()
    }

    private fun obtenerDto(prefs: android.content.SharedPreferences, idCliente: String): LogoClienteDto? {
        val remoto = try {
            val resp = RetrofitClient.apiService.obtenerLogosCliente(idCliente).execute()
            if (resp.isSuccessful) resp.body()?.logos else null
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar logos del cliente $idCliente: ${e.message}")
            null
        }

        if (remoto != null) {
            prefs.edit().putString("dto_$idCliente", ApiGson.instance.toJson(remoto)).apply()
            return remoto
        }

        // Sin respuesta útil del servidor (sin red, error, o cliente sin logos):
        // usar lo último que se haya cacheado para este cliente, si existe.
        val cachedJson = prefs.getString("dto_$idCliente", null) ?: return null
        return try {
            ApiGson.instance.fromJson(cachedJson, LogoClienteDto::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "Caché de logos de cliente $idCliente corrupta: ${e.message}")
            null
        }
    }

    /**
     * Descarga (si hace falta) la imagen de un slot y devuelve su ruta local.
     *
     * Antes aquí se probaba a ciegas "la misma URL pero con .svg" antes que la que daba la
     * API. Eso ya no hace falta y hacía daño: desde 2026-11-03 es el SERVIDOR el que elige
     * el SVG de la carpeta del cliente por encima de la ruta de la columna, y nos lo dice en
     * el campo `tipo`. El sondeo a ciegas, además, podía resucitar el logo anterior: si la
     * petición del .svg inventado fallaba por red, el catch de [intentarDescargar] devolvía
     * la copia en caché de ESE nombre de archivo aunque viniera de otra URL, y se cortaba
     * ahí sin llegar a pedir la imagen buena.
     *
     * Devuelve null si no hay nada que resolver (InformeBuilder cae al logo por defecto).
     */
    private fun descargarSiHaceFalta(dir: File, idCliente: String, slot: String, imagen: LogoImagenDto?): String? {
        val url = imagen?.url
        if (url.isNullOrBlank()) return null
        // La extensión la manda el servidor en `tipo`; solo se adivina desde la URL cuando
        // el campo no viene (caché vieja, o la respuesta del POST, que sigue mandando string).
        val ext = (imagen.tipo?.takeIf { it.isNotBlank() }
            ?: url.substringAfterLast('.', "png"))
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(4)
            .ifBlank { "png" }
        return intentarDescargar(dir, idCliente, slot, url, ext)
    }

    /**
     * La API devuelve las URLs de logos/firmas tal cual quedó el nombre del archivo en el
     * servidor (p. ej. ".../136/68374e1871692_LOGO ML OK.svg", con espacio literal sin
     * codificar). `URL(url).openConnection()` manda ese espacio crudo en la petición y el
     * servidor (IIS) responde 400 Bad Request, así que el logo "existe" pero nunca se
     * encuentra. Aquí se reconstruye la URI codificando correctamente el path (espacios,
     * acentos, etc.) sin tocar esquema/host/puerto.
     */
    private fun normalizarUrl(url: String): URL {
        val normalizada = try {
            URI(url).toURL()
        } catch (e: Exception) {
            val tmp = URL(url)
            URI(tmp.protocol, tmp.userInfo, tmp.host, tmp.port, tmp.path, tmp.query, null).toURL()
        }
        return exigirHttps(normalizada)
    }

    /**
     * Las URLs de las imagenes las decide el servidor, no la cabina: si alguna
     * llegara sin cifrar, esta descarga la sacaria a la red en claro. Y no pasa
     * por OkHttp, asi que aqui no hay cliente que pueda negarse. Se comprueba a
     * mano antes de abrir nada.
     */
    private fun exigirHttps(url: URL): URL {
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw java.io.IOException("Se rechaza una URL sin cifrar: ${url.protocol}://${url.host}")
        }
        return url
    }

    private fun intentarDescargar(dir: File, idCliente: String, slot: String, url: String, ext: String): String? {
        val file = File(dir, "${idCliente}_$slot.$ext")
        val marcadorUrl = File(dir, "${idCliente}_$slot.url")

        // Hay una copia local de ESTA misma URL. Antes eso bastaba para no pedir nada al
        // servidor, pero la caché se invalidaba SOLO por cambio de URL: si alguien reemplazaba
        // la imagen en el servidor conservando el nombre del archivo, el kiosco se quedaba con
        // la vieja para siempre. Ahora se hace una petición condicional (If-Modified-Since):
        // si no cambió, el servidor responde 304 y no se transfiere la imagen.
        val hayCopiaDeEstaUrl =
            file.exists() && marcadorUrl.exists() && marcadorUrl.readText() == url

        // Se descarga primero a un archivo temporal y solo se reemplaza el definitivo si la
        // descarga termina completa: si se escribiera directo sobre `file` y la conexión se
        // cortara a medias (p. ej. el servidor no manda el certificado intermedio y falla el
        // TLS mid-transfer), `file.outputStream()` ya habría truncado cualquier copia buena
        // anterior, dejando un archivo corrupto que luego se reusaría como si fuera válido.
        val temp = File(dir, "${idCliente}_$slot.$ext.tmp")
        return try {
            val conn = (normalizarUrl(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                if (hayCopiaDeEstaUrl) ifModifiedSince = file.lastModified()
            }
            val codigo = conn.responseCode

            if (codigo == HttpURLConnection.HTTP_NOT_MODIFIED && hayCopiaDeEstaUrl) {
                conn.disconnect()
                return file.absolutePath
            }
            if (codigo !in 200..299) {
                conn.disconnect()
                // Un fallo transitorio del servidor no debe dejar al cliente sin logo: si ya
                // hay una copia buena de esta URL, se sigue usando. En cambio un 404/403/410
                // significa que la imagen ya no está ahí, y entonces sí se devuelve null para
                // que el caller pruebe la otra extensión (ver descargarSiHaceFalta).
                val transitorio = codigo >= 500 || codigo == 408 || codigo == 429
                return if (transitorio && hayCopiaDeEstaUrl) file.absolutePath else null
            }

            // Fecha del servidor, leída ANTES de cerrar la conexión: se le copia al archivo
            // para que el If-Modified-Since de la próxima vez sea exacto.
            val fechaServidor = conn.lastModified
            conn.inputStream.use { input -> temp.outputStream().use { out -> input.copyTo(out) } }
            conn.disconnect()
            temp.copyTo(file, overwrite = true)
            temp.delete()
            if (fechaServidor > 0) file.setLastModified(fechaServidor)
            marcadorUrl.writeText(url)
            // El logo pudo cambiar de formato (p. ej. de .png a .svg). La copia anterior se
            // queda huérfana y rutaImagenSlotActual() coge la primera que liste el filesystem,
            // así que la miniatura de Ajustes podía seguir enseñando la vieja indefinidamente.
            dir.listFiles { f ->
                f.isFile && f.nameWithoutExtension == "${idCliente}_$slot" &&
                    f != file && f != marcadorUrl
            }?.forEach { it.delete() }
            file.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo descargar logo ($slot, .$ext) del cliente $idCliente: ${e.message}")
            temp.delete()
            // Si ya había una copia completa DE ESTA MISMA URL, mejor usarla que no mostrar nada.
            // Antes bastaba con que el archivo existiera, viniera de donde viniera: un fallo de
            // red al pedir una imagen NUEVA devolvía la ANTERIOR como si fuera la buena.
            if (hayCopiaDeEstaUrl) file.absolutePath else null
        }
    }

    // Detecta el patrón "<svg>...<image ... xlink:href="data:image/png;base64,XXXX" ...>...</svg>":
    // no es un SVG vectorial, es una imagen rasterizada (a veces de varios MB / miles de px)
    // simplemente envuelta en una etiqueta <svg> para que el servidor pueda servirla como ".svg".
    private val patronImagenEmbebida = Regex(
        "xlink:href=\"data:image/(?:png|jpe?g);base64,([A-Za-z0-9+/=\\s]+)\"",
        RegexOption.IGNORE_CASE
    )

    /**
     * Decodifica en miniatura un logo que llegó como ".svg" pero cuyo contenido es en realidad
     * una imagen rasterizada embebida en base64 (ver [patronImagenEmbebida]).
     *
     * Por qué hace falta: el renderer de SVG (androidsvg, vía Coil SvgDecoder) decodifica esa
     * imagen embebida a su RESOLUCIÓN COMPLETA antes de componerla en el lienzo, sin importar
     * qué tan chico sea el ImageView de destino — hay logos reales en producción de 4000x2000px
     * (~33 MB de bitmap crudo) que el servidor entrega "envueltos" así. Decodificar eso para una
     * miniatura de 70dp de alto, tres veces seguidas (izq/der/firma), es lo que agota la memoria
     * en una tablet de 2GB de RAM y deja los logos sin mostrarse (fallback a ic_info) aunque la
     * descarga haya sido exitosa.
     *
     * Aquí se extrae el base64 embebido y se decodifica directo con BitmapFactory +
     * inSampleSize, el mismo truco de downsampling real que ya usa el resto de la app.
     *
     * Devuelve null si el archivo no es SVG, o si SÍ es un SVG vectorial genuino (sin imagen
     * embebida) — en ese caso el caller debe seguir usando el pipeline normal de Coil/SvgDecoder.
     */
    fun decodificarSvgEnvueltoComoImagen(file: File, anchoObjetivoPx: Int): Bitmap? {
        if (!file.extension.equals("svg", ignoreCase = true)) return null
        return try {
            val texto = file.bufferedReader().use { it.readText() }
            val match = patronImagenEmbebida.find(texto) ?: return null
            val base64 = match.groupValues[1].replace("\\s".toRegex(), "")
            val bytes = Base64.decode(base64, Base64.DEFAULT)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0) return null

            var sample = 1
            val objetivo = anchoObjetivoPx.coerceAtLeast(1)
            while (bounds.outWidth / (sample * 2) >= objetivo) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo decodificar la imagen embebida del SVG ${file.name}: ${e.message}")
            null
        }
    }
}
