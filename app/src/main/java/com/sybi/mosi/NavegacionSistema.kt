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
     * Claves de fabricante que muestran u ocultan los botones virtuales.
     *
     * Van emparejadas con el interruptor: 1 = botones a la vista, 0 = fuera.
     * `hide_navigation_bar` es la única al revés, de ahí que se liste aparte.
     *
     * No son de AOSP. En el emulador no existe ninguna; en el RK3288 de cabina
     * existen algunas. Escribir una clave que la ROM no usa no rompe nada: se
     * queda ahí sin que nadie la lea.
     */
    private val CLAVES_FABRICANTE = listOf(
        "virtual_keys",
        "show_virtual_keys",
        "navigation_bar_show",
        "system_bar_show",
        "status_bar_show"
    )

    private val CLAVES_FABRICANTE_INVERTIDAS = listOf("hide_navigation_bar")

    /**
     * Empareja las claves de fabricante con el interruptor.
     *
     * Android NO deja que una app de terceros escriba claves de Settings.System
     * que no sean parte del catálogo público, por mucho WRITE_SETTINGS que se le
     * conceda; el proveedor responde "You cannot keep your settings in the secure
     * settings". Comprobado en el emulador: la misma clave que la app no puede
     * escribir, el shell la escribe sin problema. Así que estas claves son
     * territorio de root, y aquí se usa `su`.
     *
     * Leerlas sí es libre, y eso evita abrir un shell cuando ya están bien: en una
     * ROM donde no existan -- el caso del emulador y de AOSP en general -- no se
     * hace nada en absoluto.
     *
     * @return true si hizo falta tocarlas y se pudo.
     */
    fun aplicarClavesDeFabricante(context: Context, navegacionVisible: Boolean): Boolean {
        val encendido = if (navegacionVisible) "1" else "0"
        val apagado = if (navegacionVisible) "0" else "1"

        val pendientes = mutableListOf<Pair<String, String>>()
        CLAVES_FABRICANTE.forEach { clave ->
            if (existeYDifiere(context, clave, encendido)) pendientes += clave to encendido
        }
        CLAVES_FABRICANTE_INVERTIDAS.forEach { clave ->
            if (existeYDifiere(context, clave, apagado)) pendientes += clave to apagado
        }

        if (pendientes.isEmpty()) {
            Log.d(TAG, "Botones virtuales: nada que emparejar (la ROM no usa esas claves o ya están bien)")
            return false
        }

        val comando = pendientes.joinToString("; ") { (clave, valor) -> "settings put system $clave $valor" }
        val hecho = runCatching {
            Runtime.getRuntime().exec(arrayOf("su", "-c", comando)).waitFor() == 0
        }.getOrElse {
            Log.w(TAG, "Botones virtuales: no se pudo usar su (${it.message})")
            false
        }

        Log.i(
            TAG,
            if (hecho) "Botones virtuales emparejados con el interruptor: ${pendientes.joinToString { it.first }}"
            else "Botones virtuales SIN emparejar (hace falta root): ${pendientes.joinToString { it.first }}"
        )
        return hecho
    }

    /**
     * true solo si la ROM usa esa clave y su valor no es el que toca. Una clave
     * que no existe se deja en paz: inventarla no enciende ninguna función.
     */
    private fun existeYDifiere(context: Context, clave: String, esperado: String): Boolean {
        val actual = runCatching {
            Settings.System.getString(context.contentResolver, clave)
        }.getOrNull()
        return actual != null && actual != esperado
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
        // Los botones virtuales de la ROM se emparejan SIEMPRE, no solo cuando
        // policy_control se desincroniza: son dos ajustes independientes y
        // cualquiera de los dos puede haber quedado mal por separado. Tenerlo
        // dentro de la rama de correccion era un error: con policy_control ya
        // en su sitio, estas claves no se escribian nunca.
        aplicarClavesDeFabricante(context, visible)

        val esperado = valorEsperado(visible)
        val actual = valorActual(context)
        if (actual == esperado) {
            Log.i(TAG, "policy_control ya está en '$esperado'; no se toca nada")
            return
        }
        Log.i(TAG, "policy_control está en '$actual' y debería estar en '$esperado'; se corrige")
        aplicar(context, visible)
    }
}
