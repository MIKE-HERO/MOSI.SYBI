package com.sybi.mosi.integration

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.sybi.mosi.DeviceInfoActivity
import com.sybi.mosi.TelemedicineSettingsActivity
import com.sybi.mosi.admin.PermisosAdmin
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import com.sybi.mosi.network.soloCifrado

data class MosiAvailableUpdate(
    val id: String,
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val mandatory: Boolean,
    val requestId: String,
    /**
     * El panel eligio esta version para ESTA cabina.
     *
     * No es lo mismo que `mandatory`: una opcional no se instala sola, pero una
     * asignada si, porque ya hubo una persona decidiendo en el panel. Es lo que
     * hace que el boton del directorio no dependa de que alguien acepte un aviso
     * delante del quiosco.
     */
    val asignada: Boolean = false
)

data class MosiSucursal(val id: Int, val nombre: String) {
    override fun toString(): String = nombre
}

data class MosiCliente(val id: String, val nombre: String)

class MosiApiException(message: String, val statusCode: Int? = null) : Exception(message)

/**
 * Que logotipo debe tener esta cabina en su pantalla de inicio.
 *
 * No es una orden: viene en cada sondeo y dice el estado deseado, no una
 * accion. La cabina lo compara con lo que ya aplico y actua solo si cambio.
 */
data class LogoInicioRemotoDto(val archivo: String, val url: String)

/** Lo que devuelve un sondeo: lo que hay que hacer y como hay que estar. */
/**
 * Lo que el servidor entrega cuando el panel autorizo reactivar esta cabina.
 *
 * Lleva la serie ademas del codigo porque quien pregunta puede no saberla: es
 * justo el caso que esto viene a resolver.
 */
data class MosiReactivacion(val codigo: String, val numeroSerie: String)

/**
 * Un encargo del panel que se mira al momento: volver a buscar el VideoLoop,
 * decir si el correo esta configurado, recibir una cuenta nueva.
 *
 * Va por un carril propio del sondeo, separado de [MosiOrden]: esa se consume
 * al entregarse, asi que si compartieran sitio, pedir un diagnostico cancelaria
 * un rescate a medias.
 */
data class MosiTarea(
    val tipo: String,
    val nonce: String,
    val venceEnSegundos: Long,
    val datos: JSONObject
) {
    companion object {
        const val VIDEOLOOP_RESCATE = "videoloop_rescate"
        const val CORREO_ESTADO = "correo_estado"
        const val CORREO_CONFIGURAR = "correo_configurar"

        /**
         * El panel le lanzo una actualizacion a ESTA cabina y quiere que la
         * busque ya, sin esperar al siguiente arranque ni a la ronda del
         * programador. El APK no viaja por aqui: sigue llegando por el canal
         * de actualizaciones de siempre.
         */
        const val ACTUALIZAR_APP = "actualizar_app"

        /**
         * El panel pide que la cabina se fije como propietaria del dispositivo
         * (device owner) usando root. Es la misma operacion que el arranque
         * intenta solo; esto es el disparo manual para reintentar o forzarla.
         */
        const val DEVICE_OWNER_ADQUIRIR = "device_owner_adquirir"
    }
}

data class MosiSondeo(
    val orden: MosiOrden?,
    val logoInicio: LogoInicioRemotoDto?,
    /**
     * Clave nueva de VideoLoop, si el panel acaba de enlazar uno con esta
     * cabina. Viene una sola vez: el servidor la borra al entregarla.
     */
    val videoloopClave: String?,
    /** El encargo que el panel dejo para esta cabina, si hay alguno. */
    val tarea: MosiTarea? = null,
    /**
     * Temporada visual que el panel eligio para ESTA cabina: el adorno de la
     * pantalla de inicio. Declarativa como [logoInicio] -- viene en cada vuelta,
     * asi que tanto lo enciende como lo apaga.
     *
     * null NO es "sin adorno": es "el panel no supo decirlo" (version vieja del
     * servidor, falta la columna, la base tropezo). Ante eso la cabina se queda
     * con lo que tiene guardado. Para apagarlo, el panel manda "ninguna".
     */
    val temporada: String? = null,
    /** Definicion visual COMPLETA de una temporada nueva (data-driven), si el panel la manda. */
    val temporadaVisual: String? = null
)

