package com.sybi.mosi.integration

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.util.UUID

/** Almacén cifrado para la identidad y el token individual de la cabina... */
object MosiSecureStore {
    private const val TAG = "MosiSecureStore"
    private const val FILE_NAME = "MosiIntegrationSecure"
    private const val KEY_TOKEN = "cabina_token"
    private const val KEY_SERIAL = "activated_serial"
    private const val KEY_DEVICE_ID = "stable_device_id"
    private const val KEY_SYNC_INTERVAL = "sync_interval_seconds"
    private const val KEY_LAST_SYNC = "last_sync_iso"
    private const val KEY_ROUTE_TELEMETRY = "route_telemetry"
    private const val KEY_ROUTE_UPDATE_CHECK = "route_update_check"
    private const val KEY_ROUTE_UPDATE_EVENT = "route_update_event"
    private const val KEY_UPDATE_ID = "pending_update_id"
    private const val KEY_UPDATE_VERSION = "pending_update_version"
    private const val KEY_UPDATE_REQUEST_ID = "pending_update_request_id"
    private const val KEY_VIDEOLOOP_KEY = "videoloop_key"

    private fun prefs(context: Context): SharedPreferences {
        val alias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        return EncryptedSharedPreferences.create(
            FILE_NAME,
            alias,
            context.applicationContext,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    // Evita cualquier respaldo en SharedPreferences sin cifrar si el Keystore falla.
    private fun <T> withPrefs(context: Context, fallback: T, block: (SharedPreferences) -> T): T = try {
        block(prefs(context))
    } catch (e: Exception) {
        Log.e(TAG, "No se pudo usar el almacén cifrado: ${e.javaClass.simpleName}: ${e.message}")
        fallback
    }

    /**
     * Si el almacen cifrado se puede abrir y leer.
     *
     * Hace falta porque token() devuelve "" en dos situaciones que no se
     * parecen en nada: la cabina nunca se activo, o el almacen existe pero ya
     * no se puede descifrar. Para todo el resto de la app las dos se veian
     * igual -- "no activada" -- y la segunda acababa mostrando la pantalla de
     * activacion a una cabina que si estaba dada de alta.
     *
     * El almacen se apoya en una llave del Keystore de Android. En los equipos
     * de las cabinas, Android 7.1.2, esa pieza es fragil: la llave puede dejar
     * de servir tras un reinicio o una actualizacion del sistema, y entonces
     * todas las lecturas fallan aunque el archivo siga completo.
     */
    fun almacenLegible(context: Context): Boolean = try {
        prefs(context).getString(KEY_TOKEN, null)
        true
    } catch (e: Exception) {
        Log.e(TAG, "🔒 El almacén cifrado NO es legible: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    /**
     * Tira el almacen cifrado y su llave maestra para poder crear uno nuevo.
     *
     * Solo tiene sentido cuando ya quedo demostrado que no se puede leer: lo
     * que se borra ahi es ilegible de todas formas. Quien llame a esto debe
     * tener con que volver a llenarlo -- RespaldoIdentidad -- porque si no,
     * cambia una cabina ilegible por una cabina vacia, que es lo mismo pero
     * sin vuelta atras.
     */
    fun descartarAlmacenIlegible(context: Context): Boolean = try {
        val archivo = java.io.File(
            java.io.File(context.applicationInfo.dataDir, "shared_prefs"),
            "$FILE_NAME.xml"
        )
        val borrado = !archivo.exists() || archivo.delete()
        val alias = MasterKeys.AES256_GCM_SPEC.keystoreAlias
        runCatching {
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .deleteEntry(alias)
        }.onFailure { Log.w(TAG, "No se pudo borrar la llave maestra: ${it.javaClass.simpleName}") }
        Log.w(TAG, "🧹 Almacén cifrado descartado para reconstruirlo (archivo borrado: $borrado)")
        borrado
    } catch (e: Exception) {
        Log.e(TAG, "No se pudo descartar el almacén: ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    /**
     * Deja el almacen en condiciones de usarse, aunque sea vacio.
     *
     * Si no se puede leer, lo unico que se pierde al tirarlo es contenido que
     * ya era ilegible: ninguna lectura iba a devolverlo nunca. Lo que no se
     * pierde es el numero de serie, que vive en DevicePrefs y no pasa por
     * aqui.
     *
     * Importa llamarlo DESPUES de haber intentado restaurar desde el respaldo,
     * nunca antes: el respaldo trae el token bueno, y tirar el almacen primero
     * no lo estropea pero deja la cabina vacia si el respaldo resultara
     * inservible.
     *
     * Devuelve si el almacen se puede usar al salir.
     */
    fun asegurarAlmacenUsable(context: Context): Boolean {
        if (almacenLegible(context)) return true
        if (!descartarAlmacenIlegible(context)) return false
        val usable = almacenLegible(context)
        Log.w(TAG, if (usable) "♻️ Almacén cifrado reconstruido y utilizable" else "El almacén sigue sin poder usarse tras descartarlo")
        return usable
    }

    fun token(context: Context): String = withPrefs(context, "") { it.getString(KEY_TOKEN, "").orEmpty() }
    fun serialActivado(context: Context): String = withPrefs(context, "") { it.getString(KEY_SERIAL, "").orEmpty() }
    fun estaActivado(context: Context): Boolean = token(context).startsWith("MLMOSI_")

    fun guardarActivacion(
        context: Context,
        token: String,
        serial: String,
        intervaloSegundos: Long,
        rutaTelemetria: String = "/api/mosi_telemetria.php",
        rutaConsultaActualizacion: String = "/api/mosi_actualizacion_consultar.php",
        rutaEventoActualizacion: String = "/api/mosi_actualizacion_evento.php"
    ) {
        require(token.startsWith("MLMOSI_")) { "El servidor devolvió un token MOSI inválido" }
        prefs(context).edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_SERIAL, serial.trim())
            .putLong(KEY_SYNC_INTERVAL, intervaloSegundos.coerceAtLeast(60L))
            .putString(KEY_ROUTE_TELEMETRY, rutaTelemetria)
            .putString(KEY_ROUTE_UPDATE_CHECK, rutaConsultaActualizacion)
            .putString(KEY_ROUTE_UPDATE_EVENT, rutaEventoActualizacion)
            .apply()
    }

    fun borrarActivacion(context: Context) {
        withPrefs(context, Unit) { it.edit().remove(KEY_TOKEN).remove(KEY_SERIAL).apply() }
    }

    fun guardarClaveVideoLoop(context: Context, clave: String) {
        prefs(context).edit().putString(KEY_VIDEOLOOP_KEY, clave.trim()).apply()
    }

    fun claveVideoLoop(context: Context): String =
        withPrefs(context, "") { it.getString(KEY_VIDEOLOOP_KEY, "").orEmpty() }

    fun deviceId(context: Context): String {
        val existing = withPrefs(context, "") { it.getString(KEY_DEVICE_ID, "").orEmpty() }
        if (existing.isNotBlank()) return existing
        val generated = UUID.randomUUID().toString()
        prefs(context).edit().putString(KEY_DEVICE_ID, generated).commit()
        return generated
    }

    fun intervaloSegundos(context: Context): Long =
        withPrefs(context, 120L) { it.getLong(KEY_SYNC_INTERVAL, 120L).coerceAtLeast(60L) }

    fun rutaTelemetria(context: Context): String = withPrefs(context, "/api/mosi_telemetria.php") {
        it.getString(KEY_ROUTE_TELEMETRY, "/api/mosi_telemetria.php").orEmpty()
    }
    fun rutaConsultaActualizacion(context: Context): String = withPrefs(context, "/api/mosi_actualizacion_consultar.php") {
        it.getString(KEY_ROUTE_UPDATE_CHECK, "/api/mosi_actualizacion_consultar.php").orEmpty()
    }
    fun rutaEventoActualizacion(context: Context): String = withPrefs(context, "/api/mosi_actualizacion_evento.php") {
        it.getString(KEY_ROUTE_UPDATE_EVENT, "/api/mosi_actualizacion_evento.php").orEmpty()
    }

    fun guardarUltimaSincronizacion(context: Context, iso: String) =
        withPrefs(context, Unit) { it.edit().putString(KEY_LAST_SYNC, iso).apply() }

    fun ultimaSincronizacion(context: Context): String? =
        withPrefs(context, null) { it.getString(KEY_LAST_SYNC, null) }

    fun guardarActualizacionPendiente(context: Context, id: String, version: String, requestId: String) {
        prefs(context).edit()
            .putString(KEY_UPDATE_ID, id)
            .putString(KEY_UPDATE_VERSION, version)
            .putString(KEY_UPDATE_REQUEST_ID, requestId)
            .apply()
    }

    data class ActualizacionPendiente(val id: String, val version: String, val requestId: String)

    fun actualizacionPendiente(context: Context): ActualizacionPendiente? = withPrefs(context, null) { p ->
        val id = p.getString(KEY_UPDATE_ID, "").orEmpty()
        if (id.isBlank()) null else ActualizacionPendiente(
            id,
            p.getString(KEY_UPDATE_VERSION, "").orEmpty(),
            p.getString(KEY_UPDATE_REQUEST_ID, "").orEmpty()
        )
    }

    fun limpiarActualizacionPendiente(context: Context) = withPrefs(context, Unit) {
        it.edit().remove(KEY_UPDATE_ID).remove(KEY_UPDATE_VERSION).remove(KEY_UPDATE_REQUEST_ID).apply()
    }
}
