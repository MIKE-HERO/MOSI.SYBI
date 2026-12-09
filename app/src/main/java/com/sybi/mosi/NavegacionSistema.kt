package com.sybi.mosi

import android.content.Context
import android.util.Log

/**
 * Controla la visibilidad de la barra de navegación del sistema y los ajustes
 * de fabricante correspondientes ("Virtual Keys and Status Bar", "Swipe to Show")
 * mediante Root (su) y SettingsProvider, sin forzar policy_control global para
 * permitir que los ajustes nativos de Android funcionen correctamente.
 */
object NavegacionSistema {

    private const val TAG = "NavegacionSistema"

    enum class Via { ROOT, NINGUNA }

    fun aplicar(context: Context, navegacionVisible: Boolean): Via {
        val valKey = if (navegacionVisible) "1" else "0"
        val hideVal = if (navegacionVisible) "0" else "1"

        val comandos = listOf(
            "settings put global policy_control null",
            "settings put system virtual_keys $valKey",
            "settings put system show_virtual_keys $valKey",
            "settings put system navigation_bar_show $valKey",
            "settings put system system_bar_show $valKey",
            "settings put system hide_navigation_bar $hideVal",
            "settings put system status_bar_show $valKey",
            "settings put system swipe_to_show 0",
            "settings put system hidebar_swipe 0",
            "settings put system hidebar_button 0",
            "settings put system hide_bar_btn 0"
        )

        val comandoCompleto = comandos.joinToString("; ") + if (navegacionVisible) "; wm overscan 0,0,0,0" else ""

        val exito = runCatching {
            val proceso = Runtime.getRuntime().exec(arrayOf("su", "-c", comandoCompleto))
            proceso.waitFor() == 0
        }.getOrElse {
            Log.w(TAG, "No se pudo aplicar NavegacionSistema con su: ${it.message}")
            false
        }

        Log.i(TAG, "NavegacionSistema.aplicar(visible=$navegacionVisible) -> exito=$exito")
        return if (exito) Via.ROOT else Via.NINGUNA
    }

    fun reconciliar(context: Context) {
        val visible = context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
            .getBoolean(BaseActivity.PREF_NAVEGACION_VISIBLE, false)
        aplicar(context, visible)
    }
}
