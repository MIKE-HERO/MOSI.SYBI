package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import com.sybi.mosi.integration.DiagnosticoRedCliente.aJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pregunta al servidor, cada 30 segundos, si el panel dejo algo para esta
 * cabina.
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

    /**
     * Ritmo mientras la cabina no tiene token.
     *
     * Antes aqui no se preguntaba nada -- sin token no hay nada que consultar --
     * y por eso una cabina que perdia su activacion se quedaba muda para
     * siempre. Ahora si hay algo que preguntar: si el panel autorizo
     * reactivarla. Dos minutos es el compromiso entre que el administrador no
     * se quede mirando la pantalla y no gastar peticiones en una cabina que
     * nadie va a reactivar hoy.
     */
    private const val INTERVALO_SIN_ACTIVAR_MS = 2 * 60_000L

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
        if (!MosiSecureStore.activacionUtilizable(context)) {
            // Sin token no se puede consultar nada... salvo si el panel
            // autorizo reactivar esta cabina. Es la unica puerta que le queda.
            //
            // Se mira activacionUtilizable y no estaActivado porque tener un
            // token no sirve de nada si el servidor lo rechaza: una cabina que
            // restauro del respaldo el token que el panel acababa de revocar se
            // creia activada y dejaba de pedir nada. Desde fuera parecia que
            // habia dejado de intentarlo por su cuenta.
            val reactivada = try {
                ReactivacionRemota.intentar(context)
            } catch (e: Exception) {
                Log.d(TAG, "La reactivación no pudo intentarse: ${e.message}")
                false
            }
            // Si quedo activada, se vuelve al ritmo normal sin esperar dos
            // minutos: lo primero que hace una cabina recien activada es tener
            // ordenes pendientes que atender.
            return if (reactivada) INTERVALO_MS else INTERVALO_SIN_ACTIVAR_MS
        }
        val api = MosiApiClient(context)
        val sondeo = try {
            api.consultarSondeo()
        } catch (e: Exception) {
            // Sin ruido: esto corre 2,900 veces al dia y un log por fallo
            // llenaria el archivo en una tarde sin internet.
            Log.d(TAG, "No se pudo consultar ordenes (${e.message}); se reintenta en ${INTERVALO_TRAS_FALLO_MS / 60000} min")
            return INTERVALO_TRAS_FALLO_MS
        }

        // El logo de inicio viene en cada respuesta y casi nunca cambia: se
        // compara con el aplicado y lo normal es que no haya nada que hacer.
        try {
            LogoInicioRemoto.aplicarSiCambio(context, sondeo.logoInicio)
        } catch (e: Exception) {
            // Que el logo no se pueda aplicar no puede impedir que la cabina
            // atienda sus ordenes, que es para lo que existe este sondeo.
            Log.w(TAG, "No se pudo revisar el logo de inicio: ${e.message}")
        }

        // Clave nueva de VideoLoop. Viene una sola vez, cuando el panel acaba
        // de enlazar uno: el servidor la borra al entregarla. Sin esto la
        // cabina se quedaria con la clave vieja y perderia el control de la
        // pantalla secundaria -- ni sus ordenes pasarian ni la encontraria al
        // buscarla, porque la busqueda va por la huella de la clave.
        sondeo.videoloopClave?.let { clave ->
            try {
                if (com.sybi.mosi.VideoLoopRemote.getSavedKey(context) != clave) {
                    com.sybi.mosi.VideoLoopRemote.saveKey(context, clave)
                    Log.i(TAG, "🔑 Clave de VideoLoop actualizada desde el panel")
                }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo guardar la clave de VideoLoop: ${e.message}")
            }
        }

        // Un video que llevarle al VideoLoop de esta cabina por la red local.
        // Va antes que la orden y aparte de ella: 'orden' se consume al
        // entregarla, asi que si compartieran sitio, pedir un diagnostico
        // cancelaria una carga a medias y al reves.
        sondeo.videoloopTarea?.let { tarea ->
            Log.i(TAG, "🎬 El panel pide llevarle ${tarea.nombre} a VideoLoop")
            PuenteVideoLoop.atender(context, api, tarea)
            // Enseguida otra vuelta: acaba de cambiar lo que VideoLoop tiene
            // puesto, y el panel estaria ensenando la lista de antes.
            return INTERVALO_MS
        }

        val orden = sondeo.orden ?: return INTERVALO_MS

        Log.d(TAG, "📋 Orden recibida: ${orden.tipo} (${orden.nonce.take(8)}…)")
        when (orden.tipo) {
            MosiOrden.DIAGNOSTICO_RED -> atenderDiagnosticoRed(context, api, orden)
            else -> Log.w(TAG, "Orden de tipo desconocido: ${orden.tipo}. Se ignora.")
        }
        return INTERVALO_MS
    }

    /**
     * Mide y reporta. Si la medicion revienta, se reporta el fallo en vez de
     * callarse: el tecnico que pulso el boton tiene que ver un motivo, no un
     * modal esperando hasta que caduque.
     */
    private suspend fun atenderDiagnosticoRed(context: Context, api: MosiApiClient, orden: MosiOrden) {
        val medicion = try {
            DiagnosticoRedCliente.medir(context)
        } catch (e: Exception) {
            Log.w(TAG, "La medicion de red fallo: ${e.message}")
            runCatching { api.reportarDiagnosticoRed(orden.nonce, null, "La cabina no pudo medir su red: ${e.message}") }
            return
        }
        val motivo = medicion.motivoDelFracaso()
        try {
            api.reportarDiagnosticoRed(orden.nonce, if (motivo == null) medicion.aJson() else null, motivo)
            Log.d(TAG, "✅ Diagnostico de red entregado")
        } catch (e: Exception) {
            // La orden caduca sola en el servidor, asi que no se reintenta:
            // el panel dira que la cabina no respondio, que es la verdad.
            Log.w(TAG, "No se pudo entregar el diagnostico: ${e.message}")
        }
    }
}
