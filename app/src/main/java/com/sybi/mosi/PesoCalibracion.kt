package com.sybi.mosi

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Corrección de peso por software (cero y factor de pendiente) con interruptor de activación.
 */
object PesoCalibracion {

    private const val TAG = "PesoCalibracion"
    private const val PREFS = "DevicePrefs"
    private const val KEY_CERO = "peso_calib_cero_kg"
    private const val KEY_FACTOR = "peso_calib_factor"
    private const val KEY_FECHA = "peso_calib_fecha"
    private const val KEY_ENABLED = "peso_calib_enabled"
    private const val KEY_PATRON = "peso_calib_patron_kg"

    const val FACTOR_NEUTRO = 1.0f

    private const val CERO_MIN = -50.0
    private const val CERO_MAX = 50.0
    private const val FACTOR_MIN = 0.5
    private const val FACTOR_MAX = 2.0
    private const val CARGA_MINIMA_KG = 0.5

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cero(context: Context): Double = prefs(context).getFloat(KEY_CERO, 0f).toDouble()

    fun factor(context: Context): Double =
        prefs(context).getFloat(KEY_FACTOR, FACTOR_NEUTRO).toDouble()

    fun fecha(context: Context): String? = prefs(context).getString(KEY_FECHA, null)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        Log.i(TAG, "Corrección de peso por software activada: $enabled")
    }

    fun hayCorreccion(context: Context): Boolean =
        isEnabled(context) && (cero(context) != 0.0 || factor(context) != FACTOR_NEUTRO.toDouble())

    fun aplicar(context: Context, crudoKg: Double): Double {
        val crudoLimpio = if (crudoKg < 0.0) 0.0 else crudoKg
        if (!isEnabled(context)) return crudoLimpio
        return corregir(crudoLimpio, cero(context), factor(context))
    }

    fun corregir(crudoKg: Double, ceroKg: Double, factor: Double): Double {
        val corregido = (crudoKg - ceroKg) * factor
        return if (corregido < 0.0) 0.0 else corregido
    }

    fun factorPara(validadoKg: Double, crudoKg: Double, ceroKg: Double): Double? {
        val base = crudoKg - ceroKg
        if (base <= CARGA_MINIMA_KG) return null
        val factor = validadoKg / base
        if (!factor.isFinite() || factor < FACTOR_MIN || factor > FACTOR_MAX) return null
        return factor
    }

    fun guardarCero(context: Context, ceroKg: Double): Boolean {
        if (!ceroKg.isFinite() || ceroKg < CERO_MIN || ceroKg > CERO_MAX) {
            Log.w(TAG, "Cero fuera de rango, no se guarda: $ceroKg kg")
            return false
        }
        prefs(context).edit()
            .putFloat(KEY_CERO, ceroKg.toFloat())
            .putFloat(KEY_FACTOR, FACTOR_NEUTRO)
            .putString(KEY_FECHA, ahora())
            .apply()
        Log.i(TAG, "Cero guardado: $ceroKg kg (factor reiniciado a 1.0)")
        return true
    }

    fun guardarFactor(context: Context, factor: Double): Boolean {
        if (!factor.isFinite() || factor < FACTOR_MIN || factor > FACTOR_MAX) {
            Log.w(TAG, "Factor fuera de rango, no se guarda: $factor")
            return false
        }
        prefs(context).edit()
            .putFloat(KEY_FACTOR, factor.toFloat())
            .putString(KEY_FECHA, ahora())
            .apply()
        Log.i(TAG, "Factor guardado: $factor")
        return true
    }

    /**
     * Peso con el que se calibró, en kg, o 0 si no consta. Lo usa la pantalla de
     * comprobación para avisar de que comprobar en el MISMO punto donde se calibró no
     * demuestra nada sobre la pendiente: ahí la recta pasa exacta por construcción.
     */
    fun pesoPatron(context: Context): Double = prefs(context).getFloat(KEY_PATRON, 0f).toDouble()

    fun guardarPatron(context: Context, pesoKg: Double) {
        if (!pesoKg.isFinite() || pesoKg <= 0.0) return
        prefs(context).edit().putFloat(KEY_PATRON, pesoKg.toFloat()).apply()
    }

    fun restablecer(context: Context) {
        prefs(context).edit()
            .remove(KEY_CERO)
            .remove(KEY_FACTOR)
            .remove(KEY_FECHA)
            .remove(KEY_PATRON)
            .apply()
        Log.i(TAG, "Corrección de peso restablecida")
    }

    fun resumen(context: Context): String {
        if (!isEnabled(context)) return "Corrección de peso desactivada (modo bruto)."
        if (!hayCorreccion(context)) return "Sin factor de corrección activo."
        val partes = mutableListOf<String>()
        val c = cero(context)
        if (c != 0.0) partes.add(String.format(Locale.US, "Cero: %+.2f kg", -c))
        val f = factor(context)
        if (f != FACTOR_NEUTRO.toDouble()) partes.add(String.format(Locale.US, "Factor: %.4f", f))
        val cuando = fecha(context)?.let { " ($it)" } ?: ""
        return partes.joinToString(" | ") + cuando
    }

    private fun ahora(): String =
        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date())
}
