package com.sybi.mosi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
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
import kotlin.math.abs

/** Token para cancelar solo la espera del ack sin tocar los demás callbacks del handler. */
private val TOKEN_ACK = Any()

/**
 * Calibración de altura (flujo de siempre) y de peso (flujo nuevo, 2026-12-08).
 *
 * El de peso cambió porque el anterior no podía arreglar el fallo reportado en campo:
 * mandaba un único comando de PENDIENTE (`0x2C` con el peso patrón) y nada más. Una
 * calibración de pendiente gira la recta alrededor del cero, así que con el cero desplazado
 * —plataforma rozando el chasis, o el equipo encendido con algo encima, que es cuando estas
 * placas hacen su cero— la desviación se mantiene por muchas veces que se repita. De ahí el
 * "ya se calibró y sigue marcando 10 kg de diferencia".
 *
 * Flujo nuevo, en dos pasos:
 *
 *  1. PONER A CERO. Se le manda a la placa el comando de peso con valor 0 y la plataforma
 *     vacía, que es como estas placas fijan su punto cero (antes era inalcanzable: la
 *     pantalla rechazaba cualquier valor <= 0). Después se mide 5 s y lo que la placa SIGA
 *     marcando se guarda como cero de software. Si el firmware aceptó el cero, eso sale ~0 y
 *     no estorba; si lo ignoró, la app lo descuenta a partir de ese momento.
 *
 *  2. CAPTURAR Y AJUSTAR. Se mide 5 s con el peso conocido encima, se enseña lo capturado y
 *     el técnico introduce cuánto hay que corregirle (±, en pasos de 100 g). Al finalizar se
 *     le manda ese valor validado a la placa como pendiente, se vuelve a medir para
 *     comprobar, y solo si la placa sigue sin dar el valor correcto se guarda un factor en la
 *     app. Es decir: la placa se arregla primero y la app absorbe únicamente el resto.
 *
 * Ver [PesoCalibracion] para cómo se aplica la corrección (en un único punto del código).
 */
class CalibrateActivity : BaseActivity() {

    companion object {
        private const val TAG = "CalibrateActivity"

        /** Duración de cada captura. Pedido explícito: 5 segundos. */
        private const val CAPTURA_MS = 5000L

        /** Se repite la petición de lectura a mitad de ventana por si la placa da un solo dato. */
        private const val REPETIR_LECTURA_MS = 2500L

        /** Espera máxima al ack de la placa antes de seguir sin él. */
        private const val ESPERA_ACK_MS = 6000L

        /** Diferencia por debajo de la cual se da por bueno que la placa obedeció la pendiente. */
        private const val TOLERANCIA_KG = 0.2

        /** Paso del ajuste ±, en décimas de kilo, y rango del peso editable (0 a 300 kg). */
        private const val PASO_DECIMAS = 1
        private const val MAX_PESO_DECIMAS = 3000
    }

    private enum class Paso { INICIO, CERO, CERO_LISTO, CAPTURA, AJUSTE, FINALIZANDO, HECHO }

    private data class Guion(
        val titulo: String,
        val texto: String,
        val boton: String,
        val habilitado: Boolean
    )

    // ── Vistas comunes ──
    private lateinit var sideBarLayout: View
    private lateinit var btnBack: View
    private lateinit var switchCalibracion: Switch
    private lateinit var tvTitle: TextView
    private lateinit var tvSubtitulo: TextView
    private lateinit var tvLabelAltura: TextView
    private lateinit var tvLabelPeso: TextView

    // ── Altura (flujo de siempre) ──
    private lateinit var panelAltura: LinearLayout
    private lateinit var tvInstrucciones: TextView
    private lateinit var tvLabelValor: TextView
    private lateinit var etValor: EditText
    private lateinit var btnCalibrate: Button

    // ── Peso (flujo nuevo) ──
    private lateinit var panelPeso: LinearLayout
    private lateinit var tvPesoEstado: TextView
    private lateinit var btnRestablecerPeso: Button
    private lateinit var tvPesoPasoTitulo: TextView
    private lateinit var tvPesoPasoTexto: TextView
    private lateinit var tvPesoLectura: TextView
    private lateinit var tvPesoLecturaPie: TextView
    private lateinit var btnPesoMenos: Button
    private lateinit var btnPesoMas: Button
    private lateinit var tvPesoResultado: TextView
    private lateinit var btnPesoPrincipal: Button

