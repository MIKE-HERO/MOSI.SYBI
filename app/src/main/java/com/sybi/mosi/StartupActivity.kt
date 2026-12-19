package com.sybi.mosi

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sybi.mosi.helpers.FaceBiometricsCache
import com.sybi.mosi.integration.MosiSecureStore
import com.sybi.mosi.integration.MosiTelemetryWorker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class StartupActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "StartupActivity"
        private const val MIN_LOADING_DURATION_MS = 5000L
        private const val MAX_LOADING_DURATION_MS = 10000L
    }

    private lateinit var tvStartupStatus: TextView
    @Volatile private var hasNavigated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_startup)

        tvStartupStatus = findViewById(R.id.tvStartupStatus)

        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)

        Log.i(TAG, "🚀 [STARTUP] Pantalla de inicio cargada. Iniciando secuencia de arranque...")

        startInitialization()
    }

    private fun startInitialization() {
        val startTime = System.currentTimeMillis()

        // 1. Hilo de respaldo (Timer de seguridad incondicional a los 10 segundos)
        lifecycleScope.launch(Dispatchers.Main) {
            delay(MAX_LOADING_DURATION_MS)
            if (!hasNavigated) {
                Log.w(TAG, "⏰ [STARTUP] Alcanzado límite máximo de 10 segundos. Forzando navegación...")
                navigateToNextScreen()
            }
        }

        // 2. Tareas de inicialización
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                Log.d(TAG, "🔌 [STARTUP 1/4] Conectando puertos seriales y periféricos...")
                updateStatus("Conectando dispositivos periféricos y puertos seriales...")
                runCatching {
                    val devicePrefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
                    DeviceDefaults.ensureDefaultPorts(devicePrefs)
                    startService(Intent(this@StartupActivity, SerialService::class.java))
                }.onFailure { Log.e(TAG, "Error iniciando SerialService: ${it.message}") }
                delay(300)

                Log.d(TAG, "🔌 [STARTUP 2/4] Inicializando USB...")
                updateStatus("Inicializando dispositivos USB...")
                runCatching {
                    val devicePrefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
                    if (devicePrefs.getBoolean("device_oxigeno", true)) {
                        UsbOxygenManager.getInstance(this@StartupActivity).init()
                    }
                }.onFailure { Log.e(TAG, "Error inicializando USB: ${it.message}") }
                delay(300)

                Log.d(TAG, "👤 [STARTUP 3/4] Cargando datos biométricos de pacientes...")
                updateStatus("Cargando datos biométricos para el reconocimiento facial...")
                if (!FaceBiometricsCache.isLoaded()) {
                    val deferred = CompletableDeferred<Unit>()
                    FaceBiometricsCache.preload(this@StartupActivity) {
                        deferred.complete(Unit)
                    }
                    withTimeoutOrNull(3000L) {
                        deferred.await()
                    }
                }
                delay(300)

                Log.d(TAG, "🌐 [STARTUP 4/4] Verificando estado del quiosco...")
                updateStatus("Comprobando estado del sistema...")
                val isActivated = MosiSecureStore.estaActivado(this@StartupActivity)
                if (isActivated) {
                    runCatching {
                        val telePrefs = getSharedPreferences("TelemedicinePrefs", Context.MODE_PRIVATE)
                        val idSucursal = telePrefs.getString("id_sucursal", "").orEmpty()
                        val idCliente = telePrefs.getString("id_cliente", "").orEmpty()
                        if (idSucursal.isNotBlank() || idCliente.isNotBlank()) {
                            ClienteLogoCache.purgarOverridesHeredados(this@StartupActivity)
                            LogoSyncHelper.sincronizarLogoDeCliente(this@StartupActivity, idSucursal, idCliente)
                        }
                        MosiTelemetryWorker.schedule(this@StartupActivity, 0L)
                    }.onFailure { Log.w(TAG, "Advertencia en tareas secundarias: ${it.message}") }
                }

                updateStatus("¡Inicialización completada con éxito!")
                Log.i(TAG, "✅ [STARTUP] Inicialización de tareas finalizada exitosamente.")

            } catch (e: Exception) {
                Log.e(TAG, "⚠️ [STARTUP] Excepción durante inicialización: ${e.message}", e)
            } finally {
                // Respetar la duración mínima de 5 segundos
                val elapsed = System.currentTimeMillis() - startTime
                if (elapsed < MIN_LOADING_DURATION_MS) {
                    delay(MIN_LOADING_DURATION_MS - elapsed)
                }

                // Usar NonCancellable para garantizar que se ejecute la navegación aun si la corrutina fue cancelada
                withContext(NonCancellable + Dispatchers.Main) {
                    Log.d(TAG, "🚀 [STARTUP] Solicitando navegación a pantalla posterior (elapsed: ${System.currentTimeMillis() - startTime}ms)")
                    navigateToNextScreen()
                }
            }
        }
    }

    @Synchronized
    private fun navigateToNextScreen() {
        if (hasNavigated) return
        hasNavigated = true

        if (isFinishing || isDestroyed) return
        val isActivated = MosiSecureStore.estaActivado(this@StartupActivity)
        Log.i(TAG, "🔀 [STARTUP] Navegando a pantalla final. Activado: $isActivated")
        val intent = if (isActivated) {
            Intent(this@StartupActivity, MainActivity::class.java)
        } else {
            Intent(this@StartupActivity, com.sybi.mosi.integration.MosiActivationActivity::class.java)
        }
        startActivity(intent)
        finish()
    }

    private suspend fun updateStatus(message: String) {
        withContext(NonCancellable + Dispatchers.Main) {
            tvStartupStatus.text = message
        }
    }
}
