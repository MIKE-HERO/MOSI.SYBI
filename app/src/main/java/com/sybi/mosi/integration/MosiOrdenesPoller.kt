package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import com.sybi.mosi.AutoLogHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pregunta al servidor, cada 30 segundos, si el panel dejo algo para esta
 * cabina. Hoy lo unico que puede pedir el panel es el log de red.
 *
 * Hace falta porque la MOSI vive detras del NAT de la clinica: nadie la puede
 * llamar desde fuera, asi que la unica manera de pedirle algo es que ella
 * pregunte. Y para que un boton del panel se sienta inmediato, tiene que
 * preguntar seguido.
 *
 * No se usa WorkManager: su trabajo periodico tiene un suelo de 15 minutos,
 * que para esto es una eternidad. La cabina es un quiosco encendido todo el
 * dia con el proceso vivo, asi que una corrutina de la Application es el
 * sitio honesto para esto. Si el proceso muere, el sondeo muere con el y
 * vuelve al arrancar; no se pierde nada, porque una orden sin recoger caduca
 * sola en el servidor.
 *
 * El coste es un GET-POST diminuto cada 30 s -- unas 2,900 peticiones al dia,
 * casi todas con la respuesta "no hay nada" -- y ninguna escritura en base de
 * datos en el servidor.
 */
object MosiOrdenesPoller {

    private const val TAG = "MosiOrdenes"

    /** Ritmo normal. Es lo que tarda, como mucho, un boton en responder. */
    private const val INTERVALO_MS = 30_000L

    /**
     * Ritmo cuando el servidor no contesta. Si la clinica se quedo sin
     * internet, insistir cada 30 s no lo arregla y solo quema bateria y log:
     * se espera cinco minutos y se vuelve a probar.
     */
    private const val INTERVALO_TRAS_FALLO_MS = 5 * 60_000L

    /** Y cuando la cabina no esta activada no hay nada que preguntar. */
    private const val INTERVALO_SIN_ACTIVAR_MS = 10 * 60_000L

    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trabajo: Job? = null

    /**
     * Arranca el sondeo. Llamarlo dos veces no arranca dos bucles: el segundo
     * se encuentra el primero vivo y no hace nada.
     */
    fun iniciar(context: Context) {
        if (trabajo?.isActive == true) {
            Log.d(TAG, "El sondeo ya estaba corriendo")
            return
        }
        val app = context.applicationContext
        trabajo = alcance.launch {
            Log.d(TAG, "🔎 Sondeo de ordenes arrancado (cada ${INTERVALO_MS / 1000}s)")
            while (isActive) {
                val espera = unaVuelta(app)
                delay(espera)
            }
        }
    }

    fun detener() {
        trabajo?.cancel()
        trabajo = null
    }

    /** Una consulta. Devuelve cuanto hay que esperar antes de la siguiente. */
    private suspend fun unaVuelta(context: Context): Long {
        if (!MosiSecureStore.estaActivado(context)) {
            return INTERVALO_SIN_ACTIVAR_MS
        }
        val api = MosiApiClient(context)
        val orden = try {
            api.consultarOrden()
        } catch (e: Exception) {
            // Sin ruido: esto corre 2,900 veces al dia y un log por fallo
            // llenaria el archivo en una tarde sin internet.
            Log.d(TAG, "No se pudo consultar ordenes (${e.message}); se reintenta en ${INTERVALO_TRAS_FALLO_MS / 60000} min")
            return INTERVALO_TRAS_FALLO_MS
        }

        if (orden == null) return INTERVALO_MS

        Log.d(TAG, "📋 Orden recibida: ${orden.tipo}")
        when (orden.tipo) {
            // Se reusa el envio de log que ya existia para el fin de
            // teleconsulta. Mide la red, arma el log y lo manda al correo de
            // soporte; no vuelve nada por aqui y no se guarda nada.
            MosiOrden.LOG_RED -> AutoLogHelper.enviarLogSolicitadoDesdePanel(context)
            else -> Log.w(TAG, "Orden de tipo desconocido: ${orden.tipo}. Se ignora.")
        }
        return INTERVALO_MS
    }
}
