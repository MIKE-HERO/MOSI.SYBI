package com.sybi.mosi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.util.Locale

/** Token para cancelar solo la espera del ack sin tocar los demás callbacks del handler. */
private val TOKEN_ACK = Any()

/**
 * Calibración de altura y peso por separado con logs detallados de acciones,
 * tomas de medición robustas y control de toasts.
 */
class CalibrateActivity : BaseActivity() {

    companion object {
        private const val TAG = "CalibrateActivity"
        private const val ESPERA_ACK_MS = 6000L
    }

    // ── Vistas comunes ──
    private lateinit var sideBarLayout: View
    private lateinit var btnBack: View
    private lateinit var tabAltura: LinearLayout
    private lateinit var tabPeso: LinearLayout
    private lateinit var tvTabAltura: TextView
    private lateinit var tvTabPeso: TextView
    private lateinit var tvTitle: TextView

    // ── Altura ──
    private lateinit var panelAltura: LinearLayout
    private lateinit var tvAlturaLectura: TextView
    private lateinit var btnMedirAltura: Button
    private lateinit var etValor: EditText
    private lateinit var btnCalibrate: Button

    // ── Peso ──
    private lateinit var panelPeso: LinearLayout
    private lateinit var tvPesoLectura: TextView
    private lateinit var btnPonerACero: Button
    private lateinit var btnMedirPeso: Button
    private lateinit var etPesoReal: EditText
    private lateinit var btnCalibrarPeso: Button

    /** true = Altura, false = Peso */
    private var modoAltura: Boolean = true
    private var colorTema: Int = Color.parseColor("#0F3E82")

    private val handler = Handler(Looper.getMainLooper())
    private var ackEsperado: String? = null
    private var alLlegarAck: ((Boolean) -> Unit)? = null

    private var capturandoPesoMedicion = false
    private var capturandoAlturaMedicion = false
    private var ultimoPesoCrudo: Double = Double.NaN
    private var ultimoAlturaCruda: Double = Double.NaN

    // ============================================================
    // RECEIVERS
    // ============================================================