    /** true = Altura, false = Peso */
    private var modoAltura: Boolean = true
    private var calibrandoAltura = false
    private var colorTema: Int = Color.parseColor("#0F3E82")

    private val handler = Handler(Looper.getMainLooper())

    // ── Estado del flujo de peso ──
    private var paso = Paso.INICIO
    private val muestrasCrudas = mutableListOf<Double>()
    private var capturando = false
    private var alTerminarCaptura: ((Double?) -> Unit)? = null
    /**
     * Cero medido en el paso 1, TODAVÍA sin guardar. Nada se persiste hasta 'Finalizar': si el
     * técnico se arrepiente a mitad, o sale de la pantalla, la cabina se queda exactamente
     * como estaba. Null = no hay calibración en curso y vale el que ya estuviera guardado.
     */
    private var ceroPendiente: Double? = null
    private var pesoCapturado = 0.0
    /** Peso que el técnico está editando, en décimas de kilo. */
    private var pesoEditadoDecimas = 0
    /**
     * Mientras es false se ignora todo lo que mande la báscula. Al capturar se deja de
     * escuchar a propósito: si no, la placa sigue emitiendo y el número que el técnico está
     * editando se repinta solo cada pocas décimas, que es lo que hacía imposible editarlo.
     */
    private var escuchando = true
    private var ackEsperado: String? = null
    private var alLlegarAck: ((Boolean) -> Unit)? = null

    private val pesoEditado: Double get() = pesoEditadoDecimas / 10.0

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
                // Flujo de peso: el ack lo consume la máquina de estados.
                val esperado = ackEsperado
                if (esperado != null && tipo == esperado) {
                    ackEsperado = null
                    handler.removeCallbacksAndMessages(TOKEN_ACK)
                    val cb = alLlegarAck
                    alLlegarAck = null
                    cb?.invoke(status == "OK")
                    return@runOnUiThread
                }

                // Flujo de altura: comportamiento de siempre.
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

