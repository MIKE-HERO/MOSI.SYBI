package com.sybi.mosi

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.view.animation.OvershootInterpolator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaPlayer
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.sybi.mosi.database.AppDatabase
import com.sybi.mosi.database.Resultado
import com.sybi.mosi.helpers.HWFatHelper
import com.sybi.mosi.measurement.*
import com.sybi.mosi.measurement.EcgStorage
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking


class MeasurementActivity : BaseActivity(), MeasurementController.Callbacks {

    companion object {
        private const val TAG = "MeasurementActivity"
        private const val ERROR_COLOR = "#F44336"
        private const val KEY_CURRENT_MEASUREMENT_TYPE = "current_measurement_type"

        /** Identidad de la paciente a la que pertenecen los resultados guardados. */
        private const val KEY_SESION_PACIENTE = "sesion_paciente"
        private const val KEY_ECG_ESPERANDO_RESULTADO = "ecg_esperando_resultado"
        private const val KEY_ECG_MEASUREMENT_START_TIME = "ecg_measurement_start_time"

        // ═══ FIX: tiempo máximo para esperar ECG (app externa tarda 40-60s) ═══
        // 75s = margen holgado sobre el peor caso de 60s
        private const val ECG_TIMEOUT_MS = 75_000L
        // Si el paciente regresa a la pestaña ECG después de este tiempo, liberar
        private const val ECG_UMBRAL_LIBERAR_AL_VOLVER_MS = 70_000L
    }

    // ── Estado y managers ─────────────────────────────────
    private val state = MeasurementState()
    private var firstButtonTriggered = false
    private val hwFatHelper = HWFatHelper(this)
    private lateinit var deviceManager: DeviceConnectionManager
    private lateinit var controller: MeasurementController
    private lateinit var ecgManager: EcgManager

    // ── Datos del paciente ────────────────────────────────
    private var pacienteId = 0
    private var pacienteIdLocal = 0L
    private var pacienteNombre = ""
    private var pacienteFechaNacimiento = ""
    private var pacienteGenero = "M"
    private var pacienteTelefono = ""
    private var currentResultadoId: Long = 0L

    // ── Vistas ────────────────────────────────────────────
    private lateinit var measurementResults: MeasurementResults

    // ÚLTIMOS RESULTADOS (Historial)
    private lateinit var layoutLastResults: LinearLayout
    private lateinit var lastGroupAlturaPeso: LinearLayout
    private lateinit var lastGroupPresion: LinearLayout
    private lateinit var lastGroupOxigeno: LinearLayout
    private lateinit var lastGroupComposicion: LinearLayout
    private lateinit var lastGroupEcg: LinearLayout
    private lateinit var tvLastHeight: TextView
    private lateinit var tvLastWeight: TextView
    private lateinit var tvLastIMC: TextView
    private lateinit var tvLastSistolica: TextView
    private lateinit var tvLastDiastolica: TextView
    private lateinit var tvLastPulso: TextView
    private lateinit var tvLastSpO2: TextView
    private lateinit var tvLastPulseRate: TextView
    private lateinit var tvLastPI: TextView
    private lateinit var tvLastTemperature: TextView
    private lateinit var tvLastFat: TextView
    private lateinit var tvLastMuscle: TextView
    private lateinit var tvLastMetabolism: TextView
    private lateinit var tvLastEcgHeartRate: TextView
    private lateinit var tvLastEcgQRS: TextView
    private lateinit var tvLastEcgResult: TextView

    // ECG
    private lateinit var layoutResultadosEcg: LinearLayout
    private lateinit var tvResultHeartRate: TextView
    private lateinit var tvResultPAxis: TextView
    private lateinit var tvResultQRSAxis: TextView
    private lateinit var tvResultTAxis: TextView
    private lateinit var tvResultPR: TextView
    private lateinit var tvResultQRS: TextView
    private lateinit var tvResultQT: TextView
    private lateinit var tvResultQTC: TextView
    private lateinit var tvResultRV5: TextView
    private lateinit var tvResultSV1: TextView
    private lateinit var tvResultResCode: TextView
    private lateinit var ecgImageView: ImageView
    private lateinit var cardEcgImage: CardView
    private lateinit var ecgLoadingView: View
    private lateinit var ecgLoadingAnim: com.sybi.mosi.measurement.EqualizerLoaderView
    private var ecgEsperandoResultado = false
    private var ecgMeasurementStartTime = 0L

    // ═══ FIX: watchdog periódico para liberar UI de ECG sin depender de showEcgTab() ═══
    private val ecgWatchdogHandler = Handler(Looper.getMainLooper())
    private val ecgWatchdogRunnable = object : Runnable {
        override fun run() {
            if (!ecgEsperandoResultado || ecgMeasurementStartTime == 0L) return
            val elapsed = System.currentTimeMillis() - ecgMeasurementStartTime
            if (elapsed > ECG_TIMEOUT_MS) {
                Log.w(TAG, "⏰ Watchdog ECG: ${elapsed}ms sin resultado, liberando UI")
                liberarEcgAtascado()
            } else {
                ecgWatchdogHandler.postDelayed(this, 5_000L)
            }
        }
    }

    private lateinit var imgGuide: ImageView
    private lateinit var tvGuideStep: TextView
    private lateinit var guidePanel: View
    private lateinit var measuringAnimationHost: View
    private lateinit var measuringAnimationView: com.sybi.mosi.measurement.EqualizerLoaderView
    private lateinit var resultsPanel: View
    private val guideHandler = Handler(Looper.getMainLooper())
    private var guideSequenceToken = 0
    private var guideBreathingAnimator: android.animation.ObjectAnimator? = null
    private lateinit var waveformView: WaveformView
    private lateinit var layoutStatusContent: LinearLayout
    private lateinit var tvStatusMessage: TextView
    private lateinit var ivStatusCheck: ImageView
    private lateinit var statusSweep: LoadingSweepView
    private var activeResultPills: List<TextView> = emptyList()
    private var pillPulseAnimator: ValueAnimator? = null
    private var pillLightColor: Int = Color.parseColor("#E3EAF7")
    private var pillPulseColor: Int = Color.parseColor("#B9CCEE")
    private lateinit var groupAlturaPeso: LinearLayout
    private lateinit var groupTemperatura: LinearLayout
    private lateinit var groupComposicion: LinearLayout
    private lateinit var groupPresion: LinearLayout
    private lateinit var groupOxigeno: LinearLayout
    private lateinit var groupEcg: LinearLayout
    private lateinit var groupAzucar: LinearLayout
    private lateinit var groupAcidoUrico: LinearLayout
    private lateinit var groupColesterol: LinearLayout

    private lateinit var tvStatusProgress: TextView
    private lateinit var layoutResultadosComposicion: LinearLayout

    private lateinit var btnStarECG: Button
    private lateinit var btnConfirmMeasurements: View
    private lateinit var btnRepeat: View
    private lateinit var tvCountdownMessage: TextView
    private lateinit var tvMeasurementTitle: TextView
    private var countdownTimer: CountDownTimer? = null
    private var mediaPlayer: MediaPlayer? = null

    private lateinit var allButtons: List<View>
    private lateinit var tabSelectorIndicator: View
    private var tabIconActiveColor: Int = Color.parseColor("#B8D4E8")
    private var currentMeasurementType = ""
    private val completedMeasurements = mutableSetOf<String>()
    private val erroredMeasurements = mutableSetOf<String>()
    private var currentPlayingAudioName: String? = null
    private var isActivityResumed = false
    private var oxygenReadingStarted = false

