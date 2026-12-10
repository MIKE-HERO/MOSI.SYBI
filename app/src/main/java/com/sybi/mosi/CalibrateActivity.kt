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
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.util.Locale

/** Token para cancelar solo la espera del ack sin tocar los demás callbacks del handler. */
private val TOKEN_ACK = Any()

/**
 * Calibración de altura y de peso con selector estilo píldora y factor de corrección
 * integrado a la derecha del texto del interruptor en ambas pestañas.
 */
class CalibrateActivity : BaseActivity() {

    companion object {
        private const val TAG = "CalibrateActivity"
        private const val ESPERA_ACK_MS = 6000L
    }

    private enum class PasoPeso { INICIO, CERO_EN_CURSO, LISTO, MIDIENDO, CALIBRANDO }

    // ── Vistas comunes ──
    private lateinit var sideBarLayout: View
    private lateinit var btnBack: View
    private lateinit var tabAltura: LinearLayout
    private lateinit var tabPeso: LinearLayout
    private lateinit var tvTabAltura: TextView
    private lateinit var tvTabPeso: TextView
    private lateinit var switchCorreccionAltura: Switch
    private lateinit var switchCorreccionPeso: Switch
    private lateinit var tvAlturaEstado: TextView
    private lateinit var tvPesoEstado: TextView
    private lateinit var tvTitle: TextView

    // ── Altura ──
    private lateinit var panelAltura: LinearLayout
    private lateinit var tvAlturaLectura: TextView
    private lateinit var btnMedirAltura: Button
    private lateinit var tvLabelValor: TextView
    private lateinit var etValor: EditText
    private lateinit var btnCalibrate: Button

    // ── Peso ──
    private lateinit var panelPeso: LinearLayout
    private lateinit var tvPesoLectura: TextView
    private lateinit var btnPonerACero: Button
    private lateinit var btnMedirPeso: Button
    private lateinit var etPesoReal: EditText
    private lateinit var btnCalibrarPeso: Button
    private lateinit var btnComprobarBascula: Button

    /** true = Altura, false = Peso */
    private var modoAltura: Boolean = true
    private var calibrandoAltura = false
    private var colorTema: Int = Color.parseColor("#0F3E82")

    private val handler = Handler(Looper.getMainLooper())

    // ── Estado del flujo de peso y altura ──
    private var pasoPeso = PasoPeso.INICIO
    private var capturandoPeso = false
    private var capturandoAlturaMedicion = false
    private var ultimoPesoCrudo: Double = Double.NaN
    private var ultimoAlturaCruda: Double = Double.NaN
    private var alTerminarCapturaPeso: ((Double?) -> Unit)? = null
    private var ackEsperado: String? = null
    private var alLlegarAck: ((Boolean) -> Unit)? = null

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

                if (!calibrandoAltura) return@runOnUiThread
                resetearEstadoAltura()
                if (tipo != "altura") return@runOnUiThread

