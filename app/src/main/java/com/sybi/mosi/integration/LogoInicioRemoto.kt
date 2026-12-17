package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import com.sybi.mosi.LogoSyncHelper
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Aplica el logotipo de la pantalla de inicio que eligio el panel.
 *
 * El panel no manda una orden: en cada sondeo dice cual DEBE ser el logo, y
 * aqui se compara con el que ya se aplico. Si coincide no se hace nada, que es
 * el caso de las 2,900 veces al dia. Si cambio, se descarga y se aplica.
 *
 * Esa forma declarativa es deliberada. Con una orden de un solo uso habria que
 * llevar en el servidor la cuenta de que cabina aplico que, y una cabina que se
 * reinstala o un equipo que se cambia se quedarian con el logo viejo para
 * siempre sin que nadie se entere. Asi el siguiente sondeo lo corrige solo.
 *
 * Bloqueante: se llama desde la corrutina de MosiOrdenesPoller, que ya esta en
 * Dispatchers.IO.
 */
object LogoInicioRemoto {

    private const val TAG = "LogoInicio"
    private const val PREFS = "AppPrefs"

    /**
     * El nombre del archivo que esta aplicado ahora mismo. Lo lee tambien
     * LogoSyncHelper, para no pisar la eleccion del panel al sincronizar con
     * el cliente; de ahi que la constante viva alli.
     */
    private const val PREF_APLICADO = LogoSyncHelper.PREF_LOGO_DEL_PANEL

    /**
     * Cuando fallo el ultimo intento, para no redescargar cada 30 s una imagen
     * que el servidor no esta sirviendo.
     */
    private const val PREF_ULTIMO_FALLO = "LogoInicioUltimoFallo"
    private const val ESPERA_TRAS_FALLO_MS = 10 * 60_000L

    private const val MAX_BYTES = 4 * 1024 * 1024

    /**
     * Reconcilia lo que pide el panel con lo que hay puesto.
     *
     * @return true si se aplico algo (es decir, si cambio el logo).
     */
    fun aplicarSiCambio(context: Context, deseado: LogoInicioRemotoDto?): Boolean {
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        if (deseado == null) {
            // El panel ya no elige el logo de esta cabina. Se suelta el mando:
            // vuelve a sincronizarse con el cliente, como antes de que nadie
            // tocara el panel.
            //
            // La imagen que se ve NO cambia en este momento. Cambiarla aqui
            // exigiria resolver el logo del cliente sin tener delante la
            // sucursal activa, y dejaria la pantalla en blanco si ese cliente
            // no tiene logo. Se deja la que hay y la proxima sincronizacion
            // -- al guardar ajustes o al cambiar de cliente -- pone la suya.
            if (prefs.getString(PREF_APLICADO, null) != null) {
                prefs.edit().remove(PREF_APLICADO).remove(PREF_ULTIMO_FALLO).apply()
                Log.i(TAG, "El panel solto el logo de inicio; vuelve a mandar el del cliente")
            }
            return false
        }
        if (prefs.getString(PREF_APLICADO, null) == deseado.archivo) return false

        val ultimoFallo = prefs.getLong(PREF_ULTIMO_FALLO, 0L)
        if (ultimoFallo > 0 && System.currentTimeMillis() - ultimoFallo < ESPERA_TRAS_FALLO_MS) {
            return false
        }

        val descargado = descargar(ctx, deseado) ?: run {
            prefs.edit().putLong(PREF_ULTIMO_FALLO, System.currentTimeMillis()).apply()
            return false
        }

        return try {
            // El idCliente solo se usa para el log de LogoSyncHelper; el archivo
            // ya viene resuelto por el panel.
            LogoSyncHelper.aplicarArchivo(ctx, "panel", descargado.absolutePath)
            prefs.edit()
                .putString(PREF_APLICADO, deseado.archivo)
                .remove(PREF_ULTIMO_FALLO)
                .apply()
            Log.i(TAG, "Logo de inicio actualizado desde el panel: ${deseado.archivo}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo aplicar el logo del panel: ${e.message}")
            prefs.edit().putLong(PREF_ULTIMO_FALLO, System.currentTimeMillis()).apply()
            false
        } finally {
            descargado.delete()
        }
    }

    /**
     * El nombre del archivo puede traer espacios y acentos sin codificar, como
     * ya pasa con los logos del cliente: `URL.openConnection()` los manda
     * crudos e IIS contesta 400. Se reconstruye la URI codificando el path.
     */
    private fun normalizarUrl(url: String): URL = exigirHttps(
        try {
            URI(url).toURL()
        } catch (e: Exception) {
            val tmp = URL(url)
            URI(tmp.protocol, tmp.userInfo, tmp.host, tmp.port, tmp.path, tmp.query, null).toURL()
        }
    )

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

    private fun descargar(ctx: Context, deseado: LogoInicioRemotoDto): File? {
        val extension = deseado.archivo.substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("svg", "png", "jpg", "jpeg", "webp") } ?: "png"
        val destino = File(ctx.cacheDir, "logo_inicio_descarga.$extension")

        var conexion: HttpURLConnection? = null
        var exito = false
        return try {
            conexion = (normalizarUrl(deseado.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                instanceFollowRedirects = true
            }
            val codigo = conexion.responseCode
            if (codigo !in 200..299) {
                Log.w(TAG, "El servidor devolvio HTTP $codigo para ${deseado.archivo}")
                return null
            }

            // A un archivo temporal y con tope: una respuesta que no sea la
            // imagen esperada -- una pagina de error, por ejemplo -- no tiene
            // por que llenar el almacenamiento de la cabina.
            destino.outputStream().use { salida ->
                conexion.inputStream.use { entrada ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val leidos = entrada.read(buffer)
                        if (leidos < 0) break
                        total += leidos
                        if (total > MAX_BYTES) {
                            Log.w(TAG, "La descarga de ${deseado.archivo} excede el tope; se descarta")
                            return null
                        }
                        salida.write(buffer, 0, leidos)
                    }
                }
            }
            exito = destino.length() > 0L
            if (exito) destino else null
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo descargar ${deseado.archivo}: ${e.message}")
            null
        } finally {
            conexion?.disconnect()
            // Cualquier salida que no sea la buena -- excepcion, HTTP de error,
            // tope excedido -- deja un archivo incompleto o vacio. No sirve
            // para nada y no debe quedarse ocupando espacio en la cabina.
            if (!exito) destino.delete()
        }
    }
}
