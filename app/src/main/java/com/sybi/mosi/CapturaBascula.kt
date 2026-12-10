package com.sybi.mosi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.localbroadcastmanager.content.LocalBroadcastManager

/**
 * Ventana de medición de la báscula: pide lecturas, las acumula durante unos segundos y
 * devuelve la mediana. Lo usan la pantalla de calibración y la de comprobación — son el mismo
 * mecanismo y tenerlo dos veces es la forma segura de que acaben midiendo distinto.
 *
 * [escuchando] a false ignora todo lo que llegue: sirve para congelar la pantalla mientras el
 * técnico edita un valor, sin que la placa se lo repinte por debajo.
 */
class CapturaBascula(
    private val context: Context,
    /** Cada lectura cruda que llega, para el visor en vivo. */
    private val alLeer: (Double) -> Unit
) {

    companion object {
        private const val TAG = "CapturaBascula"

        /** Duración de cada captura. Pedido explícito: 5 segundos. */
        const val CAPTURA_MS = 5000L

        /** Se repite la petición a mitad de ventana por si la placa contesta con un solo dato. */
        private const val REPETIR_LECTURA_MS = 2500L

        /**
         * Mediana y no promedio: una trama corrupta o un golpe en la plataforma desplaza el
         * promedio, y la mediana ni se entera.
         */
        fun mediana(valores: List<Double>): Double? {
            if (valores.isEmpty()) return null
            val ordenados = valores.sorted()
            val n = ordenados.size
            return if (n % 2 == 1) ordenados[n / 2]
            else (ordenados[n / 2 - 1] + ordenados[n / 2]) / 2.0
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val muestras = mutableListOf<Double>()
    private var capturando = false
    private var alTerminar: ((Double?) -> Unit)? = null

    var escuchando = true

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.getStringExtra("type") != "PESO_CRUDO") return
            val crudo = intent.getDoubleExtra("weight_raw", Double.NaN)
            if (crudo.isNaN()) return
            handler.post {
                if (!escuchando) return@post
                if (capturando) muestras.add(crudo)
                alLeer(crudo)
            }
        }
    }

    fun registrar() {
        LocalBroadcastManager.getInstance(context)
            .registerReceiver(receiver, IntentFilter("DEVICE_DATA_RECEIVED"))
    }

    fun liberar() {
        cancelar()
        try {
            LocalBroadcastManager.getInstance(context).unregisterReceiver(receiver)
        } catch (_: Exception) { }
    }

    /** Pide a la placa que mande altura/peso. Sin esto no llega nada. */
    fun pedirLectura() {
        LocalBroadcastManager.getInstance(context).sendBroadcast(
            Intent("SEND_READ_COMMAND").putExtra("command_type", "ALTURA_PESO")
        )
    }

    /** Mide durante [CAPTURA_MS] y devuelve la mediana, o null si no llegó ninguna lectura. */
    fun capturar(alAcabar: (Double?) -> Unit) {
        muestras.clear()
        capturando = true
        alTerminar = alAcabar

        pedirLectura()
        handler.postDelayed({ if (capturando) pedirLectura() }, REPETIR_LECTURA_MS)

        handler.postDelayed({
            if (!capturando) return@postDelayed
            capturando = false
            val cb = alTerminar
            alTerminar = null
            val valor = mediana(muestras)
            Log.d(TAG, "Captura terminada: ${muestras.size} muestras, mediana=$valor")
            cb?.invoke(valor)
        }, CAPTURA_MS)
    }

    fun capturando(): Boolean = capturando

    fun cancelar() {
        capturando = false
        alTerminar = null
        handler.removeCallbacksAndMessages(null)
    }
}
