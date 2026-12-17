package com.sybi.mosi.telemedicina

import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import com.sybi.mosi.network.soloCifrado

class TelemedicinaException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Cliente de los servicios PHP de telemedicina de sybiml.com y de Firestore.
 *
 * Replica las llamadas que hace la página web (telemedicina/js/videollamadas/services.js)
 * para que el médico reciba exactamente los mismos datos que con el flujo web.
 * Los ids se devuelven como JsonElement para reenviarlos con el mismo tipo (número o texto)
 * que entrega el servidor.
 *
 * @param telemedicinaUrl URL de la página de telemedicina (Ajustes → Telemedicina),
 *        p. ej. https://www.sybiml.com/telemedicina/. Las APIs cuelgan de su origen.
 */
class TelemedicinaApi(telemedicinaUrl: String) {

    companion object {
        private const val TAG = "TelemedicinaApi"
        private const val DEFAULT_URL = "https://www.sybiml.com/telemedicina/"

        // jQuery envía JSON.stringify(...) con este content-type cuando no se indica otro
        private val FORM = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
        private val JSON = "application/json".toMediaType()
    }

    sealed class ApiKeyResultado {
        data class ServidorLleno(val mensaje: String) : ApiKeyResultado()
        /**
         * [apirtcId]/[apirtcToken] solo vienen si la app de apiRTC usa autenticación con token JSON;
         * la web actual no los usa, así que normalmente son nulos.
         */
        data class Asignada(
            val idApikeyMedico: JsonElement,
            val apikey: String,
            val apirtcId: String? = null,
            val apirtcToken: String? = null
        ) : ApiKeyResultado()
    }

    data class Medico(val datos: JsonObject) {
        val id: JsonElement get() = datos.get("id") ?: JsonNull.INSTANCE
        val idSucursal: JsonElement get() = datos.get("id_Sucursal") ?: JsonNull.INSTANCE
        val nombre: String get() = datos.get("nombre").textoONulo().orEmpty()
    }

    data class Notificacion(val idNotificacion: JsonElement, val stSucursal: JsonElement)

    private val paginaUrl: HttpUrl = normalizarUrl(telemedicinaUrl)
    private val origen: HttpUrl = paginaUrl.newBuilder().encodedPath("/").query(null).build()

    private val client = OkHttpClient.Builder()
        .soloCifrado()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    // ==========================================
    // API KEY DE apiRTC
    // ==========================================
    suspend fun obtenerApikey(idUsuarioWeb: Int, idCabina: String): ApiKeyResultado {
        val url = origen.newBuilder()
            .addPathSegments("system/ML/obtenerApikeyMedico/API/index.php")
            .addQueryParameter("usuario", idUsuarioWeb.toString())
            // La web manda su query string completa (location.search)
            .addQueryParameter("queryString", "?id_usuario=$idUsuarioWeb&idMachine=$idCabina")
            .build()
        val resp = get(url)

        val mensaje = resp.get("mensaje").textoONulo()
        if (!mensaje.isNullOrBlank()) return ApiKeyResultado.ServidorLleno(mensaje)

        val apikey = resp.get("apikey").textoONulo()
            ?: throw TelemedicinaException("El servidor no asignó una clave de videollamada")
        return ApiKeyResultado.Asignada(
            resp.get("id_apikeyMedico") ?: JsonNull.INSTANCE,
            apikey,
            resp.get("apirtc_id").textoONulo()?.takeIf { it.isNotBlank() },
            resp.get("apirtc_token").textoONulo()?.takeIf { it.isNotBlank() }
        )
    }

    /** Libera la clave de apiRTC y registra los minutos consumidos. */
    suspend fun liberarApikey(idApikeyMedico: JsonElement, minutosOcupados: Int) {
        val body = JsonObject().apply {
            add("id_apikeyMedico", idApikeyMedico)
            addProperty("i_minutosOcupados", minutosOcupados)
        }
        post(origen.resolve("system/ML/obtenerApikeyMedico/API/index.php")!!, body, JSON)
    }

