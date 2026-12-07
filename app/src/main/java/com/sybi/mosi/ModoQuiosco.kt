package com.sybi.mosi

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.sybi.mosi.admin.PermisosAdmin

/**
 * Deja los tres botones de Android INACTIVOS, no solo escondidos.
 *
 * Ocultar no es desactivar. Con IMMERSIVE_STICKY y `policy_control` los
 * botones desaparecen de la vista, pero un deslizamiento desde el borde los
 * trae de vuelta y siguen funcionando: el paciente puede irse al escritorio
 * en mitad de una medición. Para que sea "como si no existieran" hace falta
 * el modo de tarea bloqueada (Lock Task), que es el mecanismo que Android
 * trae para quioscos.
 *
 * Con MOSI como propietario del dispositivo (ver [PermisosAdmin]), entrar en
 * Lock Task NO pide la confirmación de "pantalla fijada": se aplica solo.
 * Dentro de ese modo Android desactiva de verdad INICIO y RECIENTES -- no los
 * tapa, los ignora -- y bloquea la persiana de notificaciones.
 *
 * ── Lo que Lock Task NO cubre ──────────────────────────────────────────────
 *
 * El botón ATRÁS sigue vivo dentro de la aplicación; Android no lo desactiva
 * porque navegar hacia atrás no saca al usuario de la tarea bloqueada. Ese se
 * apaga en [BaseActivity], interceptando la tecla.
 *
 * ── Por qué los navegadores van en la lista ────────────────────────────────
 *
 * En Lock Task, Android bloquea el salto a cualquier aplicación que no esté
 * autorizada. La teleconsulta abre Firefox en Custom Tabs, así que si no se
 * autoriza el navegador la videollamada deja de abrirse. Van todos los
 * paquetes que [CustomTabsHelper] sabe usar, no solo el elegido: la
 * preferencia se puede cambiar desde Ajustes sin pasar por aquí.
 */
object ModoQuiosco {

    private const val TAG = "ModoQuiosco"

    /**
     * Aplicaciones externas que MOSI abre durante una sesión y que, por tanto,
     * tienen que poder correr con el quiosco bloqueado.
     *
     * - El ECG (`com.ecgmac.ecgtab`), que ECGHelper lanza con
     *   startActivityForResult. Sin autorizarlo, el electro NO se podría tomar.
     * - AnyDesk, el soporte remoto que se abre desde el menú técnico.
     */
    private val APPS_EXTERNAS = listOf(
        "com.ecgmac.ecgtab",
        "com.anydesk.anydeskandroid"
    )

    /** MOSI y todo lo que la app puede llegar a abrir dentro del quiosco. */
    private fun paquetesPermitidos(context: Context): Array<String> =
        (listOf(context.packageName) +
            APPS_EXTERNAS +
            CustomTabsHelper.FIREFOX_PACKAGES +
            CustomTabsHelper.CHROME_PACKAGES)
            .distinct()
            .toTypedArray()

    /**
     * Autoriza de antemano qué paquetes pueden correr en tarea bloqueada.
     * Sin esto, [bloquear] no tiene efecto. Solo funciona siendo propietario
     * del dispositivo; se llama una vez al arrancar la app.
     */
    fun preparar(context: Context) {
        if (!PermisosAdmin.esPropietario(context)) {
            Log.i(TAG, "MOSI no es propietario del dispositivo: los botones solo se podrán ocultar, no desactivar")
            return
        }
        runCatching {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val paquetes = paquetesPermitidos(context)
            dpm.setLockTaskPackages(PermisosAdmin.componente(context), paquetes)
            Log.i(TAG, "Tarea bloqueada autorizada para ${paquetes.size} paquete(s): ${paquetes.joinToString()}")
        }.onFailure {
            Log.w(TAG, "No se pudo autorizar la tarea bloqueada: ${it.message}")
        }
    }

    /** true si esta pantalla ya está en tarea bloqueada. */
    fun estaBloqueado(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        } else {
            @Suppress("DEPRECATION") am.isInLockTaskMode
        }
    }

    /**
     * Entra o sale del modo de tarea bloqueada según el interruptor
     * "Navegación" de Ajustes: apagado = botones inactivos.
     *
     * Es idempotente: si ya está en el estado pedido no hace nada, que es lo
     * que permite llamarlo en cada onResume sin coste.
     */
    fun aplicar(activity: Activity, navegacionVisible: Boolean) {
        val bloqueado = estaBloqueado(activity)

        if (navegacionVisible) {
            if (!bloqueado) return
            runCatching { activity.stopLockTask() }
                .onSuccess { Log.i(TAG, "Tarea bloqueada liberada: los botones de Android vuelven a funcionar") }
                .onFailure { Log.w(TAG, "No se pudo salir de la tarea bloqueada: ${it.message}") }
            return
        }

        if (bloqueado) return
        if (!PermisosAdmin.esPropietario(activity)) {
            // Sin propiedad del dispositivo, startLockTask() mostraría el
            // diálogo de "pantalla fijada", que en un quiosco es peor que no
            // hacer nada: deja una pregunta en pantalla esperando a alguien.
            Log.w(
                TAG,
                "No se desactivan los botones: MOSI no es propietario del dispositivo. " +
                    "Se activa con el instalador de cabina (dpm set-device-owner)."
            )
            return
        }
        runCatching { activity.startLockTask() }
            .onSuccess { Log.i(TAG, "Tarea bloqueada activa: INICIO y RECIENTES quedan inactivos") }
            .onFailure { Log.w(TAG, "No se pudo entrar en tarea bloqueada: ${it.message}") }
    }
}
