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
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.util.Locale
import kotlin.math.abs

/**
 * Comprobación de la báscula: lo que de verdad da garantía, porque calibrar no la da.
 *
 * Una calibración de dos puntos define una recta y poco más. Repetirla no demuestra que la
 * báscula mida bien; comprobarla en puntos DISTINTOS de esa recta, sí. Tres pruebas, en este
 * orden, y cada una caza un fallo que las otras no ven:
 *
 *  1. **Peso de comprobación**, en el centro y distinto del usado para calibrar. Valida la
 *     pendiente. Si se usa el mismo peso con el que se calibró, la pantalla lo avisa: eso no
 *     demuestra nada por construcción.
 *  2. **Esquinas**: el mismo peso en las cuatro posiciones del plato. Caza plato torcido, pata
 *     corta o roce con el chasis — cosas que ninguna calibración arregla y que hacen que el
 *     peso dependa de dónde se pare la persona.
 *  3. **Vuelta a cero** tras retirar la carga, al final a propósito: así mide el creep real
 *     después de haber estado cargada, no el de una plataforma en reposo.
 *
 * Los criterios están en [ComprobacionBascula], con pruebas unitarias.
 */
class ComprobarBasculaActivity : BaseActivity() {

    companion object {
        private const val TAG = "ComprobarBascula"
        private const val PASO_DECIMAS = 1
        private const val MAX_PESO_DECIMAS = 3000
        private const val POSICIONES = 4

        private val NOMBRE_POSICION = listOf(
            "adelante-izquierda",
            "adelante-derecha",
            "atrás-derecha",
            "atrás-izquierda"
        )
    }

    private enum class Paso {
        INICIO,
        MIDIENDO_CENTRO,
        VALOR_REAL,
        ESQUINA,
        MIDIENDO_ESQUINA,
        PEDIR_CERO,
        MIDIENDO_CERO,
        RESUMEN
    }

    private data class Guion(
        val titulo: String,
        val texto: String,
        val boton: String,
        val habilitado: Boolean,
        val secundario: String? = null
    )

    private lateinit var sideBarLayout: View
    private lateinit var btnBack: View
    private lateinit var tvCalibracionVigente: TextView
    private lateinit var tvPasoTitulo: TextView
    private lateinit var tvPasoTexto: TextView
    private lateinit var tvLectura: TextView
    private lateinit var tvLecturaPie: TextView
    private lateinit var tvResumen: TextView
    private lateinit var btnPrincipal: Button
    private lateinit var btnSecundario: Button
    private lateinit var btnMenos: Button
    private lateinit var btnMas: Button

    private var colorTema: Int = Color.parseColor("#0F3E82")
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var captura: CapturaBascula

    private var paso = Paso.INICIO
    private var medidoCentro = 0.0
    private var realDecimas = 0
    private var indicePosicion = 0
    private val lecturasPosicion = mutableListOf<Double>()

    private var resultadoPeso: ComprobacionBascula.ResultadoPeso? = null
    private var resultadoEsquinas: ComprobacionBascula.ResultadoEsquinas? = null
    private var resultadoCero: ComprobacionBascula.ResultadoCero? = null

    private val pesoReal: Double get() = realDecimas / 10.0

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
        setContentView(R.layout.activity_comprobar_bascula)

        sideBarLayout = findViewById(R.id.themeAccentBar)
        btnBack = findViewById(R.id.btnBackComprobar)
        tvCalibracionVigente = findViewById(R.id.tvCalibracionVigente)
        tvPasoTitulo = findViewById(R.id.tvPasoTitulo)
        tvPasoTexto = findViewById(R.id.tvPasoTexto)
        tvLectura = findViewById(R.id.tvLectura)
        tvLecturaPie = findViewById(R.id.tvLecturaPie)
        tvResumen = findViewById(R.id.tvResumen)
        btnPrincipal = findViewById(R.id.btnPrincipal)
        btnSecundario = findViewById(R.id.btnSecundario)
        btnMenos = findViewById(R.id.btnMenos)
        btnMas = findViewById(R.id.btnMas)

        captura = CapturaBascula(this) { crudo -> pintarLecturaEnVivo(crudo) }

