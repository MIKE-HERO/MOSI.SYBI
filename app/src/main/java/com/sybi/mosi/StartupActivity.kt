package com.sybi.mosi

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sybi.mosi.helpers.FaceBiometricsCache
import com.sybi.mosi.integration.MosiApiClient
import com.sybi.mosi.integration.MosiSecureStore
import com.sybi.mosi.integration.MosiTelemetryWorker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StartupActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "StartupActivity"
        private const val MIN_LOADING_DURATION_MS = 5000L
    }

    private lateinit var tvStartupStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_startup)

        tvStartupStatus = findViewById(R.id.tvStartupStatus)

        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)

        startInitialization()
    }

    private fun startInitialization() {
        val startTime = System.currentTimeMillis()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // 1. Conectar dispositivos periféricos y puertos seriales
                updateStatus("Conectando dispositivos periféricos y puertos seriales...")
                val devicePrefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
                DeviceDefaults.ensureDefaultPorts(devicePrefs)
                startService(Intent(this@StartupActivity, SerialService::class.java))
                delay(400)

                // 2. Inicializar USB
                updateStatus("Inicializando dispositivos USB...")
                if (devicePrefs.getBoolean("device_oxigeno", true)) {
                    val usbManager = UsbOxygenManager.getInstance(this@StartupActivity)
                    usbManager.init()
                }
                delay(300)

                // 3. Cargar datos biométricos
                updateStatus("Cargando datos biométricos para el reconocimiento facial...")
                if (FaceBiometricsCache.isLoaded()) {
                    // Ya cargado
                } else {
                    val deferred = CompletableDeferred<Unit>()
                    FaceBiometricsCache.preload(this@StartupActivity) {
                        deferred.complete(Unit)
                    }
                    deferred.await()
                }
                delay(300)

                // 4. Comprobando conexión con el servidor y sincronizando datos/logo del cliente
                updateStatus("Comprobando conexión con el servidor y sincronizando datos del cliente...")
                val isActivated = MosiSecureStore.estaActivado(this@StartupActivity)
                if (isActivated) {
                    try {
                        val telePrefs = getSharedPreferences("TelemedicinePrefs", Context.MODE_PRIVATE)
                        val idSucursal = telePrefs.getString("id_sucursal", "").orEmpty()
                        val idCliente = telePrefs.getString("id_cliente", "").orEmpty()
                        if (idSucursal.isNotBlank() || idCliente.isNotBlank()) {
                            ClienteLogoCache.purgarOverridesHeredados(this@StartupActivity)
                            LogoSyncHelper.sincronizarLogoDeCliente(this@StartupActivity, idSucursal, idCliente)
                        }
                        MosiTelemetryWorker.schedule(this@StartupActivity, 0L)
                    } catch (e: Exception) {
                        Log.w(TAG, "Advertencia al sincronizar o verificar latido con servidor: ${e.message}")
                    }
                } else {
                    try {
                        val api = MosiApiClient(this@StartupActivity)
                        api.verificarServidorInstalacion()
                    } catch (e: Exception) {
                        Log.w(TAG, "Advertencia de conexión con servidor de instalación: ${e.message}")
                    }
                }

                updateStatus("¡Inicialización completada con éxito!")

                // Asegurar duración mínima de 5 segundos
                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed < MIN_LOADING_DURATION_MS) {
                    delay(MIN_LOADING_DURATION_MS - elapsed)
                }

                // 5. Transición a MainActivity o Pantalla de Activación
                withContext(Dispatchers.Main) {
                    val intent = if (com.sybi.mosi.integration.MosiActivationActivity
                            .puedeContinuarSinActivar(this@StartupActivity)) {
                        Intent(this@StartupActivity, MainActivity::class.java)
                    } else {
                        Intent(this@StartupActivity, com.sybi.mosi.integration.MosiActivationActivity::class.java)
                    }
                    startActivity(intent)
                    finish()
                }

            } catch (e: Throwable) {
                Log.e(TAG, "Error durante la inicialización en arranque: ${e.message}", e)
                updateStatus("Error en inicialización: ${e.message}. Continuando...")

                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed < MIN_LOADING_DURATION_MS) {
                    delay(MIN_LOADING_DURATION_MS - elapsed)
                }

                withContext(Dispatchers.Main) {
                    val intent = if (com.sybi.mosi.integration.MosiActivationActivity
                            .puedeContinuarSinActivar(this@StartupActivity)) {
                        Intent(this@StartupActivity, MainActivity::class.java)
                    } else {
                        Intent(this@StartupActivity, com.sybi.mosi.integration.MosiActivationActivity::class.java)
                    }
                    startActivity(intent)
                    finish()
                }
            }
        }
    }

    private suspend fun updateStatus(message: String) {
        withContext(Dispatchers.Main) {
            tvStartupStatus.text = message
        }
    }
}