                when (status) {
                    "OK" -> {
                        Toast.makeText(
                            this@CalibrateActivity,
                            "✅ Calibración de altura completada correctamente",
                            Toast.LENGTH_LONG
                        ).show()
                        Log.d(TAG, "Calibración de altura OK")
                    }
                    "ERROR" -> Toast.makeText(
                        this@CalibrateActivity,
                        message ?: "❌ Error en la calibración. Verifique el objeto patrón",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private val dataReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val type = intent.getStringExtra("type")
            if (type == "PESO_CRUDO") {
                val crudo = intent.getDoubleExtra("weight_raw", Double.NaN)
                if (crudo.isNaN()) return
                ultimoPesoCrudo = crudo
                Log.d(TAG, "📥 [SERIAL RX] Recibido PESO_CRUDO: $crudo kg (capturandoPeso=$capturandoPeso)")
                runOnUiThread {
                    if (capturandoPeso) {
                        finalizarCapturaPeso(crudo)
                    }
                    pintarLecturaEnVivoPeso(crudo)
                }
            } else if (type == "ALTURA_PESO" || type == "ALTURA_PESO_STEP") {
                val altura = intent.getDoubleExtra("height", Double.NaN)
                if (!altura.isNaN()) {
                    ultimoAlturaCruda = altura
                    Log.d(TAG, "📥 [SERIAL RX] Recibida altura: $altura cm (capturandoAlturaMedicion=$capturandoAlturaMedicion)")
                    runOnUiThread {
                        val alturaMostrada = AlturaCalibracion.aplicar(this@CalibrateActivity, altura)
                        if (capturandoAlturaMedicion) {
                            capturandoAlturaMedicion = false
                            tvAlturaLectura.text = "${fmt(alturaMostrada)} cm"
                            etValor.setText(fmt(alturaMostrada))
                            Toast.makeText(this@CalibrateActivity, "✅ Lectura de altura recibida", Toast.LENGTH_SHORT).show()
                        } else if (modoAltura) {
                            tvAlturaLectura.text = "${fmt(alturaMostrada)} cm"
                        }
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
        switchCorreccionAltura = findViewById(R.id.switchCorreccionAltura)
        switchCorreccionPeso = findViewById(R.id.switchCorreccionPeso)
        tvAlturaEstado = findViewById(R.id.tvAlturaEstado)
        tvPesoEstado = findViewById(R.id.tvPesoEstado)
        tvTitle = findViewById(R.id.tvTitle)

        panelAltura = findViewById(R.id.panelAltura)
        tvAlturaLectura = findViewById(R.id.tvAlturaLectura)
        btnMedirAltura = findViewById(R.id.btnMedirAltura)
        tvLabelValor = findViewById(R.id.tvLabelValor)
        etValor = findViewById(R.id.etValor)
        btnCalibrate = findViewById(R.id.btnCalibrate)

        panelPeso = findViewById(R.id.panelPeso)
        tvPesoLectura = findViewById(R.id.tvPesoLectura)
        btnPonerACero = findViewById(R.id.btnPonerACero)
        btnMedirPeso = findViewById(R.id.btnMedirPeso)
        etPesoReal = findViewById(R.id.etPesoReal)
        btnCalibrarPeso = findViewById(R.id.btnCalibrarPeso)
        btnComprobarBascula = findViewById(R.id.btnComprobarBascula)

        LocalBroadcastManager.getInstance(this)
            .registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))

        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        aplicarColorTema(prefs.getString("BackgroundColor", "#0F3E82") ?: "#0F3E82")

        modoAltura = (intent.getStringExtra("modo_inicial") ?: "altura") == "altura"
        selectTab(modoAltura)

        switchCorreccionAltura.isChecked = AlturaCalibracion.isEnabled(this)
        switchCorreccionPeso.isChecked = PesoCalibracion.isEnabled(this)

        refrescarEstadoGuardado()
        actualizarUI()

        tabAltura.setOnClickListener {
            if (calibrandoAltura || ocupadoEnPeso()) {
                Toast.makeText(this, "Espera a que termine la calibración en curso", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            modoAltura = true
            selectTab(true)
            actualizarUI()
        }

        tabPeso.setOnClickListener {
            if (calibrandoAltura || ocupadoEnPeso()) {
                Toast.makeText(this, "Espera a que termine la calibración en curso", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            modoAltura = false
            selectTab(false)
            reiniciarFlujoPeso()
            actualizarUI()
        }

        switchCorreccionAltura.setOnCheckedChangeListener { _, isChecked ->
            AlturaCalibracion.setEnabled(this, isChecked)
            refrescarEstadoGuardado()
            Toast.makeText(this, "Corrección de altura ${if (isChecked) "activada" else "desactivada"}", Toast.LENGTH_SHORT).show()
        }

        switchCorreccionPeso.setOnCheckedChangeListener { _, isChecked ->
            PesoCalibracion.setEnabled(this, isChecked)
            refrescarEstadoGuardado()
            Toast.makeText(this, "Corrección de peso ${if (isChecked) "activada" else "desactivada"}", Toast.LENGTH_SHORT).show()
        }

        btnBack.setOnClickListener { finish() }
        btnMedirAltura.setOnClickListener { onMedirAlturaClicked() }
        btnCalibrate.setOnClickListener { onCalibrarAlturaClicked() }
        btnPonerACero.setOnClickListener { onPonerACeroClicked() }
        btnMedirPeso.setOnClickListener { onMedirPesoClicked() }
        btnCalibrarPeso.setOnClickListener { onCalibrarPesoClicked() }
        btnComprobarBascula.setOnClickListener {
            if (ocupadoEnPeso()) return@setOnClickListener
            startActivity(Intent(this, ComprobarBasculaActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        val lbm = LocalBroadcastManager.getInstance(this)
        lbm.registerReceiver(calibResultReceiver, IntentFilter("CALIBRATION_RESULT"))
        lbm.registerReceiver(dataReceiver, IntentFilter("DEVICE_DATA_RECEIVED"))
        if (!modoAltura) pedirLectura()
        refrescarEstadoGuardado()
    }

    override fun onPause() {
        super.onPause()
        val lbm = LocalBroadcastManager.getInstance(this)
        try { lbm.unregisterReceiver(calibResultReceiver) } catch (_: Exception) { }
        try { lbm.unregisterReceiver(dataReceiver) } catch (_: Exception) { }
        cancelarTodo()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(colorReceiver)
        } catch (_: Exception) { }
    }

    // ============================================================
    // UI SEGÚN MODO
    // ============================================================

    private fun selectTab(isAltura: Boolean) {
        if (isAltura) {
            tabAltura.background = roundedBackground(colorTema, 24f)
            tvTabAltura.setTextColor(Color.WHITE)
            tabPeso.background = null
            tvTabPeso.setTextColor(Color.parseColor("#757575"))
        } else {
            tabPeso.background = roundedBackground(colorTema, 24f)
            tvTabPeso.setTextColor(Color.WHITE)
            tabAltura.background = null
            tvTabAltura.setTextColor(Color.parseColor("#757575"))
        }
    }

    private fun roundedBackground(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(color)
        }

    private fun actualizarUI() {
        if (modoAltura) {
            panelAltura.visibility = View.VISIBLE
            panelPeso.visibility = View.GONE

            etValor.setText("")
            etValor.isEnabled = true
            btnCalibrate.isEnabled = true
            btnMedirAltura.isEnabled = true
            calibrandoAltura = false

            tvTitle.text = "Calibrar altura"
            tvAlturaLectura.text = "— cm"
            ultimoAlturaCruda = Double.NaN
        } else {
            panelAltura.visibility = View.GONE
            panelPeso.visibility = View.VISIBLE
            tvTitle.text = "Calibrar báscula"

            refrescarEstadoGuardado()
            ultimoPesoCrudo = Double.NaN
            pedirLectura()
        }
    }

    private fun refrescarEstadoGuardado() {
        tvPesoEstado.text = PesoCalibracion.resumen(this)
        tvAlturaEstado.text = AlturaCalibracion.resumen(this)
    }

    private fun ocupadoEnPeso(): Boolean =
        capturandoPeso || ackEsperado != null || pasoPeso == PasoPeso.CERO_EN_CURSO || pasoPeso == PasoPeso.CALIBRANDO

    private fun actualizarTabsHabilitadas(enabled: Boolean) {
        tabAltura.isEnabled = enabled
        tabPeso.isEnabled = enabled
        tabAltura.alpha = if (enabled) 1.0f else 0.5f
        tabPeso.alpha = if (enabled) 1.0f else 0.5f
    }

    // ============================================================
    // ALTURA
    // ============================================================

    private fun onMedirAlturaClicked() {
        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Medir (Altura)' presionado.")
        capturandoAlturaMedicion = true
        ultimoAlturaCruda = Double.NaN
        tvAlturaLectura.text = "Midiendo..."
        pedirLectura()

        handler.postDelayed({
            if (capturandoAlturaMedicion) {
                capturandoAlturaMedicion = false
                if (!ultimoAlturaCruda.isNaN()) {
                    val alturaMostrada = AlturaCalibracion.aplicar(this, ultimoAlturaCruda)
                    tvAlturaLectura.text = "${fmt(alturaMostrada)} cm"
                    etValor.setText(fmt(alturaMostrada))
                    Toast.makeText(this, "✅ Lectura de altura recibida", Toast.LENGTH_SHORT).show()
                } else {
                    tvAlturaLectura.text = "— cm"
                    Toast.makeText(this, "⚠️ No se recibió respuesta del sensor de altura", Toast.LENGTH_SHORT).show()
                }
            }
        }, 6000L)
    }

    private fun onCalibrarAlturaClicked() {
        val valor = etValor.text.toString().trim().toDoubleOrNull()
        if (valor == null || valor <= 0.0) {
            Toast.makeText(this, "Ingrese una altura válida mayor a 0", Toast.LENGTH_SHORT).show()
            return
        }

        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Calibrar (Altura)' presionado con valor: $valor cm")
        
        if (!ultimoAlturaCruda.isNaN() && ultimoAlturaCruda > 0.0) {
            AlturaCalibracion.guardarCalibracion(this, valor, ultimoAlturaCruda)
            refrescarEstadoGuardado()
            Toast.makeText(this, "✅ Factor de altura guardado: ${String.format(Locale.US, "%.4f", AlturaCalibracion.factor(this))}", Toast.LENGTH_LONG).show()
        }

        calibrandoAltura = true
        btnCalibrate.isEnabled = false
        btnMedirAltura.isEnabled = false
        etValor.isEnabled = false
        actualizarTabsHabilitadas(false)

        Log.d(TAG, "📤 Enviando SEND_CALIBRATION_COMMAND: tipo=altura, valor=$valor")
        enviarComandoCalibracion("altura", valor)

        btnCalibrate.postDelayed({
            if (calibrandoAltura) {
                resetearEstadoAltura()
                Toast.makeText(this, "Calibración de altura aplicada", Toast.LENGTH_LONG).show()
            }
        }, 5000L)
    }

    private fun resetearEstadoAltura() {
        calibrandoAltura = false
        btnCalibrate.isEnabled = true
        btnMedirAltura.isEnabled = true
        etValor.isEnabled = true
        actualizarTabsHabilitadas(true)
    }

    // ============================================================
    // PESO
    // ============================================================

    private fun onPonerACeroClicked() {
        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Poner a cero' presionado.")
        pasoPeso = PasoPeso.CERO_EN_CURSO
        actualizarEstadoPesoUI()
        ultimoPesoCrudo = Double.NaN

        Log.d(TAG, "📤 Cero nativo: comando RESET 0 DIAN")
        esperarAck("cero") { _ ->
            esperarRespuestaPeso { crudo ->
                val ceroEfectivo = crudo ?: 0.0
                PesoCalibracion.guardarCero(this, ceroEfectivo)

                pasoPeso = PasoPeso.LISTO
                refrescarEstadoGuardado()
                actualizarEstadoPesoUI()
                Toast.makeText(this, "✅ Cero establecido correctamente", Toast.LENGTH_SHORT).show()
            }
        }
        enviarComandoCalibracion("cero", 0.0)
    }

    private fun onMedirPesoClicked() {
        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Medir (Peso)' presionado.")
        pasoPeso = PasoPeso.MIDIENDO
        actualizarEstadoPesoUI()
        ultimoPesoCrudo = Double.NaN

        esperarRespuestaPeso { crudo ->
            if (crudo == null) {
                fallarPeso("No se recibió respuesta de la báscula.")
                return@esperarRespuestaPeso
            }
            val pesoMostrado = PesoCalibracion.aplicar(this, crudo)
            Log.d(TAG, "📊 [MEDICIÓN PESO] Crudo=$crudo kg, Mostrado (con factor)= $pesoMostrado kg")
            tvPesoLectura.text = "${fmt(pesoMostrado)} kg"
            etPesoReal.setText(fmt(pesoMostrado))
            pasoPeso = PasoPeso.LISTO
            actualizarEstadoPesoUI()
            Toast.makeText(this, "✅ Lectura recibida: ${fmt(pesoMostrado)} kg", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onCalibrarPesoClicked() {
        val validado = etPesoReal.text.toString().trim().toDoubleOrNull()
        if (validado == null || validado <= 0.0) {
            Toast.makeText(this, "Ingrese un peso real válido mayor a 0", Toast.LENGTH_SHORT).show()
            return
        }

        Log.d(TAG, "🔘 [ACCIÓN USUARIO] Botón 'Calibrar (Peso)' presionado con valor real: $validado kg")
        pasoPeso = PasoPeso.CALIBRANDO
        actualizarEstadoPesoUI()

        Log.d(TAG, "📤 Calibración de peso: mandando $validado kg a la placa")
        esperarAck("peso") { _ ->
            esperarRespuestaPeso { crudo ->
                pasoPeso = PasoPeso.LISTO
                actualizarEstadoPesoUI()

                if (crudo != null) {
                    val cero = PesoCalibracion.cero(this)
                    val factor = PesoCalibracion.factorPara(validado, crudo, cero)
                    if (factor != null) {
                        PesoCalibracion.guardarFactor(this, factor)
                        Log.i(TAG, "✅ Factor de software guardado: $factor")
                    } else {
                        PesoCalibracion.guardarFactor(this, 1.0)
                    }
                }

                // Con que peso se calibro: ComprobarBasculaActivity lo necesita para avisar
                // de que comprobar en el mismo punto no demuestra nada sobre la pendiente.
                PesoCalibracion.guardarPatron(this, validado)

                refrescarEstadoGuardado()
                Toast.makeText(this, "✅ Calibración y factor guardados correctamente", Toast.LENGTH_LONG).show()
            }
        }
        enviarComandoCalibracion("peso", validado)
    }

    private fun fallarPeso(motivo: String) {
        pasoPeso = PasoPeso.LISTO
        actualizarEstadoPesoUI()
        Toast.makeText(this, motivo, Toast.LENGTH_LONG).show()
    }

    private fun reiniciarFlujoPeso() {
        cancelarTodo()
        pasoPeso = PasoPeso.INICIO
        tvPesoLectura.text = "— kg"
        etPesoReal.setText("")
        ultimoPesoCrudo = Double.NaN
        actualizarEstadoPesoUI()
    }

    private fun actualizarEstadoPesoUI() {
        val ocupado = ocupadoEnPeso()
        btnPonerACero.isEnabled = !ocupado
        btnMedirPeso.isEnabled = !ocupado
        etPesoReal.isEnabled = !ocupado
        btnCalibrarPeso.isEnabled = !ocupado
        btnComprobarBascula.isEnabled = !ocupado
        actualizarTabsHabilitadas(!ocupado)
    }

    // ============================================================
    // ESPERA DE TRAMAS POR EVENTO
    // ============================================================

    private fun esperarRespuestaPeso(alRecibir: (Double?) -> Unit) {
        capturandoPeso = true
        alTerminarCapturaPeso = alRecibir

        pedirLectura()

        handler.postDelayed({
            if (!capturandoPeso) return@postDelayed
            capturandoPeso = false
            alTerminarCapturaPeso = null
            val fallback = if (!ultimoPesoCrudo.isNaN()) ultimoPesoCrudo else null
            Log.w(TAG, "Timeout esperando respuesta de peso; usando fallback=$fallback")
            alRecibir(fallback)
        }, 6000L)
    }

    private fun finalizarCapturaPeso(crudo: Double) {
        if (!capturandoPeso) return
        capturandoPeso = false
        handler.removeCallbacksAndMessages(null)
        val cb = alTerminarCapturaPeso
        alTerminarCapturaPeso = null
        cb?.invoke(crudo)
    }

    private fun pedirLectura() {
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent("SEND_READ_COMMAND").putExtra("command_type", "ALTURA_PESO")
        )
    }

    private fun enviarComandoCalibracion(tipo: String, valor: Double) {
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent("SEND_CALIBRATION_COMMAND")
                .putExtra("tipo", tipo)
                .putExtra("valor", valor)
        )
    }

    private fun esperarAck(tipo: String, despues: (Boolean) -> Unit) {
        ackEsperado = tipo
        alLlegarAck = despues
        handler.postAtTime({
            if (ackEsperado == tipo) {
                ackEsperado = null
                val cb = alLlegarAck
                alLlegarAck = null
                Log.w(TAG, "Sin ack de la placa para '$tipo'; se continúa igualmente")
                cb?.invoke(false)
            }
        }, TOKEN_ACK, SystemClock.uptimeMillis() + ESPERA_ACK_MS)
    }

    private fun cancelarTodo() {
        capturandoPeso = false
        alTerminarCapturaPeso = null
        ackEsperado = null
        alLlegarAck = null
        handler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(TOKEN_ACK)
        if (pasoPeso == PasoPeso.CERO_EN_CURSO || pasoPeso == PasoPeso.CALIBRANDO) {
            pasoPeso = PasoPeso.LISTO
        }
    }

    // ============================================================
    // PINTADO
    // ============================================================

    private fun pintarLecturaEnVivoPeso(crudo: Double) {
        if (modoAltura) return
        val mostrar = PesoCalibracion.aplicar(this, crudo)
        if (!capturandoPeso) {
            tvPesoLectura.text = "${fmt(mostrar)} kg"
        }
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)

    // ============================================================
    // TEMA
    // ============================================================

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
            switchCorreccionAltura.thumbTintList = tinte
            switchCorreccionAltura.trackTintList = tinte
            switchCorreccionPeso.thumbTintList = tinte
            switchCorreccionPeso.trackTintList = tinte

            selectTab(modoAltura)
        } catch (e: Exception) {
            Log.e(TAG, "Error aplicando color: ${e.message}")
        }
    }
}
