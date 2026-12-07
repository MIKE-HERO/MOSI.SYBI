package com.sybi.mosi

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Mantiene la opción de Android que oculta los botones de navegación
 * alineada con el interruptor "Navegación" de Ajustes.
 *
 * `global policy_control` es la opción de AOSP que existe desde Android 4.4 y
 * sigue en el 7.1.2 del quiosco: con `immersive.full=*` el sistema esconde la
 * barra de navegación y la de estado para TODAS las aplicaciones, no solo
 * para MOSI -- incluido el navegador donde corre la teleconsulta, que es
 * donde más estorba que el paciente tenga a mano el botón de inicio.
 *
 * El valor vive en Settings.Global, así que sobrevive a los reinicios por su
 * cuenta. Esto solo existe para el caso en que alguien lo haya cambiado por
 * fuera (una limpieza de fábrica, una actualización de la ROM, un técnico con
 * adb): al arrancar se compara con lo que dice la preferencia y solo se
 * invoca `su` si de verdad no coinciden.
 */
object NavegacionSistema {

    private const val TAG = "NavegacionSistema"

    /** Lo que debe tener `policy_control` según el interruptor. */
    fun valorEsperado(navegacionVisible: Boolean): String =
        if (navegacionVisible) "null" else "immersive.full=*"

    private fun valorActual(context: Context): String =
        runCatching {
            Settings.Global.getString(context.contentResolver, "policy_control")
        }.getOrNull().let { if (it.isNullOrBlank()) "null" else it }

    /**
     * Vuelve a aplicar la opción del sistema si se salió de sincronía.
     * No hace nada -- ni siquiera abre un shell -- cuando ya coincide.
     */
    fun reconciliar(context: Context) {
        val visible = context.getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
            .getBoolean(BaseActivity.PREF_NAVEGACION_VISIBLE, false)
        val esperado = valorEsperado(visible)
        val actual = valorActual(context)
        if (actual == esperado) {
            Log.d(TAG, "policy_control ya está en '$esperado'; no se toca nada")
            return
        }

        Log.i(TAG, "policy_control está en '$actual' y debería estar en '$esperado'; se corrige")
        runCatching {
            val proceso = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "settings put global policy_control $esperado")
            )
            proceso.waitFor()
        }.onFailure {
            Log.w(TAG, "No se pudo corregir policy_control (¿sin root?): ${it.message}")
        }
    }
}
