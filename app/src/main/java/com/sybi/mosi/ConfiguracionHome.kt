package com.sybi.mosi

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.util.Log
import com.sybi.mosi.admin.PermisosAdmin

/**
 * Helper para asegurar que Launcher3 sea la aplicación de inicio (HOME) por defecto
 * del sistema Android en el quiosco médico.
 */
object ConfiguracionHome {

    private const val TAG = "ConfiguracionHome"
    private const val LAUNCHER3_PACKAGE_DEFAULT = "com.android.launcher3"
    private const val LAUNCHER3_ACTIVITY_DEFAULT = "com.android.launcher3.Launcher"

    /**
     * Busca en el PackageManager el componente correspondiente a Launcher3
     * que responda a la categoría HOME.
     */
    fun obtenerComponenteLauncher3(context: Context): ComponentName {
        val pm = context.packageManager
        val intentHome = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
        }

        val resolveInfos = runCatching {
            val list = pm.queryIntentActivities(intentHome, PackageManager.MATCH_DEFAULT_ONLY)
            if (list.isNotEmpty()) list else pm.queryIntentActivities(intentHome, 0)
        }.getOrDefault(emptyList())

        // 1. Buscar coincidencia que contenga "launcher3" (excluyendo MOSI)
        val launcher3Match = resolveInfos.firstOrNull { info ->
            val pkg = info.activityInfo.packageName
            val cls = info.activityInfo.name
            pkg != context.packageName &&
                    (pkg.contains("launcher3", ignoreCase = true) || cls.contains("launcher3", ignoreCase = true))
        }

        if (launcher3Match != null) {
            val comp = ComponentName(launcher3Match.activityInfo.packageName, launcher3Match.activityInfo.name)
            Log.i(TAG, "Launcher3 encontrado dinámicamente: $comp")
            return comp
        }

        // 2. Si no se encontró "launcher3", buscar coincidencia con "launcher"
        val launcherMatch = resolveInfos.firstOrNull { info ->
            val pkg = info.activityInfo.packageName
            pkg != context.packageName && pkg.contains("launcher", ignoreCase = true)
        }

        if (launcherMatch != null) {
            val comp = ComponentName(launcherMatch.activityInfo.packageName, launcherMatch.activityInfo.name)
            Log.i(TAG, "Launcher alternativo encontrado: $comp")
            return comp
        }

        // 3. Fallback al componente estándar de Launcher3
        Log.w(TAG, "No se encontró Launcher3 mediante queryIntentActivities, usando default: $LAUNCHER3_PACKAGE_DEFAULT/$LAUNCHER3_ACTIVITY_DEFAULT")
        return ComponentName(LAUNCHER3_PACKAGE_DEFAULT, LAUNCHER3_ACTIVITY_DEFAULT)
    }

    /**
     * Asigna a Launcher3 como la aplicación HOME preferida y persistente.
     * Utiliza Device Policy Manager (Device Owner) y comandos Root (su).
     */
    fun asegurarLauncher3ComoHome(context: Context) {
        val targetComponent = obtenerComponenteLauncher3(context)
        val targetPkg = targetComponent.packageName
        val targetCls = targetComponent.className
        val targetShortStr = "${targetPkg}/${targetCls}"

        Log.i(TAG, "Iniciando asignación de Launcher3 como HOME ($targetShortStr)...")

        // 1. Asignar vía Device Policy Manager (Device Owner)
        if (PermisosAdmin.esPropietario(context)) {
            runCatching {
                val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val admin = PermisosAdmin.componente(context)

                val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    addCategory(Intent.CATEGORY_DEFAULT)
                }

                // Limpiar cualquier preferencia persistente anterior de nuestra app si existiera
                runCatching { dpm.clearPackagePersistentPreferredActivities(admin, context.packageName) }

                // Agregar Launcher3 como la actividad preferida persistente para HOME
                dpm.addPersistentPreferredActivity(admin, filter, targetComponent)
                Log.i(TAG, "✅ DevicePolicyManager: Launcher3 ($targetShortStr) asignado como persistent preferred activity para HOME")
            }.onFailure {
                Log.e(TAG, "Error al configurar HOME en DevicePolicyManager: ${it.message}", it)
            }
        } else {
            Log.w(TAG, "MOSI no es Device Owner, se omitió la configuración vía DevicePolicyManager")
        }

        // 2. Asignar vía comandos Root (su)
        runCatching {
            val comandos = listOf(
                "cmd package set-home-activity $targetShortStr",
                "cmd package set-home-activity $targetPkg",
                "pm set-home-activity $targetShortStr",
                "pm set-home-activity $targetPkg",
                "cmd role add-role-holder android.app.role.HOME $targetPkg",
                "settings put secure default_home $targetPkg"
            )
            val cmdFull = comandos.joinToString("; ")
            val proceso = Runtime.getRuntime().exec(arrayOf("su", "-c", cmdFull))
            val exitCode = proceso.waitFor()
            Log.i(TAG, "Ejecutados comandos root para fijar Launcher3 como HOME (exitCode=$exitCode)")
        }.onFailure {
            Log.w(TAG, "No se pudieron ejecutar comandos root para HOME: ${it.message}")
        }
    }
}
