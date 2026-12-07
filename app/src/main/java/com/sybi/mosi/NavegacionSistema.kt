package com.sybi.mosi

import android.content.Context
import android.content.pm.PackageManager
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
 * ── Dos vías para escribirla, en este orden ────────────────────────────────
 *
 * 1. WRITE_SECURE_SETTINGS. Es un permiso de firma: Android NO lo concede al
 *    instalar, lo concede una vez el instalador de cabina con
 *    `adb shell pm grant`, y dura hasta que se desinstale la app. Sin root.
 * 2. `su`. Es lo que había antes, y es exactamente donde se rompía: en una
 *    cabina sin root el proceso ni siquiera arranca
 *    ("Cannot run program su: error=13, Permission denied"), el comando no
 *    llegaba nunca al sistema y el interruptor no hacía nada.
 *
 * Si ninguna de las dos está disponible, dentro de MOSI los botones igual
 * desaparecen -- de eso se encarga BaseActivity con IMMERSIVE_STICKY, que no
 * necesita permisos --, pero reaparecen en cualquier otra aplicación.
 */
object NavegacionSistema {

    private const val TAG = "NavegacionSistema"
    private const val CLAVE = "policy_control"

    /** Resultado de intentar aplicar la opción, para log y para la interfaz. */
    enum class Via { PERMISO, ROOT, NINGUNA }

    /** Lo que debe tener `policy_control` según el interruptor. */
    fun valorEsperado(navegacionVisible: Boolean): String =
        if (navegacionVisible) "null" else "immersive.full=*"

    private fun valorActual(context: Context): String =
        runCatching {
            Settings.Global.getString(context.contentResolver, CLAVE)
        }.getOrNull().let { if (it.isNullOrBlank()) "null" else it }

    private fun tienePermiso(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Escribe la opción del sistema. Devuelve por qué vía lo consiguió, o
     * [Via.NINGUNA] si no pudo.
     */
    fun aplicar(context: Context, navegacionVisible: Boolean): Via {
        val esperado = valorEsperado(navegacionVisible)

        if (tienePermiso(context)) {
            // Se escribe la cadena "null" tal cual, que es exactamente lo que
            // deja `settings put global policy_control null` -- la forma
            // verificada en Android 7.1 (API 25) de que vuelvan los botones.
            // Escribir un null de Kotlin borraría la clave: el efecto final es
            // el mismo, pero no es lo que se probó.
            val escrito = runCatching {
                Settings.Global.putString(context.contentResolver, CLAVE, esperado)
            }.getOrElse { false }
            if (escrito) {
                Log.i(TAG, "policy_control = '$esperado' (con WRITE_SECURE_SETTINGS)")
                return Via.PERMISO
            }
            Log.w(TAG, "Hay permiso pero la escritura de policy_control falló; se intenta con su")
        }

        val conRoot = runCatching {
            val proceso = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "settings put global $CLAVE $esperado")
            )
            proceso.waitFor() == 0
        }.getOrElse {
            Log.w(TAG, "No se pudo usar su: ${it.message}")
            false
        }

        if (conRoot) {
            Log.i(TAG, "policy_control = '$esperado' (con su)")
            return Via.ROOT
        }

        Log.w(
            TAG,
            "No se pudo escribir policy_control: ni WRITE_SECURE_SETTINGS ni su. " +
                "Dentro de MOSI los botones se ocultan igual, pero reaparecerán en otras apps. " +
                "Concédelo con: adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS"
        )
        return Via.NINGUNA
    }

    /**
     * Vuelve a aplicar la opción del sistema si se salió de sincronía.
     *
     * El valor vive en Settings.Global y sobrevive a los reinicios por su
     * cuenta; esto cubre el caso de que alguien lo haya cambiado por fuera
     * (una limpieza de fábrica, una actualización de la ROM, un técnico con
     * adb). No hace nada cuando ya coincide.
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
        aplicar(context, visible)
    }
}
