package com.sybi.mosi

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Portón de verificación diaria de calibración.
 *
 * Cada día, antes de abrir el servicio, la fleboenfermera confirma que la cabina
 * mida bien altura y peso (solo calibra si algo desfasa). Cuando termina, se
 * sella la fecha de hoy. La fecha vive en DevicePrefs (disco), así que sobrevive
 * a apagados/encendidos del MOSI; al cambiar de día vuelve a quedar pendiente.
 *
 * Lo usan MainActivity (para abrir la pantalla si falta) y CalibrateActivity
 * (para sellar al terminar o al calibrar).
 */
object VerificacionDiaria {

    private const val PREFS = "DevicePrefs"
    private const val KEY_FECHA = "fechaVerificacionCalibracion"

    private fun hoy(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** true si hoy todavía no se ha hecho la verificación. */
    fun pendiente(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FECHA, null) != hoy()

    /** Marca la verificación de hoy como hecha (persiste entre reinicios). */
    fun sellarHoy(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FECHA, hoy())
            .apply()
    }

    /** Última fecha sellada en formato yyyy-MM-dd, o null si nunca se hizo. */
    fun fechaSellada(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FECHA, null)
}