    // ── Receivers de datos ────────────────────────────────
    private val dataReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            handleDeviceData(intent)
        }
    }

    private val waveReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == "OXYGEN_WAVE_DATA" && currentMeasurementType == "OXIGENO") {
                waveformView.addPoint(intent.getIntExtra("value", 0))
                if (!oxygenReadingStarted) {
                    oxygenReadingStarted = true
                    showStatusMessage("Esperando resultados...", "#FF9800")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContentView(R.layout.activity_measurement)

        readPatientIntent()
        limpiarResultadosSiEsOtraPaciente()
        bindViews()
        setupManagers()
        setupReceivers()
        setupButtons()
        applyTheme()
        startGuideBreathing()
        restoreEcgPendingState(savedInstanceState)

        controller.postDelayed({
            deviceManager.query()
        }, 300)
    }

    /**
     * Borra los resultados ya tomados SOLO si esta pantalla se abre para otra
     * paciente.
     *
     * Antes la condición era `savedInstanceState == null`, o sea "la Activity se
     * creó de cero". Eso no significa paciente nueva: la app externa del ECG
     * (com.ecgmac.ecgtab) deja a MOSI en segundo plano, y en un equipo de 2 GB
     * Android mata el proceso mientras tanto. Si al volver la Activity se crea
     * sin estado guardado -- que es lo que pasa cuando se relanza con un Intent
     * nuevo en vez de restaurarse -- se limpiaba todo, y la paciente perdía
     * altura, peso, presión, temperatura y oxígeno justo al marcar el electro.
     * Reporte de cabina del 2026-12-07.
     *
     * El fin de sesión legítimo ya lo cubre ResultsActivity.clearResults(), que
     * vacía estas mismas preferencias.
     *
     * Sin identidad -- modo invitado sin teléfono ni id -- se conserva el
     * comportamiento anterior y se limpia: dos invitadas distintas se verían
     * igual, y mezclar los datos de dos personas es peor que perderlos.
     */
    private fun limpiarResultadosSiEsOtraPaciente() {
        val prefs = getSharedPreferences("ResultsPrefs", Context.MODE_PRIVATE)

        // La identidad se lee del Intent, no de los campos: readPatientIntent()
        // lanza un hilo que puede reescribirlos con lo que encuentre en la base,
        // y entonces la misma paciente tendría una identidad distinta según
        // cuándo acabe esa consulta. Los extras del Intent no cambian.
        val idLocal = intent.getLongExtra("id_local", 0L)
        val idWeb = intent.getIntExtra("id_usuario_web", 0)
        val telefono = intent.getStringExtra("telefono").orEmpty()

        val sesion = when {
            idLocal > 0L -> "local:$idLocal"
            idWeb > 0 -> "web:$idWeb"
            telefono.isNotBlank() -> "tel:$telefono"
            else -> null
        }

        if (sesion == null) {
            Log.i(TAG, "Sin identidad de paciente: se limpian los resultados previos")
            prefs.edit().clear().apply()
            return
        }

        if (prefs.getString(KEY_SESION_PACIENTE, null) == sesion) {
            Log.i(TAG, "Misma paciente: se conservan los resultados ya tomados")
            return
        }

        Log.i(TAG, "Paciente distinta: se limpian los resultados previos")
        prefs.edit().clear().putString(KEY_SESION_PACIENTE, sesion).apply()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_MEASUREMENT_TYPE, currentMeasurementType)
        outState.putBoolean(KEY_ECG_ESPERANDO_RESULTADO, ecgEsperandoResultado)
        outState.putLong(KEY_ECG_MEASUREMENT_START_TIME, ecgMeasurementStartTime)
    }

    /**
     * En equipos de poca RAM, Android puede matar esta Activity en segundo plano
     * mientras la app externa de ECG está al frente. Al volver, el proceso se
     * recrea desde cero: sin esto, se perdería el aviso de "procesando..." y la
     * búsqueda del archivo de resultado nunca se reengancharía.
     *
     * ═══ FIX: si el startTime ya está vencido (>75s), no reenganchar; liberar UI. ═══
     */
    private fun restoreEcgPendingState(savedInstanceState: Bundle?) {
        val savedState = savedInstanceState ?: return
        if (savedState.getString(KEY_CURRENT_MEASUREMENT_TYPE) != "ECG") return

        firstButtonTriggered = true

        showEcgTab()

        val estabaEsperando = savedState.getBoolean(KEY_ECG_ESPERANDO_RESULTADO, false)
        val startTime = savedState.getLong(KEY_ECG_MEASUREMENT_START_TIME, 0L)
        if (estabaEsperando && startTime > 0L) {
            val elapsed = System.currentTimeMillis() - startTime
            if (elapsed > ECG_TIMEOUT_MS) {
                Log.w(TAG, "restoreEcgPendingState: medición vencida (${elapsed}ms), no se reengancha")
                erroredMeasurements.add("ECG")
                showStatusMessage("Tiempo de espera agotado. Reintenta la medición.", ERROR_COLOR)
                showSuccessCheck(false)
                btnStarECG.visibility = View.VISIBLE
                ecgLoadingView.visibility = View.GONE
                setRepeatMode(true)
                return
            }
            ecgEsperandoResultado = true
            ecgMeasurementStartTime = startTime
            btnStarECG.visibility = View.GONE
            ecgLoadingView.visibility = View.VISIBLE
            ecgManager.resumePendingMeasurement(pacienteId.toString(), startTime)
            arrancarEcgWatchdog()
        }
    }

    // ── Setup ─────────────────────────────────────────────

    private fun readPatientIntent() {
        pacienteId = intent.getIntExtra("id_usuario_web", 0)
        pacienteIdLocal = intent.getLongExtra("id_local", 0L)
        pacienteNombre = intent.getStringExtra("nombre") ?: ""
        pacienteTelefono = intent.getStringExtra("telefono") ?: ""
        pacienteFechaNacimiento = intent.getStringExtra("fecha_nacimiento") ?: ""
        pacienteGenero = intent.getStringExtra("genero") ?: "M"

        if (pacienteId == 0 && pacienteTelefono.isNotEmpty()) {
            Thread {
                runBlocking {
                    val p = AppDatabase.getInstance(this@MeasurementActivity)
                        .pacienteDao().obtenerPacientePorTelefono(pacienteTelefono)
                    p?.let {
                        pacienteId = it.id_usuario_web ?: 0
                        pacienteIdLocal = it.id_local
                        pacienteNombre = it.nombre
                        pacienteFechaNacimiento = it.fecha_nacimiento
                        pacienteGenero = it.genero
                    }
                }
            }.start()
        }
    }

    private fun bindViews() {
        measurementResults = MeasurementResults(this)
        measurementResults.bindViews()

        layoutLastResults = findViewById(R.id.layoutLastResults)
        lastGroupAlturaPeso = findViewById(R.id.lastGroupAlturaPeso)
        lastGroupPresion = findViewById(R.id.lastGroupPresion)
        lastGroupOxigeno = findViewById(R.id.lastGroupOxigeno)
        lastGroupComposicion = findViewById(R.id.lastGroupComposicion)
        lastGroupEcg = findViewById(R.id.lastGroupEcg)
        tvLastHeight = findViewById(R.id.tvLastHeight)
        tvLastWeight = findViewById(R.id.tvLastWeight)
        tvLastIMC = findViewById(R.id.tvLastIMC)
        tvLastSistolica = findViewById(R.id.tvLastSistolica)
        tvLastDiastolica = findViewById(R.id.tvLastDiastolica)
        tvLastPulso = findViewById(R.id.tvLastPulso)
        tvLastSpO2 = findViewById(R.id.tvLastSpO2)
        tvLastPulseRate = findViewById(R.id.tvLastPulseRate)
        tvLastPI = findViewById(R.id.tvLastPI)
        tvLastTemperature = findViewById(R.id.tvLastTemperature)
        tvLastFat = findViewById(R.id.tvLastFat)
        tvLastMuscle = findViewById(R.id.tvLastMuscle)
        tvLastMetabolism = findViewById(R.id.tvLastMetabolism)
        tvLastEcgHeartRate = findViewById(R.id.tvLastEcgHeartRate)
        tvLastEcgQRS = findViewById(R.id.tvLastEcgQRS)
        tvLastEcgResult = findViewById(R.id.tvLastEcgResult)

        layoutResultadosEcg = findViewById(R.id.layoutResultadosEcg)
        tvResultHeartRate = findViewById(R.id.tvResultHeartRate)
        tvResultPAxis = findViewById(R.id.tvResultPAxis)
        tvResultQRSAxis = findViewById(R.id.tvResultQRSAxis)
        tvResultTAxis = findViewById(R.id.tvResultTAxis)
        tvResultPR = findViewById(R.id.tvResultPR)
        tvResultQRS = findViewById(R.id.tvResultQRS)
        tvResultQT = findViewById(R.id.tvResultQT)
        tvResultQTC = findViewById(R.id.tvResultQTC)
        tvResultRV5 = findViewById(R.id.tvResultRV5)
        tvResultSV1 = findViewById(R.id.tvResultSV1)
        tvResultResCode = findViewById(R.id.tvResultResCode)
        ecgImageView = findViewById(R.id.ecgImageView)
        cardEcgImage = findViewById(R.id.cardEcgImage)
        ecgLoadingView = findViewById(R.id.ecgLoadingView)
        ecgLoadingAnim = findViewById(R.id.ecgLoadingAnim)
        imgGuide = findViewById(R.id.imgMeasurementGuide)
        tvGuideStep = findViewById(R.id.tvGuideStep)
        guidePanel = findViewById(R.id.guidePanel)
        measuringAnimationHost = findViewById(R.id.measuringAnimationHost)
        measuringAnimationView = findViewById(R.id.measuringAnimationView)
        resultsPanel = findViewById(R.id.resultsPanel)
        waveformView = findViewById(R.id.waveformView)
        layoutStatusContent = findViewById(R.id.layoutStatusContent)
        tvStatusMessage = findViewById(R.id.tvStatusMessage)
        ivStatusCheck = findViewById(R.id.ivStatusCheck)
        statusSweep = findViewById(R.id.statusSweep)
        groupAlturaPeso = findViewById(R.id.groupAlturaPeso)
        groupTemperatura = findViewById(R.id.groupTemperatura)
        groupComposicion = findViewById(R.id.groupComposicion)
        groupPresion = findViewById(R.id.groupPresion)
        groupOxigeno = findViewById(R.id.groupOxigeno)
        groupEcg = findViewById(R.id.groupEcg)
        groupAzucar = findViewById(R.id.groupAzucar)
        groupAcidoUrico = findViewById(R.id.groupAcidoUrico)
        groupColesterol = findViewById(R.id.groupColesterol)

        tvStatusProgress = findViewById(R.id.tvStatusProgress)
        layoutResultadosComposicion = findViewById(R.id.layoutResultadosComposicion)

        btnStarECG = findViewById(R.id.btnStarECG)
        btnConfirmMeasurements = findViewById(R.id.btnConfirmMeasurements)
        btnRepeat = findViewById(R.id.btnRepeatReading)
        tvCountdownMessage = findViewById(R.id.tvCountdownMessage)
        tvMeasurementTitle = findViewById(R.id.tvMeasurementTitle)
        btnConfirmMeasurements.visibility = View.GONE
    }

    private fun setupManagers() {
        deviceManager = DeviceConnectionManager(this) {
            runOnUiThread {
                updateDeviceStatusMessage()
                if (!firstButtonTriggered && !isFinishing) {
                    firstButtonTriggered = true
                    findFirstActiveButtonAndClick()
                }
            }
        }

        controller = MeasurementController(this, state, deviceManager, this)

        ecgManager = EcgManager(
            activity = this,
            onResult = { results, bitmap ->
                state.ecgResults = results
                state.ecgImage = bitmap
                showEcgResults(results, bitmap)
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = View.VISIBLE
                onMeasurementComplete()
                // ✅ Ya no hace falta startActivity aquí: ECGHelper.traerActivityAlFrente()
                //    se encarga de traer MeasurementActivity al frente ANTES de este callback.
            },
            onError = { error ->
                // Se muestra el codigo junto al mensaje: es lo que la persona
                // de soporte necesita para saber que fallo sin ver el log.
                Toast.makeText(this, error.textoParaPantalla(), Toast.LENGTH_LONG).show()
                Log.e(TAG, "⚡ ECG sin trazo [${error.codigo} ${error.clave}]: ${error.mensaje}")
                reportarFalloEcg(error)
                ecgEsperandoResultado = false
                ecgMeasurementStartTime = 0L
                onMeasurementError()
            }
        )
        ecgManager.init()

        cardEcgImage.setOnClickListener {
            state.ecgImage?.let { showFullScreenImage(it) }
        }

        deviceManager.register()
    }

    private val colorReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val newColor = intent.getStringExtra("new_color") ?: return
            applyTheme(Color.parseColor(newColor))
        }
    }

    private fun setupReceivers() {
        LocalBroadcastManager.getInstance(this).apply {
            registerReceiver(dataReceiver, IntentFilter("DEVICE_DATA_RECEIVED"))
            registerReceiver(waveReceiver, IntentFilter("OXYGEN_WAVE_DATA"))
            registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))
        }
    }

    private fun applyTheme() {
        val saved = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
            .getString("BackgroundColor", "#0F3E82") ?: "#0F3E82"
        applyTheme(Color.parseColor(saved))
    }

    private fun applyTheme(color: Int) {
        findViewById<View>(R.id.bottomMeasurementBarContainer).setBackgroundColor(color)
        btnStarECG.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        applyPillTheme(color)

        tabIconActiveColor = lightenColor(color, 0.65f)
        if (::allButtons.isInitialized) actualizarTabSeleccionado(animar = false)
    }

    private fun applyPillTheme(themeColor: Int) {
        pillLightColor = lightenColor(themeColor, 0.85f)
        pillPulseColor = lightenColor(themeColor, 0.55f)

        layoutStatusContent.background = pillDrawable(pillLightColor, 28f)
        statusSweep.setCornerRadiusDp(28f)
        statusSweep.setSweepColor(themeColor)

        measurementResults.applyLoaderColor(themeColor)
        measuringAnimationView.setBarColor(themeColor)
        ecgLoadingAnim.setBarColor(themeColor)
        waveformView.setLineColor(themeColor)
    }

    private fun getPatientAge(): Int {
        if (pacienteFechaNacimiento.isBlank()) return 30
        return try {
            val partes = pacienteFechaNacimiento.split("/")
            if (partes.size < 3) return 30
            val dia = partes[0].toInt()
            val mes = partes[1].toInt()
            val anio = partes[2].toInt()

            val calendario = java.util.Calendar.getInstance()
            val anioActual = calendario.get(java.util.Calendar.YEAR)
            val mesActual = calendario.get(java.util.Calendar.MONTH) + 1
            val diaActual = calendario.get(java.util.Calendar.DAY_OF_MONTH)

            var edad = anioActual - anio
            if (mesActual < mes || (mesActual == mes && diaActual < dia)) {
                edad--
            }
            edad.coerceIn(1, 120)
        } catch (e: Exception) {
            30
        }
    }

    private fun updatePillColor(textView: TextView, isNormal: Boolean) {
        val color = if (isNormal) {
            Color.parseColor("#4D4CAF50")
        } else {
            Color.parseColor("#4DF44336")
        }
        textView.background = pillDrawable(color, 18f)
    }

    private fun setActiveResultPills(vararg views: TextView) {
        activeResultPills = views.toList()
    }

    private fun startPillPulse() {
        if (pillPulseAnimator != null || activeResultPills.isEmpty()) return
        pillPulseAnimator = ValueAnimator.ofObject(ArgbEvaluator(), pillLightColor, pillPulseColor).apply {
            duration = 900
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val color = anim.animatedValue as Int
                activeResultPills.forEach { (it.background as? android.graphics.drawable.GradientDrawable)?.setColor(color) }
            }
            start()
        }
    }

    private fun stopPillPulse() {
        pillPulseAnimator?.cancel()
        pillPulseAnimator = null
    }

    private fun lightenColor(color: Int, whiteRatio: Float): Int {
        val r = (Color.red(color) * (1 - whiteRatio) + 255 * whiteRatio).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * (1 - whiteRatio) + 255 * whiteRatio).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * (1 - whiteRatio) + 255 * whiteRatio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun pillDrawable(fillColor: Int, radiusDp: Float): android.graphics.drawable.GradientDrawable {
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(fillColor)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ── Botones ───────────────────────────────────────────

    private fun setupButtons() {
        val btnAlturaPeso = findViewById<LinearLayout>(R.id.btnNavAlturaPeso)
        val btnComposicion = findViewById<LinearLayout>(R.id.btnNavComposicion)
        val btnPresion = findViewById<LinearLayout>(R.id.btnNavPresion)
        val btnTemperatura = findViewById<LinearLayout>(R.id.btnNavTemperatura)
        val btnOxigeno = findViewById<LinearLayout>(R.id.btnNavOxigeno)
        val btnEcg = findViewById<LinearLayout>(R.id.btnNavEcg)
        val btnAzucar = findViewById<LinearLayout>(R.id.btnNavAzucar)
        val btnAcidoUrico = findViewById<LinearLayout>(R.id.btnNavAcidoUrico)
        val btnColesterol = findViewById<LinearLayout>(R.id.btnNavColesterol)

        allButtons = listOf(btnAlturaPeso, btnComposicion, btnPresion, btnTemperatura,
            btnOxigeno, btnEcg, btnAzucar, btnAcidoUrico, btnColesterol)
        tabSelectorIndicator = findViewById(R.id.tabSelectorIndicator)

        val prefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        fun active(k: String) = prefs.getBoolean(k, true)
        if (!active("device_altura_peso")) btnAlturaPeso.visibility = View.GONE
        if (!active("device_composicion")) btnComposicion.visibility = View.GONE
        if (!active("device_presion")) btnPresion.visibility = View.GONE
        if (!active("device_temperatura")) btnTemperatura.visibility = View.GONE
        if (!active("device_oxigeno")) btnOxigeno.visibility = View.GONE
        if (!active("device_ecg")) btnEcg.visibility = View.GONE
        if (!active("device_azucar")) btnAzucar.visibility = View.GONE
        if (!active("device_acido_urico")) btnAcidoUrico.visibility = View.GONE
        if (!active("device_colesterol")) btnColesterol.visibility = View.GONE

        btnAlturaPeso.setOnClickListener { startHeightWeight() }
        btnComposicion.setOnClickListener { startComposition() }
        btnPresion.setOnClickListener { startPressure() }
        btnTemperatura.setOnClickListener { startTemperature() }
        btnOxigeno.setOnClickListener { startOxygen() }
        btnEcg.setOnClickListener { showEcgTab() }
        btnStarECG.setOnClickListener { startEcg(ecgDerivacionesConfiguradas()) }
        btnAzucar.setOnClickListener { showUnavailable("Azúcar en Sangre", "azucar") }
        btnAcidoUrico.setOnClickListener { showUnavailable("Ácido Úrico", "acido_urico") }
        btnColesterol.setOnClickListener { showUnavailable("Colesterol Total", "colesterol") }
        btnRepeat.setOnClickListener { repeatCurrent() }

        findViewById<View>(R.id.btnExitMeasurement).setOnClickListener {
            if (hayMedicionesTomadas()) mostrarDialogoSalirConInforme() else finish()
        }
        btnConfirmMeasurements.setOnClickListener {
            btnConfirmMeasurements.isEnabled = false
            findViewById<TextView>(R.id.tvConfirmMeasurementsText)?.text = "Guardando..."

            Thread {
                guardarResultadosEnBD()
                saveAllResults()

                runOnUiThread {
                    startActivity(Intent(this, ResultsActivity::class.java)
                        .putExtra("id_local", pacienteIdLocal))
                    finish()
                }
            }.start()
        }
    }

    private fun hayMedicionesTomadas(): Boolean =
        state.hasHeightWeight() || state.hasComposition() || state.hasPressure() ||
                state.hasTemperature() || state.hasOxygen() || state.hasEcg() ||
                completedMeasurements.isNotEmpty() || erroredMeasurements.isNotEmpty()

    /**
     * Las mediciones que esta cabina tiene encendidas, con su nombre para la
     * bitacora. Azucar, acido urico y colesterol no entran: hoy abren un aviso
     * de "no disponible", asi que contarlas haria parcial cualquier sesion.
     */
    private fun medicionesHabilitadas(): Map<String, String> {
        val prefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        fun on(k: String) = prefs.getBoolean(k, true)
        val mapa = linkedMapOf<String, String>()
        if (on("device_altura_peso")) mapa["ALTURA_PESO"] = "altura y peso"
        if (on("device_composicion")) mapa["COMPOSICION"] = "composición"
        if (on("device_presion")) mapa["PRESION"] = "presión"
        if (on("device_temperatura")) mapa["TEMPERATURA"] = "temperatura"
        if (on("device_oxigeno")) mapa["OXIGENO"] = "oxígeno"
        if (on("device_ecg")) mapa["ECG"] = "ECG"
        return mapa
    }

    /** Lo que de verdad se llego a tomar, venga del set o del estado. */
    private fun medicionHecha(clave: String): Boolean = when (clave) {
        "ALTURA_PESO" -> completedMeasurements.contains(clave) || state.hasHeightWeight()
        "COMPOSICION" -> completedMeasurements.contains(clave) || state.hasComposition()
        "PRESION" -> completedMeasurements.contains(clave) || state.hasPressure()
        "TEMPERATURA" -> completedMeasurements.contains(clave) || state.hasTemperature()
        "OXIGENO" -> completedMeasurements.contains(clave) || state.hasOxygen()
        "ECG" -> completedMeasurements.contains(clave) || state.hasEcg()
        else -> completedMeasurements.contains(clave)
    }

    /**
     * Anota en la bitacora del panel que la toma de signos se quedo a medias.
     *
     * Se llama al salir de la pantalla, por el camino que sea: confirmando el
     * informe o cerrando sin mas. Lo que decide no es como se salio sino cuanto
     * se tomo de lo que esta cabina tiene encendido.
     *
     * Salir sin tomar NADA no se reporta: eso no es una medicion a medias, es
     * una pantalla que alguien abrio y cerro, y llenaria la bitacora de ruido.
     */
    private fun reportarMedicionParcialSiProcede() {
        if (medicionParcialReportada) return
        val habilitadas = medicionesHabilitadas()
        if (habilitadas.isEmpty()) return
        val faltan = habilitadas.filterKeys { !medicionHecha(it) }
        val hechas = habilitadas.size - faltan.size
        if (hechas == 0 || faltan.isEmpty()) return
        medicionParcialReportada = true
        val detalle = "Se tomaron $hechas de ${habilitadas.size}. Faltaron: " +
                faltan.values.joinToString(", ") + "."
        com.sybi.mosi.integration.MosiCicloVida.reportar(applicationContext, "medicion_parcial", detalle)
    }

    /** Para no contar dos veces la misma sesion de medicion. */
    private var medicionParcialReportada = false

    /** Para no mandar dos eventos por el mismo intento de ECG. */
    private var ecgFalloReportado = false

    /**
     * Manda el fallo del ECG a la bitacora del panel.
     *
     * Solo viaja el codigo y su mensaje: ni el nombre ni el identificador de
     * la paciente, que no hacen falta para saber que cabina falla y por que.
     * Una sola vez por intento: el watchdog y el helper pueden avisar los dos
     * del mismo fallo.
     */
    private fun reportarFalloEcg(error: EcgError) {
        if (ecgFalloReportado) return
        ecgFalloReportado = true
        val detalle = "${error.codigo} ${error.clave}: ${error.mensaje}"
        Log.w(TAG, "📤 Reportando fallo de ECG al panel: $detalle")
        com.sybi.mosi.integration.MosiCicloVida.reportar(applicationContext, "ecg_error", detalle)
    }

    private fun mostrarDialogoSalirConInforme() {
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Mediciones tomadas")
            .setMessage("¿Deseas ver el informe de tus mediciones antes de salir?")
            .setPositiveButton("Ver informe") { _, _ ->
                Thread {
                    guardarResultadosEnBD()
                    saveAllResults()
                    runOnUiThread {
                        startActivity(
                            Intent(this, ResultsActivity::class.java)
                                .putExtra("id_local", pacienteIdLocal)
                        )
                        finish()
                    }
                }.start()
            }
            .setNegativeButton("Salir sin ver") { _, _ -> finish() }
            .create()
        setupDialogKeyboardBehavior(dialog)
        dialog.show()
    }

    // ── Flujos de medición ────────────────────────────────

    private fun startHeightWeight() {
        currentMeasurementType = "ALTURA_PESO"
        switchTab("Altura y Peso", "altura_peso", groupAlturaPeso, skipGenericGuide = true)
        measurementResults.updateHeightWeight(state.height, state.weight, state.imc)

        if (completedMeasurements.contains("ALTURA_PESO") || state.hasHeightWeight()) {
            showHeightWeightStage(3)
            setHeightWeightPresentation(showResults = true)
            btnRepeat.visibility = View.VISIBLE
            showStatusMessage("Medición completada correctamente", "#4CAF50")
            showSuccessCheck(true)
            return
        }
        setHeightWeightPresentation(showResults = false)
        startHeightWeightGuideSequence()
        showReady()
        controller.sendCommand("ALTURA_PESO")
    }

    private fun startComposition() {
        currentMeasurementType = "COMPOSICION"
        switchTab("Composición Corporal", "composicion", groupComposicion, skipGenericGuide = true)

        if (completedMeasurements.contains("COMPOSICION") || state.hasComposition()) {
            setGuideImage("composicion_sujetando")
            setHeightWeightPresentation(showResults = true)
            tvStatusProgress.visibility = View.GONE
            renderComposition()
            btnRepeat.visibility = View.VISIBLE
            showStatusMessage("Medición completada correctamente", "#4CAF50")
            showSuccessCheck(true)
            return
        }
        if (!state.hasHeightWeight()) {
            Toast.makeText(this, "⚠️ Primero mide altura y peso", Toast.LENGTH_LONG).show()
            onMeasurementError(); return
        }

        measurementResults.clearComposition()
        setHeightWeightPresentation(showResults = false)
        startCompositionGuideSequence()
        tvStatusProgress.text = "0%"
        tvStatusProgress.visibility = View.VISIBLE
        ivStatusCheck.visibility = View.GONE

        sendPatientDataToService()
        showReady()
        controller.sendCommand("COMPOSICION")
    }

    private fun startPressure() {
        currentMeasurementType = "PRESION"
        switchTab("Presión Arterial", "presion", groupPresion, skipGenericGuide = true)
        measurementResults.updatePressure(state.systolic, state.diastolic, state.pulse)

        if (completedMeasurements.contains("PRESION") || state.hasPressure()) {
            setGuideImage("guia_presion")
            setHeightWeightPresentation(showResults = true)
            btnRepeat.visibility = View.VISIBLE
            showStatusMessage("Medición completada correctamente", "#4CAF50")
            showSuccessCheck(true)
            return
        }
        setHeightWeightPresentation(showResults = false)
        startClinicalGuideSequence(
            type = "PRESION",
            imageName = "guia_presion",
            steps = listOf(
                "1. Siéntate con la espalda apoyada y coloca ambos pies sobre la plataforma.",
                "2. Introduce el brazo en el brazalete y apóyalo sin hacer fuerza.",
                "3. Presiona el botón azul, no hables y permanece inmóvil."
            )
        )
        showReady()
        controller.sendCommand("PRESION")
    }

    private fun startTemperature() {
        currentMeasurementType = "TEMPERATURA"
        switchTab("Temperatura Corporal", "temperatura", groupTemperatura, skipGenericGuide = true)
        measurementResults.updateTemperature(state.temperature, state.temperatureF)

        if (completedMeasurements.contains("TEMPERATURA") || state.hasTemperature()) {
            setGuideImage("guia_temperatura")
            setHeightWeightPresentation(showResults = true)
            btnRepeat.visibility = View.VISIBLE
            showStatusMessage("Medición completada correctamente", "#4CAF50")
            showSuccessCheck(true)
            return
        }
        setHeightWeightPresentation(showResults = false)
        startClinicalGuideSequence(
            type = "TEMPERATURA",
            imageName = "guia_temperatura",
            steps = listOf(
                "1. Toma el termómetro por el mango.",
                "2. Acércalo al centro de la frente sin tocar la piel.",
                "3. Mantén la posición un instante mientras se registra la temperatura."
            ),
            stepDurationMs = 1700L
        )
        showReady()
        controller.sendCommand("TEMPERATURA")
    }

    private fun startOxygen() {
        currentMeasurementType = "OXIGENO"
        oxygenReadingStarted = false
        switchTab("Oxígeno en Sangre", "oxigeno", groupOxigeno, skipGenericGuide = true)
        measurementResults.updateOxygen(state.spo2, state.pulseRate, state.pi)

        if (completedMeasurements.contains("OXIGENO") || state.hasOxygen()) {
            setGuideImage("guia_oximetro")
            setHeightWeightPresentation(showResults = true)
            btnRepeat.visibility = View.VISIBLE
            showStatusMessage("Medición completada correctamente", "#4CAF50")
            showSuccessCheck(true)
            return
        }
        setHeightWeightPresentation(showResults = false)
        startClinicalGuideSequence(
            type = "OXIGENO",
            imageName = "guia_oximetro",
            steps = listOf(
                "1. Siéntate cómodamente y relaja la mano.",
                "2. Introduce completamente el dedo índice en el oxímetro.",
                "3. Mantén la mano quieta hasta que termine la lectura."
            )
        )
        waveformView.clear()
        waveformView.visibility = View.VISIBLE
        controller.startOxygenMeasurement()
    }

    private fun showEcgTab() {
        currentMeasurementType = "ECG"
        switchTab("ECG", "ecg", groupEcg)
        setActiveResultPills()

        layoutResultadosEcg.visibility = View.GONE

        // Si el startTime ya está vencido (>75s), liberar UI completa
        if (ecgEsperandoResultado && ecgMeasurementStartTime > 0L) {
            val elapsed = System.currentTimeMillis() - ecgMeasurementStartTime
            if (elapsed > ECG_TIMEOUT_MS) {
                Log.w(TAG, "⚠️ ECG vencido (${elapsed}ms) al volver a la pestaña; liberando UI")
                liberarEcgAtascado()
                return
            }
            if (elapsed > ECG_UMBRAL_LIBERAR_AL_VOLVER_MS) {
                Log.w(TAG, "⚠️ ECG a punto de vencer (${elapsed}ms); arrancando watchdog")
                arrancarEcgWatchdog()
            }
            // ═══ FIX: si el paciente vuelve a la pestaña ECG y aún hay una
            //          medición pendiente, forzar UNA búsqueda inmediata del
            //          resultado. La app externa ya escribió los archivos y
            //          ECGHelper puede haberse quedado en un estado donde
            //          onResume() no disparó. Forzamos un re-poll manual. ═══
            Log.d(TAG, "showEcgTab: ECG pendiente, forzando búsqueda inmediata del resultado")
            ecgManager.onResume()   // ← fuerza readFileData() con isPolling=false
        }

        if (completedMeasurements.contains("ECG") || state.hasEcg()) {
            state.ecgResults?.let { showEcgResults(it, state.ecgImage!!) }
            btnStarECG.visibility = View.GONE
            btnRepeat.visibility = View.VISIBLE
            showStatusMessage("Medición completada correctamente", "#4CAF50")
            showSuccessCheck(true)
        } else {
            if (ecgEsperandoResultado) {
                showStatusMessage("Procesando electrocardiograma...", "#FF9800")
                showSuccessCheck(false)
                btnStarECG.visibility = View.GONE
                ecgLoadingView.visibility = View.VISIBLE
                btnRepeat.visibility = View.GONE
                arrancarEcgWatchdog()
            } else {
                showStatusMessage("Presione el botón ECG para iniciar la medición", "#FF9800")
                showSuccessCheck(false)
                btnStarECG.visibility = View.VISIBLE
                ecgLoadingView.visibility = View.GONE
                btnRepeat.visibility = if (erroredMeasurements.contains("ECG")) View.VISIBLE else View.GONE
            }
        }
    }

    /**
     * ═══ FIX NUEVO ═══
     * Libera el estado de ECG atascado: cancela watchdog, cancela polling,
     * restaura botones y muestra mensaje de error con opción de reintentar.
     * Es idempotente: si ya está liberado, no hace nada.
     */
    private fun liberarEcgAtascado() {
        if (!ecgEsperandoResultado && !erroredMeasurements.contains("ECG")) return
        Log.w(TAG, "🧹 liberarEcgAtascado: restaurando UI de ECG")
        ecgEsperandoResultado = false
        ecgMeasurementStartTime = 0L
        ecgWatchdogHandler.removeCallbacksAndMessages(null)
        ecgManager.cancel()
        erroredMeasurements.add("ECG")
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            ecgLoadingView.visibility = View.GONE
            btnStarECG.visibility = View.VISIBLE
            btnRepeat.visibility = View.GONE
            showStatusMessage("Tiempo de espera agotado. Reintenta la medición.", ERROR_COLOR)
            showSuccessCheck(false)
            setRepeatMode(true)
            checkLastMeasurement()
        }
    }

    /** ═══ FIX: arranca el watchdog periódico (cada 5s evalúa si hay que liberar) ═══ */
    private fun arrancarEcgWatchdog() {
        ecgWatchdogHandler.removeCallbacks(ecgWatchdogRunnable)
        if (ecgEsperandoResultado) {
            ecgWatchdogHandler.postDelayed(ecgWatchdogRunnable, 5_000L)
        }
    }

    private fun showUnavailable(title: String, key: String) {
        currentMeasurementType = key.uppercase()
        switchTab(title, key, null)
        btnStarECG.visibility = View.GONE
        btnRepeat.visibility = View.GONE
        showStatusMessage("Función no disponible", "#FF9800")
    }

    private fun ecgDerivacionesConfiguradas(): Int =
        getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
            .getInt(TestElementsActivity.PREF_ECG_DERIVACIONES, 6)

    private fun startEcg(derivaciones: Int) {
        btnStarECG.visibility = View.GONE
        ecgWatchdogHandler.removeCallbacks(ecgWatchdogRunnable)

        // ⚡ Cerrar la app externa y esperar a que el sistema la elimine por completo
        cerrarAppEcgExterna()
        try { Thread.sleep(1000) } catch (_: InterruptedException) {} // ⏳ 1 segundo

        ecgFalloReportado = false
        val startTime = System.currentTimeMillis()
        val ok = ecgManager.startMeasurement(
            pacienteNombre, pacienteId.toString(), pacienteGenero, pacienteFechaNacimiento, derivaciones
        )
        if (ok) {
            ecgEsperandoResultado = true
            ecgMeasurementStartTime = startTime
            ecgLoadingView.visibility = View.VISIBLE
            arrancarEcgWatchdog()
        } else {
            Toast.makeText(this, "No se pudo encontrar la app de ECG", Toast.LENGTH_LONG).show()
            // Este camino no pasa por el callback de EcgManager, asi que el
            // ECG-01 se reporta aqui o no se reporta nunca.
            reportarFalloEcg(EcgError.APP_NO_DISPONIBLE)
            onMeasurementError()
        }
    }

    private fun cerrarAppEcgExterna() {
        try {
            Log.d(TAG, "Intentando cerrar app externa de ECG (com.ecgmac.ecgtab)...")
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "am force-stop com.ecgmac.ecgtab"))
            process.waitFor() // ⏳ Esperar a que el comando termine de verdad
        } catch (_: Exception) {
            try {
                val process = Runtime.getRuntime().exec("am force-stop com.ecgmac.ecgtab")
                process.waitFor()
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo cerrar la app de ECG por shell", e)
            }
        }
    }

    private fun repeatCurrent() {
        cancelCountdownTimer()
        setRepeatMode(false)
        showSuccessCheck(false)
        completedMeasurements.remove(currentMeasurementType)
        erroredMeasurements.remove(currentMeasurementType)
        getAudioName(currentMeasurementType, "start")?.let { playAudio(it, forceRestart = true) }
        if (!deviceManager.isAvailableFor(currentMeasurementType)) {
            showStatusMessage("Error: no se encuentra el dispositivo", "#F44336")
            setRepeatMode(true)
            return
        }
        when (currentMeasurementType) {
            "ALTURA_PESO" -> {
                setHeightWeightPresentation(showResults = false)
                state.resetHeightWeight()
                measurementResults.updateHeightWeight(0.0, 0.0, 0.0)
                showReady(); controller.forceSendCommand("ALTURA_PESO")
            }
            "COMPOSICION" -> {
                if (!state.hasHeightWeight()) {
                    Toast.makeText(this, "⚠️ Primero mide altura y peso", Toast.LENGTH_LONG).show()
                    return
                }
                state.resetComposition()
                measurementResults.clearComposition()
                setHeightWeightPresentation(showResults = false)
                startCompositionGuideSequence()
                tvStatusProgress.text = "0%"
                tvStatusProgress.visibility = View.VISIBLE
                ivStatusCheck.visibility = View.GONE

                sendPatientDataToService(); showReady(); controller.forceSendCommand("COMPOSICION")
            }
            "PRESION" -> {
                setHeightWeightPresentation(showResults = false)
                startClinicalGuideSequence("PRESION", "guia_presion", listOf(
                    "1. Siéntate con la espalda apoyada y coloca ambos pies sobre la plataforma.",
                    "2. Introduce el brazo en el brazalete y apóyalo sin hacer fuerza.",
                    "3. Presiona el botón azul, no hables y permanece inmóvil."
                ))
                state.resetPressure()
                measurementResults.updatePressure(0, 0, 0)
                showReady(); controller.forceSendCommand("PRESION")
            }
            "TEMPERATURA" -> {
                setHeightWeightPresentation(showResults = false)
                startClinicalGuideSequence("TEMPERATURA", "guia_temperatura", listOf(
                    "1. Toma el termómetro por el mango.",
                    "2. Acércalo al centro de la frente sin tocar la piel.",
                    "3. Mantén la posición un instante mientras se registra la temperatura."
                ), 1700L)
                state.resetTemperature()
                measurementResults.updateTemperature(0.0, 0.0)
                showReady(); controller.forceSendCommand("TEMPERATURA")
            }
            "OXIGENO" -> {
                setHeightWeightPresentation(showResults = false)
                startClinicalGuideSequence("OXIGENO", "guia_oximetro", listOf(
                    "1. Siéntate cómodamente y relaja la mano.",
                    "2. Introduce completamente el dedo índice en el oxímetro.",
                    "3. Mantén la mano quieta hasta que termine la lectura."
                ))
                state.resetOxygen()
                oxygenReadingStarted = false
                measurementResults.updateOxygen(0, 0, 0.0)
                waveformView.clear()
                controller.startOxygenMeasurement()
            }
            "ECG" -> {
                state.resetEcg()
                layoutResultadosEcg.visibility = View.GONE
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = View.GONE
                startEcg(ecgDerivacionesConfiguradas())
            }
        }
    }

    // ── Manejo de datos entrantes ─────────────────────────

    private fun handleDeviceData(intent: Intent) {
        runOnUiThread {
            when (intent.getStringExtra("type")) {
                "ALTURA_PESO" -> {
                    state.height = intent.getDoubleExtra("height", 0.0)
                    state.weight = intent.getDoubleExtra("weight", 0.0)
                    state.imc = intent.getDoubleExtra("imc", 0.0)
                    if (state.hasHeightWeight()) {
                        measurementResults.updateHeightWeight(state.height, state.weight, state.imc)
                        if (currentMeasurementType == "ALTURA_PESO") {
                            groupAlturaPeso.visibility = View.VISIBLE
                            if (!completedMeasurements.contains("ALTURA_PESO")) {
                                completedMeasurements.add("ALTURA_PESO")
                                onMeasurementComplete()
                            }
                        }
                    }
                }
                "COMPOSICION" -> {
                    state.fatRate = intent.getDoubleExtra("fat_rate", 0.0)
                    state.waterRate = intent.getDoubleExtra("water_rate", 0.0)
                    state.muscle = intent.getDoubleExtra("muscle", 0.0)
                    state.metabolism = intent.getIntExtra("metabolism", 0)
                    state.visceralFat = intent.getDoubleExtra("visceral_fat", 0.0)
                    state.idealWeight = intent.getDoubleExtra("ideal_weight", 0.0)
                    state.protein = intent.getDoubleExtra("protein", 0.0)
                    state.mineral = intent.getDoubleExtra("mineral", 0.0)
                    state.fatKg = intent.getDoubleExtra("fat", 0.0)
                    state.waterKg = intent.getDoubleExtra("water", 0.0)
                    state.notFat = intent.getDoubleExtra("not_fat", 0.0)
                    state.fatType = intent.getIntExtra("fat_type", 0)

                    if (currentMeasurementType == "COMPOSICION") {
                        tvStatusProgress.visibility = View.GONE
                        renderComposition()
                        if (!completedMeasurements.contains("COMPOSICION")) {
                            completedMeasurements.add("COMPOSICION")
                            onMeasurementComplete()
                        }
                    }
                }
                "COMPOSICION_PROGRESS" -> {
                    val progress = intent.getIntExtra("progress", 0)
                    if (currentMeasurementType == "COMPOSICION") {
                        tvStatusProgress.text = "$progress%"
                        tvStatusProgress.visibility = View.VISIBLE
                        ivStatusCheck.visibility = View.GONE
                        showStatusMessage("Analizando composición...", "#FF9800")
                        groupComposicion.visibility = View.VISIBLE
                    }
                }
                "PRESION_LIVE" -> {
                    val pressure = intent.getIntExtra("pressure", 0)
                    if (pressure > 0) {
                        showStatusMessage("🩺 Midiendo presión en vivo: $pressure mmHg", "#FF9800")
                    }
                }
                "PRESION_RAW" -> {
                    if (currentMeasurementType == "PRESION" && !state.hasPressure()) {
                        showStatusMessage("📡 Midiendo presión arterial...", "#FF9800")
                    }
                }
                "PRESION" -> {
                    state.systolic = intent.getIntExtra("systolic", 0)
                    state.diastolic = intent.getIntExtra("diastolic", 0)
                    state.pulse = intent.getIntExtra("pulse", 0)
                    if (state.hasPressure()) {
                        measurementResults.updatePressure(state.systolic, state.diastolic, state.pulse)
                        if (currentMeasurementType == "PRESION") {
                            groupPresion.visibility = View.VISIBLE
                            if (!completedMeasurements.contains("PRESION")) {
                                completedMeasurements.add("PRESION")
                                onMeasurementComplete()
                            }
                        }
                    }
                }
                "TEMPERATURA" -> {
                    state.temperature = intent.getDoubleExtra("temperature", 0.0)
                    state.temperatureF = intent.getDoubleExtra("temperature_f", 0.0)
                    state.bodyMode = intent.getStringExtra("mode") ?: ""
                    if (state.hasTemperature()) {
                        measurementResults.updateTemperature(state.temperature, state.temperatureF)
                        if (currentMeasurementType == "TEMPERATURA") {
                            groupTemperatura.visibility = View.VISIBLE
                            if (!completedMeasurements.contains("TEMPERATURA")) {
                                completedMeasurements.add("TEMPERATURA")
                                onMeasurementComplete()
                            }
                        }
                    }
                }
                "OXIGENO" -> {
                    state.pendingSpO2 = intent.getIntExtra("spo2", 0)
                    state.pendingPulseRate = intent.getIntExtra("pulse_rate", 0)
                    state.pendingPI = intent.getDoubleExtra("pi", 0.0)
                    if (state.pendingSpO2 > 0) {
                        state.hasPendingResult = true
                    }
                }
                "STATUS" -> {
                    val status = intent.getStringExtra("data") ?: ""
                    onStatusMessage(status, "#0F3E82")
                }
            }
        }
    }

    private fun renderComposition() {
        val age = getPatientAge()
        val isMale = pacienteGenero.equals("M", ignoreCase = true)
        measurementResults.updateComposition(state, isMale, age)
        groupComposicion.visibility = View.VISIBLE
    }

    private fun showEcgResults(results: EcgResults, image: Bitmap) {
        // ═══ FIX: cancelar watchdog al mostrar resultado exitoso ═══
        ecgWatchdogHandler.removeCallbacks(ecgWatchdogRunnable)

        ecgImageView.setImageBitmap(image)
        ecgImageView.visibility = View.VISIBLE
        cardEcgImage.visibility = View.VISIBLE
        tvResultHeartRate.text = "Frecuencia\n${results.heartRate} bpm"
        tvResultPAxis.text = "Eje P\n${results.pAxis}"
        tvResultQRSAxis.text = "Eje QRS\n${results.qrsAxis}"
        tvResultTAxis.text = "Eje T\n${results.tAxis}"
        tvResultPR.text = "Intervalo PR\n${results.prInterval}"
        tvResultQRS.text = "Duración QRS\n${results.qrsDuration}"
        tvResultQT.text = "Intervalo QT\n${results.qtd}"
        tvResultQTC.text = "QT Corregido\n${results.qtc}"
        tvResultRV5.text = "Onda RV5\n${results.rv5}"
        tvResultSV1.text = "Onda SV1\n${results.sv1}"
        tvResultResCode.text = "Resultado\n${results.resCode}"

        val isMale = pacienteGenero.equals("M", ignoreCase = true)
        val maxQtc = if (isMale) 440.0 else 450.0
        val prVal = results.prInterval.toIntOrNull() ?: 0
        val qrsVal = results.qrsDuration.toIntOrNull() ?: 0
        val qtcVal = results.qtc.toDoubleOrNull() ?: 0.0

        updatePillColor(tvResultHeartRate, results.heartRate in 60..100)
        updatePillColor(tvResultPAxis, true)
        updatePillColor(tvResultQRSAxis, true)
        updatePillColor(tvResultTAxis, true)
        updatePillColor(tvResultPR, prVal in 120..200)
        updatePillColor(tvResultQRS, qrsVal in 60..110)
        updatePillColor(tvResultQT, true)
        updatePillColor(tvResultQTC, qtcVal in 300.0..maxQtc)
        updatePillColor(tvResultRV5, true)
        updatePillColor(tvResultSV1, true)
        updatePillColor(tvResultResCode, results.resCode.equals("Normal", ignoreCase = true) || results.resCode == "0")
        ecgEsperandoResultado = false
        ecgMeasurementStartTime = 0L
        ecgLoadingView.visibility = View.GONE
        btnStarECG.visibility = View.GONE
        layoutResultadosEcg.visibility = View.VISIBLE
        groupEcg.visibility = View.VISIBLE

        if (!completedMeasurements.contains("ECG")) {
            completedMeasurements.add("ECG")
            onMeasurementComplete()
        }
    }

    // ── UI helpers ────────────────────────────────────────

    private fun switchTab(
        title: String,
        key: String,
        group: LinearLayout?,
        skipGenericGuide: Boolean = false
    ) {
        guideSequenceToken++
        cancelCountdownTimer()
        controller.cancelTimers()
        controller.prepareTab(key.uppercase())

        // ═══ FIX: si salimos de la pestaña ECG con medición pendiente vencida,
        //          cancelar el polling en background ═══
        if (currentMeasurementType == "ECG" && ecgEsperandoResultado &&
            System.currentTimeMillis() - ecgMeasurementStartTime > ECG_UMBRAL_LIBERAR_AL_VOLVER_MS
        ) {
            Log.w(TAG, "switchTab: ECG pendiente vencido, cancelando polling")
            ecgManager.cancel()
            ecgEsperandoResultado = false
            ecgMeasurementStartTime = 0L
            erroredMeasurements.add("ECG")
        }

        if (currentMeasurementType == "OXIGENO" && key.uppercase() != "OXIGENO") {
            LocalBroadcastManager.getInstance(this).sendBroadcast(Intent("STOP_OXYGEN_MEASURE"))
        }
        setRepeatMode(false)
        tvStatusProgress.visibility = View.GONE
        mostrarAnimacionMidiendo(false)
        listOf(groupAlturaPeso, groupTemperatura, groupComposicion, groupPresion,
            groupOxigeno, groupEcg, groupAzucar, groupAcidoUrico, groupColesterol)
            .forEach { it.visibility = View.GONE }

        layoutResultadosEcg.visibility = View.GONE
        guidePanel.visibility = View.VISIBLE
        resultsPanel.visibility = View.VISIBLE

        group?.visibility = View.VISIBLE

        loadLastResults(key)

        waveformView.visibility = if (key == "oxigeno") View.VISIBLE else View.GONE

        tvMeasurementTitle.text = title
        tvMeasurementTitle.visibility = View.VISIBLE
        tvCountdownMessage.visibility = View.GONE

        if (!skipGenericGuide) {
            setGuideImage("instruccion_$key")
        }
        tvGuideStep.visibility = if (key == "altura_peso") View.VISIBLE else View.GONE
        updateButtonVisibility()

        if (!completedMeasurements.contains(currentMeasurementType)) {
            getAudioName(currentMeasurementType, "start")?.let { playAudio(it) }
        }

        actualizarTabSeleccionado()
    }

    private fun setHeightWeightPresentation(showResults: Boolean) {
    }

    private fun loadLastResults(key: String) {
        lastGroupAlturaPeso.visibility = View.GONE
        lastGroupPresion.visibility = View.GONE
        lastGroupOxigeno.visibility = View.GONE
        lastGroupComposicion.visibility = View.GONE
        lastGroupEcg.visibility = View.GONE
        tvLastTemperature.visibility = View.GONE

        when (key) {
            "altura_peso" -> {
                tvLastHeight.text = "Altura\n--"
                tvLastWeight.text = "Peso\n--"
                tvLastIMC.text = "IMC\n--"
                lastGroupAlturaPeso.visibility = View.VISIBLE
            }
            "presion" -> {
                tvLastSistolica.text = "Sistólica\n--"
                tvLastDiastolica.text = "Diastólica\n--"
                tvLastPulso.text = "Pulso\n--"
                lastGroupPresion.visibility = View.VISIBLE
            }
            "oxigeno" -> {
                tvLastSpO2.text = "SpO2\n--"
                tvLastPulseRate.text = "Pulso\n--"
                tvLastPI.text = "PI\n--"
                lastGroupOxigeno.visibility = View.VISIBLE
            }
            "temperatura" -> {
                tvLastTemperature.text = "Temperatura: --"
                tvLastTemperature.visibility = View.VISIBLE
            }
            "composicion" -> {
                tvLastFat.text = "Grasa\n--"
                tvLastMuscle.text = "Músculo\n--"
                tvLastMetabolism.text = "Meta.\n--"
                lastGroupComposicion.visibility = View.VISIBLE
            }
            "ecg" -> {
                tvLastEcgHeartRate.text = "Frecuencia\n--"
                tvLastEcgQRS.text = "QRS\n--"
                tvLastEcgResult.text = "Resultado\n--"
                lastGroupEcg.visibility = View.VISIBLE
            }
        }

        if (pacienteIdLocal == 0L) return

        Thread {
            runBlocking {
                val db = AppDatabase.getInstance(this@MeasurementActivity)
                val lastResult = db.resultadoDao().obtenerResultadosPorIdLocal(pacienteIdLocal).firstOrNull()

                if (lastResult != null) {
                    runOnUiThread {
                        when (key) {
                            "altura_peso" -> {
                                tvLastHeight.text = "Altura\n${lastResult.altura.ifBlank { "--" }} cm"
                                tvLastWeight.text = "Peso\n${lastResult.peso.ifBlank { "--" }} kg"
                                tvLastIMC.text = "IMC\n${lastResult.imc.ifBlank { "--" }}"
                            }
                            "presion" -> {
                                tvLastSistolica.text = "Sistólica\n${lastResult.sistolica.ifBlank { "--" }} mmHg"
                                tvLastDiastolica.text = "Diastólica\n${lastResult.diastolica.ifBlank { "--" }} mmHg"
                                tvLastPulso.text = "Pulso\n${lastResult.pulso.ifBlank { "--" }} bpm"
                            }
                            "oxigeno" -> {
                                tvLastSpO2.text = "SpO2\n${lastResult.spo2.ifBlank { "--" }} %"
                                tvLastPulseRate.text = "Pulso\n${lastResult.frecuencia_pulso.ifBlank { "--" }} bpm"
                                tvLastPI.text = "PI\n${lastResult.indice_perfusion.ifBlank { "--" }}"
                            }
                            "temperatura" -> {
                                tvLastTemperature.text = "Temperatura: ${lastResult.temperatura.ifBlank { "--" }} °C"
                            }
                            "composicion" -> {
                                tvLastFat.text = "Grasa\n${lastResult.grasa_corporal.ifBlank { "--" }}%"
                                tvLastMuscle.text = "Músculo\n${lastResult.masa_muscular.ifBlank { "--" }} kg"
                                tvLastMetabolism.text = "Meta.\n${lastResult.metabolismo_basal.ifBlank { "--" }} kcal"
                            }
                            "ecg" -> {
                                val hr = if (lastResult.frecuencia_cardiaca.isNotBlank()) "${lastResult.frecuencia_cardiaca} bpm" else "--"
                                val qrs = if (lastResult.duracion_qrs.isNotBlank()) lastResult.duracion_qrs else "--"
                                val res = if (lastResult.resultado_ecg.isNotBlank()) lastResult.resultado_ecg else "--"
                                tvLastEcgHeartRate.text = "Frecuencia\n$hr"
                                tvLastEcgQRS.text = "QRS\n$qrs"
                                tvLastEcgResult.text = "Resultado\n$res"
                            }
                        }
                    }
                }
            }
        }.start()
    }

    private fun setGuideImage(name: String) {
        val id = resources.getIdentifier(name, "drawable", packageName)
        val resId = if (id != 0) id else R.mipmap.ic_launcher
        if (imgGuide.drawable == null) {
            imgGuide.setImageResource(resId)
            return
        }
        imgGuide.animate().alpha(0f).setDuration(150).withEndAction {
            imgGuide.setImageResource(resId)
            imgGuide.animate().alpha(1f).setDuration(200).start()
        }.start()
    }

    private fun startHeightWeightGuideSequence() {
        val token = ++guideSequenceToken
        showHeightWeightStage(1)
        guideHandler.postDelayed({
            if (token == guideSequenceToken && currentMeasurementType == "ALTURA_PESO" && !state.hasHeightWeight()) {
                showHeightWeightStage(2)
            }
        }, 2200)
        guideHandler.postDelayed({
            if (token == guideSequenceToken && currentMeasurementType == "ALTURA_PESO" && !state.hasHeightWeight()) {
                showHeightWeightStage(3)
                startAnalysisMessages(token, "ALTURA_PESO")
            }
        }, 4800)
    }

    private fun startCompositionGuideSequence() {
        val token = ++guideSequenceToken
        showCompositionStage(1)
        guideHandler.postDelayed({
            if (token == guideSequenceToken && currentMeasurementType == "COMPOSICION" && !state.hasComposition()) {
                showCompositionStage(2)
            }
        }, 2600)
        guideHandler.postDelayed({
            if (token == guideSequenceToken && currentMeasurementType == "COMPOSICION" && !state.hasComposition()) {
                showCompositionStage(3)
                startAnalysisMessages(token, "COMPOSICION")
            }
        }, 5400)
    }

    private fun showCompositionStage(stage: Int) {
        setGuideImage("composicion_sujetando")
        tvGuideStep.text = when (stage) {
            1 -> "1. Siéntate con la espalda recta y coloca ambos pies sobre la plataforma."
            2 -> "2. Sujeta firmemente los electrodos con ambas manos, como se muestra en la imagen."
            else -> "3. Mantén los brazos estables, no hables y permanece inmóvil."
        }
        tvGuideStep.visibility = View.VISIBLE
    }

    private fun startClinicalGuideSequence(
        type: String,
        imageName: String,
        steps: List<String>,
        stepDurationMs: Long = 2400L
    ) {
        val token = ++guideSequenceToken
        setGuideImage(imageName)
        tvGuideStep.text = steps.first()
        tvGuideStep.visibility = View.VISIBLE
        steps.drop(1).forEachIndexed { index, message ->
            guideHandler.postDelayed({
                if (token == guideSequenceToken && currentMeasurementType == type && isMeasurementWaiting(type)) {
                    tvGuideStep.text = message
                }
            }, stepDurationMs * (index + 1))
        }
        guideHandler.postDelayed({
            if (token == guideSequenceToken && currentMeasurementType == type && isMeasurementWaiting(type)) {
                startAnalysisMessages(token, type)
            }
        }, stepDurationMs * steps.size)
    }

    private fun isMeasurementWaiting(type: String): Boolean = when (type) {
        "ALTURA_PESO" -> !state.hasHeightWeight()
        "COMPOSICION" -> !state.hasComposition()
        "PRESION" -> !state.hasPressure()
        "TEMPERATURA" -> !state.hasTemperature()
        "OXIGENO" -> !state.hasOxygen()
        else -> false
    }

    private fun startAnalysisMessages(token: Int, type: String) {
        val messages = listOf(
            "Un momento, estamos analizando tus datos…",
            "Validando la calidad de la medición…",
            "Calculando tus resultados…",
            "Casi terminamos, permanece inmóvil…"
        )
        fun showMessage(index: Int) {
            val waiting = isMeasurementWaiting(type)
            if (token != guideSequenceToken || currentMeasurementType != type || !waiting) return
            tvGuideStep.animate().alpha(0f).setDuration(160).withEndAction {
                if (token != guideSequenceToken) return@withEndAction
                tvGuideStep.text = messages[index % messages.size]
                tvGuideStep.animate().alpha(1f).setDuration(220).start()
            }.start()
            guideHandler.postDelayed({ showMessage(index + 1) }, 2300)
        }
        guideHandler.postDelayed({ showMessage(0) }, 2200)
    }

    private fun showHeightWeightStage(stage: Int) {
        when (stage) {
            1 -> {
                setGuideImage("altura_peso_sentado")
                tvGuideStep.text = "1. Siéntate frente a la máquina y coloca ambos pies sobre la plataforma."
            }
            2 -> {
                setGuideImage("altura_peso_levantando")
                tvGuideStep.text = "2. Levántate despacio y mantén los pies dentro del área marcada."
            }
            else -> {
                setGuideImage("altura_peso_de_pie")
                tvGuideStep.text = if (state.hasHeightWeight()) {
                    "¡Listo! Revisa tus resultados y elige Siguiente o Regresar."
                } else {
                    "3. Mira al frente, mantén la espalda recta y permanece inmóvil."
                }
            }
        }
        tvGuideStep.visibility = View.VISIBLE
    }

    private fun startGuideBreathing() {
        if (guideBreathingAnimator != null) return
        val scaleX = android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.035f)
        val scaleY = android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.035f)
        guideBreathingAnimator = android.animation.ObjectAnimator.ofPropertyValuesHolder(imgGuide, scaleX, scaleY).apply {
            duration = 2800
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopGuideBreathing() {
        guideBreathingAnimator?.cancel()
        guideBreathingAnimator = null
        imgGuide.scaleX = 1f
        imgGuide.scaleY = 1f
    }

    private fun showReady() {
        showStatusMessage("Dispositivo listo para medición", "#4CAF50")
        controller.postStatusDelayed("Esperando resultados...", "#FF9800", 5000)
    }

    private fun showStatusMessage(msg: String, color: String) {
        tvStatusMessage.text = msg
        tvStatusMessage.setTextColor(Color.parseColor(color))
        tvStatusMessage.visibility = View.VISIBLE

        val isWaiting = color == "#FF9800" || msg == "Dispositivo listo para medición"
        val isSuccess = color == "#4CAF50" && msg.contains("completada")

        if (isWaiting) {
            startStatusShimmer()
        } else {
            stopStatusShimmer()
        }
        showSuccessCheck(isSuccess)
    }

    private fun startStatusShimmer() {
        statusSweep.visibility = View.VISIBLE
        statusSweep.start()
        startPillPulse()
        mostrarAnimacionMidiendo(true)
    }

    private fun stopStatusShimmer() {
        statusSweep.stop()
        statusSweep.visibility = View.GONE
        stopPillPulse()
        mostrarAnimacionMidiendo(false)
    }

    private fun mostrarAnimacionMidiendo(midiendo: Boolean) {
        val tieneIndicadorPropio = currentMeasurementType == "OXIGENO" || currentMeasurementType == "COMPOSICION" ||
                currentMeasurementType == "ECG"
        measuringAnimationHost.visibility = if (midiendo && !tieneIndicadorPropio) View.VISIBLE else View.GONE
    }

    private fun showSuccessCheck(show: Boolean) {
        if (show) {
            tvStatusProgress.visibility = View.GONE
            ivStatusCheck.scaleX = 0f
            ivStatusCheck.scaleY = 0f
            ivStatusCheck.visibility = View.VISIBLE
            ivStatusCheck.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(350)
                .setInterpolator(OvershootInterpolator())
                .start()
        } else {
            ivStatusCheck.visibility = View.GONE
        }
    }

    private fun updateButtonVisibility() {
        when (currentMeasurementType) {
            "ECG" -> {
                btnStarECG.visibility = if (state.ecgResults == null && !ecgEsperandoResultado) View.VISIBLE else View.GONE
                ecgLoadingView.visibility = if (ecgEsperandoResultado) View.VISIBLE else View.GONE
                btnRepeat.visibility = if (state.ecgResults != null || erroredMeasurements.contains("ECG")) View.VISIBLE else View.GONE
            }
            "ALTURA_PESO" -> {
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = if (state.hasHeightWeight()) View.VISIBLE else View.GONE
            }
            "COMPOSICION" -> {
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = if (state.fatRate > 0) View.VISIBLE else View.GONE
            }
            "PRESION" -> {
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = if (state.hasPressure()) View.VISIBLE else View.GONE
            }
            "TEMPERATURA" -> {
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = if (state.hasTemperature()) View.VISIBLE else View.GONE
            }
            "OXIGENO" -> {
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = if (state.hasOxygen()) View.VISIBLE else View.GONE
            }
            else -> {
                btnStarECG.visibility = View.GONE
                btnRepeat.visibility = View.GONE
            }
        }
    }

    private fun updateDeviceStatusMessage() {
        if (isFinishing || isDestroyed) return
        if (!deviceManager.isAvailableFor(currentMeasurementType)) {
            showStatusMessage("Error: no se encuentra el dispositivo", "#F44336")
            setRepeatMode(true)
        }
    }

    private fun findFirstActiveButtonAndClick() {
        allButtons.firstOrNull { it.visibility == View.VISIBLE }?.performClick()
    }

    private fun checkLastMeasurement() {
        val prefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)

        val activeKeys = listOf(
            "device_altura_peso" to "ALTURA_PESO",
            "device_composicion" to "COMPOSICION",
            "device_presion" to "PRESION",
            "device_temperatura" to "TEMPERATURA",
            "device_oxigeno" to "OXIGENO",
            "device_ecg" to "ECG"
        ).filter { (prefKey, _) -> prefs.getBoolean(prefKey, true) }

        val allAttempted = activeKeys.isNotEmpty() && activeKeys.all { (_, type) ->
            completedMeasurements.contains(type) || erroredMeasurements.contains(type)
        }

        val lastActiveType = activeKeys.lastOrNull()?.second
        val lastFinished = lastActiveType != null && (
                completedMeasurements.contains(lastActiveType) || erroredMeasurements.contains(lastActiveType)
                )

        if (allAttempted || lastFinished) {
            btnConfirmMeasurements.visibility = View.VISIBLE
        }
    }

    private fun sendPatientDataToService() {
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent("SET_PATIENT_DATA")
                .putExtra("birth_date", pacienteFechaNacimiento)
                .putExtra("gender", pacienteGenero)
        )
    }

    private fun showFullScreenImage(image: Bitmap) {
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_fullscreen_image)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.MATCH_PARENT
        )
        dialog.findViewById<ImageView>(R.id.fullscreenImageView).apply {
            setImageBitmap(image)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.findViewById<ImageView>(R.id.btnCloseFullscreen).setOnClickListener { dialog.dismiss() }
        if (!isFinishing && !isDestroyed) dialog.show()
    }

    // ── Persistencia ──────────────────────────────────────

    private fun saveAllResults() {
        val prefsObj = getSharedPreferences("ResultsPrefs", Context.MODE_PRIVATE)
        prefsObj.edit().clear().apply()
        val editor = prefsObj.edit()
        with(state) {
            if (height > 0) {
                editor.putFloat("height", height.toFloat())
                editor.putFloat("weight", weight.toFloat())
                editor.putFloat("imc", imc.toFloat())
            }
            if (fatRate > 0) editor.putFloat("fat_rate", fatRate.toFloat())
            if (waterRate > 0) editor.putFloat("water_rate", waterRate.toFloat())
            if (muscle > 0) editor.putFloat("muscle", muscle.toFloat())
            if (metabolism > 0) editor.putInt("metabolism", metabolism)
            if (visceralFat > 0) editor.putFloat("visceral_fat", visceralFat.toFloat())
            if (idealWeight > 0) editor.putFloat("ideal_weight", idealWeight.toFloat())
            if (protein > 0) editor.putFloat("protein", protein.toFloat())
            if (mineral > 0) editor.putFloat("mineral", mineral.toFloat())
            if (fatKg > 0) editor.putFloat("fat", fatKg.toFloat())
            if (waterKg > 0) editor.putFloat("water", waterKg.toFloat())
            if (notFat > 0) editor.putFloat("not_fat", notFat.toFloat())
            if (fatType > 0) editor.putInt("fat_type", fatType)
            if (systolic > 0) {
                editor.putInt("systolic", systolic)
                editor.putInt("diastolic", diastolic)
                editor.putInt("pulse", pulse)
            }
            if (temperature > 0) {
                editor.putFloat("temperature", temperature.toFloat())
                editor.putFloat("temperature_f", temperatureF.toFloat())
            }
            if (spo2 > 0) {
                editor.putInt("spo2", spo2)
                editor.putInt("pulse_rate", pulseRate)
                editor.putFloat("pi", pi.toFloat())
            }
        }
        editor.apply()

        val ecg = state.ecgResults
        if (ecg != null) {
            ecgManager.saveToPrefs(this, ecg, state.ecgImage)
        } else {
            // Sin trazo: se deja el codigo del fallo para que el envio en vivo
            // mande el motivo en lugar de un resultado inventado.
            ecgManager.claveDeError()?.let { clave ->
                prefsObj.edit()
                    .putString("ecg_res_code", clave)
                    .remove("ecg_image_path")
                    .remove("ecg_image")
                    .apply()
                Log.w(TAG, "⚡ Preferencias guardadas sin ECG, código: $clave")
            }
        }
    }

    private fun guardarResultadosEnBD() {
        val db = AppDatabase.getInstance(this)
        val dao = db.resultadoDao()

        val fecha = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())

        // Usar directamente la ruta del JPG en ECGDATA/RETURN/ sin crear copias duplicadas en filesDir/ecg/
        //
        // Doble condicion a proposito: getLastJpgPath() ya devuelve null si
        // esta medicion no entrego trazo, y ademas se exige que haya
        // resultados en memoria. Guardar una ruta sin resultado es lo que
        // hacia que el informe mostrara el ECG de otra paciente.
        val rutaEcgInterna: String =
            if (state.ecgResults != null) ecgManager.getLastJpgPath() ?: "" else ""

        // Si se intento el ECG y no salio, se guarda el codigo del fallo en
        // lugar del resultado clinico. Si nadie lo intento, queda vacio.
        val claveErrorEcg: String? = if (state.ecgResults == null) ecgManager.claveDeError() else null
        if (claveErrorEcg != null) {
            Log.w(TAG, "⚡ Guardando medición sin ECG con código de error: $claveErrorEcg")
        }

        val pacienteActual = runBlocking {
            if (pacienteIdLocal != 0L) {
                db.pacienteDao().obtenerPacientePorIdLocal(pacienteIdLocal)
            } else null
        }

        val idUsuarioWebFinal = pacienteActual?.id_usuario_web ?: pacienteId
        Log.d(TAG, "💾 Guardando resultado: id_local=$pacienteIdLocal, id_usuario_web=$idUsuarioWebFinal, currentResultadoId=$currentResultadoId")

        val r = Resultado(
            id_resultado = currentResultadoId,
            id_local = pacienteIdLocal,
            id_usuario_web = idUsuarioWebFinal,
            altura = if (state.height > 0) "%.1f".format(java.util.Locale.US, state.height) else "",
            peso = if (state.weight > 0) "%.3f".format(java.util.Locale.US, state.weight) else "",
            imc = if (state.imc > 0) "%.1f".format(java.util.Locale.US, state.imc) else "",
            grasa_corporal = if (state.fatRate > 0) "%.1f".format(java.util.Locale.US, state.fatRate) else "",
            grasa_corporal_kg = if (state.fatKg > 0) "%.1f".format(java.util.Locale.US, state.fatKg) else "",
            agua_corporal = if (state.waterRate > 0) "%.1f".format(java.util.Locale.US, state.waterRate) else "",
            agua_corporal_kg = if (state.waterKg > 0) "%.3f".format(java.util.Locale.US, state.waterKg) else "",
            masa_muscular = if (state.muscle > 0) "%.1f".format(java.util.Locale.US, state.muscle) else "",
            masa_libre_grasa = if (state.notFat > 0) "%.1f".format(java.util.Locale.US, state.notFat) else "",
            proteina = if (state.protein > 0) "%.1f".format(java.util.Locale.US, state.protein) else "",
            minerales = if (state.mineral > 0) "%.1f".format(java.util.Locale.US, state.mineral) else "",
            metabolismo_basal = if (state.metabolism > 0) state.metabolism.toString() else "",
            grasa_visceral = if (state.visceralFat > 0) "%.1f".format(java.util.Locale.US, state.visceralFat) else "",
            peso_ideal = if (state.idealWeight > 0) "%.1f".format(java.util.Locale.US, state.idealWeight) else "",
            tipo_grasa = if (state.fatType > 0) state.fatType.toString() else "",
            sistolica = if (state.systolic > 0) state.systolic.toString() else "",
            diastolica = if (state.diastolic > 0) state.diastolic.toString() else "",
            pulso = if (state.pulse > 0) state.pulse.toString() else "",
            temperatura = if (state.temperature > 0) "%.1f".format(java.util.Locale.US, state.temperature) else "",
            temperatura_f = if (state.temperatureF > 0) "%.1f".format(java.util.Locale.US, state.temperatureF) else "",
            spo2 = if (state.spo2 > 0) state.spo2.toString() else "",
            frecuencia_pulso = if (state.pulseRate > 0) state.pulseRate.toString() else "",
            indice_perfusion = if (state.pi > 0) "%.1f".format(java.util.Locale.US, state.pi) else "",
            frecuencia_cardiaca = state.ecgResults?.heartRate?.toString() ?: "",
            eje_p = state.ecgResults?.pAxis ?: "",
            eje_qrs = state.ecgResults?.qrsAxis ?: "",
            eje_t = state.ecgResults?.tAxis ?: "",
            intervalo_pr = state.ecgResults?.prInterval ?: "",
            duracion_qrs = state.ecgResults?.qrsDuration ?: "",
            intervalo_qt = state.ecgResults?.qtd ?: "",
            qt_corregido = state.ecgResults?.qtc ?: "",
            onda_rv5 = state.ecgResults?.rv5 ?: "",
            onda_sv1 = state.ecgResults?.sv1 ?: "",
            resultado_ecg = state.ecgResults?.resCode ?: claveErrorEcg ?: "",
            ruta_ecg = rutaEcgInterna,
            fecha_medicion = fecha
        )

        runBlocking {
            if (currentResultadoId == 0L) {
                currentResultadoId = dao.insertarResultado(r)
                Log.d(TAG, "💾 Nuevo resultado insertado localmente con ID: $currentResultadoId")
            } else {
                dao.actualizarResultado(r)
                Log.d(TAG, "💾 Resultado local existente actualizado con ID: $currentResultadoId")
            }
        }
    }

    // ── Callbacks del Controller ──────────────────────────

    override fun onStatusMessage(message: String, color: String) {
        showStatusMessage(message, color)
        if (color.equals(ERROR_COLOR, ignoreCase = true)) {
            DailyReportManager.recordSessionError(this, pacienteIdLocal, message)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) setRepeatMode(true)
            }
        }
    }

    override fun onMeasurementComplete() {
        runOnUiThread {
            if (!isActivityResumed || isFinishing || isDestroyed) return@runOnUiThread

            Log.d(TAG, "✅ [MEDICIÓN COMPLETADA] Tipo: $currentMeasurementType")
            when (currentMeasurementType) {
                "ALTURA_PESO" -> Log.d(TAG, "   📏 Altura y Peso -> Altura: ${state.height} cm, Peso: ${state.weight} kg, IMC: ${state.imc}")
                "COMPOSICION" -> Log.d(TAG, "   🧬 Composición -> Grasa: ${state.fatRate}%, Agua: ${state.waterRate}%, Músculo: ${state.muscle} kg")
                "PRESION" -> Log.d(TAG, "   🩺 Presión -> ${state.systolic}/${state.diastolic}, Pulso: ${state.pulse}")
                "TEMPERATURA" -> Log.d(TAG, "   🌡️ Temperatura -> ${state.temperature} °C")
                "OXIGENO" -> Log.d(TAG, "   🫁 Oxígeno -> SpO2: ${state.spo2}%, PR: ${state.pulseRate}, PI: ${state.pi}")
                "ECG" -> Log.d(TAG, "   ⚡ ECG -> HR: ${state.ecgResults?.heartRate}, ResCode: ${state.ecgResults?.resCode}")
            }

            // ✅ Guardar automáticamente localmente en la BD y prefs al finalizar cada medición
            Thread {
                guardarResultadosEnBD()
                saveAllResults()
            }.start()

            controller.cancelStatusDelayed()
            showStatusMessage(getString(R.string.measurement_success), "#4CAF50")
            if (currentMeasurementType == "ALTURA_PESO") {
                guideSequenceToken++
                showHeightWeightStage(3)
                setHeightWeightPresentation(showResults = true)
            } else if (currentMeasurementType == "COMPOSICION") {
                guideSequenceToken++
                setHeightWeightPresentation(showResults = true)
            } else if (currentMeasurementType in setOf("PRESION", "TEMPERATURA", "OXIGENO")) {
                guideSequenceToken++
                setHeightWeightPresentation(showResults = true)
            }
            erroredMeasurements.remove(currentMeasurementType)
            setRepeatMode(false)
            updateButtonVisibility()
            checkLastMeasurement()
            getAudioName(currentMeasurementType, "exito")?.let { playAudio(it, forceRestart = true) }
            startCountdownToNextTab()
        }
    }

    private fun setRepeatMode(error: Boolean) {
        val textRetry = if (error) getString(R.string.measurement_retry) else "Repetir"
        findViewById<TextView>(R.id.tvRepeatReadingText)?.text = textRetry
        if (error) btnRepeat.visibility = View.VISIBLE
    }

    override fun onMeasurementError() {
        if (currentMeasurementType == "ECG") {
            ecgEsperandoResultado = false
            ecgMeasurementStartTime = 0L
            // ═══ FIX: cancelar watchdog y polling ═══
            ecgWatchdogHandler.removeCallbacksAndMessages(null)
            ecgManager.cancel()
        }
        if (currentMeasurementType.isNotEmpty() && !completedMeasurements.contains(currentMeasurementType)) {
            erroredMeasurements.add(currentMeasurementType)
        }

        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            controller.cancelStatusDelayed()
            cancelCountdownTimer()
            tvStatusProgress.visibility = View.GONE
            if (currentMeasurementType == "ECG") {
                ecgLoadingView.visibility = View.GONE
                btnStarECG.visibility = View.VISIBLE  // ═══ FIX: restaurar botón ═══
            }
            if (currentMeasurementType in setOf("ALTURA_PESO", "COMPOSICION", "PRESION", "TEMPERATURA", "OXIGENO")) {
                guideSequenceToken++
                setHeightWeightPresentation(showResults = true)
                if (currentMeasurementType == "COMPOSICION") groupComposicion.visibility = View.GONE
            }
            layoutResultadosEcg.visibility = View.GONE
            showStatusMessage(getString(R.string.measurement_error), ERROR_COLOR)
            updateButtonVisibility()
            setRepeatMode(true)
            checkLastMeasurement()
            getAudioName(currentMeasurementType, "error")?.let { playAudio(it, forceRestart = true) }
            startCountdownToNextTab()
        }
    }

    private fun getAudioPrefix(type: String): String? {
        return when (type) {
            "ALTURA_PESO" -> "alturapeso"
            "COMPOSICION" -> "comp"
            "PRESION" -> "presion"
            "TEMPERATURA" -> "temp"
            "OXIGENO" -> "oxigeno"
            "ECG" -> "ecg"
            else -> null
        }
    }

    private fun getAudioName(type: String, event: String): String? {
        val prefix = getAudioPrefix(type) ?: return null
        return "${prefix}_$event"
    }

    private fun resolveAudioResId(soundName: String): Int {
        return resources.getIdentifier(soundName, "raw", packageName)
    }

    private fun playAudio(soundName: String, forceRestart: Boolean = false) {
        if (!isActivityResumed || isFinishing || isDestroyed) {
            Log.d(TAG, "🔇 Ignorando audio $soundName porque la actividad no está en primer plano")
            return
        }
        if (!forceRestart && mediaPlayer?.isPlaying == true && currentPlayingAudioName == soundName) {
            return
        }
        stopAudio()
        try {
            val resId = resolveAudioResId(soundName)
            if (resId != 0) {
                currentPlayingAudioName = soundName
                mediaPlayer = MediaPlayer.create(this, resId)?.apply {
                    setOnCompletionListener {
                        currentPlayingAudioName = null
                        stopAudio()
                    }
                    start()
                }
            } else {
                Log.w(TAG, "Audio resource not found: $soundName")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error playing audio: $soundName", e)
        }
    }

    private fun stopAudio() {
        try {
            currentPlayingAudioName = null
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping audio", e)
        } finally {
            mediaPlayer = null
        }
    }

    private fun isButtonForCurrentType(button: View, type: String): Boolean {
        return when (type) {
            "ALTURA_PESO" -> button.id == R.id.btnNavAlturaPeso
            "COMPOSICION" -> button.id == R.id.btnNavComposicion
            "PRESION" -> button.id == R.id.btnNavPresion
            "TEMPERATURA" -> button.id == R.id.btnNavTemperatura
            "OXIGENO" -> button.id == R.id.btnNavOxigeno
            "ECG" -> button.id == R.id.btnNavEcg
            "AZUCAR" -> button.id == R.id.btnNavAzucar
            "ACIDO_URICO" -> button.id == R.id.btnNavAcidoUrico
            "COLESTEROL" -> button.id == R.id.btnNavColesterol
            else -> false
        }
    }

    private fun actualizarTabSeleccionado(animar: Boolean = true) {
        val boton = allButtons.firstOrNull { isButtonForCurrentType(it, currentMeasurementType) } ?: return
        allButtons.forEach { btn ->
            val icono = (btn as? LinearLayout)?.getChildAt(0) as? ImageView ?: return@forEach
            icono.setColorFilter(
                if (btn === boton) tabIconActiveColor else Color.WHITE,
                android.graphics.PorterDuff.Mode.SRC_IN
            )
        }
        moverSelectorTab(boton, animar)
    }

    private fun moverSelectorTab(target: View, animar: Boolean) {
        val fila = target.parent as? View
        if (target.width == 0 || fila == null || fila.height == 0) {
            target.post { moverSelectorTab(target, animar) }
            return
        }
        val margenH = dp(6)
        val destX = (target.left + margenH).toFloat()
        val destW = target.width - margenH * 2
        val destY = fila.top.toFloat()
        val destH = fila.height

        val params = tabSelectorIndicator.layoutParams
        if (!animar || tabSelectorIndicator.width == 0) {
            params.width = destW
            params.height = destH
            tabSelectorIndicator.layoutParams = params
            tabSelectorIndicator.x = destX
            tabSelectorIndicator.y = destY
            return
        }

        tabSelectorIndicator.animate()
            .x(destX).y(destY)
            .setDuration(260)
            .setInterpolator(OvershootInterpolator(1.1f))
            .start()

        val anchoInicial = tabSelectorIndicator.width
        val altoInicial = tabSelectorIndicator.height
        if (anchoInicial != destW || altoInicial != destH) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                addUpdateListener {
                    val f = it.animatedValue as Float
                    params.width = (anchoInicial + (destW - anchoInicial) * f).toInt()
                    params.height = (altoInicial + (destH - altoInicial) * f).toInt()
                    tabSelectorIndicator.layoutParams = params
                }
                start()
            }
        }
    }

    private fun getNextVisibleButton(): View? {
        val visibleButtons = allButtons.filter { it.visibility == View.VISIBLE }
        val currentIndex = visibleButtons.indexOfFirst { isButtonForCurrentType(it, currentMeasurementType) }
        if (currentIndex != -1 && currentIndex + 1 < visibleButtons.size) {
            return visibleButtons[currentIndex + 1]
        }
        return null
    }

    private fun startCountdownToNextTab() {
        cancelCountdownTimer()
        val nextButton = getNextVisibleButton() ?: return
        tvMeasurementTitle.visibility = View.GONE
        tvCountdownMessage.visibility = View.VISIBLE
        tvCountdownMessage.text = "Siguiente medición en 5 segundos"

        countdownTimer = object : CountDownTimer(5000, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val secondsLeft = (millisUntilFinished / 1000).toInt() + 1
                if (secondsLeft in 1..5) {
                    val unitText = if (secondsLeft == 1) "segundo" else "segundos"
                    tvCountdownMessage.text = "Siguiente medición en $secondsLeft $unitText"
                }
            }
            override fun onFinish() {
                cancelCountdownTimer()
                nextButton.performClick()
            }
        }.start()
    }

    private fun cancelCountdownTimer() {
        countdownTimer?.cancel()
        countdownTimer = null
        if (::tvCountdownMessage.isInitialized) {
            tvCountdownMessage.visibility = View.GONE
            tvCountdownMessage.text = ""
        }
    }

    override fun onButtonVisibilityChanged() = updateButtonVisibility()

    override fun onOxygenResult(spo2: Int, pulseRate: Int, pi: Double) {
        state.spo2 = spo2
        state.pulseRate = pulseRate
        state.pi = pi
        measurementResults.updateOxygen(spo2, pulseRate, pi)

        if (currentMeasurementType == "OXIGENO") {
            groupOxigeno.visibility = View.VISIBLE
            if (!completedMeasurements.contains("OXIGENO")) {
                completedMeasurements.add("OXIGENO")
                onMeasurementComplete()
            }
        }
    }

    // ── Lifecycle ─────────────────────────────────────────
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        Log.d(TAG, "🔄 onNewIntent: MeasurementActivity traída al frente")
        // No hace falta nada más: onResume() ya relanza la búsqueda si hay ECG pendiente.
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        applyTheme()
        ecgManager.onResume()
        updateButtonVisibility()
        checkLastMeasurement()

        // ═══ Asegurar que SerialService esté vivo y sus hilos activos ═══
        // NO detenemos hilos aquí; solo verificamos/arrancamos si faltan.
        LocalBroadcastManager.getInstance(this).sendBroadcast(Intent("QUERY_CONNECTED_DEVICES"))
        LocalBroadcastManager.getInstance(this).sendBroadcast(Intent("START_SERIAL_READING"))

        // ═══ FIX: si hay un ECG pendiente y estamos en la pestaña ECG,
        //          reanudar watchdog Y forzar búsqueda inmediata del resultado.
        //          El paciente acaba de volver de la app externa (que ya
        //          escribió los archivos) y necesitamos que ECGHelper los lea
        //          aunque onResume() del helper no haya disparado. ═══
        if (ecgEsperandoResultado) {
            arrancarEcgWatchdog()
            if (currentMeasurementType == "ECG") {
                Log.d(TAG, "onResume: ECG pendiente, forzando búsqueda del resultado")
                ecgManager.onResume()
            }
        }

        if (VideoLoopRemote.isMeasurementMuteEnabled(this)) {
            val appContext = applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                VideoLoopRemote.silenciarMientras(appContext, TAG)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        isActivityResumed = false
        cancelCountdownTimer()
        stopAudio()
        controller.cancelTimers()
        stopStatusShimmer()
        stopGuideBreathing()
    }

    override fun onStop() {
        super.onStop()
        isActivityResumed = false
        cancelCountdownTimer()
        stopAudio()
        controller.cancelTimers()
    }

    override fun onDestroy() {
        super.onDestroy()
        // isFinishing distingue salir de la pantalla de un giro o un cambio de
        // configuracion, que tambien pasan por aqui y no son una medicion que
        // se abandona.
        if (isFinishing) reportarMedicionParcialSiProcede()
        isActivityResumed = false
        cancelCountdownTimer()
        stopAudio()
        // ═══ FIX: cancelar watchdog y ecgManager ═══
        ecgWatchdogHandler.removeCallbacksAndMessages(null)
        ecgManager.cancel()
        controller.destroy()
        if (currentMeasurementType == "COMPOSICION" && !completedMeasurements.contains("COMPOSICION")) {
            LocalBroadcastManager.getInstance(this)
                .sendBroadcast(Intent("SEND_STOP_COMMAND").putExtra("command_type", "COMPOSICION"))
        }
        deviceManager.unregister()
        try { LocalBroadcastManager.getInstance(this).unregisterReceiver(dataReceiver) } catch (_: Exception) {}
        try { LocalBroadcastManager.getInstance(this).unregisterReceiver(waveReceiver) } catch (_: Exception) {}
        try { LocalBroadcastManager.getInstance(this).unregisterReceiver(colorReceiver) } catch (_: Exception) {}
        if (VideoLoopRemote.isMeasurementMuteEnabled(this)) {
            val appContext = applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                VideoLoopRemote.restaurarSilencio(appContext, TAG)
            }
        }
    }
}