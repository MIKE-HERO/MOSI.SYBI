package com.sybi.mosi

import android.content.Context
import android.util.Log
import java.util.Locale

/**
 * Corrección de altura por software que aplica la app sobre lo que reporta el sensor.
 * Permite activar o desactivar la corrección mediante interruptor para pruebas comparativas.
 */
object AlturaCalibracion {

    private const val TAG = "AlturaCalibracion"
    private const val PREFS = "DevicePrefs"
    private const val KEY_FACTOR = "altura_calib_factor"
    private const val KEY_ENABLED = "altura_calib_enabled"

    const val FACTOR_NEUTRO = 1.0f

    private const val FACTOR_MIN = 0.8
    private const val FACTOR_MAX = 1.2

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun factor(context: Context): Double =
        prefs(context).getFloat(KEY_FACTOR, FACTOR_NEUTRO).toDouble()

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        Log.i(TAG, "Corrección de altura por software activada: $enabled")
    }

    fun hayCorreccion(context: Context): Boolean =
        isEnabled(context) && factor(context) != FACTOR_NEUTRO.toDouble()

    fun aplicar(context: Context, crudoCm: Double): Double {
        val crudoLimpio = if (crudoCm < 0.0) 0.0 else crudoCm
        if (!isEnabled(context)) return crudoLimpio
        val fac = factor(context)
        val corregido = crudoLimpio * fac
        return if (corregido < 0.0) 0.0 else corregido
    }

    fun guardarCalibracion(context: Context, realCm: Double, crudoCm: Double): Boolean {
        if (crudoCm <= 0.0 || !realCm.isFinite()) return false
        val factor = realCm / crudoCm
        if (!factor.isFinite() || factor < FACTOR_MIN || factor > FACTOR_MAX) {
            Log.w(TAG, "Factor de altura fuera de rango: $factor")
            return false
        }
        prefs(context).edit()
            .putFloat(KEY_FACTOR, factor.toFloat())
            .apply()
        Log.i(TAG, "Factor de altura guardado: $factor (real=$realCm, crudo=$crudoCm)")
        return true
    }

    fun restablecer(context: Context) {
        prefs(context).edit()
            .remove(KEY_FACTOR)
            .apply()
        Log.i(TAG, "Corrección de altura restablecida")
    }

    fun resumen(context: Context): String {
        if (!isEnabled(context)) return "Corrección de altura desactivada (modo bruto)."
        if (!hayCorreccion(context)) return "Sin corrección de altura por software."
        return String.format(Locale.US, "Factor altura: %.4f", factor(context))
    }
}