    // ==========================================
    // MÉDICOS
    // ==========================================
    /** Devuelve el médico disponible para la cabina o null si no hay ninguno. */
    suspend fun obtenerMedicoDisponible(idCabina: String): Medico? {
        val url = origen.newBuilder()
            .addPathSegments("system/ML/Notificaciones/API/medicos.php")
            .addQueryParameter("cabinamedica", "true")
            .addQueryParameter("id_cabinaMedica", idCabina)
            .build()
        val resp = get(url)
        if (resp.get("status").textoONulo() != "200") return null
        val primero = (resp.get("data") as? JsonArray)?.firstOrNull() as? JsonObject
        return primero?.let { Medico(it) }
    }

    /** Nombre del médico que tomó la llamada identificada por [codigo]. */
    suspend fun obtenerNombreMedicoActual(idUsuarioWeb: Int, codigo: String): String? {
        val url = origen.newBuilder()
            .addPathSegments("system/ml/Notificaciones/API/medicoActual.php")
            .addQueryParameter("id_usuarioWeb", idUsuarioWeb.toString())
            .addQueryParameter("st_mensaje", codigo)
            .build()
        val primero = (get(url).get("data") as? JsonArray)?.firstOrNull() as? JsonObject
        return primero?.get("nombre").textoONulo()
    }

    // ==========================================
    // LISTA DE ESPERA
    // ==========================================
    /** Registra al paciente en la lista de espera. Devuelve el id de la cola. */
    suspend fun entrarListaEspera(idUsuarioWeb: Int, idCabina: String, idApikeyMedico: JsonElement): JsonElement {
        val body = JsonObject().apply {
            addProperty("id_usuarioWeb", idUsuarioWeb.toString())
            addProperty("id_cabinaMedica", idCabina)
            add("id_apikeyMedico", idApikeyMedico)
        }
        return post(logTelemedicinaUrl(), body, FORM).get("id") ?: JsonNull.INSTANCE
    }

    suspend fun salirListaEspera(idCola: JsonElement) {
        val body = JsonObject().apply { add("id_cola", idCola) }
        post(logTelemedicinaUrl(), body, FORM)
    }

    private fun logTelemedicinaUrl() = origen.resolve("system/ML/Notificaciones/API/logTelemedicina.php")!!

    // ==========================================
    // NOTIFICACIÓN AL MÉDICO
    // ==========================================
    /**
     * Usa notificacion_v2.php, igual que la web: si el paciente ya tiene una notificación activa
     * hoy la reutiliza en vez de insertar una fila nueva por cada intento.
     */
    suspend fun registrarNotificacion(campos: JsonObject): Notificacion {
        val resp = post(origen.resolve("system/ML/Notificaciones/API/notificacion_v2.php")!!, campos, FORM)
        val idNotificacion = resp.get("id_notificacion")
            ?: throw TelemedicinaException("El servidor no devolvió el id de la notificación")
        return Notificacion(idNotificacion, resp.get("st_sucursal") ?: JsonNull.INSTANCE)
    }

    suspend fun cancelarNotificacion(idNotificacion: JsonElement) {
        val body = JsonObject().apply { add("id_notificacion", idNotificacion) }
        post(origen.resolve("system/ML/Notificaciones/API/cancelarNotificacion.php")!!, body, FORM)
    }

