package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import com.sybi.mosi.VideoLoopRemote
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lleva un video del panel al VideoLoop de esta cabina.
 *
 * Existe para los VideoLoop que no salen a internet. Uno que si sale se baja
 * el archivo el solo y esto no se usa; pero en muchas clinicas la pantalla
 * secundaria esta en una red sin salida, y entonces el unico camino es que la
 * cabina -- que si tiene token y si tiene internet -- haga de puente por la
 * red local.
 *
 * El archivo pasa por la cache de la app y se borra siempre al terminar: son
 * cientos de megas y dejarlos ahi llenaria el disco del equipo en unas pocas
 * cargas.
 */
object PuenteVideoLoop {

    private const val TAG = "PuenteVideoLoop"

    /** Descargar por la red de una clinica puede tardar bastante. */
    private const val TIMEOUT_CONEXION_MS = 15_000
    private const val TIMEOUT_LECTURA_MS = 10 * 60_000

    /**
     * Margen de disco que se exige antes de empezar.
     *
     * Bajar 400 MB para descubrir al final que no caben deja el equipo sin
     * espacio y la pantalla igual que estaba.
     */
    private const val MARGEN_BYTES = 80L * 1024 * 1024

    /**
     * Hace el encargo y le dice al panel como fue.
     *
     * Nunca lanza: esto corre dentro del sondeo, y que un video que no cabe
     * tumbe el bucle dejaria a la cabina sin atender sus demas ordenes.
     */
    suspend fun atender(context: Context, api: MosiApiClient, tarea: VideoLoopTarea) {
        var ok = false
        var detalle = "no se intento"
        var temporal: File? = null
        try {
            temporal = descargar(context, tarea)
            val r = VideoLoopRemote.uploadFile(context, temporal, tarea.reemplazar)
            ok = r.ok
            detalle = if (r.ok) {
                "llevado por la MOSI (${temporal.length()} bytes)"
            } else {
                // El motivo de VideoLoopRemote tal cual: distingue "no se
                // encontro en la red" de "clave incorrecta", y esa diferencia
                // es justo lo que hace falta saber desde el panel.
                r.error ?: "VideoLoop no lo acepto"
            }
        } catch (e: Throwable) {
            detalle = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "No se pudo llevar ${tarea.nombre}: $detalle")
        } finally {
            temporal?.delete()
        }

        try {
            api.reportarTareaVideoLoop(tarea.nonce, ok, detalle)
        } catch (e: Exception) {
            // Si no se puede reportar, el panel seguira diciendo "encargado".
            // No se reintenta: la orden ya no esta pendiente para esta cabina,
            // y volver a bajarla significaria mandar el video dos veces.
            Log.w(TAG, "No se pudo reportar el resultado: ${e.message}")
        }
    }

    private fun descargar(context: Context, tarea: VideoLoopTarea): File {
        val conn = (URL(tarea.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_CONEXION_MS
            readTimeout = TIMEOUT_LECTURA_MS
            // El endpoint comprueba que el token es de esta cabina y que el
            // video es suyo. Va en cabecera y no en la URL: IIS escribe la
            // query string en sus registros.
            setRequestProperty("X-Mosi-Token", MosiSecureStore.token(context))
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val codigo = conn.responseCode
            if (codigo !in 200..299) throw IllegalStateException("el panel respondio HTTP $codigo")
            val largo = conn.contentLengthLong
            if (largo <= 0) throw IllegalStateException("el panel no dijo cuanto pesa el archivo")

            val cache = context.cacheDir
            if (cache.usableSpace < largo + MARGEN_BYTES) {
                throw IllegalStateException("no cabe en la cabina: hacen falta ${largo / 1048576} MB libres")
            }

            // El nombre lo pone el panel, pero se vuelve a limpiar aqui: es lo
            // que acaba siendo una ruta en disco.
            val nombre = nombreSeguro(tarea.nombre)
                ?: throw IllegalStateException("ese nombre de archivo no sirve")
            val destino = File(cache, "puente_videoloop_$nombre")
            destino.delete()
            conn.inputStream.use { entrada ->
                destino.outputStream().use { salida -> entrada.copyTo(salida, 64 * 1024) }
            }
            if (destino.length() != largo) {
                destino.delete()
                throw IllegalStateException("la descarga se corto: ${destino.length()} de $largo bytes")
            }
            Log.i(TAG, "⬇️ Bajado ${destino.name} ($largo bytes); ahora a VideoLoop")
            return destino
        } finally {
            conn.disconnect()
        }
    }

    /** Mismo criterio que VideoLoop, para no mandarle algo que va a rechazar. */
    private fun nombreSeguro(crudo: String): String? {
        val nombre = crudo.substringAfterLast('/').substringAfterLast('\\').trim()
            .replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_")
        if (nombre.isEmpty() || nombre.startsWith(".") || nombre.length > 200) return null
        val extension = nombre.substringAfterLast('.', "").lowercase()
        return nombre.takeIf { extension in EXTENSIONES }
    }

    private val EXTENSIONES = setOf("mp4", "m4v", "mkv", "webm", "mov", "3gp", "ts", "avi")
}
