package com.sybi.mosi.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.util.Log
import android.Manifest

/**
 * Concesión automática de permisos cuando la app es propietaria del dispositivo.
 *
 * Alcance real de un administrador: puede conceder los permisos de ejecución (cámara, micrófono,
 * ubicación, almacenamiento...) y fijar la política para que futuros permisos se acepten solos.
 * NO puede activar el modo OTG/anfitrión del puerto USB ni saltarse el permiso USB por
 * dispositivo: eso lo decide el firmware del equipo y el propio sistema.
 */
object PermisosAdmin {

    private const val TAG = "MosiAdmin"

    data class Estado(val esPropietario: Boolean, val concedidos: Int, val total: Int, val pendientes: List<String>)

    fun componente(context: Context) = ComponentName(context, MosiAdminReceiver::class.java)

    private fun dpm(context: Context) =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun esPropietario(context: Context): Boolean =
        runCatching { dpm(context).isDeviceOwnerApp(context.packageName) }.getOrDefault(false)

    /** Permisos peligrosos (de ejecución) que declara la app. */
    fun permisosPeligrosos(context: Context): List<String> {
        val pm = context.packageManager
        val info: PackageInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        return info.requestedPermissions.orEmpty().filter { permiso ->
            runCatching {
                pm.getPermissionInfo(permiso, 0).protectionLevel and PermissionInfo.PROTECTION_MASK_BASE ==
                        PermissionInfo.PROTECTION_DANGEROUS
            }.getOrDefault(false)
        }
    }