    private val calibResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != "CALIBRATION_RESULT") return

            val tipo = intent.getStringExtra("tipo") ?: ""
            val status = intent.getStringExtra("status") ?: ""
            val message = intent.getStringExtra("message")

            runOnUiThread {
                val esperado = ackEsperado
                if (esperado != null && tipo == esperado) {
                    ackEsperado = null
                    handler.removeCallbacksAndMessages(TOKEN_ACK)
                    val cb = alLlegarAck
                    alLlegarAck = null
                    cb?.invoke(status == "OK")
                    return@runOnUiThread
                }

                when (tipo) {
                    "altura" -> {
                        if (status == "OK") {
                            mostrarToast("✅ Calibración de altura exitosa en hardware")
                        } else {
                            mostrarToast(message ?: "❌ Error en calibración de altura")
                        }
                    }
                    "peso", "cero" -> {
                        if (status == "OK") {
                            mostrarToast("✅ Calibración de peso / cero exitosa en hardware")
                        } else {
                            mostrarToast(message ?: "❌ Error en calibración de peso")
                        }
                    }
                }
            }
        }
    }

    private val dataReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val type = intent.getStringExtra("type")
            if (type == "PESO_CRUDO") {
                val crudo = intent.getDoubleExtra("weight_raw", Double.NaN)
                if (!crudo.isNaN()) {
                    ultimoPesoCrudo = crudo
                    runOnUiThread {
                        if (capturandoPesoMedicion) {
                            capturandoPesoMedicion = false
                            tvPesoLectura.text = "${fmt(crudo)} kg"
                            etPesoReal.setText(fmt(crudo))
                            mostrarToast("✅ Lectura de peso recibida: ${fmt(crudo)} kg")
                            Log.d(TAG, "📥 [CAPTURA PESO] Recibido y fijado: $crudo kg")
                        }
                    }
                }
            } else if (type == "ALTURA_PESO" || type == "ALTURA_PESO_STEP") {
                val altura = intent.getDoubleExtra("height", Double.NaN)
                val peso = intent.getDoubleExtra("weight", Double.NaN)
                if (!altura.isNaN()) {
                    ultimoAlturaCruda = altura
                    runOnUiThread {
                        if (capturandoAlturaMedicion) {
                            capturandoAlturaMedicion = false
                            tvAlturaLectura.text = "${fmt(altura)} cm"
                            etValor.setText(fmt(altura))
                            mostrarToast("✅ Lectura de altura recibida: ${fmt(altura)} cm")
                            Log.d(TAG, "📥 [CAPTURA ALTURA] Recibido y fijado: $altura cm")
                        }
                    }
                }
                if (!peso.isNaN() && capturandoPesoMedicion) {
                    ultimoPesoCrudo = peso
                    runOnUiThread {
                        capturandoPesoMedicion = false
                        tvPesoLectura.text = "${fmt(peso)} kg"
                        etPesoReal.setText(fmt(peso))
                        mostrarToast("✅ Lectura de peso recibida: ${fmt(peso)} kg")
                        Log.d(TAG, "📥 [CAPTURA PESO] Recibido y fijado: $peso kg")
                    }
                }
            }
        }
    }

    private val colorReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.getStringExtra("new_color")?.let { aplicarColorTema(it) }
        }
    }

    // ============================================================
    // CICLO DE VIDA
    // ============================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContentView(R.layout.activity_calibrate)

        sideBarLayout = findViewById(R.id.themeAccentBar)
        btnBack = findViewById(R.id.btnBackCalibrate)
        tabAltura = findViewById(R.id.tabAltura)
        tabPeso = findViewById(R.id.tabPeso)
        tvTabAltura = findViewById(R.id.tvTabAltura)
        tvTabPeso = findViewById(R.id.tvTabPeso)
        tvTitle = findViewById(R.id.tvTitle)

        panelAltura = findViewById(R.id.panelAltura)
        tvAlturaLectura = findViewById(R.id.tvAlturaLectura)
        btnMedirAltura = findViewById(R.id.btnMedirAltura)
        etValor = findViewById(R.id.etValor)
        btnCalibrate = findViewById(R.id.btnCalibrate)

        panelPeso = findViewById(R.id.panelPeso)
        tvPesoLectura = findViewById(R.id.tvPesoLectura)
        btnPonerACero = findViewById(R.id.btnPonerACero)
        btnMedirPeso = findViewById(R.id.btnMedirPeso)
        etPesoReal = findViewById(R.id.etPesoReal)
        btnCalibrarPeso = findViewById(R.id.btnCalibrarPeso)

        LocalBroadcastManager.getInstance(this)
            .registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))

        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        aplicarColorTema(prefs.getString("BackgroundColor", "#0F3E82") ?: "#0F3E82")

        modoAltura = (intent.getStringExtra("modo_inicial") ?: "altura") == "altura"
        selectTab(modoAltura)
        actualizarUI()

        tabAltura.setOnClickListener {
            Log.d(TAG, "🔘 [ACCIÓN USUARIO] Pestaña 'Calibrar Altura' seleccionada.")
            detenerLectura()
            modoAltura = true
            selectTab(true)
            actualizarUI()
        }

        tabPeso.setOnClickListener {
            Log.d(TAG, "🔘 [ACCIÓN USUARIO] Pestaña 'Calibrar Báscula' seleccionada.")
            detenerLectura()
            modoAltura = false
            selectTab(false)
            actualizarUI()
        }

        btnMedirAltura.setOnClickListener { onMedirAlturaClicked() }
        btnCalibrate.setOnClickListener { onCalibrarAlturaClicked() }

        btnPonerACero.setOnClickListener { onPonerACeroClicked() }
        btnMedirPeso.setOnClickListener { onMedirPesoClicked() }
        btnCalibrarPeso.setOnClickListener { onCalibrarPesoClicked() }

        btnBack.setOnClickListener {
            Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Regresar' presionado.")
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        val lbm = LocalBroadcastManager.getInstance(this)
        lbm.registerReceiver(calibResultReceiver, IntentFilter("CALIBRATION_RESULT"))
        lbm.registerReceiver(dataReceiver, IntentFilter("DEVICE_DATA_RECEIVED"))
    }

    override fun onPause() {
        super.onPause()
        detenerLectura()
        val lbm = LocalBroadcastManager.getInstance(this)
        try { lbm.unregisterReceiver(calibResultReceiver) } catch (_: Exception) { }
        try { lbm.unregisterReceiver(dataReceiver) } catch (_: Exception) { }
        cancelarTodo()
    }

    override fun onDestroy() {
        super.onDestroy()
        detenerLectura()
        try {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(colorReceiver)
        } catch (_: Exception) { }
    }

    // ============================================================
    // UI Y PESTAÑAS
    // ============================================================

    private fun selectTab(isAltura: Boolean) {
        if (isAltura) {
            tabAltura.background = roundedBackground(colorTema, 24f)
            tvTabAltura.setTextColor(Color.WHITE)
            tabPeso.background = null
            tvTabPeso.setTextColor(Color.parseColor("#757575"))
            panelAltura.visibility = View.VISIBLE
            panelPeso.visibility = View.GONE
            tvTitle.text = "Calibrar altura"
        } else {
            tabPeso.background = roundedBackground(colorTema, 24f)
            tvTabPeso.setTextColor(Color.WHITE)
            tabAltura.background = null
            tvTabAltura.setTextColor(Color.parseColor("#757575"))
            panelAltura.visibility = View.GONE
            panelPeso.visibility = View.VISIBLE
            tvTitle.text = "Calibrar báscula"
        }
    }

    private fun roundedBackground(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(color)
        }

    private fun actualizarUI() {
        if (modoAltura) {
            etValor.setText("")
            ultimoAlturaCruda = Double.NaN
        } else {
            etPesoReal.setText("")
            ultimoPesoCrudo = Double.NaN
        }
    }

    // ============================================================
    // ACCIONES DE MEDICIÓN Y CALIBRACIÓN
    // ============================================================

    private fun mostrarToast(mensaje: String) {
        Log.d(TAG, "💬 [TOAST MOSTRADO] $mensaje")
        Toast.makeText(this, mensaje, Toast.LENGTH_SHORT).show()
    }

    private fun pedirLectura() {
        Log.d(TAG, "📤 [SERIAL TX] Solicitando lectura ALTURA_PESO (Open + Start)")
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent("SEND_READ_COMMAND").putExtra("command_type", "ALTURA_PESO")
        )
    }

    private fun detenerLectura() {
        Log.d(TAG, "🛑 [SERIAL TX] Deteniendo lectura (STOP)")
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent("SEND_STOP_COMMAND").putExtra("command_type", "ALTURA_PESO")
        )
    }

    private fun onMedirAlturaClicked() {
        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Medir Altura' presionado.")
        capturandoAlturaMedicion = true
        ultimoAlturaCruda = Double.NaN
        tvAlturaLectura.text = "Midiendo..."
        etValor.setText("")
        pedirLectura()

        handler.postDelayed({
            if (capturandoAlturaMedicion) {
                capturandoAlturaMedicion = false
                if (!ultimoAlturaCruda.isNaN()) {
                    tvAlturaLectura.text = "${fmt(ultimoAlturaCruda)} cm"
                    etValor.setText(fmt(ultimoAlturaCruda))
                    mostrarToast("✅ Lectura de altura recibida: ${fmt(ultimoAlturaCruda)} cm")
                    Log.d(TAG, "📊 [MEDICIÓN ALTURA] Resultado mostrado: $ultimoAlturaCruda cm")
                } else {
                    tvAlturaLectura.text = "— cm"
                    mostrarToast("⚠️ No se recibió respuesta del sensor de altura")
                    Log.w(TAG, "⚠️ [TIMEOUT ALTURA] No se recibió trama 0xD2 a tiempo")
                }
            }
        }, 12000L) // Aumentado a 12s para dar tiempo suficiente al sensor ultrasónico de altura
    }

    private fun onCalibrarAlturaClicked() {
        val valor = etValor.text.toString().trim().toDoubleOrNull()
        if (valor == null || valor <= 0.0) {
            mostrarToast("Ingrese una altura válida mayor a 0")
            return
        }

        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Calibrar Altura' presionado con valor: $valor cm")
        mostrarToast("📤 Enviando calibración de altura...")
        enviarComandoCalibracion("altura", valor)
    }

    private fun onPonerACeroClicked() {
        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Ajustar a Cero' presionado.")
        mostrarToast("📤 Enviando ajuste a cero...")
        esperarAck("cero") { ok ->
            if (ok) {
                mostrarToast("✅ Cero establecido correctamente en hardware")
                Log.d(TAG, "✅ Cero confirmado OK por hardware")
            } else {
                mostrarToast("⚠️ Cero enviado (sin ACK de confirmación)")
                Log.w(TAG, "⚠️ Cero sin ACK confirmado")
            }
        }
        enviarComandoCalibracion("cero", 0.0)
    }

    private fun onMedirPesoClicked() {
        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Medir Peso' presionado.")
        capturandoPesoMedicion = true
        ultimoPesoCrudo = Double.NaN
        tvPesoLectura.text = "Midiendo..."
        etPesoReal.setText("")
        pedirLectura()

        handler.postDelayed({
            if (capturandoPesoMedicion) {
                capturandoPesoMedicion = false
                if (!ultimoPesoCrudo.isNaN()) {
                    tvPesoLectura.text = "${fmt(ultimoPesoCrudo)} kg"
                    etPesoReal.setText(fmt(ultimoPesoCrudo))
                    mostrarToast("✅ Lectura de peso recibida: ${fmt(ultimoPesoCrudo)} kg")
                    Log.d(TAG, "📊 [MEDICIÓN PESO] Resultado mostrado: $ultimoPesoCrudo kg")
                } else {
                    tvPesoLectura.text = "— kg"
                    mostrarToast("⚠️ No se recibió respuesta de la báscula")
                    Log.w(TAG, "⚠️ [TIMEOUT PESO] No se recibió trama 0xD1 a tiempo")
                }
            }
        }, 8000L) // Aumentado a 8s
    }

    private fun onCalibrarPesoClicked() {
        val validado = etPesoReal.text.toString().trim().toDoubleOrNull()
        if (validado == null || validado <= 0.0) {
            mostrarToast("Ingrese un peso real válido mayor a 0")
            return
        }

        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Calibrar Peso' presionado con valor real: $validado kg")
        mostrarToast("📤 Enviando calibración de peso...")
        esperarAck("peso") { ok ->
            if (ok) {
                mostrarToast("✅ Calibración de peso completada en hardware")
                Log.d(TAG, "✅ Calibración de peso confirmada OK por hardware")
            } else {
                mostrarToast("⚠️ Calibración enviada (sin ACK de confirmación)")
                Log.w(TAG, "⚠️ Calibración de peso sin ACK confirmado")
            }
        }
        enviarComandoCalibracion("peso", validado)
    }

    private fun enviarComandoCalibracion(tipo: String, valor: Double) {
        Log.d(TAG, "📤 [SERIAL TX] SEND_CALIBRATION_COMMAND: tipo=$tipo, valor=$valor")
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent("SEND_CALIBRATION_COMMAND")
                .putExtra("tipo", tipo)
                .putExtra("valor", valor)
        )
    }

    private fun esperarAck(tipo: String, despues: (Boolean) -> Unit) {
        Log.d(TAG, "⏳ Esperando ACK de hardware para '$tipo'...")
        ackEsperado = tipo
        alLlegarAck = despues
        handler.postAtTime({
            if (ackEsperado == tipo) {
                ackEsperado = null
                val cb = alLlegarAck
                alLlegarAck = null
                Log.w(TAG, "⚠️ [TIMEOUT ACK] Sin ACK de la placa para '$tipo'")
                cb?.invoke(false)
            }
        }, TOKEN_ACK, SystemClock.uptimeMillis() + ESPERA_ACK_MS)
    }

    private fun cancelarTodo() {
        capturandoPesoMedicion = false
        capturandoAlturaMedicion = false
        ackEsperado = null
        alLlegarAck = null
        handler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(TOKEN_ACK)
        Log.d(TAG, "🧹 Cancelando todas las esperas pendientes en CalibrateActivity")
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)

    private fun aplicarColorTema(hexColor: String) {
        try {
            colorTema = Color.parseColor(hexColor)
            sideBarLayout.setBackgroundColor(colorTema)
            val tinte = ColorStateList.valueOf(colorTema)
            btnCalibrate.backgroundTintList = tinte
            btnMedirAltura.backgroundTintList = tinte
            btnPonerACero.backgroundTintList = tinte
            btnMedirPeso.backgroundTintList = tinte
            btnCalibrarPeso.backgroundTintList = tinte
            selectTab(modoAltura)
        } catch (e: Exception) {
            Log.e(TAG, "Error aplicando color: ${e.message}")
        }
    }
}
