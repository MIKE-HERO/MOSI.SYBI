package com.sybi.mosi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.localbroadcastmanager.content.LocalBroadcastManager

class SettingsActivity : BaseActivity() {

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

        // Cargar el color guardado al inicio
        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val isMulticolor = prefs.getBoolean("MulticolorEnabled", false)
        val savedColorHex = if (isMulticolor) {
            prefs.getString("MulticolorColorVivo", null)
                ?: prefs.getString("BackgroundColor", "#31536A")
                ?: "#31536A"
        } else {
            prefs.getString("BackgroundColor", "#31536A")
                ?: "#31536A"
        }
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
        val isMulticolor = prefs.getBoolean("MulticolorEnabled", false)
        val savedColorHex = if (isMulticolor) {
            prefs.getString("MulticolorColorVivo", null)
                ?: prefs.getString("BackgroundColor", "#31536A")
                ?: "#31536A"
        } else {
            prefs.getString("BackgroundColor", "#31536A")
                ?: "#31536A"
        }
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
}