    /** Lecturas de la báscula: alimentan el visor en vivo y la ventana de captura. */
    private val pesoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra("type") != "PESO_CRUDO") return
            val crudo = intent.getDoubleExtra("weight_raw", Double.NaN)
            if (crudo.isNaN()) return
            runOnUiThread {
                if (!escuchando) return@runOnUiThread
                if (capturando) muestrasCrudas.add(crudo)
                pintarLecturaEnVivo(crudo)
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
        switchCalibracion = findViewById(R.id.switchCalibracion)
        tvTitle = findViewById(R.id.tvTitle)
        tvSubtitulo = findViewById(R.id.tvSubtitulo)
        tvLabelAltura = findViewById(R.id.tvLabelAltura)
        tvLabelPeso = findViewById(R.id.tvLabelPeso)

        panelAltura = findViewById(R.id.panelAltura)
        tvInstrucciones = findViewById(R.id.tvInstrucciones)
        tvLabelValor = findViewById(R.id.tvLabelValor)
        etValor = findViewById(R.id.etValor)
        btnCalibrate = findViewById(R.id.btnCalibrate)

        panelPeso = findViewById(R.id.panelPeso)
        tvPesoEstado = findViewById(R.id.tvPesoEstado)
        btnRestablecerPeso = findViewById(R.id.btnRestablecerPeso)
        tvPesoPasoTitulo = findViewById(R.id.tvPesoPasoTitulo)
        tvPesoPasoTexto = findViewById(R.id.tvPesoPasoTexto)
        tvPesoLectura = findViewById(R.id.tvPesoLectura)
        tvPesoLecturaPie = findViewById(R.id.tvPesoLecturaPie)
        btnPesoMenos = findViewById(R.id.btnPesoMenos)
        btnPesoMas = findViewById(R.id.btnPesoMas)
        tvPesoResultado = findViewById(R.id.tvPesoResultado)
        btnPesoPrincipal = findViewById(R.id.btnPesoPrincipal)

        LocalBroadcastManager.getInstance(this)
            .registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))

        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        aplicarColorTema(prefs.getString("BackgroundColor", "#0F3E82") ?: "#0F3E82")

        modoAltura = (intent.getStringExtra("modo_inicial") ?: "altura") == "altura"
        switchCalibracion.isChecked = !modoAltura
        actualizarUI()

        switchCalibracion.setOnCheckedChangeListener { _, isChecked ->
            if (calibrandoAltura || ocupadoEnPeso()) {
                // No dejar cambiar de modo a media calibración: el ack que llegue sería del
                // otro tipo y la pantalla acabaría describiendo algo que no pasó.
                switchCalibracion.isChecked = !isChecked
                Toast.makeText(this, "Espera a que termine la calibración en curso", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            modoAltura = !isChecked
            reiniciarFlujoPeso()
            actualizarUI()
        }

        btnBack.setOnClickListener { finish() }
        btnCalibrate.setOnClickListener { onCalibrarAlturaClicked() }
        btnPesoPrincipal.setOnClickListener { onBotonPesoClicked() }
        btnRestablecerPeso.setOnClickListener { onRestablecerClicked() }
        configurarBotonesAjuste()
    }

    override fun onResume() {
        super.onResume()
        val lbm = LocalBroadcastManager.getInstance(this)
        lbm.registerReceiver(calibResultReceiver, IntentFilter("CALIBRATION_RESULT"))
        lbm.registerReceiver(pesoReceiver, IntentFilter("DEVICE_DATA_RECEIVED"))
        if (!modoAltura) pedirLectura()
    }

    override fun onPause() {
        super.onPause()
        val lbm = LocalBroadcastManager.getInstance(this)
        try { lbm.unregisterReceiver(calibResultReceiver) } catch (_: Exception) { }
        try { lbm.unregisterReceiver(pesoReceiver) } catch (_: Exception) { }
        // Una calibración a medias no sobrevive a salir de la pantalla: sus callbacks pintan
        // sobre vistas que ya no se ven y el técnico no llegaría a leer el resultado.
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

    private fun actualizarUI() {
        if (modoAltura) {
            panelAltura.visibility = View.VISIBLE
            panelPeso.visibility = View.GONE
            tvSubtitulo.text = "Instrucciones"

            etValor.setText("")
            etValor.isEnabled = true
            btnCalibrate.isEnabled = true
            calibrandoAltura = false

            tvTitle.text = "Calibrar altura"
            tvInstrucciones.text =
                "1. Coloque un objeto de altura conocida (regla, cinta métrica o persona) bajo el sensor de altura.\n\n" +
                    "2. Espere a que la lectura se estabilice.\n\n" +
                    "3. Ingrese la altura real del objeto patrón en centímetros.\n\n" +
                    "4. Presione 'Calibrar altura' para finalizar."
            tvLabelValor.text = "Altura real del objeto patrón (cm)"
            etValor.hint = "Ej: 170.0"
            btnCalibrate.text = "Calibrar altura"

            tvLabelAltura.setTextColor(colorTema)
            tvLabelPeso.setTextColor(Color.parseColor("#888888"))
        } else {
            panelAltura.visibility = View.GONE
            panelPeso.visibility = View.VISIBLE
            tvTitle.text = "Calibrar báscula"
            tvSubtitulo.text = "Calibración en dos pasos"

            tvLabelPeso.setTextColor(colorTema)
            tvLabelAltura.setTextColor(Color.parseColor("#888888"))

            pintarPasoPeso()
            pedirLectura()
        }
        refrescarEstadoGuardado()
    }

    private fun refrescarEstadoGuardado() {
        tvPesoEstado.text = PesoCalibracion.resumen(this)
        btnRestablecerPeso.visibility =
            if (PesoCalibracion.hayCorreccion(this)) View.VISIBLE else View.GONE
    }

    /** El cero que manda ahora mismo: el de esta calibración si la hay, si no el guardado. */
    private fun ceroVigente(): Double = ceroPendiente ?: PesoCalibracion.cero(this)

    /**
     * Cómo se corrige una lectura según el punto del flujo: crudo mientras no hay un cero
     * fiable, con el cero pendiente durante la calibración, y con lo ya guardado al terminar.
     */
    private fun corregirSegunEstado(crudo: Double): Double = when (paso) {
        Paso.INICIO, Paso.CERO -> crudo
        Paso.HECHO -> PesoCalibracion.aplicar(this, crudo)
        else -> PesoCalibracion.corregir(crudo, ceroVigente(), 1.0)
    }

    private fun ocupadoEnPeso(): Boolean =
        paso == Paso.CERO || paso == Paso.CAPTURA || paso == Paso.FINALIZANDO

    // ============================================================
    // ALTURA (flujo de siempre)
    // ============================================================

    private fun onCalibrarAlturaClicked() {
        val valor = etValor.text.toString().trim().toDoubleOrNull()
        if (valor == null || valor <= 0.0) {
            Toast.makeText(this, "Ingrese una altura válida mayor a 0", Toast.LENGTH_SHORT).show()
            return
        }

        calibrandoAltura = true
        btnCalibrate.isEnabled = false
        etValor.isEnabled = false
        switchCalibracion.isEnabled = false

        Log.d(TAG, "📤 Enviando SEND_CALIBRATION_COMMAND: tipo=altura, valor=$valor")
        enviarComandoCalibracion("altura", valor)

        btnCalibrate.postDelayed({
            if (calibrandoAltura) {
                resetearEstadoAltura()
                Toast.makeText(this, "No se recibió respuesta del dispositivo", Toast.LENGTH_LONG).show()
            }
        }, 10000)
    }

    private fun resetearEstadoAltura() {
        calibrandoAltura = false
        btnCalibrate.isEnabled = true
        etValor.isEnabled = true
        switchCalibracion.isEnabled = true
    }

    // ============================================================
    // PESO — MÁQUINA DE ESTADOS
    // ============================================================

    private fun onBotonPesoClicked() {
        when (paso) {
            Paso.INICIO, Paso.HECHO -> ponerACero()
            Paso.CERO_LISTO -> capturarPeso()
            Paso.AJUSTE -> finalizar()
            else -> { /* en curso: el botón está deshabilitado */ }
        }
    }

    /** PASO 1 — cero por hardware y, lo que quede sin corregir, cero de software. */
    private fun ponerACero() {
        paso = Paso.CERO
        pesoEditadoDecimas = 0
        escuchando = true
        mostrarBotonesAjuste(false)
        pintarPasoPeso()

        Log.d(TAG, "📤 Cero: comando de peso con valor 0, plataforma vacía")
        esperarAck("cero") { aceptado ->
            Log.d(TAG, "Cero: la placa ${if (aceptado) "aceptó" else "no confirmó"} el comando")
            tvPesoPasoTexto.text = "Midiendo 5 segundos con la plataforma vacía. No la toques."
            capturar { mediana ->
                if (mediana == null) {
                    fallar("No llegó ninguna lectura de la báscula. Revisa el cable y el puerto serie.")
                    return@capturar
                }
                if (!PesoCalibracion.ceroValido(mediana)) {
                    fallar(
                        "La báscula marcó ${fmt(mediana)} kg con la plataforma vacía: está fuera de " +
                            "lo razonable. Revisa que nada roce la plataforma antes de calibrar."
                    )
                    return@capturar
                }
                ceroPendiente = mediana
                paso = Paso.CERO_LISTO
                pintarPasoPeso(
                    (if (abs(mediana) < 0.1)
                        "La báscula aceptó el cero: marcaba ${fmt(mediana)} kg vacía. "
                    else
                        "La báscula seguía marcando ${fmt(mediana)} kg vacía, así que lo descuenta " +
                            "la app. ") +
                        "Nada se ha guardado todavía: se guarda al finalizar."
                )
            }
        }
        enviarComandoCalibracion("cero", 0.0)
    }

    /** PASO 2a — capturar lo que marca con el peso conocido encima. */
    private fun capturarPeso() {
        paso = Paso.CAPTURA
        pintarPasoPeso()
        capturar { mediana ->
            if (mediana == null) {
                fallar("No llegó ninguna lectura de la báscula.")
                return@capturar
            }
            pesoCapturado = PesoCalibracion.corregir(mediana, ceroVigente(), 1.0)
            pesoEditadoDecimas = Math.round(pesoCapturado * 10).toInt()
            // Se deja de escuchar: a partir de aquí el número de pantalla es el que el
            // técnico edita, no el que manda la báscula.
            escuchando = false
            paso = Paso.AJUSTE
            mostrarBotonesAjuste(true)
            pintarAjuste()
            pintarPasoPeso()
        }
    }

    /** PASO 2b — mandar el valor validado a la placa y quedarse solo con lo que no corrija. */
    private fun finalizar() {
        val validado = pesoEditado
        if (validado <= 0.0) {
            Toast.makeText(this, "El peso tiene que ser mayor que 0", Toast.LENGTH_SHORT).show()
            return
        }

        // Sin tocar el peso capturado no hay pendiente que corregir, pero el cero del paso 1
        // sigue siendo parte de la calibración y es AQUI donde se guarda.
        if (abs(validado - pesoCapturado) < 0.05) {
            paso = Paso.HECHO
            mostrarBotonesAjuste(false)
            if (!guardarCeroDeEstaCalibracion()) return
            volverAEscuchar()
            pintarPasoPeso(
                "Guardado. No hizo falta corregir la pendiente: la báscula ya daba " +
                    "${fmt(pesoCapturado)} kg."
            )
            return
        }

        paso = Paso.FINALIZANDO
        mostrarBotonesAjuste(false)
        escuchando = true
        pintarPasoPeso()

        Log.d(TAG, "📤 Pendiente: mandando $validado kg a la placa")
        esperarAck("peso") { aceptado ->
            Log.d(TAG, "Pendiente: la placa ${if (aceptado) "aceptó" else "no confirmó"} el comando")
            tvPesoPasoTexto.text = "Comprobando. No quites el peso de la plataforma."
            capturar { mediana ->
                if (mediana == null) {
                    fallar("No se pudo comprobar: dejó de llegar la lectura.")
                    return@capturar
                }
                cerrarCalibracion(validado, mediana)
            }
        }
        enviarComandoCalibracion("peso", validado)
    }

    /**
     * Decide si hace falta corrección por software. Si la placa aceptó la pendiente, su lectura
     * ya coincide con lo validado y el factor se queda en 1.0.
     */
    private fun cerrarCalibracion(validado: Double, medianaCruda: Double) {
        val cero = ceroVigente()
        val corregido = PesoCalibracion.corregir(medianaCruda, cero, 1.0)
        paso = Paso.HECHO
        mostrarBotonesAjuste(false)

        // Primero el cero (reinicia el factor), después el factor: es el orden que deja la
        // calibración coherente, sin mezclar la pendiente de una pasada anterior.
        if (!guardarCeroDeEstaCalibracion()) return

        if (abs(corregido - validado) <= TOLERANCIA_KG) {
            pintarPasoPeso("Guardado. La báscula aceptó la calibración: ahora marca ${fmt(corregido)} kg.")
        } else {
            val factor = PesoCalibracion.factorPara(validado, medianaCruda, cero)
            if (factor != null && PesoCalibracion.guardarFactor(this, factor)) {
                pintarPasoPeso(
                    "Guardado. La báscula se quedó en ${fmt(corregido)} kg en vez de " +
                        "${fmt(validado)} kg, así que la diferencia la corrige la app."
                )
            } else {
                pintarPasoPeso(
                    "La báscula marcó ${fmt(corregido)} kg en vez de ${fmt(validado)} kg y la " +
                        "diferencia es demasiado grande para corregirla por software. Se guardó " +
                        "solo el cero. Revisa la mecánica de la plataforma y vuelve a empezar."
                )
            }
        }
        volverAEscuchar()
    }

    /**
     * Persiste el cero medido en el paso 1. Es el único sitio donde se escribe: hasta aquí
     * todo vivía en memoria y salir de la pantalla no dejaba rastro.
     */
    private fun guardarCeroDeEstaCalibracion(): Boolean {
        val cero = ceroVigente()
        if (!PesoCalibracion.guardarCero(this, cero)) {
            fallar("No se pudo guardar el cero (${fmt(cero)} kg). Vuelve a empezar la calibración.")
            return false
        }
        ceroPendiente = null
        return true
    }

    private fun volverAEscuchar() {
        escuchando = true
        refrescarEstadoGuardado()
        pedirLectura()
    }

    private fun onRestablecerClicked() {
        if (ocupadoEnPeso()) return
        PesoCalibracion.restablecer(this)
        reiniciarFlujoPeso()
        refrescarEstadoGuardado()
        pintarPasoPeso("Corrección borrada: se vuelve a usar el peso tal cual lo da la báscula.")
        Toast.makeText(this, "Corrección de peso restablecida", Toast.LENGTH_SHORT).show()
    }

    private fun fallar(motivo: String) {
        paso = Paso.INICIO
        ceroPendiente = null
        escuchando = true
        mostrarBotonesAjuste(false)
        pintarPasoPeso(motivo)
        Toast.makeText(this, motivo, Toast.LENGTH_LONG).show()
    }

    private fun reiniciarFlujoPeso() {
        cancelarTodo()
        paso = Paso.INICIO
        ceroPendiente = null
        pesoEditadoDecimas = 0
        pesoCapturado = 0.0
        escuchando = true
        mostrarBotonesAjuste(false)
    }

    // ============================================================
    // CAPTURA DE 5 SEGUNDOS
    // ============================================================

    private fun capturar(alTerminar: (Double?) -> Unit) {
        muestrasCrudas.clear()
        capturando = true
        alTerminarCaptura = alTerminar

        pedirLectura()
        handler.postDelayed({ if (capturando) pedirLectura() }, REPETIR_LECTURA_MS)

        handler.postDelayed({
            if (!capturando) return@postDelayed
            capturando = false
            val cb = alTerminarCaptura
            alTerminarCaptura = null
            val valor = mediana(muestrasCrudas)
            Log.d(TAG, "Captura terminada: ${muestrasCrudas.size} muestras, mediana=$valor")
            cb?.invoke(valor)
        }, CAPTURA_MS)
    }

    /**
     * Mediana y no promedio: una trama corrupta o un golpe en la plataforma desplaza el
     * promedio, y la mediana ni se entera.
     */
    private fun mediana(valores: List<Double>): Double? {
        if (valores.isEmpty()) return null
        val ordenados = valores.sorted()
        val n = ordenados.size
        return if (n % 2 == 1) ordenados[n / 2]
        else (ordenados[n / 2 - 1] + ordenados[n / 2]) / 2.0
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

    /** Espera el ack de la placa; si no llega en [ESPERA_ACK_MS], sigue igualmente. */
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
        capturando = false
        alTerminarCaptura = null
        ackEsperado = null
        alLlegarAck = null
        handler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(TOKEN_ACK)
        // Cualquier calibración a medias se descarta entera: como nada se guardó hasta
        // 'Finalizar', volver atrás deja la cabina exactamente como estaba.
        if (paso != Paso.INICIO && paso != Paso.HECHO) {
            paso = Paso.INICIO
            ceroPendiente = null
            escuchando = true
            mostrarBotonesAjuste(false)
        }
    }

    // ============================================================
    // AJUSTE ±
    // ============================================================

    private fun configurarBotonesAjuste() {
        repetirAlMantener(btnPesoMenos) { cambiarPeso(-PASO_DECIMAS) }
        repetirAlMantener(btnPesoMas) { cambiarPeso(PASO_DECIMAS) }
    }

    /**
     * Mantener pulsado repite y acelera. Sin esto, corregir 10 kg son 100 toques y el técnico
     * acabaría no usando el ajuste fino, que es justo para lo que está.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun repetirAlMantener(boton: View, accion: () -> Unit) {
        var intervalo = 260L
        val repetidor = object : Runnable {
            override fun run() {
                accion()
                intervalo = (intervalo * 3 / 4).coerceAtLeast(40L)
                handler.postDelayed(this, intervalo)
            }
        }
        boton.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (paso != Paso.AJUSTE) return@setOnTouchListener true
                    v.isPressed = true
                    intervalo = 260L
                    accion()
                    handler.postDelayed(repetidor, 420L)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    handler.removeCallbacks(repetidor)
                }
            }
            true
        }
    }

    private fun cambiarPeso(delta: Int) {
        if (paso != Paso.AJUSTE) return
        pesoEditadoDecimas = (pesoEditadoDecimas + delta).coerceIn(0, MAX_PESO_DECIMAS)
        pintarAjuste()
    }

    private fun mostrarBotonesAjuste(visibles: Boolean) {
        val v = if (visibles) View.VISIBLE else View.GONE
        btnPesoMenos.visibility = v
        btnPesoMas.visibility = v
        if (!visibles) tvPesoResultado.text = ""
    }

    /** El número grande ES el valor editable: no hay un segundo número que confunda. */
    private fun pintarAjuste() {
        tvPesoLectura.text = "${fmt(pesoEditado)} kg"
        tvPesoLecturaPie.text = "La báscula capturó ${fmt(pesoCapturado)} kg"
        val diferencia = pesoEditado - pesoCapturado
        tvPesoResultado.text =
            if (abs(diferencia) < 0.05) "Sin corregir"
            else "Corrección: " + String.format(Locale.US, "%+.1f", diferencia) + " kg"
    }

    // ============================================================
    // PINTADO
    // ============================================================

    private fun pintarLecturaEnVivo(crudo: Double) {
        if (modoAltura || paso == Paso.AJUSTE) return
        val mostrar = corregirSegunEstado(crudo)
        tvPesoLectura.text = "${fmt(mostrar)} kg"
        tvPesoLecturaPie.text =
            if (abs(mostrar - crudo) >= 0.05) "La báscula manda ${fmt(crudo)} kg" else ""
    }

    private fun pintarPasoPeso(mensaje: String? = null) {
        val guion = when (paso) {
            Paso.INICIO -> Guion(
                "Paso 1 de 2 — Poner a cero",
                "Retira todo de la plataforma y comprueba que nada la roce. Después pulsa " +
                    "'Poner a cero': se le manda el cero a la báscula y se mide 5 segundos.",
                "Poner a cero", true
            )
            Paso.CERO -> Guion(
                "Paso 1 de 2 — Poniendo a cero",
                "Mandando el cero a la báscula…",
                "Poniendo a cero…", false
            )
            Paso.CERO_LISTO -> Guion(
                "Paso 2 de 2 — Capturar",
                "Coloca el peso conocido sobre la plataforma (o súbete tú) y pulsa 'Capturar " +
                    "peso'. Se mide 5 segundos sin moverse.",
                "Capturar peso", true
            )
            Paso.CAPTURA -> Guion(
                "Paso 2 de 2 — Capturando",
                "Midiendo 5 segundos. No te muevas y no toques la plataforma.",
                "Capturando…", false
            )
            Paso.AJUSTE -> Guion(
                "Paso 2 de 2 — Ajustar y finalizar",
                "La báscula ya no se está leyendo: el número de arriba es el que estás editando. " +
                    "Ajústalo con − y + hasta el peso real y pulsa 'Finalizar' para guardar. " +
                    "Deja el peso sobre la plataforma: se comprueba al guardar.",
                "Finalizar", true
            )
            Paso.FINALIZANDO -> Guion(
                "Guardando",
                "Mandando el peso validado a la báscula…",
                "Guardando…", false
            )
            Paso.HECHO -> Guion(
                "Calibración terminada",
                "Listo. Puedes volver a empezar si quieres comprobarla.",
                "Volver a calibrar", true
            )
        }

        tvPesoPasoTitulo.text = guion.titulo
        tvPesoPasoTexto.text = mensaje ?: guion.texto
        btnPesoPrincipal.text = guion.boton
        btnPesoPrincipal.isEnabled = guion.habilitado
        switchCalibracion.isEnabled = !ocupadoEnPeso()
        btnRestablecerPeso.isEnabled = !ocupadoEnPeso()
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
            btnPesoPrincipal.backgroundTintList = tinte
            btnPesoMenos.backgroundTintList = tinte
            btnPesoMas.backgroundTintList = tinte
            tvPesoPasoTitulo.setTextColor(colorTema)
            switchCalibracion.thumbTintList = tinte
            switchCalibracion.trackTintList = tinte

            if (modoAltura) {
                tvLabelAltura.setTextColor(colorTema)
                tvLabelPeso.setTextColor(Color.parseColor("#888888"))
            } else {
                tvLabelPeso.setTextColor(colorTema)
                tvLabelAltura.setTextColor(Color.parseColor("#888888"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error aplicando color: ${e.message}")
        }
    }
}
