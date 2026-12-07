package com.sybi.mosi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : BaseActivity() {

    // Un técnico que entra aquí tiene que poder salir aunque el quiosco esté
    // bloqueado: si Ajustes también se tragara ATRÁS, la única salida sería
    // volver a encender la navegación desde esta misma pantalla.
    override fun permiteBotonAtras(): Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Ocultar SOLO la barra de estado (Hora, batería, señal)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
        setContentView(R.layout.activity_settings)

        // --- RECEPTOR DE CAMBIO DE COLOR ---
        val rootView = findViewById<View>(android.R.id.content)
        val btnBack = findViewById<ImageButton>(R.id.btnBackSettings)
        val btnHome = findViewById<ImageButton>(R.id.btnHomeSettings)

        val colorReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val newColor = intent.getStringExtra("new_color") ?: return
                rootView.setBackgroundColor(Color.parseColor("#EDF4F8"))
                val colorInt = try {
                    Color.parseColor(newColor)
                } catch (_: Exception) {
                    Color.parseColor("#31536A")
                }
                btnBack?.setColorFilter(colorInt)
                btnHome?.setColorFilter(colorInt)
            }
        }
        LocalBroadcastManager.getInstance(this)
            .registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))

        // Cargar el color guardado al inicio (siempre el color del tema principal)
        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val savedColorHex = prefs.getString("BackgroundColor", "#31536A") ?: "#31536A"
        val themeColorInt = try {
            Color.parseColor(savedColorHex)
        } catch (_: Exception) {
            Color.parseColor("#31536A")
        }

        rootView.setBackgroundColor(Color.parseColor("#EDF4F8"))
        btnBack?.setColorFilter(themeColorInt)
        btnHome?.setColorFilter(themeColorInt)
        // ------------------------------------------------

        // 0.1 Botón: Reiniciar Equipo
        findViewById<View>(R.id.btnRebootDevice)?.setOnClickListener {
            reiniciarDispositivo()
        }

        // 0.15 Botón: Activar/Desactivar Navegación del Sistema
        val prefsNav = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val initialNavVisible = prefsNav.getBoolean("SystemNavigationVisible", false)
        actualizarBotonNavegacion(initialNavVisible)
        findViewById<View>(R.id.btnToggleNavigation)?.setOnClickListener {
            val currentVisible = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE).getBoolean("SystemNavigationVisible", false)
            setNavegacionSistema(!currentVisible)
        }

        // 0.2 Botón: Cerrar Aplicación
        findViewById<View>(R.id.btnCloseApp)?.setOnClickListener {
            cerrarAplicacion()
        }

        // 0.3 Botón Regresar
        btnBack?.setOnClickListener {
            finish()
        }

        // 0.4 Botón Home
        btnHome?.setOnClickListener {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
        }

        // 1. Botón: Ajustes básicos (si existe en el layout)
        val basicResId = resources.getIdentifier("btnBasicSettings", "id", packageName)
        if (basicResId != 0) {
            findViewById<LinearLayout>(basicResId)?.setOnClickListener {
                startActivity(Intent(this, BasicSettingsActivity::class.java))
            }
        }

        // 2. Botón: Configuración del LOGOTIPO
        findViewById<LinearLayout>(R.id.btnLogoSettings)?.setOnClickListener {
            startActivity(Intent(this, LogoSettingsActivity::class.java))
        }

        // 3. Botón: Elementos de prueba
        findViewById<LinearLayout>(R.id.btnElementsTest)?.setOnClickListener {
            startActivity(Intent(this, TestElementsActivity::class.java))
        }

        // 4. Botón: Ajustes de usuario
        findViewById<LinearLayout>(R.id.btnUserSettings)?.setOnClickListener {
            startActivity(Intent(this, UserSettingsActivity::class.java))
        }

        // 5. Botón: Configuración de telemedicina
        findViewById<LinearLayout>(R.id.btnTelemedicineSettings)?.setOnClickListener {
            startActivity(Intent(this, TelemedicineSettingsActivity::class.java))
        }

        // 5.1 Botón: Cliente (selección de cliente/sucursal, antes dentro de Telemedicina)
        findViewById<LinearLayout>(R.id.btnClienteSettings)?.setOnClickListener {
            startActivity(Intent(this, ClienteSettingsActivity::class.java))
        }

        findViewById<LinearLayout>(R.id.btnMeasurementParameters)?.setOnClickListener {
            startActivity(Intent(this, MeasurementParametersActivity::class.java))
        }

        // 8. Botón: Información del dispositivo
        findViewById<LinearLayout>(R.id.btnDeviceInfo)?.setOnClickListener {
            startActivity(Intent(this, DeviceInfoActivity::class.java))
        }

        // 9. Botón: Configuración de contraseña
        findViewById<LinearLayout>(R.id.btnPasswordSettings)?.setOnClickListener {
            startActivity(Intent(this, PasswordSettingsActivity::class.java))
        }

        // 10. Botón: Testeo y calibración de micrófono
        findViewById<LinearLayout>(R.id.btnMicTest)?.setOnClickListener {
            startActivity(Intent(this, CalibTestActivity::class.java))
        }

        // 11. Botón: Pantalla publicitaria
        findViewById<LinearLayout>(R.id.btnAdvertisingScreen)?.setOnClickListener {
            startActivity(Intent(this, VideoLoopControlActivity::class.java))
        }

        // 12. Configuración de informes
        findViewById<LinearLayout>(R.id.btnReportSettings)?.setOnClickListener {
            startActivity(Intent(this, ReportSettingsActivity::class.java))
        }

        // 13. Botón: Respaldo (exportar/importar pacientes y mediciones)
        findViewById<LinearLayout>(R.id.btnBackupSettings)?.setOnClickListener {
            startActivity(Intent(this, BackupActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        val btnBack = findViewById<ImageButton>(R.id.btnBackSettings)
        val btnHome = findViewById<ImageButton>(R.id.btnHomeSettings)
        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val savedColorHex = prefs.getString("BackgroundColor", "#31536A") ?: "#31536A"
        val themeColorInt = try {
            Color.parseColor(savedColorHex)
        } catch (_: Exception) {
            Color.parseColor("#31536A")
        }
        btnBack?.setColorFilter(themeColorInt)
        btnHome?.setColorFilter(themeColorInt)
    }

    private fun reiniciarDispositivo() {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_reboot_title)
            .setMessage(R.string.dialog_reboot_msg)
            .setPositiveButton(R.string.btn_yes) { _, _ -> ejecutarReiniciodeEquipo() }
            .setNegativeButton(R.string.btn_no, null)
            .show()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun ejecutarReiniciodeEquipo() {
        var exito = false

        // Intento 1: PowerManager (app de sistema / firma)
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.reboot(null)
            exito = true
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Intento 2: Shell / Root
        if (!exito) {
            try {
                val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot"))
                process.waitFor()
                exito = true
            } catch (e: Exception) {
                try {
                    val process = Runtime.getRuntime().exec("reboot")
                    process.waitFor()
                    exito = true
                } catch (e2: Exception) {
                    e2.printStackTrace()
                }
            }
        }

        // Intento 3: Broadcast
        if (!exito) {
            try {
                val intent = Intent("android.intent.action.REBOOT")
                intent.putExtra("nowait", 1)
                intent.putExtra("interval", 1)
                intent.putExtra("window", 0)
                sendBroadcast(intent)
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(
                    this,
                    "No se pudo reiniciar el dispositivo automáticamente",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun cerrarAplicacion() {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_close_app_title)
            .setMessage(R.string.dialog_close_app_msg)
            .setPositiveButton(R.string.btn_yes) { _, _ -> finishAffinity() }
            .setNegativeButton(R.string.btn_no, null)
            .show()
    }

    private fun actualizarBotonNavegacion(visible: Boolean) {
        val txtNav = findViewById<TextView>(R.id.txtToggleNavigation) ?: return
        val iconNav = findViewById<ImageView>(R.id.iconToggleNavigation)
        if (visible) {
            txtNav.text = "Navegación: ON"
            txtNav.setTextColor(Color.parseColor("#2E7D32"))
            iconNav?.setColorFilter(Color.parseColor("#2E7D32"))
        } else {
            txtNav.text = "Navegación: OFF"
            txtNav.setTextColor(Color.parseColor("#31536A"))
            iconNav?.setColorFilter(Color.parseColor("#31536A"))
        }
    }

    private fun setNavegacionSistema(visible: Boolean) {
        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("SystemNavigationVisible", visible).apply()

        val valKey = if (visible) "1" else "0"
        val hideVal = if (visible) "0" else "1"

        val cmd = "settings put system virtual_keys $valKey; " +
                "settings put system show_virtual_keys $valKey; " +
                "settings put system navigation_bar_show $valKey; " +
                "settings put system system_bar_show $valKey; " +
                "settings put system hide_navigation_bar $hideVal; " +
                "settings put system status_bar_show $valKey; " +
                "settings put system swipe_to_show 0; " +
                "settings put system hidebar_swipe 0; " +
                "settings put system hidebar_button 0; " +
                "settings put system hide_bar_btn 0" +
                // `policy_control` -- la opción que de verdad apaga los
                // botones -- ya NO va aquí: la escribe NavegacionSistema, que
                // primero intenta con WRITE_SECURE_SETTINGS y solo cae a `su`
                // si no lo tiene. Todo este comando depende de root, y en una
                // cabina sin root no llegaba nada al sistema.
                if (visible) "; wm overscan 0,0,0,0" else ""

        lifecycleScope.launch(Dispatchers.IO) {
            // La opción de AOSP primero, que es la que funciona sin root.
            val via = NavegacionSistema.aplicar(this@SettingsActivity, visible)
            // Botones virtuales: va emparejado con el interruptor. Sin root
            // tambien, si el instalador habilito WRITE_SETTINGS.
            NavegacionSistema.aplicarClavesDeFabricante(this@SettingsActivity, visible)
            // Las claves de fabricante después, como refuerzo donde la ROM
            // las respeta. Si no hay root esto no hace nada, y da igual.
            runCatching {
                val process = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                process.waitFor()
            }
            withContext(Dispatchers.Main) {
                actualizarBotonNavegacion(visible)
                LocalBroadcastManager.getInstance(this@SettingsActivity)
                    .sendBroadcast(Intent("ACTION_UPDATE_NAVIGATION"))
                aplicarModoNavegacion()
                val msg = when {
                    via == NavegacionSistema.Via.NINGUNA && !visible ->
                        "⚠ Botones ocultos solo dentro de MOSI: falta el permiso del sistema"
                    visible -> "✅ Navegación del sistema activada y fija"
                    else -> "🔒 Navegación ocultada y bloqueada"
                }
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }
}
