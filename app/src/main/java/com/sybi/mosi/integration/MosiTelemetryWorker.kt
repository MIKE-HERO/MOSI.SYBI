package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sybi.mosi.database.AppDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

class MosiTelemetryWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "MosiTelemetryWorker"
        private const val UNIQUE_WORK = "mosi-telemetry-next"
        private const val KEY_REQUEST_ID = "request_id"

        fun schedule(context: Context, delaySeconds: Long = 0L) {
            val activated = MosiSecureStore.estaActivado(context)
            Log.d(TAG, "📡 [LATIDO] Solicitando programar telemetría. Activado: $activated, delay: ${delaySeconds}s")
            if (!activated) {
                Log.w(TAG, "⚠️ [LATIDO] No se puede programar telemetría: la cabina no está activada (sin token MLMOSI_)")
                return
            }
            val requestId = UUID.randomUUID().toString()
            Log.d(TAG, "📡 [LATIDO] Creando WorkRequest con request_id: $requestId")
            val request = OneTimeWorkRequestBuilder<MosiTelemetryWorker>()
                .setInputData(workDataOf(KEY_REQUEST_ID to requestId))
                .setInitialDelay(delaySeconds.coerceAtLeast(0L), TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK,
                ExistingWorkPolicy.REPLACE,
                request
            )
            Log.d(TAG, "✅ [LATIDO] Trabajo de telemetría encolado correctamente en WorkManager.")
        }
    }

    override suspend fun doWork(): Result {
        val activated = MosiSecureStore.estaActivado(applicationContext)
        val serial = runCatching { MosiSecureStore.serialActivado(applicationContext) }.getOrElse { "error" }
        Log.d(TAG, "🚀 [LATIDO] Ejecutando doWork() de MosiTelemetryWorker. Activado: $activated, Serial: $serial")

        if (!activated) {
            Log.w(TAG, "⚠️ [LATIDO] doWork abortado: cabina no activada.")
            return Result.success()
        }

        return try {
            val api = MosiApiClient(applicationContext)
            val database = AppDatabase.getInstance(applicationContext)
            val pendingPacientes = database.pacienteDao().contarPendientesSincronizacion()
            val pendingResultados = database.resultadoDao().contarPendientesSincronizacion()
            val pending = pendingPacientes + pendingResultados
            val requestId = inputData.getString(KEY_REQUEST_ID) ?: "desconocido"

            Log.d(TAG, "📊 [LATIDO] Datos recolectados - Pendientes sync: $pending (Pacientes: $pendingPacientes, Resultados: $pendingResultados). RequestID: $requestId")

            val sensors = sensorStatus()
            val telemetryJson = api.technicalTelemetry(pending, 0, sensors)
            val ruta = MosiSecureStore.rutaTelemetria(applicationContext)
            Log.d(TAG, "🌐 [LATIDO] Enviando telemetría al servidor. Ruta: $ruta, Serial: $serial")

            api.enviarTelemetria(requestId, telemetryJson)

            val now = api.nowIso()
            MosiSecureStore.guardarUltimaSincronizacion(applicationContext, now)
            val interval = MosiSecureStore.intervaloSegundos(applicationContext)
            Log.d(TAG, "✅ [LATIDO] ¡Latido enviado exitosamente! Última sync: $now. Reprogramando próximo latido en ${interval}s.")

            schedule(applicationContext, interval)
            Result.success()
        } catch (e: MosiApiException) {
            Log.e(TAG, "❌ [LATIDO] MosiApiException al enviar telemetría: ${e.message} (HTTP code: ${e.statusCode})", e)
            if (e.statusCode == 401 || e.statusCode == 403) {
                Log.e(TAG, "🔒 [LATIDO] Error de autenticación (${e.statusCode}). Marcando como FAILURE y borrando activación.")
                Result.failure()
            } else {
                Log.w(TAG, "🔄 [LATIDO] Error recuperable (${e.message}). Solicitando RETRY de WorkManager.")
                Result.retry()
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ [LATIDO] Excepción inesperada al enviar telemetría: ${e.javaClass.simpleName}: ${e.message}", e)
            Log.w(TAG, "🔄 [LATIDO] Solicitando RETRY por excepción inesperada.")
            Result.retry()
        }
    }

    private fun sensorStatus(): JSONArray {
        val prefs = applicationContext.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        val definitions = listOf(
            Triple("bascula", "device_altura_peso", "device_altura_peso_port"),
            Triple("presion", "device_presion", "device_presion_port"),
            Triple("temperatura", "device_temperatura", "device_temperatura_port"),
            Triple("oximetro", "device_oxigeno", "device_oxigeno_port"),
            Triple("tarjeta_ic", "device_ic_card", "device_ic_card_port")
        )
        return JSONArray().apply {
            definitions.forEach { (name, enabledKey, portKey) ->
                val enabled = prefs.getBoolean(enabledKey, true)
                val configured = !prefs.getString(portKey, "").isNullOrBlank()
                put(JSONObject()
                    .put("nombre", name)
                    .put("conectado", enabled && configured)
                    .put("estado", when {
                        !enabled -> "deshabilitado"
                        configured -> "configurado"
                        else -> "sin_puerto"
                    }))
            }
        }
    }
}
