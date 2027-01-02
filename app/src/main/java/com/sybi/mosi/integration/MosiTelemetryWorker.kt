package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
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
        private const val TRABAJO_PERIODICO = "mosi-telemetry-periodico"
        private const val KEY_REQUEST_ID = "request_id"
        private const val KEY_PERIODICO = "periodico"

        /** 15 min es el minimo que admite WorkManager para trabajo periodico. */
        private const val PERIODO_MINUTOS = 15L
        private const val FLEX_MINUTOS = 5L

        private const val PREFS_RED = "TelemetriaRed"
        private const val KEY_ULTIMA_VELOCIDAD = "ultima_medicion_velocidad_ms"

        /**
         * Cada cuanto se corre el test de velocidad real.
         *
         * No va en cada latido a proposito. El test descarga 5 MB y sube 1 MB;
         * en la pantalla principal se late cada 2 minutos, asi que medir siempre
         * serian unos 4 GB al mes por cabina solo en diagnostico. Cada 6 horas
         * da cuatro muestras al dia -- suficiente para ver si el internet de una
         * cabina esta mal -- por unos 24 MB diarios.
         *
         * Los campos baratos (IP, MAC, interfaz, senal, capacidad del enlace) si
         * van en todos los latidos: no cuestan trafico.
         */
        private const val VELOCIDAD_CADA_MS = 6L * 60L * 60L * 1000L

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

        /**
         * Latido periódico de respaldo, cada 15 minutos.
         *
         * El latido normal es una cadena: cada envío correcto programa el siguiente desde
         * doWork(). Eso funciona mientras la cadena no se rompa, pero tiene un punto frágil:
         * un 401 o un 403 devuelve Result.failure() y ahí la cadena muere para siempre. No
         * se reprograma nada, y la cabina deja de reportar hasta que alguien vuelva a la
         * pantalla principal -- que es justo lo que no pasa en una cabina desatendida.
         *
         * Este trabajo periódico no depende de la cadena ni de ninguna pantalla: WorkManager
         * lo repite por su cuenta, sobrevive a que muera el proceso y se reprograma solo tras
         * reiniciar el equipo. Con KEEP no pisa al que ya esté encolado, así que llamarlo en
         * cada arranque es inofensivo.
         *
         * No sustituye a la cadena, le pone suelo: en la pantalla principal se sigue latiendo
         * cada 2 minutos y esto solo entra cuando lo otro falla.
         */
        fun programarPeriodico(context: Context) {
            if (!MosiSecureStore.estaActivado(context)) {
                Log.w(TAG, "⚠️ [LATIDO] Cabina no activada: no se programa el latido periódico")
                return
            }
            val request = PeriodicWorkRequestBuilder<MosiTelemetryWorker>(
                PERIODO_MINUTOS, TimeUnit.MINUTES,
                FLEX_MINUTOS, TimeUnit.MINUTES
            )
                .setInputData(workDataOf(KEY_PERIODICO to true))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                TRABAJO_PERIODICO,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            Log.d(TAG, "✅ [LATIDO] Latido periódico de respaldo programado cada $PERIODO_MINUTOS min")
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
            // "Por sincronizar" = SOLO resultados (mediciones). Los pacientes NO se
            // cuentan: nada en la app marca un paciente como sincronizado (no hay
            // ruta de subida propia; viajan con la medicion), asi que su contador
            // nunca bajaba y el panel se quedaba clavado en un numero que no se
            // quitaba aunque todo hubiera llegado al servidor. pendingPacientes se
            // conserva solo para el log de diagnostico.
            val pending = pendingResultados
            // Uno nuevo por ejecución. El servidor descarta por request_id repetido, así que
            // un valor fijo -- el del trabajo periódico, que no puede cambiar su inputData --
            // convertiría todos los latidos menos el primero en duplicados silenciosos.
            val requestId = inputData.getString(KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString()

            Log.d(TAG, "📊 [LATIDO] Datos recolectados - Pendientes sync (solo resultados): $pending (Resultados: $pendingResultados; Pacientes sin marcar, no se cuentan: $pendingPacientes). RequestID: $requestId")

            val sensors = sensorStatus()
            val velocidad = medirVelocidadSiToca()
            val telemetryJson = api.technicalTelemetry(pending, 0, sensors, velocidad)
            val ruta = MosiSecureStore.rutaTelemetria(applicationContext)
            Log.d(TAG, "🌐 [LATIDO] Enviando telemetría al servidor. Ruta: $ruta, Serial: $serial")

            api.enviarTelemetria(requestId, telemetryJson)

            val now = api.nowIso()
            MosiSecureStore.guardarUltimaSincronizacion(applicationContext, now)
            val interval = MosiSecureStore.intervaloSegundos(applicationContext)
            Log.d(TAG, "✅ [LATIDO] ¡Latido enviado exitosamente! Última sync: $now. Reprogramando próximo latido en ${interval}s.")

            // Solo encadena el latido normal. Si lo hiciera también el periódico, cada
            // ejecución suya abriría una cadena nueva y acabarían solapándose.
            if (inputData.getBoolean(KEY_PERIODICO, false)) {
                Log.d(TAG, "🔁 [LATIDO] Era el latido periódico de respaldo: no encadena otro.")
            } else {
                schedule(applicationContext, interval)
            }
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

    /**
     * Corre el test de velocidad solo si ya paso el intervalo. Devuelve null
     * cuando no toca, y el latido entonces no manda campos de velocidad en vez
     * de mandarlos vacios.
     *
     * La marca de tiempo se guarda antes de medir, no despues: si el test se
     * cuelga o la cabina se reinicia a medias, el siguiente latido no vuelve a
     * intentarlo de inmediato. Un hueco en las graficas es mejor que una cabina
     * descargando 5 MB cada dos minutos.
     */
    private suspend fun medirVelocidadSiToca(): com.sybi.mosi.SpeedTestHelper.ResultadoSpeedTest? {
        val prefs = applicationContext.getSharedPreferences(PREFS_RED, Context.MODE_PRIVATE)
        val ultima = prefs.getLong(KEY_ULTIMA_VELOCIDAD, 0L)
        val ahora = System.currentTimeMillis()
        // Un reloj que salta hacia atras (NTP al arrancar) dejaria 'ultima' en el
        // futuro y bloquearia la medicion para siempre: se trata como vencida.
        if (ultima in 1..ahora && ahora - ultima < VELOCIDAD_CADA_MS) {
            Log.d(TAG, "⏭️ [LATIDO] Test de velocidad omitido: se midio hace ${(ahora - ultima) / 60000} min")
            return null
        }
        prefs.edit().putLong(KEY_ULTIMA_VELOCIDAD, ahora).apply()
        return try {
            Log.d(TAG, "🌐 [LATIDO] Midiendo velocidad real para la telemetria...")
            com.sybi.mosi.SpeedTestHelper.ejecutarTest()
        } catch (e: Exception) {
            // El latido vale mas que la medicion: si el test falla, se manda sin ella.
            Log.w(TAG, "⚠️ [LATIDO] El test de velocidad fallo, el latido sigue sin el: ${e.message}")
            null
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
