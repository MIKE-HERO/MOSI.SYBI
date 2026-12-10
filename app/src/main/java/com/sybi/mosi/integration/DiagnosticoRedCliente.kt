package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import com.sybi.mosi.SpeedTestHelper
import com.sybi.mosi.network.ConnectivityStatus
import com.sybi.mosi.network.ConnectivityStatusProvider
import org.json.JSONObject

/**
 * Lo que la cabina midio de su propia red, en un momento concreto.
 *
 * Cada campo es nullable y el null significa "no se pudo medir", que no es lo
 * mismo que cero. Mandar un 0 de latencia o de bajada se leeria en el panel
 * como un enlace perfecto justo cuando la prueba fallo, que es el peor error
 * posible en una pantalla de diagnostico.
 */
data class MedicionRed(
    val ipPublica: String? = null,
    val ipLocal: String? = null,
    val mac: String? = null,
    val interfaz: String? = null,
    val tipoConexion: String? = null,
    val nombreRed: String? = null,
    val senalDbm: Int? = null,
    val senalNivel: Int? = null,
    val enlaceBajadaKbps: Int? = null,
    val enlaceSubidaKbps: Int? = null,
    val latenciaMs: Long? = null,
    val bajadaMbps: Double? = null,
    val subidaMbps: Double? = null,
    val duracionMs: Long = 0L
) {
    /**
     * Si se consiguio algo que ensenarle al tecnico. La duracion no cuenta:
     * esa siempre esta, aunque todo lo demas haya fallado.
     */
    val tieneAlgoUtil: Boolean
        get() = ipPublica != null || ipLocal != null || mac != null || interfaz != null ||
            tipoConexion != null || nombreRed != null || senalDbm != null || senalNivel != null ||
            enlaceBajadaKbps != null || enlaceSubidaKbps != null || latenciaMs != null ||
            bajadaMbps != null || subidaMbps != null

    /** El motivo que vera el tecnico si no hubo nada. null si si hubo. */
    fun motivoDelFracaso(): String? =
        if (tieneAlgoUtil) null
        else "La cabina no pudo leer nada de su red: ni IP, ni MAC, ni velocidad."
}

/**
 * Mide la red de la cabina cuando el panel lo pide, y nada mas.
 *
 * Esto NO es telemetria. La telemetria se manda sola cada pocos minutos y se
 * archiva; esto se mide solo cuando un tecnico pulsa un boton, viaja una vez
 * y no se guarda en ningun sitio -- ni aqui ni en el servidor. La IP publica,
 * la MAC y las velocidades son ciertas en el momento de medirlas y a la hora
 * ya no describen nada.
 *
 * El test de velocidad descarga unos megas de verdad, asi que medir cuesta
 * entre 10 y 30 segundos y gasta datos. Por eso no se hace por iniciativa
 * propia: solo cuando hay una orden.
 */
object DiagnosticoRedCliente {

    private const val TAG = "DiagnosticoRed"

    suspend fun medir(context: Context): MedicionRed {
        val arranque = System.currentTimeMillis()
        val estado = runCatching { ConnectivityStatusProvider.get(context) }
            .onFailure { Log.w(TAG, "No se pudo leer la conectividad: ${it.message}") }
            .getOrNull()
        val velocidad = runCatching { SpeedTestHelper.ejecutarTest() }
            .onFailure { Log.w(TAG, "El test de velocidad fallo: ${it.message}") }
            .getOrNull()

        val medicion = armar(estado, velocidad, System.currentTimeMillis() - arranque)
        Log.d(TAG, "Medicion lista en ${medicion.duracionMs} ms. Util: ${medicion.tieneAlgoUtil}")
        return medicion
    }

    /**
     * Junta las dos fuentes en una medicion, descartando lo que no es un dato.
     *
     * Separado de medir() a proposito: aqui no hay nada de Android, asi que
     * esta parte -- la que decide que viaja y que no -- se puede probar de
     * verdad en la JVM.
     */
    internal fun armar(
        estado: ConnectivityStatus?,
        velocidad: SpeedTestHelper.ResultadoSpeedTest?,
        duracionMs: Long
    ): MedicionRed = MedicionRed(
        ipPublica = velocidad?.ipPublica?.limpio(),
        ipLocal = estado?.localIp?.limpio(),
        mac = estado?.macAddress?.limpio(),
        interfaz = estado?.interfaceName?.limpio(),
        tipoConexion = estado?.transport?.limpio(),
        nombreRed = estado?.ssid?.limpio(),
        senalDbm = estado?.signalDbm,
        senalNivel = estado?.signalLevel,
        // downlinkKbps y upstreamKbps valen -1 cuando el sistema no los
        // declara, no 0. Un -1 en el panel seria basura.
        enlaceBajadaKbps = estado?.downlinkKbps?.takeIf { it > 0 },
        enlaceSubidaKbps = estado?.upstreamKbps?.takeIf { it > 0 },
        latenciaMs = velocidad?.latenciaMs,
        bajadaMbps = velocidad?.bajadaMbps,
        subidaMbps = velocidad?.subidaMbps,
        duracionMs = duracionMs
    )

    /** Una cadena en blanco no es un dato; el SSID oculto llega asi. */
    private fun String.limpio(): String? = trim().takeIf { it.isNotEmpty() }

    /** Lo unico que toca Android aqui: pasar la medicion al JSON que viaja. */
    fun MedicionRed.aJson(): JSONObject {
        val j = JSONObject()
        ipPublica?.let { j.put("ip_publica", it) }
        ipLocal?.let { j.put("ip_local", it) }
        mac?.let { j.put("mac", it) }
        interfaz?.let { j.put("interfaz", it) }
        tipoConexion?.let { j.put("tipo_conexion", it) }
        nombreRed?.let { j.put("nombre_red", it) }
        senalDbm?.let { j.put("senal_dbm", it) }
        senalNivel?.let { j.put("senal_nivel", it) }
        enlaceBajadaKbps?.let { j.put("enlace_bajada_kbps", it) }
        enlaceSubidaKbps?.let { j.put("enlace_subida_kbps", it) }
        latenciaMs?.let { j.put("latencia_ms", it) }
        bajadaMbps?.let { j.put("bajada_mbps", it) }
        subidaMbps?.let { j.put("subida_mbps", it) }
        j.put("duracion_ms", duracionMs)
        return j
    }
}
