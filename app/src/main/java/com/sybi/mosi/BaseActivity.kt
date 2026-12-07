package com.sybi.mosi

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.localbroadcastmanager.content.LocalBroadcastManager

open class BaseActivity : AppCompatActivity() {

    // El teclado ya no se oculta por inactividad: se queda fijo hasta que se toca fuera de los
    // campos de texto o el botón "Ocultar teclado" que aparece junto a él.
    private val keyboardHelper by lazy { KeyboardDismissHelper(window) { hideKeyboardAndClearFocus() } }

    // ── Modo multicolor (ciclo del color de marca) ─────────────────────────────────────
    // Solo MainActivity sobrescribe debeAnimarMulticolor() a true para ciclar el modo multicolor.
    // Las demás pantallas mantienen únicamente el color de tema configurado (BackgroundColor).
    private val multicolorHandler = Handler(Looper.getMainLooper())
    private var multicolorRunnable: Runnable? = null
    private var multicolorAnimator: ValueAnimator? = null
    private var multicolorColors: List<Int> = emptyList()
    private var multicolorIndex = 0
    private var multicolorColorVivo: Int = Color.parseColor("#0F3E82")
    private var multicolorSettingsReceiver: BroadcastReceiver? = null

    /** La pantalla de inicio la sobrescribe a true para ser la única que cicla (animado). */
    protected open fun debeAnimarMulticolor(): Boolean = false

    /** Sobrescribible por MainActivity para actualizar la UI cuando cambia el color del ciclo. */
    protected open fun onMulticolorColorChanged(colorInt: Int) {}

    companion object {
        private const val MULTICOLOR_INTERVAL_MS = 30_000L // 2.5 minutos entre cada cambio
        private const val MULTICOLOR_TRANSITION_MS = 3000L  // duración de la transición suave
        private const val PREF_MULTICOLOR_INDEX = "MulticolorCurrentIndex"
        private const val PREF_MULTICOLOR_VIVO = "MulticolorColorVivo"

        /** Interruptor "Navegación" de Ajustes. false = botones de Android ocultos. */
        const val PREF_NAVEGACION_VISIBLE = "SystemNavigationVisible"
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.sybi.mosi.helpers.LocaleHelper.applyLanguage(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        preventInitialFocus()
    }

    override fun onResume() {
        super.onResume()
        preventInitialFocus()
        keyboardHelper.attach()
        registrarReceptorAjustesMulticolor()
        iniciarCicloMulticolorSiAplica()
        registrarReceptorNavegacion()
        aplicarModoNavegacion()
    }

    /**
     * Una pantalla puede devolver true para conservar el botón ATRÁS aunque
     * el quiosco esté bloqueado. Lo usa Ajustes: si ahí también se tragara la
     * tecla, un técnico podría quedarse sin salida.
     */
    protected open fun permiteBotonAtras(): Boolean = false

    /**
     * ATRÁS queda inactivo mientras el interruptor "Navegación" esté apagado.
     *
     * Lock Task desactiva INICIO y RECIENTES, pero no ATRÁS: Android lo deja
     * vivo porque navegar hacia atrás no saca al usuario de la tarea
     * bloqueada. Para que los tres se comporten igual -- "como si no
     * existieran" -- la tecla se traga aquí.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !permiteBotonAtras()) {
            val visible = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
                .getBoolean(PREF_NAVEGACION_VISIBLE, false)
            if (!visible) {
                android.util.Log.d("ModoQuiosco", "ATRÁS ignorado en ${javaClass.simpleName}: quiosco bloqueado")
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        super.onPause()
        keyboardHelper.detach()
        if (debeAnimarMulticolor()) guardarColorVivo(multicolorColorVivo)
        detenerCicloMulticolor()
        desregistrarReceptorAjustesMulticolor()
        desregistrarReceptorNavegacion()
    }

    private var navigationReceiver: BroadcastReceiver? = null

    private fun registrarReceptorNavegacion() {
        if (navigationReceiver != null) return
        navigationReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                aplicarModoNavegacion()
            }
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(
            navigationReceiver!!,
            IntentFilter("ACTION_UPDATE_NAVIGATION")
        )
    }

    private fun desregistrarReceptorNavegacion() {
        navigationReceiver?.let {
            try { LocalBroadcastManager.getInstance(this).unregisterReceiver(it) } catch (_: Exception) {}
        }
        navigationReceiver = null
    }

    /**
     * Aplica el interruptor "Navegación" de Ajustes a ESTA pantalla.
     *
     * Antes esto ponía SYSTEM_UI_FLAG_VISIBLE siempre, sin leer la
     * preferencia: el interruptor dependía por completo de que la ROM
     * respetara las claves `settings put system ...` que manda
     * SettingsActivity, y en el RK3288 varias de esas claves no existen. El
     * resultado era un botón que se pintaba en "OFF" y dejaba los tres
     * botones de Android a la vista.
     *
     * Con IMMERSIVE_STICKY los botones desaparecen sin root. Un deslizamiento
     * desde el borde los asoma unos segundos y se vuelven a ir solos; para
     * que no asomen siquiera hace falta la opción del sistema
     * (`policy_control`), que es lo que aplica SettingsActivity.
     */
    protected fun aplicarModoNavegacion() {
        val visible = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_NAVEGACION_VISIBLE, false)
        // Esconder no es desactivar: los flags de abajo quitan los botones de
        // la vista, y ModoQuiosco es lo que de verdad los deja inertes.
        ModoQuiosco.aplicar(this, visible)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (visible) {
            View.SYSTEM_UI_FLAG_VISIBLE
        } else {
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            aplicarModoNavegacion()
        }
    }