        LocalBroadcastManager.getInstance(this)
            .registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))

        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        aplicarColorTema(prefs.getString("BackgroundColor", "#0F3E82") ?: "#0F3E82")

        btnBack.setOnClickListener { finish() }
        btnPrincipal.setOnClickListener { onPrincipal() }
        btnSecundario.setOnClickListener { onSecundario() }
        repetirAlMantener(btnMenos) { cambiarReal(-PASO_DECIMAS) }
        repetirAlMantener(btnMas) { cambiarReal(PASO_DECIMAS) }

        tvCalibracionVigente.text = "Calibración vigente: " + PesoCalibracion.resumen(this)
        pintarPaso()
    }

    override fun onResume() {
        super.onResume()
        captura.registrar()
        captura.escuchando = true
        captura.pedirLectura()
    }

    override fun onPause() {
        super.onPause()
        captura.liberar()
        handler.removeCallbacksAndMessages(null)
        // Una comprobación a medias no vale: sus pasos se miden seguidos a propósito.
        if (paso != Paso.INICIO && paso != Paso.RESUMEN) reiniciar()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(colorReceiver)
        } catch (_: Exception) { }
    }

    // ============================================================
    // FLUJO
    // ============================================================

    private fun onPrincipal() {
        when (paso) {
            Paso.INICIO, Paso.RESUMEN -> empezar()
            Paso.VALOR_REAL -> confirmarValorReal()
            Paso.ESQUINA -> medirPosicion()
            Paso.PEDIR_CERO -> medirCero()
            else -> { /* midiendo: el botón está deshabilitado */ }
        }
    }

    private fun onSecundario() {
        // Única acción secundaria: saltarse las esquinas cuando no hay tiempo o no hay un peso
        // cómodo de mover. Se salta entera, no a medias: una dispersión con dos posiciones no
        // dice nada.
        if (paso == Paso.ESQUINA) {
            resultadoEsquinas = null
            lecturasPosicion.clear()
            pedirCero()
        }
    }

    private fun empezar() {
        reiniciar()
        paso = Paso.MIDIENDO_CENTRO
        pintarPaso()
        captura.escuchando = true
        captura.capturar { mediana ->
            if (mediana == null) {
                fallar("No llegó ninguna lectura de la báscula.")
                return@capturar
            }
            medidoCentro = PesoCalibracion.aplicar(this, mediana)
            realDecimas = Math.round(medidoCentro * 10).toInt()
            // Se congela: el número pasa a ser el que el técnico edita.
            captura.escuchando = false
            paso = Paso.VALOR_REAL
            mostrarAjuste(true)
            pintarAjuste()
            pintarPaso()
        }
    }

    private fun confirmarValorReal() {
        if (pesoReal <= 0.0) {
            Toast.makeText(this, "El peso real tiene que ser mayor que 0", Toast.LENGTH_SHORT).show()
            return
        }
        resultadoPeso = ComprobacionBascula.evaluarPeso(medidoCentro, pesoReal)
        Log.i(TAG, "Comprobación de peso: medido=$medidoCentro real=$pesoReal -> ${resultadoPeso?.veredicto}")

        mostrarAjuste(false)
        captura.escuchando = true
        indicePosicion = 0
        lecturasPosicion.clear()
        paso = Paso.ESQUINA
        pintarPaso()
    }

    private fun medirPosicion() {
        paso = Paso.MIDIENDO_ESQUINA
        pintarPaso()
        captura.capturar { mediana ->
            if (mediana == null) {
                fallar("No llegó ninguna lectura de la báscula.")
                return@capturar
            }
            lecturasPosicion.add(PesoCalibracion.aplicar(this, mediana))
            indicePosicion++
            if (indicePosicion >= POSICIONES) {
                resultadoEsquinas = ComprobacionBascula.evaluarEsquinas(lecturasPosicion.toList())
                Log.i(TAG, "Comprobación de esquinas: $lecturasPosicion -> ${resultadoEsquinas?.veredicto}")
                pedirCero()
            } else {
                paso = Paso.ESQUINA
                pintarPaso()
            }
        }
    }

    private fun pedirCero() {
        paso = Paso.PEDIR_CERO
        pintarPaso()
    }

    private fun medirCero() {
        paso = Paso.MIDIENDO_CERO
        pintarPaso()
        captura.capturar { mediana ->
            if (mediana == null) {
                fallar("No llegó ninguna lectura de la báscula.")
                return@capturar
            }
            resultadoCero = ComprobacionBascula.evaluarCero(PesoCalibracion.aplicar(this, mediana))
            Log.i(TAG, "Comprobación de cero: ${resultadoCero?.residualKg} -> ${resultadoCero?.veredicto}")
            paso = Paso.RESUMEN
            pintarResumen()
            pintarPaso()
        }
    }

    private fun fallar(motivo: String) {
        reiniciar()
        pintarPaso(motivo)
        Toast.makeText(this, motivo, Toast.LENGTH_LONG).show()
    }

    private fun reiniciar() {
        captura.cancelar()
        captura.escuchando = true
        paso = Paso.INICIO
        medidoCentro = 0.0
        realDecimas = 0
        indicePosicion = 0
        lecturasPosicion.clear()
        resultadoPeso = null
        resultadoEsquinas = null
        resultadoCero = null
        mostrarAjuste(false)
        tvResumen.visibility = View.GONE
    }

    // ============================================================
    // AJUSTE DEL VALOR REAL
    // ============================================================

    private fun cambiarReal(delta: Int) {
        if (paso != Paso.VALOR_REAL) return
        realDecimas = (realDecimas + delta).coerceIn(0, MAX_PESO_DECIMAS)
        pintarAjuste()
    }

    private fun mostrarAjuste(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        btnMenos.visibility = v
        btnMas.visibility = v
    }

    private fun pintarAjuste() {
        tvLectura.text = "${fmt(pesoReal)} kg"
        tvLecturaPie.text = "La báscula midió ${fmt(medidoCentro)} kg"
    }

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
                    if (paso != Paso.VALOR_REAL) return@setOnTouchListener true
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

    // ============================================================
    // PINTADO
    // ============================================================

    private fun pintarLecturaEnVivo(crudo: Double) {
        if (paso == Paso.VALOR_REAL) return
        val mostrar = PesoCalibracion.aplicar(this, crudo)
        tvLectura.text = "${fmt(mostrar)} kg"
        tvLecturaPie.text =
            if (abs(mostrar - crudo) >= 0.05) "La báscula manda ${fmt(crudo)} kg" else ""
    }

    private fun pintarPaso(mensaje: String? = null) {
        val posicion = NOMBRE_POSICION.getOrElse(indicePosicion) { "" }
        val guion = when (paso) {
            Paso.INICIO -> Guion(
                "Comprobar la báscula",
                "Necesitas un peso conocido, y conviene que NO sea el mismo con el que se " +
                    "calibró: comprobar en el punto de calibración no demuestra nada. Colócalo " +
                    "en el centro de la plataforma y pulsa 'Empezar'.",
                "Empezar comprobación", true
            )
            Paso.MIDIENDO_CENTRO -> Guion(
                "1 de 3 — Peso de comprobación",
                "Midiendo 5 segundos. No toques la plataforma.",
                "Midiendo…", false
            )
            Paso.VALOR_REAL -> Guion(
                "1 de 3 — ¿Cuánto pesa de verdad?",
                "La báscula ya no se está leyendo. Ajusta con − y + hasta el peso real del " +
                    "objeto que pusiste y pulsa 'Confirmar'.",
                "Confirmar", true
            )
            Paso.ESQUINA -> Guion(
                "2 de 3 — Esquinas (${indicePosicion + 1} de $POSICIONES)",
                "Mueve el MISMO peso a la posición $posicion de la plataforma y pulsa 'Medir'. " +
                    "Esto busca plato torcido o roce: fallos que ninguna calibración arregla.",
                "Medir posición ${indicePosicion + 1}", true,
                secundario = if (indicePosicion == 0) "Omitir la prueba de esquinas" else null
            )
            Paso.MIDIENDO_ESQUINA -> Guion(
                "2 de 3 — Esquinas (${indicePosicion + 1} de $POSICIONES)",
                "Midiendo 5 segundos. No toques la plataforma.",
                "Midiendo…", false
            )
            Paso.PEDIR_CERO -> Guion(
                "3 de 3 — Vuelta a cero",
                "Retira todo de la plataforma y pulsa 'Medir cero'. Se hace al final a " +
                    "propósito: así se ve si la báscula vuelve a cero DESPUÉS de haber estado " +
                    "cargada, que es cuando aparecen el creep y los roces.",
                "Medir cero", true
            )
            Paso.MIDIENDO_CERO -> Guion(
                "3 de 3 — Vuelta a cero",
                "Midiendo 5 segundos con la plataforma vacía.",
                "Midiendo…", false
            )
            Paso.RESUMEN -> Guion(
                "Comprobación terminada",
                "Resultado abajo. Nada de esto cambia la calibración: solo la mide.",
                "Volver a comprobar", true
            )
        }

        tvPasoTitulo.text = guion.titulo
        tvPasoTexto.text = mensaje ?: guion.texto
        btnPrincipal.text = guion.boton
        btnPrincipal.isEnabled = guion.habilitado
        if (guion.secundario != null) {
            btnSecundario.text = guion.secundario
            btnSecundario.visibility = View.VISIBLE
        } else {
            btnSecundario.visibility = View.GONE
        }
    }

    private fun pintarResumen() {
        val lineas = mutableListOf<String>()
        val veredictos = mutableListOf<ComprobacionBascula.Veredicto>()

        resultadoPeso?.let { r ->
            veredictos.add(r.veredicto)
            lineas.add(
                "${icono(r.veredicto)}  Peso: midió ${fmt(r.medidoKg)} kg para ${fmt(r.realKg)} kg " +
                    "reales — error " + String.format(Locale.US, "%+.2f kg (%+.1f %%)", r.errorKg, r.errorPct) +
                    ", tolerancia ±${fmt(r.toleranciaKg)} kg"
            )
            if (ComprobacionBascula.esMismoPuntoQueCalibracion(r.realKg, PesoCalibracion.pesoPatron(this))) {
                lineas.add(
                    "⚠️  Has comprobado con un peso casi igual al de la calibración " +
                        "(${fmt(PesoCalibracion.pesoPatron(this))} kg). Eso no dice nada sobre la " +
                        "pendiente: repítelo con un peso bastante distinto."
                )
            }
        }

        val esquinas = resultadoEsquinas
        if (esquinas != null) {
            veredictos.add(esquinas.veredicto)
            lineas.add(
                "${icono(esquinas.veredicto)}  Esquinas: " +
                    esquinas.lecturas.joinToString(" / ") { fmt(it) } +
                    " kg — dispersión ${fmt(esquinas.dispersionKg)} kg, tolerancia " +
                    "${fmt(ComprobacionBascula.TOLERANCIA_ESQUINAS_KG)} kg"
            )
            if (esquinas.veredicto != ComprobacionBascula.Veredicto.BIEN) {
                lineas.add(
                    "    El peso depende de dónde se apoye. Eso es mecánico — plato torcido, " +
                        "pata corta o algo rozando — y recalibrar no lo arregla."
                )
            }
        } else {
            lineas.add("—  Esquinas: omitidas")
        }

        resultadoCero?.let { r ->
            veredictos.add(r.veredicto)
            lineas.add(
                "${icono(r.veredicto)}  Vuelta a cero: ${fmt(r.residualKg)} kg con la plataforma " +
                    "vacía, tolerancia ±${fmt(ComprobacionBascula.TOLERANCIA_CERO_KG)} kg"
            )
        }

        val global = ComprobacionBascula.peor(veredictos)
        lineas.add("")
        lineas.add(
            when (global) {
                ComprobacionBascula.Veredicto.BIEN -> "✅  La báscula pasa la comprobación."
                ComprobacionBascula.Veredicto.LIMITE -> "⚠️  Pasa justo. Conviene vigilarla y repetir en unos días."
                ComprobacionBascula.Veredicto.MAL -> "❌  No pasa. Revisa la mecánica y vuelve a calibrar."
            }
        )

        tvResumen.text = lineas.joinToString("\n")
        tvResumen.visibility = View.VISIBLE
        Log.i(TAG, "Resultado de la comprobación: $global")
    }

    private fun icono(v: ComprobacionBascula.Veredicto) = when (v) {
        ComprobacionBascula.Veredicto.BIEN -> "✅"
        ComprobacionBascula.Veredicto.LIMITE -> "⚠️"
        ComprobacionBascula.Veredicto.MAL -> "❌"
    }

    private fun fmt(v: Double) = String.format(Locale.US, "%.1f", v)

    private fun aplicarColorTema(hexColor: String) {
        try {
            colorTema = Color.parseColor(hexColor)
            sideBarLayout.setBackgroundColor(colorTema)
            val tinte = ColorStateList.valueOf(colorTema)
            btnPrincipal.backgroundTintList = tinte
            btnMenos.backgroundTintList = tinte
            btnMas.backgroundTintList = tinte
            tvPasoTitulo.setTextColor(colorTema)
            btnSecundario.setTextColor(colorTema)
        } catch (e: Exception) {
            Log.e(TAG, "Error aplicando color: ${e.message}")
        }
    }
}