    /**
     * Si la app es propietaria del dispositivo, concede todos sus permisos peligrosos y activa la
     * concesión automática para los siguientes. Si no lo es, no hace nada.
     */
    fun aplicar(context: Context): Estado {
        val propietario = esPropietario(context)
        val permisos = permisosPeligrosos(context)
        if (propietario && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val manager = dpm(context)
            val admin = componente(context)
            runCatching { manager.setPermissionPolicy(admin, DevicePolicyManager.PERMISSION_POLICY_AUTO_GRANT) }
                .onFailure { Log.e(TAG, "No se pudo fijar la política de permisos: ${it.message}") }
            permisos.forEach { permiso ->
                val ok = runCatching {
                    manager.setPermissionGrantState(
                        admin, context.packageName, permiso, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                }.getOrDefault(false)
                if (!ok) Log.w(TAG, "No se pudo conceder $permiso")
            }
            com.sybi.mosi.ConfiguracionHome.asegurarLauncher3ComoHome(context)
        }
        return estado(context)
    }

    fun estado(context: Context): Estado {
        val permisos = permisosPeligrosos(context)
        val pendientes = permisos.filter {
            context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        return Estado(esPropietario(context), permisos.size - pendientes.size, permisos.size, pendientes)
    }

    /**
     * Renuncia al modo de propietario del dispositivo. Un propietario no se puede quitar con
     * "adb" en una app de producción, así que esta salida evita tener que restablecer el equipo.
     */
    @Suppress("DEPRECATION")
    fun renunciar(context: Context): Boolean {
        if (!esPropietario(context)) return false
        return runCatching { dpm(context).clearDeviceOwnerApp(context.packageName) }.isSuccess
    }

    fun concederOverlay(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = ComponentName(context, MosiAdminReceiver::class.java)

            if (dpm.isDeviceOwnerApp(context.packageName)) {
                dpm.setPermissionGrantState(
                    admin,
                    context.packageName,
                    Manifest.permission.SYSTEM_ALERT_WINDOW,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
                Log.d("PermisosAdmin", "✅ SYSTEM_ALERT_WINDOW concedido")
                true
            } else {
                Log.w("PermisosAdmin", "⚠️ No es device owner")
                false
            }
        } catch (e: Exception) {
            Log.e("PermisosAdmin", "Error: ${e.message}", e)
            false
        }
    }

    /**
     * Asegura que el permiso de superposición (SYSTEM_ALERT_WINDOW) esté activo.
     * Intenta vía Device Policy Manager y falla a root (appops) si es necesario.
     */
    fun asegurarPermisoOverlay(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && android.provider.Settings.canDrawOverlays(context)) {
            return true
        }
        concederOverlay(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && android.provider.Settings.canDrawOverlays(context)) {
            return true
        }
        try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow"))
            p.waitFor()
        } catch (e: Exception) {
            Log.e(TAG, "Error concediendo overlay via root: ${e.message}")
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            android.provider.Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    // ── Adquisición de propietario del dispositivo (device owner) ──────────────
    //
    // Calca lo que hace el InstaladorVending por adb, pero desde la propia app y
    // con root: su -c "dpm set-device-owner com.sybi.mosi/.admin.MosiAdminReceiver".
    // El receiver ya esta declarado en el manifest, asi que lo unico que faltaba
    // era el disparador. Lo usan las dos vias: el arranque (se auto-fija si puede)
    // y el boton del panel (tarea 'device_owner_adquirir').

    data class Adquisicion(val ok: Boolean, val yaEra: Boolean, val motivo: String)

    /**
     * Intenta fijar esta app como propietaria del dispositivo. No toca nada del
     * equipo salvo el propio dpm: si el equipo no esta en condiciones (tiene
     * cuentas, no hay root, ya hay otro propietario) ABORTA y lo cuenta, en vez
     * de dejar el equipo a medias o borrar cuentas por su cuenta.
     *
     * Bloquea (lanza 'su' y espera): NO llamar desde el hilo principal.
     */
    fun adquirirPropiedad(context: Context): Adquisicion {
        if (esPropietario(context)) {
            return Adquisicion(true, true, "La cabina ya era propietaria del dispositivo")
        }
        if (!rootDisponible()) {
            return Adquisicion(false, false, "Sin acceso a root (su): no se puede fijar el propietario de forma remota")
        }
        val cuentas = cuentasDelEquipo()
        if (cuentas > 0) {
            return Adquisicion(false, false, "El equipo tiene $cuentas cuenta(s); quitalas antes: Android no admite propietario con cuentas")
        }
        val comp = componente(context).flattenToShortString()
        val salida = ejecutarRoot("dpm set-device-owner $comp")
        if (esPropietario(context)) {
            runCatching { aplicar(context) }
            return Adquisicion(true, false, "Propietaria del dispositivo fijada correctamente")
        }
        val t = salida.lowercase()
        val motivo = when {
            t.contains("unknown admin") -> "Android no reconoce el admin: la app no esta instalada como debe o falta el receiver"
            t.contains("account") -> "El equipo tiene cuentas; quitalas primero"
            t.contains("already") || t.contains("existing device owner") || t.contains("profile owner") ->
                "Ya hay un propietario o perfil asignado en el equipo"
            salida.isBlank() -> "root no respondio al comando dpm (¿su denegado?)"
            else -> "dpm rechazo la orden: ${salida.take(180)}"
        }
        return Adquisicion(false, false, motivo)
    }

    private fun rootDisponible(): Boolean = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out.contains("uid=0")
    }.getOrDefault(false)

    /**
     * Cuenta las cuentas del equipo por root (dumpsys), porque la app no declara
     * GET_ACCOUNTS. Devuelve 0 si no hay, un positivo si hay, y -1 si no se pudo
     * averiguar -- en cuyo caso el propio dpm queda de respaldo: el rechaza si hay
     * cuentas y ese error se reporta igual.
     */
    private fun cuentasDelEquipo(): Int = runCatching {
        val salida = ejecutarRoot("dumpsys account")
        if (salida.isBlank()) -1 else Regex("Account \\{").findAll(salida).count()
    }.getOrDefault(-1)

    private fun ejecutarRoot(comando: String): String = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", comando))
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        p.waitFor()
        (out + "\n" + err).trim()
    }.getOrElse { "" }
}
