package com.sybi.mosi

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Corrección de peso que aplica la app sobre lo que reporta la báscula.
 *
 * Por qué existe: la calibración que la app sabía mandar a la placa (`0x2C`) fija SOLO la
 * pendiente, con un peso patrón. Una calibración de pendiente gira la recta alrededor del
 * cero, así que si el cero está desplazado —la plataforma rozando el chasis, o el equipo
 * encendido con algo encima, que es cuando estas placas hacen su cero— el error se queda
 * igual por muchas veces que se repita la calibración. Es exactamente lo que se reportó en
 * campo el 2026-12-08: desviación constante de ~10 kg "y ya se calibró".
 *
 * Modelo: `mostrado = (crudo - cero) * factor`.
 *   - `cero`: lo que la placa sigue marcando con la plataforma vacía DESPUÉS de intentar
 *     ponerla a cero por hardware. Si el firmware acepta el cero, esto sale ~0 y no estorba.
 *   - `factor`: solo se guarda si, tras mandarle el span a la placa, la placa sigue sin dar
 *     el valor validado por el técnico. Si la placa obedece, queda en 1.0.
 *
 * Es decir: la placa se arregla primero, y la app solo absorbe lo que la placa no arregló.
 *
 * Se aplica en UN solo punto (HWFatHelper, donde se decodifica la trama 0xD1), para que la
 * pantalla, el PDF, la composición corporal, la base de datos y la telemetría vean todos el
 * mismo número. Vive en DevicePrefs, junto al resto de la configuración del equipo.
 */
object PesoCalibracion {

    private const val TAG = "PesoCalibracion"
    private const val PREFS = "DevicePrefs"
    private const val KEY_CERO = "peso_calib_cero_kg"
    private const val KEY_FACTOR = "peso_calib_factor"
    private const val KEY_FECHA = "peso_calib_fecha"

    /** Sin corrección de pendiente. */
    const val FACTOR_NEUTRO = 1.0f

    /** Un cero plausible. Fuera de esto es un error de medición, no una calibración. */
    private const val CERO_MIN = -50.0
    private const val CERO_MAX = 50.0

    /** Un factor plausible. Fuera de esto algo salió mal y es más seguro no corregir. */
    private const val FACTOR_MIN = 0.5
    private const val FACTOR_MAX = 2.0

    /** Por debajo de esto no hay carga suficiente para deducir una pendiente. */
    private const val CARGA_MINIMA_KG = 1.0

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cero(context: Context): Double = prefs(context).getFloat(KEY_CERO, 0f).toDouble()

    fun factor(context: Context): Double =
        prefs(context).getFloat(KEY_FACTOR, FACTOR_NEUTRO).toDouble()

    /** Fecha legible de la última calibración guardada, o null si nunca se calibró. */
    fun fecha(context: Context): String? = prefs(context).getString(KEY_FECHA, null)

    fun hayCorreccion(context: Context): Boolean =
        cero(context) != 0.0 || factor(context) != FACTOR_NEUTRO.toDouble()

    /**
     * Convierte el peso crudo de la placa en el peso que se muestra y se guarda.
     * Nunca devuelve negativo: un crudo por debajo del cero es ruido de la celda, no un peso.
     */
    fun aplicar(context: Context, crudoKg: Double): Double =
        corregir(crudoKg, cero(context), factor(context))

    /**
     * La corrección en sí, sin tocar preferencias: `(crudo - cero) * factor`, nunca negativa.
     * Separada para poder probarla sin dispositivo ni Android.
     */
    fun corregir(crudoKg: Double, ceroKg: Double, factor: Double): Double {
        val corregido = (crudoKg - ceroKg) * factor
        return if (corregido < 0.0) 0.0 else corregido
    }

    /**
     * Factor que haría que [crudoKg] se mostrara como [validadoKg], o null si no procede
     * guardarlo: o la carga sobre la plataforma es demasiado pequeña para deducir una
     * pendiente de ella, o el factor que sale está fuera de lo razonable (ahí el problema es
     * mecánico y taparlo con software sería mentir).
     */
    fun factorPara(validadoKg: Double, crudoKg: Double, ceroKg: Double): Double? {
        val base = crudoKg - ceroKg
        if (base <= CARGA_MINIMA_KG) return null
        val factor = validadoKg / base
        if (!factor.isFinite() || factor < FACTOR_MIN || factor > FACTOR_MAX) return null
        return factor
    }

    /**
     * Guarda el cero y REINICIA el factor: poner a cero empieza una calibración nueva, y
     * arrastrar el factor de la anterior mezclaría dos calibraciones distintas.
     * Devuelve false si el valor está fuera de rango (no se guarda nada).
     */
    /** Si un cero medido es plausible. Se comprueba al medirlo, mucho antes de guardarlo. */
    fun ceroValido(ceroKg: Double): Boolean =
        ceroKg.isFinite() && ceroKg >= CERO_MIN && ceroKg <= CERO_MAX

    fun guardarCero(context: Context, ceroKg: Double): Boolean {
        if (!ceroValido(ceroKg)) {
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

    /** Devuelve false si el factor está fuera de rango (no se guarda nada). */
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

    fun restablecer(context: Context) {
        prefs(context).edit()
            .remove(KEY_CERO)
            .remove(KEY_FACTOR)
            .remove(KEY_FECHA)
            .apply()
        Log.i(TAG, "Corrección de peso restablecida")
    }

    /** Resumen de una línea para la pantalla de calibración y para el log. */
    fun resumen(context: Context): String {
        if (!hayCorreccion(context)) return "Sin corrección: se usa el peso tal cual lo da la báscula."
        val partes = mutableListOf<String>()
        val c = cero(context)
        if (c != 0.0) partes.add(String.format(Locale.US, "cero %+.3f kg", -c))
        val f = factor(context)
        if (f != FACTOR_NEUTRO.toDouble()) partes.add(String.format(Locale.US, "factor %.4f", f))
        val cuando = fecha(context)?.let { " · $it" } ?: ""
        return partes.joinToString(", ") + cuando
    }

    private fun ahora(): String =
        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date())
}
