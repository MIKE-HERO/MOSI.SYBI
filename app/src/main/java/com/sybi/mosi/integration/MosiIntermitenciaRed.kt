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
import com.sybi.mosi.network.ConnectivityStatusProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Intermitencias del servicio de internet en la cabina.
 *
 * El caido no se puede avisar cuando ocurre -- justamente no hay red para
 * avisarlo --, asi que se anota la hora en que empezo y se guarda en disco. El
 * evento se arma y se manda cuando la conexion vuelve, ya con las dos horas: a
 * que hora se perdio y a que hora se restablecio.
 *
 * La marca vive en SharedPreferences y no en memoria porque la cabina puede
 * reiniciarse o el proceso morir durante el corte: al arrancar, [revisarPendiente]
 * encuentra la marca y cierra el incidente que quedo abierto.
 */
object MosiIntermitenciaRed {

    private const val TAG = "MosiIntermitenciaRed"
    private const val PREFS = "MosiRedIntermitencia"
    private const val KEY_INICIO = "offline_inicio_ms"

    /**
     * Cortes mas breves que esto no se reportan. Cambiar de Wi-Fi a ethernet, o
     * que el router reasocie, produce huecos de pocos segundos que no son una
     * caida del servicio: si se mandaran todos, el panel se llenaria de ruido y
     * las intermitencias reales se perderian entre ellos.
     */
    private const val MINIMO_SEGUNDOS = 20L

    /** Se perdio la conexion. Solo anota la hora; el envio viene despues. */
    fun registrarPerdida(context: Context) {
        val app = context.applicationContext
        // onLost llega por cada red que se cae, y una cabina puede tener dos.
        // Si todavia queda internet por otra interfaz no hubo corte de servicio.
        if (hayInternet(app)) return
        val prefs = prefs(app)
        if (prefs.getLong(KEY_INICIO, 0L) > 0L) return
        prefs.edit().putLong(KEY_INICIO, System.currentTimeMillis()).commit()
        Log.w(TAG, "⚠️ Inicio de intermitencia anotado")
    }

    /** Volvio la conexion: cierra el incidente abierto y lo pone en cola. */
    fun registrarRecuperacion(context: Context) {
        val app = context.applicationContext
        val prefs = prefs(app)
        val inicioMs = prefs.getLong(KEY_INICIO, 0L)
        if (inicioMs <= 0L) return
        // commit y no apply: si el proceso muere aqui, lo que no puede pasar es
        // que la marca siga puesta y el mismo corte se reporte dos veces.
        prefs.edit().remove(KEY_INICIO).commit()

        val finMs = System.currentTimeMillis()
        val duracion = (finMs - inicioMs) / 1000
        if (duracion < MINIMO_SEGUNDOS) {
            Log.d(TAG, "Corte de $duracion s descartado por breve")
            return
        }
        Log.i(TAG, "🌐 Intermitencia cerrada: $duracion s sin servicio")
        MosiIntermitenciaRedWorker.encolar(app, inicioMs, finMs, duracion)
    }

    /**
     * Al arrancar la app: si quedo un corte abierto y ya hay internet, es que la
     * conexion volvio mientras la cabina estaba apagada o el proceso muerto, y
     * nadie llamo a [registrarRecuperacion]. Se cierra ahora.
     */
    fun revisarPendiente(context: Context) {
        val app = context.applicationContext
        if (prefs(app).getLong(KEY_INICIO, 0L) <= 0L) return
        if (!hayInternet(app)) return
        registrarRecuperacion(app)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun hayInternet(context: Context): Boolean = runCatching {
        ConnectivityStatusProvider.get(context).internetAvailable
    }.getOrDefault(false)

    fun formatoIso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            .apply { timeZone = TimeZone.getDefault() }
            .format(Date(ms))
}

/**
 * Entrega durable del evento de intermitencia, con request_id idempotente.
 *
 * Es un Worker por el mismo motivo que los eventos de telemedicina: la red
 * acaba de volver y puede volver a irse a media llamada. WorkManager lo
 * reintenta hasta que el servidor lo acepte, aunque la app se haya cerrado.
 */
class MosiIntermitenciaRedWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!MosiSecureStore.estaActivado(applicationContext)) return Result.success()
        val inicioMs = inputData.getLong(KEY_INICIO, 0L)
        val finMs = inputData.getLong(KEY_FIN, 0L)
        val requestId = inputData.getString(KEY_REQUEST_ID).orEmpty()
        if (inicioMs <= 0L || finMs <= 0L || requestId.isBlank()) return Result.failure()

        // Cuanto hace que paso cada extremo, medido AHORA, al mandarlo. Son dos
        // restas sobre el mismo reloj, asi que valen aunque ese reloj este en
        // una hora o una zona equivocada; el servidor las ancla a la suya.
        val ahora = System.currentTimeMillis()
        val haceInicio = ((ahora - inicioMs) / 1000).coerceAtLeast(0L)
        val haceFin = ((ahora - finMs) / 1000).coerceAtLeast(0L)

        return try {
            MosiApiClient(applicationContext).reportarIntermitenciaRed(
                incidenteId = inputData.getString(KEY_INCIDENTE).orEmpty(),
                inicioIso = MosiIntermitenciaRed.formatoIso(inicioMs),
                finIso = MosiIntermitenciaRed.formatoIso(finMs),
                duracionSegundos = inputData.getLong(KEY_DURACION, (finMs - inicioMs) / 1000),
                haceSegundosInicio = haceInicio,
                haceSegundosFin = haceFin,
                requestId = requestId
            )
            Result.success()
        } catch (e: MosiApiException) {
            if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 422) Result.failure()
            else Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val KEY_INCIDENTE = "incidente"
        private const val KEY_INICIO = "inicio_ms"
        private const val KEY_FIN = "fin_ms"
        private const val KEY_DURACION = "duracion_segundos"
        private const val KEY_REQUEST_ID = "request_id"

        fun encolar(context: Context, inicioMs: Long, finMs: Long, duracionSegundos: Long) {
            if (!MosiSecureStore.estaActivado(context)) return
            // El identificador del incidente sale de la hora en que empezo: dos
            // cortes distintos no pueden empezar en el mismo milisegundo, y asi
            // un reintento tardio nunca se confunde con un corte nuevo.
            val incidenteId = "red-$inicioMs"
            val datos = workDataOf(
                KEY_INCIDENTE to incidenteId,
                KEY_INICIO to inicioMs,
                KEY_FIN to finMs,
                KEY_DURACION to duracionSegundos,
                KEY_REQUEST_ID to UUID.randomUUID().toString()
            )
            val trabajo = OneTimeWorkRequestBuilder<MosiIntermitenciaRedWorker>()
                .setInputData(datos)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "mosi-intermitencia-$incidenteId",
                ExistingWorkPolicy.KEEP,
                trabajo
            )
        }
    }
}