    /**
     * Agrega el documento en la colección `notificacionesMedicos` de Firestore, que es lo que
     * dispara el aviso en el portal del médico. Usa la configuración web de Firebase que
     * publica el servidor (utils/util.php), igual que la página, vía la API REST de Firestore.
     */
    suspend fun notificarMedicoFirestore(campos: JsonObject) {
        val config = obtenerConfigFirebase()
        val projectId = config.get("projectId").textoONulo()
            ?: throw TelemedicinaException("Configuración de Firebase sin projectId")
        val apiKey = config.get("apiKey").textoONulo()
            ?: throw TelemedicinaException("Configuración de Firebase sin apiKey")

        val raiz = "projects/$projectId/databases/(default)/documents"
        val nombreDocumento = "$raiz/notificacionesMedicos/${generarIdDocumento()}"
        val documento = JsonObject().apply {
            addProperty("name", nombreDocumento)
            add("fields", JsonObject().apply {
                for ((clave, valor) in campos.entrySet()) add(clave, aValorFirestore(valor))
            })
        }
        val escritura = JsonObject().apply {
            add("update", documento)
            add("currentDocument", JsonObject().apply { addProperty("exists", false) })
            // Equivalente a firebase.firestore.FieldValue.serverTimestamp()
            add("updateTransforms", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("fieldPath", "timestamp")
                    addProperty("setToServerValue", "REQUEST_TIME")
                })
            })
        }
        val body = JsonObject().apply { add("writes", JsonArray().apply { add(escritura) }) }

        val url = "https://firestore.googleapis.com/v1/$raiz:commit".toHttpUrl()
            .newBuilder().addQueryParameter("key", apiKey).build()
        post(url, body, JSON)
        // Solo se recuerda si el commit tuvo éxito: el respaldo lee y actualiza este mismo documento
        firestoreDocumento = nombreDocumento
        firestoreApiKey = apiKey
    }

    /**
     * La web del paciente pide la configuración de Firebase a /telemedicina/utils/util.php, pero la
     * URL configurada en Ajustes puede apuntar a otra carpeta (p. ej. telemedicina_v2), donde ese
     * archivo no existe (404). Se prueba primero junto a la página y luego en /telemedicina/.
     */
    private suspend fun obtenerConfigFirebase(): JsonObject {
        val candidatas = listOf(
            paginaUrl.resolve("utils/util.php")!!,
            origen.resolve("telemedicina/utils/util.php")!!
        ).distinct()
        var ultimoError: TelemedicinaException? = null
        for (url in candidatas) {
            try {
                val config = get(url)
                if (config.get("projectId") != null) return config
            } catch (e: TelemedicinaException) {
                ultimoError = e
            }
        }
        throw ultimoError ?: TelemedicinaException("Configuración de Firebase sin projectId")
    }

    // ==========================================
    // RESPALDO WebRTC (lado paciente)
    // ==========================================
    /** Estado del respaldo en el documento de Firestore de esta consulta. [eliminado] = el médico ya lo borró. */
    data class EstadoFallback(val status: String?, val roomId: String?, val eliminado: Boolean = false)

    /** Datos que entrega el servidor para el respaldo; el JWT es del rol paciente. */
    data class CredencialesFallback(
        val apiBase: String,
        val socketUrl: String,
        val jwt: String,
        val iceServers: JsonArray
    )

    /**
     * Pide al servidor el token del paciente y los servidores ICE del respaldo. El servidor es
     * quien inicia sesión con las cuentas de servicio: la app no guarda ninguna contraseña.
     */
    suspend fun obtenerCredencialesFallback(idUsuarioWeb: Int): CredencialesFallback {
        val url = paginaUrl.resolve("utils/fallback_paciente.php")!!.newBuilder()
            .addQueryParameter("id_usuarioWeb", idUsuarioWeb.toString())
            .build()
        val resp = get(url)
        fun campo(nombre: String) = resp.get(nombre).textoONulo()?.takeIf { it.isNotBlank() }
            ?: throw TelemedicinaException("Credenciales de respaldo incompletas ($nombre)")
        return CredencialesFallback(
            apiBase = campo("apiBase").trimEnd('/'),
            socketUrl = campo("socketUrl"),
            jwt = campo("jwt"),
            iceServers = resp.get("iceServers") as? JsonArray ?: JsonArray()
        )
    }

    /** Solo el paciente crea la sala (POST /rooms); el médico se une con /rooms/{id}/join. */
    suspend fun crearSalaFallback(credenciales: CredencialesFallback): String {
        val request = Request.Builder()
            .url("${credenciales.apiBase}/rooms".toHttpUrl())
            .header("Authorization", "Bearer ${credenciales.jwt}")
            .post("".toRequestBody(null))
            .build()
        val resp = ejecutar(request)
        // La respuesta puede ser {room:{id}} o el objeto de la sala directamente
        val sala = resp.get("room") as? JsonObject ?: resp
        return sala.get("id").textoONulo()
            ?: throw TelemedicinaException("El servidor de respaldo no devolvió la sala")
    }

    private var firestoreDocumento: String? = null
    private var firestoreApiKey: String? = null

    /** Lee fallback_status / fallback_room_id del documento que creó esta consulta. */
    suspend fun leerEstadoFallback(): EstadoFallback? {
        val doc = firestoreDocumento ?: return null
        val url = "https://firestore.googleapis.com/v1/$doc".toHttpUrl()
            .newBuilder().addQueryParameter("key", firestoreApiKey).build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (resp.code == 404) return@use EstadoFallback(null, null, eliminado = true)
                    if (!resp.isSuccessful) return@use null
                    @Suppress("DEPRECATION")
                    val campos = (JsonParser().parse(resp.body?.string().orEmpty()) as? JsonObject)
                        ?.get("fields") as? JsonObject
                    fun texto(nombre: String) =
                        ((campos?.get(nombre) as? JsonObject)?.get("stringValue")).textoONulo()
                    EstadoFallback(texto("fallback_status"), texto("fallback_room_id"))
                }
            } catch (e: Exception) {
                Log.w(TAG, "⚠️ No se pudo leer el estado del respaldo: ${e.message}")
                null
            }
        }
    }

    /** El paciente publica 'sala_lista' con el id de la sala, igual que la web. */
    suspend fun publicarSalaFallback(roomId: String) {
        val doc = firestoreDocumento ?: throw TelemedicinaException("No hay documento de Firestore")
        val url = "https://firestore.googleapis.com/v1/$doc".toHttpUrl().newBuilder()
            .addQueryParameter("updateMask.fieldPaths", "fallback_status")
            .addQueryParameter("updateMask.fieldPaths", "fallback_room_id")
            .addQueryParameter("key", firestoreApiKey)
            .build()
        val cuerpo = JsonObject().apply {
            add("fields", JsonObject().apply {
                add("fallback_status", aValorFirestore(JsonPrimitive("sala_lista")))
                add("fallback_room_id", aValorFirestore(JsonPrimitive(roomId)))
            })
        }
        ejecutar(Request.Builder().url(url).patch(cuerpo.toString().toRequestBody(JSON)).build())
    }

    // ==========================================
    // HTTP
    // ==========================================
    private suspend fun get(url: HttpUrl): JsonObject =
        ejecutar(Request.Builder().url(url).get().build())

    private suspend fun post(url: HttpUrl, body: JsonObject, tipo: okhttp3.MediaType): JsonObject =
        ejecutar(Request.Builder().url(url).post(body.toString().toRequestBody(tipo)).build())

    private suspend fun ejecutar(request: Request): JsonObject = withContext(Dispatchers.IO) {
        val ruta = request.url.encodedPath
        try {
            client.newCall(request).execute().use { resp ->
                val texto = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.e(TAG, "❌ HTTP ${resp.code} en $ruta: ${texto.take(300)}")
                    throw TelemedicinaException("El servidor respondió ${resp.code}")
                }
                // Gson 2.8.5 (vía converter-gson) aún no tiene JsonParser.parseString
                @Suppress("DEPRECATION")
                val json = runCatching { JsonParser().parse(texto) }.getOrNull()
                json as? JsonObject ?: JsonObject().also {
                    if (texto.isNotBlank()) Log.w(TAG, "⚠️ Respuesta no JSON en $ruta: ${texto.take(300)}")
                }
            }
        } catch (e: TelemedicinaException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "🔥 Error de red en $ruta: ${e.message}", e)
            throw TelemedicinaException("No hay conexión con el servidor de telemedicina", e)
        }
    }

    private fun normalizarUrl(url: String): HttpUrl {
        val limpia = url.trim().let { if (it.endsWith("/")) it else "$it/" }
        return limpia.toHttpUrlOrNull() ?: run {
            Log.w(TAG, "⚠️ URL de telemedicina inválida '$url', usando $DEFAULT_URL")
            DEFAULT_URL.toHttpUrl()
        }
    }

    private fun generarIdDocumento(): String {
        val caracteres = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return (1..20).map { caracteres.random() }.joinToString("")
    }

    /** Convierte un valor JSON al formato tipado de la API REST de Firestore. */
    private fun aValorFirestore(valor: JsonElement): JsonObject = JsonObject().apply {
        val primitivo = valor as? JsonPrimitive
        when {
            primitivo == null -> add("nullValue", JsonNull.INSTANCE)
            primitivo.isBoolean -> addProperty("booleanValue", primitivo.asBoolean)
            primitivo.isNumber -> {
                val texto = primitivo.asNumber.toString()
                if (texto.any { it == '.' || it == 'e' || it == 'E' }) addProperty("doubleValue", primitivo.asDouble)
                else addProperty("integerValue", texto)
            }
            else -> addProperty("stringValue", primitivo.asString)
        }
    }
}

private fun JsonElement?.textoONulo(): String? =
    (this as? JsonPrimitive)?.asString
