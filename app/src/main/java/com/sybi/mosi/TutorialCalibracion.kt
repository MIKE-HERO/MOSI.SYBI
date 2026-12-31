package com.sybi.mosi

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Tutorial guiado ("coach-mark") de la pantalla de Calibración, para la
 * fleboenfermera. Al tocar "?" se oscurece la pantalla y se va resaltando un
 * control real a la vez, con una tarjeta que explica qué es y cómo verificar
 * la altura y el peso ANTES de calibrar.
 *
 * No depende de librerías externas: dibuja el velo + el "foco" recortado sobre
 * la propia Activity y usa los ids reales de activity_calibrate.xml. Para los
 * pasos de peso cambia de pestaña con performClick() como lo haría el usuario.
 */
object TutorialCalibracion {

    fun iniciar(activity: Activity) {
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        val overlay = CoachOverlay(activity)
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        overlay.comenzar()
    }

    /**
     * Cierra el tutorial si está abierto. La Activity anfitriona debe llamarlo
     * desde onBackPressed() para que el botón atrás lo cierre en vez de dejar
     * atrapado al usuario. Devuelve true si cerró algo.
     */
    fun manejarBack(activity: Activity): Boolean {
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return false
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (c is CoachOverlay) { c.cerrarPublico(); return true }
        }
        return false
    }

    private class Paso(
        val targetId: Int?,
        val titulo: String,
        val texto: String,
        val antes: (() -> Unit)? = null
    )

    private class CoachOverlay(private val activity: Activity) : FrameLayout(activity) {

        private val dens = resources.displayMetrics.density
        private fun dp(v: Float) = v * dens

        private val empezoEnAltura =
            activity.findViewById<View>(R.id.panelAltura)?.visibility == View.VISIBLE

        private val pasos: List<Paso> = mutableListOf(
            Paso(
                null, "Esta es tu pantalla de Calibración",
                "Aquí confirmas que la cabina mida bien la altura y el peso. Te muestro cada parte; al final sabrás revisar antes de calibrar."
            ),
            Paso(
                R.id.modeTabs, "Barra de selección",
                "Elige entre Calibrar altura o Calibrar peso. Empecemos por la altura.",
                { seleccionarAltura() }
            ),
            Paso(
                R.id.tabAltura, "Calibrar altura",
                "En esta sección confirmas las mediciones de altura.",
                { seleccionarAltura() }
            ),
            Paso(
                R.id.tvAlturaLectura, "Lectura actual",
                "Es lo que el sensor de altura mide en este momento.",
                { seleccionarAltura() }
            ),
            Paso(
                R.id.btnMedirAltura, "Medir Altura",
                "Coloca un objeto de altura conocida bajo el sensor y toca aquí para capturar la lectura."
            ),
            Paso(
                R.id.etValor, "Altura real",
                "Escribe la medida exacta del objeto patrón (ej. 170.0 cm) para compararla con la lectura."
            ),
            Paso(
                R.id.btnCalibrate, "Calibrar Altura",
                "Solo si la lectura NO coincide con la medida real, toca aquí para corregir. Si coincide, no calibres."
            ),
            Paso(
                R.id.tabPeso, "Calibrar peso",
                "Ahora el peso: toca esta pestaña para verificar la báscula.",
                { seleccionarPeso() }
            ),
            Paso(
                R.id.tvPesoLectura, "Lectura en vivo",
                "El peso que detecta la plataforma en tiempo real.",
                { seleccionarPeso() }
            ),
            Paso(
                R.id.btnPonerACero, "Ajustar a Cero",
                "Con la plataforma vacía, déjala en 0.0 kg antes de verificar."
            ),
            Paso(
                R.id.etPesoReal, "Peso real",
                "Escribe el valor exacto del peso patrón (ej. 50.0 kg)."
            ),
            Paso(
                R.id.btnCalibrarPeso, "Calibrar Peso",
                "Solo si el visor NO coincide con el peso real, toca aquí. Si coincide, no calibres."
            ),
            Paso(
                null, "¡Listo!",
                "Verifica altura y peso cada mañana. Calibra solo si algo no coincide; ante la duda, reporta a soporte.",
                { restaurar() }
            )
        ).apply {
            // Solo en la verificación diaria existe el botón de "Finalizar": si está
            // visible, se añade su paso justo antes del cierre "¡Listo!".
            if (activity.findViewById<View>(R.id.btnVerificacionCorrecta)?.visibility == View.VISIBLE) {
                add(
                    size - 1,
                    Paso(
                        R.id.btnVerificacionCorrecta, "Verificación del día",
                        "Si la altura y el peso leen bien y no hizo falta calibrar, toca aquí para registrar la verificación de hoy y abrir el servicio.",
                        { seleccionarPeso() }
                    )
                )
            }
        }

        private var idx = 0
        private var hole: RectF? = null
        private val holeRadius = dp(12f)
        private val holePad = dp(6f)

        private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC0A1A2F")
        }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.parseColor("#B3FFFFFF")
        }

        private val card: LinearLayout
        private val tvTitulo: TextView
        private val tvTexto: TextView
        private val tvContador: TextView
        private val tvSaltar: TextView
        private val btnSig: TextView

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            setWillNotDraw(false)
            isClickable = true
            isFocusableInTouchMode = true

            card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = context.getDrawable(R.drawable.bg_protocolo_card)
                setPadding(dp(20f).toInt(), dp(18f).toInt(), dp(20f).toInt(), dp(15f).toInt())
                elevation = dp(12f)
            }

            tvTitulo = TextView(activity).apply {
                textSize = 18f
                setTextColor(Color.parseColor("#0F3E82"))
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            card.addView(tvTitulo, lp(marginTop = 0f))

            tvTexto = TextView(activity).apply {
                textSize = 14f
                setTextColor(Color.parseColor("#2A3442"))
                setLineSpacing(0f, 1.2f)
            }
            card.addView(tvTexto, lp(marginTop = 8f))

            // Pie: Saltar · (espaciador) · contador · Siguiente
            val pie = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            tvSaltar = TextView(activity).apply {
                text = "Saltar"
                textSize = 13f
                setTextColor(Color.parseColor("#8A97A6"))
                setPadding(dp(4f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
                isClickable = true
                setOnClickListener { cerrar() }
            }
            pie.addView(tvSaltar)

            val espaciador = View(activity)
            pie.addView(espaciador, LinearLayout.LayoutParams(0, 1, 1f))

            tvContador = TextView(activity).apply {
                textSize = 12f
                setTextColor(Color.parseColor("#8A97A6"))
            }
            pie.addView(
                tvContador,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(14f).toInt() }
            )

            btnSig = TextView(activity).apply {
                text = "Siguiente"
                textSize = 15f
                setTextColor(Color.WHITE)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = context.getDrawable(R.drawable.bg_protocolo_btn)
                setPadding(dp(26f).toInt(), dp(11f).toInt(), dp(26f).toInt(), dp(11f).toInt())
                isClickable = true
                setOnClickListener { avanzar() }
            }
            pie.addView(btnSig)

            card.addView(pie, lp(marginTop = 18f))

            addView(
                card,
                LayoutParams(dp(360f).toInt(), LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
            )

        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            isFocusable = true
            isFocusableInTouchMode = true
            requestFocus()
        }

        /** Captura el botón atrás aunque el foco no esté en la capa. */
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) cerrar()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        fun cerrarPublico() = cerrar()

        private fun lp(marginTop: Float): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { this.topMargin = dp(marginTop).toInt() }

        fun comenzar() {
            idx = 0
            post { mostrar(0) }
        }

        private fun avanzar() {
            if (idx < pasos.size - 1) {
                idx++; mostrar(idx)
            } else cerrar()
        }

        private fun mostrar(i: Int) {
            val p = pasos[i]
            p.antes?.invoke()
            val retardo = if (p.antes != null) 80L else 0L
            postDelayed({
                tvTitulo.text = p.titulo
                tvTexto.text = p.texto
                tvContador.text = "${i + 1} / ${pasos.size}"
                val ultimo = i == pasos.size - 1
                btnSig.text = if (ultimo) "Entendido" else "Siguiente"
                tvSaltar.visibility = if (ultimo) View.GONE else View.VISIBLE
                hole = if (p.targetId != null) calcularFoco(p.targetId) else null
                invalidate()
                reubicarTarjeta()
            }, retardo)
        }

        private fun calcularFoco(targetId: Int): RectF? {
            val v = activity.findViewById<View>(targetId) ?: return null
            if (v.width == 0 || v.visibility != View.VISIBLE) return null
            val ov = IntArray(2); getLocationInWindow(ov)
            val t = IntArray(2); v.getLocationInWindow(t)
            val l = (t[0] - ov[0]).toFloat() - holePad
            val top = (t[1] - ov[1]).toFloat() - holePad
            return RectF(l, top, l + v.width + 2 * holePad, top + v.height + 2 * holePad)
        }

        private fun reubicarTarjeta() {
            val ow = width; val oh = height
            if (ow == 0 || oh == 0) { post { reubicarTarjeta() }; return }

            val cw = Math.min(dp(360f), ow - dp(48f)).toInt()
            card.measure(
                MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(oh, MeasureSpec.AT_MOST)
            )
            val ch = card.measuredHeight

            val left: Float
            val top: Float
            val h = hole
            if (h == null) {
                left = (ow - cw) / 2f
                top = (oh - ch) / 2f
            } else {
                left = clamp(h.centerX() - cw / 2f, dp(16f), ow - cw - dp(16f))
                top = if (h.centerY() < oh / 2f) h.bottom + dp(16f) else h.top - ch - dp(16f)
            }

            val params = card.layoutParams as LayoutParams
            params.width = cw
            params.leftMargin = clamp(left, dp(12f), (ow - cw - dp(12f))).toInt()
            params.topMargin = clamp(top, dp(12f), (oh - ch - dp(12f)).coerceAtLeast(dp(12f))).toInt()
            params.gravity = Gravity.TOP or Gravity.START
            card.layoutParams = params
        }

        private fun clamp(v: Float, min: Float, max: Float): Float =
            if (max < min) min else Math.max(min, Math.min(max, v))

        private fun seleccionarAltura() {
            if (activity.findViewById<View>(R.id.panelAltura)?.visibility != View.VISIBLE) {
                activity.findViewById<View>(R.id.tabAltura)?.performClick()
            }
        }

        private fun seleccionarPeso() {
            if (activity.findViewById<View>(R.id.panelPeso)?.visibility != View.VISIBLE) {
                activity.findViewById<View>(R.id.tabPeso)?.performClick()
            }
        }

        private fun restaurar() {
            if (empezoEnAltura) seleccionarAltura() else seleccionarPeso()
        }

        private fun cerrar() {
            restaurar()
            (parent as? ViewGroup)?.removeView(this)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
            hole?.let {
                canvas.drawRoundRect(it, holeRadius, holeRadius, clearPaint)
                canvas.drawRoundRect(it, holeRadius, holeRadius, ringPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_UP) {
                val h = hole
                if (h != null && h.contains(event.x, event.y)) avanzar()
            }
            return true
        }
    }
}
