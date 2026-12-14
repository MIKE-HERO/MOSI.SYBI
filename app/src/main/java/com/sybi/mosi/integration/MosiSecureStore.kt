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
    private const val FILE_LOCAL = "MosiIntegrationLocal"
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

    /** Marca, mientras el proceso vive, que el Keystore ya fallo y no hay que reintentarlo. */
    @Volatile
    private var modoLocal = false

    /** Si la cabina esta funcionando con el almacen que no depende del Keystore. */
    fun usandoAlmacenLocal(): Boolean = modoLocal

    private fun cifradasConKeystore(context: Context): SharedPreferences {
        val alias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        return EncryptedSharedPreferences.create(
            FILE_NAME,
            alias,
            context.applicationContext,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /**
     * El almacen que toque, sin que el resto del archivo tenga que enterarse.
     *
     * Lo normal sigue siendo el de siempre, cifrado con el Keystore. Cuando ese
     * no se puede abrir -- que es lo que le pasa a estas cabinas tras un
     * reinicio o una actualizacion del sistema -- se usa [AlmacenLocalCifrado],
     * que deriva su llave del equipo y por tanto no se rompe por lo mismo.
     *
     * El orden importa en un caso concreto: si el almacen local ya guarda un
     * token, manda el, aunque el Keystore vuelva a funcionar. Si no, una cabina
     * que se reactivo en modo local veria de golpe un almacen bueno y vacio y
     * se creeria sin activar.
     */
    private fun prefs(context: Context): SharedPreferences {
        val local = AlmacenLocalCifrado(context, FILE_LOCAL)
        if (modoLocal) return local
        if (runCatching { local.getString(KEY_TOKEN, "").orEmpty() }
                .getOrDefault("").startsWith("MLMOSI_")) {
            modoLocal = true
            Log.w(TAG, "El token vive en el almacén local: se sigue usando ese")
            return local
        }
        return try {
            cifradasConKeystore(context)
        } catch (e: Throwable) {
            // Throwable y no Exception a proposito: por aqui pasa Tink, que al
            // leer un keyset corrupto lanza cosas como "Protocol message
            // contained an invalid tag (zero)", y no todas heredan de Exception.
            // Dejar escapar una sola deja la cabina muerta.
            modoLocal = true
            Log.e(
                TAG,
                "El Keystore no sirve (${e.javaClass.simpleName}): se pasa al almacén local"
            )
            local
        }
    }

    // Evita cualquier respaldo en SharedPreferences sin cifrar si el Keystore falla.
    private fun <T> withPrefs(context: Context, fallback: T, block: (SharedPreferences) -> T): T = try {
        block(prefs(context))
    } catch (e: Throwable) {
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
        // A proposito se pregunta por el almacen del Keystore, no por prefs():
        // prefs() ya sabe caerse al almacen local y responderia que si siempre.
        // Quien llama a esto necesita saber si el Keystore esta roto, que es lo
        // que decide si hay que restaurar la identidad desde el respaldo.
        if (modoLocal) throw IllegalStateException("ya se esta usando el almacén local")
        cifradasConKeystore(context).getString(KEY_TOKEN, null)
        true
    } catch (e: Throwable) {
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
        // Borrar el XML no basta: Android guarda una instancia de ese archivo en
        // memoria por proceso, y esa copia sigue trayendo el contenido viejo --
        // incluida la llave de Tink -- que con una llave maestra nueva ya no se
        // puede descifrar. Sin soltarla, reconstruir el almacen fallaba siempre
        // hasta reiniciar la app. deleteSharedPreferences hace las dos cosas.
        runCatching { archivo.delete() }
        val borrado = runCatching {
            context.applicationContext.deleteSharedPreferences(FILE_NAME)
        }.getOrDefault(false) || !archivo.exists()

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
        descartarAlmacenIlegible(context)
        if (almacenLegible(context)) {
            Log.w(TAG, "♻️ Almacén cifrado reconstruido y utilizable")
            return true
        }
        // El Keystore de este equipo no esta operativo y no hay forma de
        // arreglarlo desde dentro de la app. Antes esto era el final del camino:
        // la cabina no podia leer ni escribir su token, asi que no se reactivaba
        // sola ni tecleando un codigo. Ahora se sigue adelante sin el.
        modoLocal = true
        val usable = runCatching { prefs(context).getString(KEY_TOKEN, null); true }
            .getOrDefault(false)
        Log.w(
            TAG,
            if (usable) "El Keystore no sirve: se continúa con el almacén local"
            else "Ni el Keystore ni el almacén local funcionan en este equipo"
        )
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