    // ── Implementación del ciclo multicolor ─────────────────────────────────────────────

    private fun registrarReceptorAjustesMulticolor() {
        if (multicolorSettingsReceiver != null) return
        multicolorSettingsReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                detenerCicloMulticolor()
                iniciarCicloMulticolorSiAplica()
            }
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(
            multicolorSettingsReceiver!!,
            IntentFilter("ACTION_UPDATE_MULTICOLOR")
        )
    }

    private fun desregistrarReceptorAjustesMulticolor() {
        multicolorSettingsReceiver?.let {
            try { LocalBroadcastManager.getInstance(this).unregisterReceiver(it) } catch (_: Exception) {}
        }
        multicolorSettingsReceiver = null
    }

    private fun iniciarCicloMulticolorSiAplica() {
        if (!debeAnimarMulticolor()) return

        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("MulticolorEnabled", false)) {
            detenerCicloMulticolor()
            return
        }

        val guardados = prefs.getString("MulticolorColors", null)
        multicolorColors = guardados?.split(",")?.mapNotNull { hex ->
            runCatching { Color.parseColor(hex) }.getOrNull()
        } ?: emptyList()
        if (multicolorColors.size < 2) return

        multicolorIndex = prefs.getInt(PREF_MULTICOLOR_INDEX, 0).coerceIn(0, multicolorColors.size - 1)
        multicolorColorVivo = multicolorColors[multicolorIndex]

        onMulticolorColorChanged(multicolorColorVivo)
        programarSiguienteCambioMulticolor()
    }

    private fun programarSiguienteCambioMulticolor() {
        val runnable = Runnable { avanzarCicloMulticolor() }
        multicolorRunnable = runnable
        multicolorHandler.postDelayed(runnable, MULTICOLOR_INTERVAL_MS)
    }

    private fun avanzarCicloMulticolor() {
        if (multicolorColors.size < 2) return
        multicolorIndex = (multicolorIndex + 1) % multicolorColors.size
        val destino = multicolorColors[multicolorIndex]
        val origen = multicolorColorVivo

        getSharedPreferences("AppPrefs", Context.MODE_PRIVATE).edit()
            .putInt(PREF_MULTICOLOR_INDEX, multicolorIndex).apply()

        multicolorAnimator?.cancel()
        multicolorAnimator = ValueAnimator.ofObject(ArgbEvaluator(), origen, destino).apply {
            duration = MULTICOLOR_TRANSITION_MS
            addUpdateListener { anim ->
                multicolorColorVivo = anim.animatedValue as Int
                onMulticolorColorChanged(multicolorColorVivo)
            }
            start()
        }
        programarSiguienteCambioMulticolor()
    }

    private fun guardarColorVivo(color: Int) {
        val hex = String.format("#%06X", 0xFFFFFF and color)
        getSharedPreferences("AppPrefs", Context.MODE_PRIVATE).edit()
            .putString(PREF_MULTICOLOR_VIVO, hex).apply()
    }

    private fun detenerCicloMulticolor() {
        multicolorRunnable?.let { multicolorHandler.removeCallbacks(it) }
        multicolorRunnable = null
        multicolorAnimator?.cancel()
        multicolorAnimator = null
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null) {
            keyboardHelper.handleTouch(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    fun preventInitialFocus() {
        val rootView = findViewById<View>(android.R.id.content)
        rootView?.isFocusableInTouchMode = true
        rootView?.requestFocus()
        currentFocus?.clearFocus()
        hideKeyboard()
    }

    fun hideKeyboardAndClearFocus() {
        val focusView = currentFocus ?: findViewById(android.R.id.content)
        if (focusView != null) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(focusView.windowToken, 0)
            focusView.clearFocus()
        }
        val rootView = findViewById<View>(android.R.id.content)
        rootView?.isFocusableInTouchMode = true
        rootView?.requestFocus()
    }

    fun hideKeyboard() {
        val focusView = currentFocus ?: findViewById(android.R.id.content)
        if (focusView != null) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(focusView.windowToken, 0)
        }
    }

    fun setupDialogKeyboardBehavior(dialog: android.app.Dialog) {
        val dialogWindow = dialog.window ?: return
        dialogWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        fun hideDialogKeyboard() {
            val focusView = dialog.currentFocus ?: dialogWindow.decorView
            val imm = dialog.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(focusView.windowToken, 0)
            focusView.clearFocus()
        }

        val helper = KeyboardDismissHelper(dialogWindow) { hideDialogKeyboard() }

        dialog.setOnShowListener {
            helper.attach()
            hideDialogKeyboard()
        }

        val originalCallback = dialogWindow.callback
        if (originalCallback != null) {
            dialogWindow.callback = object : Window.Callback by originalCallback {
                override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
                    if (event != null) helper.handleTouch(event)
                    return originalCallback.dispatchTouchEvent(event)
                }
            }
        }

        dialog.setOnDismissListener { helper.detach() }
    }
}