/** Una tarea que el panel dejo para esta cabina. Hoy solo hay una clase. */
data class MosiOrden(
    val tipo: String,
    val nonce: String,
    val venceEnSegundos: Long
) {
    companion object {
        const val DIAGNOSTICO_RED = "diagnostico_red"
    }
}

/** Cliente del canal administrativo MOSI. Nunca registra tokens ni cuerpos clínicos. */
class MosiApiClient(private val context: Context) {
    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        /** Administrador MOSI; es distinto del portal clínico configurado para videollamadas. */
        private const val ADMIN_BASE_URL = "https://www.sybiml.com/php8/adminVending/public/"
    }

    private val client = OkHttpClient.Builder()
        .soloCifrado()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun activar(codigo: String, numeroSerie: String): JSONObject {
        val body = JSONObject()
            .put("codigo_activacion", codigo.trim())
            .put("numero_serie", numeroSerie.trim())
            .put("device_id", MosiSecureStore.deviceId(context))
            .put("android_id", androidId())
            .put("package_name", context.packageName)
            .put("certificado_sha256", certificateSha256())

        val response = post("/api/mosi_activar.php", body, authenticated = false)
        val data = response.optJSONObject("data")
            ?: throw MosiApiException("La respuesta de activación no contiene data")
        val token = data.optString("token")
        if (!token.startsWith("MLMOSI_")) throw MosiApiException("El servidor no entregó un token MOSI válido")

        val routes = data.optJSONObject("rutas") ?: JSONObject()
        val interval = data.optLong("intervalo_sincronizacion", 300L).coerceAtLeast(300L)
        MosiSecureStore.guardarActivacion(
            context = context,
            token = token,
            serial = numeroSerie,
            intervaloSegundos = interval,
            rutaTelemetria = routes.optString("telemetria", "/api/mosi_telemetria.php"),
            rutaConsultaActualizacion = routes.optString("actualizacion_consultar", "/api/mosi_actualizacion_consultar.php"),
            rutaEventoActualizacion = routes.optString("actualizacion_evento", "/api/mosi_actualizacion_evento.php")
        )
        context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE).edit()
            .putString(DeviceInfoActivity.PREF_DEVICE_SERIAL, numeroSerie.trim())
            .apply()
        RespaldoIdentidad.guardar(context)
        return data
    }

    fun iniciarSesionInstalador(email: String, password: String): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val response = post(
            "/api/mosi_instalador_login.php",
            JSONObject().put("email", email.trim()).put("password", password)
                .put("app_version", info.versionName.orEmpty()),
            authenticated = false
        )
        val token = response.optJSONObject("data")?.optString("token").orEmpty()
        if (!token.startsWith("TECH_")) throw MosiApiException("El servidor no entregó una sesión de instalador válida")
        return token
    }

    fun verificarServidorInstalacion(): String {
        val url = resolveRoute("/api/mosi_instalador_login.php")
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .post(JSONObject().toString().toRequestBody(JSON)).build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            // El endpoint responde 422 a un POST vacío: eso confirma que existe,
            // procesa JSON y está listo para recibir las credenciales reales.
            val healthy = (response.isSuccessful && json?.optBoolean("ok") == true) ||
                    (response.code == 422 && json?.has("error") == true)
            if (!healthy) {
                val detail = json?.optString("error")?.takeIf { it.isNotBlank() }
                throw MosiApiException(detail ?: "Administrador no disponible (HTTP ${response.code})", response.code)
            }
            return url
        }
    }

    fun listarClientes(tokenInstalador: String): List<MosiCliente> {
        val response = post(
            "/api/mosi_instalacion_clientes.php", JSONObject(), authenticated = false,
            extraHeaders = mapOf("X-Tecnico-Token" to tokenInstalador)
        )
        val items = response.optJSONArray("data") ?: JSONArray()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id_cliente").trim()
            val nombre = item.optString("nombre").trim()
            if (id.isNotBlank() && nombre.isNotBlank()) MosiCliente(id, nombre) else null
        }
    }

    fun listarSucursales(tokenInstalador: String, clienteId: String): List<MosiSucursal> {
        val response = post(
            "/api/mosi_instalacion_sucursales.php",
            JSONObject().put("id_cliente", clienteId.trim()), authenticated = false,
            extraHeaders = mapOf("X-Tecnico-Token" to tokenInstalador)
        )
        val items = response.optJSONArray("data") ?: JSONArray()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optInt("id_sucursal_clinica")
            val nombre = item.optString("nombre").trim()
            if (id > 0 && nombre.isNotBlank()) MosiSucursal(id, nombre) else null
        }
    }

    fun completarInstalacion(
        tokenInstalador: String,
        numeroSerie: String,
        clienteId: String,
        clienteNombre: String,
        sucursal: MosiSucursal,
        videoLoopHost: String,
        videoLoopPort: Int,
        videoLoopKey: String,
        videoLoopEmail: String,
        printerIp: String,
        printerPort: Int
    ): JSONObject {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val config = JSONObject()
            .put("id_cliente", clienteId.trim())
            .put("cliente_nombre", clienteNombre.trim())
            .put("videoloop_host", videoLoopHost.trim())
            .put("videoloop_port", videoLoopPort)
            .put("videoloop_clave", videoLoopKey)
            .put("videoloop_email", videoLoopEmail.trim())
            .put("impresora_ip", printerIp.trim())
            .put("impresora_puerto", printerPort)
        val body = JSONObject()
            .put("numero_serie", numeroSerie.trim())
            .put("id_sucursal_clinica", sucursal.id)
            .put("device_id", MosiSecureStore.deviceId(context))
            .put("android_id", androidId())
            .put("package_name", context.packageName)
            .put("certificado_sha256", certificateSha256())
            .put("app_version", info.versionName.orEmpty())
            .put("configuracion", config)
        val response = post(
            "/api/mosi_instalacion_completar.php", body, authenticated = false,
            extraHeaders = mapOf("X-Tecnico-Token" to tokenInstalador)
        )
        val data = response.optJSONObject("data") ?: throw MosiApiException("La instalación no devolvió datos")
        guardarActivacion(data, numeroSerie)
        context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE).edit()
            .putString(DeviceInfoActivity.PREF_DEVICE_SERIAL, numeroSerie.trim())
            .putString(TelemedicineSettingsActivity.PREF_CLIENTE, clienteId.trim())
            .putString(TelemedicineSettingsActivity.PREF_CLIENTE_NOMBRE, clienteNombre.trim())
            .putString(TelemedicineSettingsActivity.PREF_SUCURSAL, sucursal.id.toString())
            .putString(TelemedicineSettingsActivity.PREF_SUCURSAL_NOMBRE, sucursal.nombre)
            .putBoolean(TelemedicineSettingsActivity.PREF_TELEMEDICINE_ENABLED, true)
            .putString("printer_ip", printerIp.trim())
            .apply()
        com.sybi.mosi.VideoLoopRemote.saveHostPort(context, "${videoLoopHost.trim()}:$videoLoopPort")
        com.sybi.mosi.VideoLoopRemote.saveKey(context, videoLoopKey)
        RespaldoIdentidad.guardar(context)
        return data
    }

    private fun guardarActivacion(data: JSONObject, numeroSerie: String) {
        val token = data.optString("token")
        if (!token.startsWith("MLMOSI_")) throw MosiApiException("El servidor no entregó un token MOSI válido")
        val routes = data.optJSONObject("rutas") ?: JSONObject()
        MosiSecureStore.guardarActivacion(
            context, token, numeroSerie, data.optLong("intervalo_sincronizacion", 300L),
            routes.optString("telemetria", "/api/mosi_telemetria.php"),
            routes.optString("actualizacion_consultar", "/api/mosi_actualizacion_consultar.php"),
            routes.optString("actualizacion_evento", "/api/mosi_actualizacion_evento.php")
        )
    }

    fun enviarTelemetria(requestId: String, telemetry: JSONObject) {
        val route = MosiSecureStore.rutaTelemetria(context)
        val serial = requireSerial()
        val deviceId = MosiSecureStore.deviceId(context)
        android.util.Log.d("MosiApiClient", "📤 [TELEMETRIA] POST a ruta: $route | Serial: $serial | DeviceId: $deviceId | RequestId: $requestId")
        val body = JSONObject()
            .put("request_id", requestId)
            .put("numero_serie", serial)
            .put("device_id", deviceId)
            .put("telemetria", telemetry)
        val resp = post(route, body, authenticated = true)
        android.util.Log.d("MosiApiClient", "📥 [TELEMETRIA] Respuesta exitosa recibida: $resp")
    }

    fun consultarActualizacion(requestId: String = UUID.randomUUID().toString()): MosiAvailableUpdate? {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION") packageInfo.versionCode.toLong()
        }
        val body = JSONObject()
            .put("request_id", requestId)
            .put("numero_serie", requireSerial())
            .put("version_code_actual", versionCode)
            .put("version_name_actual", packageInfo.versionName.orEmpty())
        val response = post(MosiSecureStore.rutaConsultaActualizacion(context), body, authenticated = true)
        val update = response.optJSONObject("data")?.optJSONObject("actualizacion") ?: return null
        val url = update.optString("apk_url")
        val sha = update.optString("sha256").lowercase(Locale.US)
        if (url.isBlank()) return null
        if (!sha.matches(Regex("[0-9a-f]{64}"))) {
            throw MosiApiException("La actualización no incluye un SHA-256 válido")
        }
        return MosiAvailableUpdate(
            id = update.optString("id_actualizacion", update.optString("id")),
            versionCode = update.optLong("version_code", 0L),
            versionName = update.optString("version_name"),
            apkUrl = url,
            sha256 = sha,
            mandatory = update.optBoolean("obligatoria", false),
            requestId = requestId,
            asignada = update.optBoolean("asignada", false)
        )
    }

    fun reportarEventoActualizacion(
        event: String,
        updateId: String,
        version: String,
        requestId: String,
        detail: String? = null
    ) {
        val body = JSONObject()
            .put("request_id", requestId.ifBlank { UUID.randomUUID().toString() })
            .put("numero_serie", requireSerial())
            .put("id_actualizacion", updateId)
            .put("evento", event)
            .put("version", version)
        if (!detail.isNullOrBlank()) body.put("detalle", detail.take(500))
        post(MosiSecureStore.rutaEventoActualizacion(context), body, authenticated = true)
    }

    /**
     * Eventos de la propia app, a la misma bitacora que el resto: los cinco
     * momentos del ciclo de vida y la medicion que se quedo a medias.
     *
     * Va aparte de [reportarEventoTelemedicina] para no ensanchar la lista
     * blanca de aquella: lo que entra ahi son consultas, y una comprobacion que
     * admite de todo deja de comprobar nada.
     */
    fun reportarEventoApp(
        evento: String,
        detalle: String? = null,
        requestId: String = UUID.randomUUID().toString()
    ) {
        val permitidos = setOf(
            "app_arranque", "app_primer_plano", "app_segundo_plano", "app_cierre", "app_caida",
            "medicion_parcial",
            "ecg_error",
        )
        require(evento in permitidos) { "Evento de app no válido" }
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        val body = JSONObject()
            .put("request_id", requestId.ifBlank { UUID.randomUUID().toString() })
            .put("numero_serie", requireSerial())
            .put("sesion_id", "app-$requestId".take(120))
            .put("evento", evento)
            .put("version_code", versionCode)
            .put("version_name", info.versionName.orEmpty())
        if (!detalle.isNullOrBlank()) body.put("detalle", detalle.take(300))
        post("/api/mosi_telemedicina_evento.php", body, authenticated = true)
    }

    fun reportarEventoTelemedicina(
        event: String,
        sessionId: String,
        requestId: String = UUID.randomUUID().toString(),
        detail: String? = null
    ) {
        val allowed = setOf("inicio", "fin", "cancelacion", "error")
        require(event in allowed) { "Evento de telemedicina no válido" }
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        val body = JSONObject()
            .put("request_id", requestId.ifBlank { UUID.randomUUID().toString() })
            .put("numero_serie", requireSerial())
            .put("sesion_id", sessionId.take(120))
            .put("evento", event)
            .put("version_code", versionCode)
            .put("version_name", info.versionName.orEmpty())
        if (!detail.isNullOrBlank()) body.put("detalle", detail.take(300))
        post("/api/mosi_telemedicina_evento.php", body, authenticated = true)
    }

    /**
     * Intermitencia del servicio de internet: a que hora se perdio la conexion
     * y a que hora volvio.
     *
     * Viaja por el mismo canal de eventos que la telemedicina a proposito: es la
     * bitacora de eventos de la cabina, y el panel ya la lee entera. Lo que la
     * distingue es el tipo de evento y que trae las dos horas del corte.
     */
    /**
     * Ademas de las horas que marca el reloj de la cabina, se envia cuanto hace
     * que ocurrio cada extremo del corte, medido justo al mandar el reporte. El
     * servidor usa eso para anclar el incidente a SU reloj: una cabina con la
     * hora o la zona mal puesta -- que es lo normal en un equipo sin SIM y sin
     * nadie que lo configure -- dejaba el corte situado en el futuro.
     */
    fun reportarIntermitenciaRed(
        incidenteId: String,
        inicioIso: String,
        finIso: String,
        duracionSegundos: Long,
        haceSegundosInicio: Long,
        haceSegundosFin: Long,
        requestId: String = UUID.randomUUID().toString()
    ) {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        val body = JSONObject()
            .put("request_id", requestId.ifBlank { UUID.randomUUID().toString() })
            .put("numero_serie", requireSerial())
            .put("sesion_id", incidenteId.ifBlank { "red-$inicioIso" }.take(120))
            .put("evento", "intermitencia")
            .put("inicio_offline", inicioIso)
            .put("fin_offline", finIso)
            .put("duracion_segundos", duracionSegundos)
            .put("hace_segundos_inicio", haceSegundosInicio)
            .put("hace_segundos_fin", haceSegundosFin)
            .put("version_code", versionCode)
            .put("version_name", info.versionName.orEmpty())
        post("/api/mosi_telemedicina_evento.php", body, authenticated = true)
    }

    fun technicalTelemetry(
        pendingSync: Int,
        recentErrors: Int,
        sensors: JSONArray,
        velocidad: com.sybi.mosi.SpeedTestHelper.ResultadoSpeedTest? = null
    ): JSONObject {
        val network = com.sybi.mosi.network.ConnectivityStatusProvider.get(context)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        val json = JSONObject()
            .put("version_code", code)
            .put("version_name", info.versionName.orEmpty())
            .put("tipo_conexion", network.transport)
            .put("internet_disponible", network.internetAvailable)
            .put("wifi_conectado", network.wifiConnected)
            .put("ethernet_conectado", network.ethernetConnected)
            .put("nombre_red", network.ssid ?: JSONObject.NULL)
            // Identidad de red en la cabina. Hasta ahora estos cuatro se median
            // y se descartaban aqui mismo; el panel los pedia a mano, asi que lo
            // que mostraba era lo que alguien tecleo el dia de la instalacion.
            .put("ip_local", network.localIp ?: JSONObject.NULL)
            .put("mac_address", network.macAddress ?: JSONObject.NULL)
            .put("interfaz_red", network.interfaceName ?: JSONObject.NULL)
            .put("senal_dbm", network.signalDbm ?: JSONObject.NULL)
            .put("senal_nivel", network.signalLevel ?: JSONObject.NULL)
            // Capacidad que declara el enlace, no medida real: es lo que el
            // sistema cree del interfaz. Barato (no gasta datos) pero optimista.
            .put("enlace_bajada_kbps", network.downlinkKbps.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("enlace_subida_kbps", network.upstreamKbps.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("pendientes_sincronizacion", pendingSync)
            .put("errores_recientes", recentErrors)
            .put("ultima_sincronizacion", MosiSecureStore.ultimaSincronizacion(context) ?: JSONObject.NULL)
            .put("device_owner", PermisosAdmin.esPropietario(context))
            .put("sensores", sensors)

        // Medicion real contra Cloudflare. Solo viaja en los latidos que la
        // corrieron: si fuera en todos, el panel no podria distinguir "no se
        // midio esta vez" de "se midio y salio cero".
        if (velocidad != null) {
            json.put("velocidad_bajada_mbps", velocidad.bajadaMbps ?: JSONObject.NULL)
                .put("velocidad_subida_mbps", velocidad.subidaMbps ?: JSONObject.NULL)
                .put("latencia_ms", velocidad.latenciaMs ?: JSONObject.NULL)
                .put("ip_publica", velocidad.ipPublica ?: JSONObject.NULL)
                .put("velocidad_error", velocidad.error ?: JSONObject.NULL)
        }
        return json
    }

    /**
     * Pregunta si el panel autorizo reactivar esta cabina, y devuelve el codigo
     * de activacion si lo hizo.
     *
     * Va sin token, y tiene que ser asi: esto lo llama precisamente una cabina
     * que no tiene token. Lo que lo sostiene no es una credencial nuestra, sino
     * que el servidor no entrega nada mientras un administrador no haya abierto
     * una ventana para esta serie concreta.
     *
     * La serie se pasa desde fuera porque en este punto MosiSecureStore ya no la
     * tiene: quien llama la busca donde haya quedado.
     *
     * Devuelve null cuando no hay nada autorizado, que es el caso normal.
     */
    fun consultarReactivacion(numeroSerie: String): MosiReactivacion? {
        val cuerpo = JSONObject()
            .put("numero_serie", numeroSerie.trim())
            .put("device_id", MosiSecureStore.deviceId(context))
            .put("android_id", androidId())
        val respuesta = post("/api/mosi_reactivacion_entregar.php", cuerpo, authenticated = false)
        val datos = respuesta.optJSONObject("data") ?: return null
        if (!datos.optBoolean("autorizada", false)) return null
        val codigo = datos.optString("codigo_activacion").orEmpty()
        if (codigo.isBlank()) return null
        // La serie viene en la respuesta y manda sobre la que creiamos tener:
        // una cabina reinstalada pregunta sin saber quien es y la recupera aqui.
        return MosiReactivacion(codigo, datos.optString("numero_serie").orEmpty().trim())
    }

    /**
     * Pregunta al servidor si hay una orden para esta cabina.
     *
     * Se llama cada 30 s, asi que es a proposito lo mas escueto posible: un
     * JSON con el numero de serie y una respuesta que casi siempre es
     * "orden": null.
     */
    fun consultarSondeo(): MosiSondeo {
        val respuesta = post(
            "/api/mosi_orden_consultar.php",
            JSONObject().put("numero_serie", requireSerial()),
            authenticated = true
        )
        val datos = respuesta.optJSONObject("data")

        val ordenJson = datos?.optJSONObject("orden")
        val nonce = ordenJson?.optString("nonce").orEmpty()
        val orden = if (ordenJson == null || nonce.isBlank()) null else MosiOrden(
            tipo = ordenJson.optString("tipo"),
            nonce = nonce,
            venceEnSegundos = ordenJson.optLong("vence_en_segundos", 120L)
        )

        val logoJson = datos?.optJSONObject("logo_inicio")
        val archivo = logoJson?.optString("archivo").orEmpty()
        val url = logoJson?.optString("url").orEmpty()
        // Solo http(s): esta URL acaba en una descarga. Y las dos partes tienen
        // que venir, porque el nombre es lo que luego evita redescargar.
        val logoInicio = if (archivo.isBlank() || !url.startsWith("http", ignoreCase = true)) null
            else LogoInicioRemotoDto(archivo, url)

        // RemoteAuth de VideoLoop admite de 4 a 32 caracteres sin espacios: lo
        // que no cumpla eso no lo aceptaria, asi que se descarta aqui antes de
        // pisar la clave buena que ya tiene la cabina.
        //
        // El isNull NO sobra, y aqui el precio de que falte es alto. El panel
        // manda "videoloop_clave": null en casi todos los latidos -- la clave
        // viene una sola vez y el servidor la borra al entregarla -- y en Android
        // optString sobre un null de JSON devuelve la CADENA "null". Que son
        // cuatro caracteres sin espacios, o sea que pasaba el filtro de abajo y
        // la cabina se guardaba "null" COMO CLAVE, perdiendo la buena para
        // siempre. El aviso ni se repetia, porque a la vuelta siguiente la
        // guardada ya era igual a la recibida.
        val claveCruda = datos
            ?.takeIf { it.has("videoloop_clave") && !it.isNull("videoloop_clave") }
            ?.optString("videoloop_clave").orEmpty().trim()
        val videoloopClave = claveCruda.takeIf {
            it.length in 4..32 &&
                it.none(Char::isWhitespace) &&
                // Cinturon y tirantes: aunque el guardia de arriba fallara en
                // alguna version de Android, "null" nunca es una clave.
                !it.equals("null", ignoreCase = true)
        }

        val tareaJson = datos?.optJSONObject("tarea")
        val tareaNonce = tareaJson?.optString("nonce").orEmpty()
        val tareaTipo = tareaJson?.optString("tipo").orEmpty()
        val tarea = if (tareaJson == null || tareaNonce.isBlank() || tareaTipo.isBlank()) null else MosiTarea(
            tipo = tareaTipo,
            nonce = tareaNonce,
            venceEnSegundos = tareaJson.optLong("vence_en_segundos", 120L),
            datos = tareaJson.optJSONObject("datos") ?: JSONObject()
        )

        // Se pasa en crudo: traducirla es cosa de Temporada.de(), que cae en
        // NINGUNA ante una clave que esta version no conozca.
        //
        // El isNull no sobra: en Android, optString sobre un null de JSON
        // devuelve la CADENA "null", no vacio. Y el panel manda
        // "temporada": null cuando no hay adorno, que es el caso normal.
        val temporada = datos
            ?.takeIf { it.has("temporada") && !it.isNull("temporada") }
            ?.optString("temporada").orEmpty().trim().takeIf { it.isNotBlank() }

        // Definicion visual COMPLETA (data-driven): temporadas que el APK no trae
        // compiladas. Se pasa el JSON crudo; Temporada.parseVisual lo interpreta.
        val temporadaVisual = datos
            ?.optJSONObject("temporada_def")
            ?.toString()
            ?.takeIf { it.isNotBlank() && it != "{}" }

        return MosiSondeo(orden, logoInicio, videoloopClave, tarea, temporada, temporadaVisual)
    }

    /**
     * Entrega la medicion de red que se pidio. El servidor la deja en un
     * archivo que se borra solo: no se guarda en base de datos.
     */
    fun reportarDiagnosticoRed(nonce: String, datos: JSONObject?, error: String?) {
        val cuerpo = JSONObject()
            .put("numero_serie", requireSerial())
            .put("nonce", nonce)
        if (error != null) cuerpo.put("error", error) else cuerpo.put("datos", datos ?: JSONObject())
        post("/api/mosi_diagnostico_reportar.php", cuerpo, authenticated = true)
    }

    /**
     * Entrega el resultado de un encargo del panel.
     *
     * Lleva el nonce porque el resultado puede llegar tarde: si quien lo pidio
     * ya encargo otra cosa, el servidor lo descarta en vez de pisar lo nuevo.
     */
    fun reportarTarea(tipo: String, nonce: String, datos: JSONObject?, error: String?) {
        val cuerpo = JSONObject()
            .put("numero_serie", requireSerial())
            .put("tipo", tipo)
            .put("nonce", nonce)
        if (error != null) cuerpo.put("error", error.take(300)) else cuerpo.put("datos", datos ?: JSONObject())
        post("/api/mosi_tarea_reportar.php", cuerpo, authenticated = true)
    }

    private fun post(
        route: String,
        body: JSONObject,
        authenticated: Boolean,
        extraHeaders: Map<String, String> = emptyMap()
    ): JSONObject {
        val url = resolveRoute(route)
        android.util.Log.d("MosiApiClient", "🌐 [API] POST request a URL: $url | Autenticado: $authenticated")
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON))
        if (authenticated) {
            val token = MosiSecureStore.token(context)
            if (token.isBlank()) throw MosiApiException("Esta cabina no está activada")
            requestBuilder.header("Authorization", "Bearer $token")
        }
        extraHeaders.forEach { (name, value) -> requestBuilder.header(name, value) }
        client.newCall(requestBuilder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            android.util.Log.d("MosiApiClient", "🌐 [API] HTTP ${response.code} respuesta para $url | Cuerpo: ${text.take(500)}")
            if (!response.isSuccessful) {
                if (authenticated && (response.code == 401 || response.code == 403)) {
                    // Antes aqui se borraba la activacion. Era una reaccion
                    // desproporcionada: un 401 puede venir de un fallo del
                    // servidor -- un ALTER TABLE caido, por ejemplo -- y la
                    // cabina se quedaba sin token de forma irreversible, sin
                    // haber hecho nada mal. Para volver habia que ir al equipo.
                    //
                    // Conservar el token no tiene contrapartida. Si de verdad
                    // fue revocado, el servidor seguira contestando 401 y lo
                    // registra en el tablero como "Token rechazado"; y cuando
                    // alguien reactive la cabina, el token nuevo pisa al viejo.
                    // Guardarlo no le da acceso a nada: quien decide es el
                    // servidor.
                    android.util.Log.e(
                        "MosiApiClient",
                        "🔒 [API] HTTP ${response.code} en $url. Se conserva la activación: " +
                            "puede ser un fallo del servidor y no un token revocado."
                    )
                    // Se conserva, pero se anota. Sin esto la cabina creia estar
                    // activada con un token que el servidor ya no acepta, dejaba
                    // de pedir reactivacion y se quedaba ahi. La anotacion se
                    // borra sola en cuanto el servidor vuelva a aceptar algo.
                    MosiSecureStore.marcarTokenRechazado(context)
                }
                val error = runCatching { JSONObject(text).optString("error") }.getOrNull()
                throw MosiApiException(error?.takeIf { it.isNotBlank() } ?: "Servidor MOSI respondió HTTP ${response.code}", response.code)
            }
            if (authenticated) MosiSecureStore.marcarTokenAceptado(context)
            val json = runCatching { JSONObject(text) }
                .getOrElse { throw MosiApiException("El servidor MOSI devolvió JSON inválido") }
            val success = when {
                json.has("ok") -> json.optBoolean("ok")
                json.has("success") -> json.optBoolean("success")
                json.has("exito") -> json.optBoolean("exito")
                else -> true
            }
            if (!success) throw MosiApiException(json.optString("error", json.optString("mensaje", "Operación rechazada por MOSI")))
            return json
        }
    }

    private fun resolveRoute(route: String): String {
        if (route.startsWith("https://")) return route
        val base = ADMIN_BASE_URL.toHttpUrl()
        return base.resolve(route.trimStart('/'))?.toString()
            ?: throw MosiApiException("Ruta administrativa MOSI inválida: $route")
    }

    private fun requireSerial(): String = MosiSecureStore.serialActivado(context).ifBlank {
        throw MosiApiException("La activación no tiene número de serie")
    }

    private fun androidId(): String = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ANDROID_ID
    ).orEmpty()

    private fun certificateSha256(): String {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures.orEmpty()
        }
        val signature = signatures.firstOrNull() ?: throw MosiApiException("No se pudo leer el certificado de la app")
        return MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    fun nowIso(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
        timeZone = TimeZone.getDefault()
    }.format(Date())
}