package com.sybi.mosi.integration

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Lleva a la bitacora del panel cuatro momentos de la app: cuando arranca,
 * cuando pasa a segundo plano, cuando vuelve al frente y cuando se cierra.
 *
 * Por que con [Application.ActivityLifecycleCallbacks] y no con
 * ProcessLifecycleOwner: el segundo necesita una dependencia nueva
 * (lifecycle-process) y aqui no hace falta. Contar las actividades iniciadas da
 * lo mismo, y el proyecto ya usa este mecanismo en
 * [com.sybi.mosi.updater.EstadoQuiosco].
 *
 * Dos cosas que conviene saber antes de leer el codigo:
 *
 * 1. **Android no avisa de que un proceso se muere.** onTerminate solo se llama
 *    en el emulador. Lo que si se puede saber es que la app estaba en primer
 *    plano la ultima vez y aparecio apagada: eso es un cierre que nadie pidio
 *    -- un fallo, un ANR o un corte de luz -- y se reporta al arrancar, que es
 *    la primera ocasion que hay de contarlo.
 *
 * 2. **Un paso fugaz por segundo plano no es noticia.** Un dialogo del sistema o
 *    una pantalla de permisos sacan la app del frente un segundo. Por eso el
 *    paso a segundo plano no se manda al momento: se encola con un retraso, y
 *    si la app vuelve antes de que venza, no se reporta ni la ida ni la vuelta.
 */
object MosiCicloVida : Application.ActivityLifecycleCallbacks {

    private const val TAG = "MosiCicloVida"
    private const val PREFS = "mosi_ciclo_vida"
    private const val KEY_EN_PRIMER_PLANO = "en_primer_plano"
    private const val KEY_FONDO_DESDE = "fondo_desde"

    /** Lo que tiene que aguantar la app fuera del frente para que cuente. */
    private const val SEGUNDOS_PARA_CONTAR = 15L

    /** Actividades iniciadas ahora mismo. Cero significa fuera del frente. */
    private var iniciadas = 0

    /** El arranque ya reporto que la app esta viva: la primera subida al frente no se repite. */
    private var primeraSubidaHecha = false

    fun registrar(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
        val prefs = prefs(app)
        // Si la sesion anterior se quedo en primer plano, nadie cerro la app:
        // se murio. Se cuenta ahora, que es la primera oportunidad.
        if (prefs.getBoolean(KEY_EN_PRIMER_PLANO, false)) {
            reportar(app, "app_caida", "La sesion anterior quedo en primer plano y el proceso ya no estaba.")
        }
        prefs.edit().putBoolean(KEY_EN_PRIMER_PLANO, false).putLong(KEY_FONDO_DESDE, 0L).apply()
        reportar(app, "app_arranque", null)
    }

    override fun onActivityStarted(activity: Activity) {
        iniciadas++
        if (iniciadas != 1) return
        val app = activity.applicationContext
        val prefs = prefs(app)
        prefs.edit().putBoolean(KEY_EN_PRIMER_PLANO, true).apply()

        val fondoDesde = prefs.getLong(KEY_FONDO_DESDE, 0L)
        prefs.edit().putLong(KEY_FONDO_DESDE, 0L).apply()
        if (!primeraSubidaHecha) {
            // La primera subida es la del arranque, que ya se conto.
            primeraSubidaHecha = true
            return
        }
        if (fondoDesde > 0L && (System.currentTimeMillis() - fondoDesde) / 1000 < SEGUNDOS_PARA_CONTAR) {
            // Volvio antes de que el paso a segundo plano se diera por bueno:
            // se cancela aquel y este no se manda. No paso nada que contar.
            WorkManager.getInstance(app).cancelUniqueWork(TRABAJO_FONDO)
            return
        }
        reportar(app, "app_primer_plano", null)
    }

    override fun onActivityStopped(activity: Activity) {
        iniciadas--
        if (iniciadas > 0) return
        iniciadas = 0
        // Un giro de pantalla destruye y recrea la actividad; eso no es salir
        // del frente, y no tiene que acabar en la bitacora.
        if (activity.isChangingConfigurations) return
        val app = activity.applicationContext
        val ahora = System.currentTimeMillis()
        prefs(app).edit().putBoolean(KEY_EN_PRIMER_PLANO, false).putLong(KEY_FONDO_DESDE, ahora).apply()
        encolar(app, "app_segundo_plano", null, SEGUNDOS_PARA_CONTAR, TRABAJO_FONDO)
    }

    override fun onActivityDestroyed(activity: Activity) {
        // La pantalla raiz terminando es lo mas cerca que deja Android de un
        // "se cerro la app". No es infalible -- matar el proceso no pasa por
        // aqui --, y para ese caso esta la deteccion de caida del arranque.
        if (!activity.isFinishing || !activity.isTaskRoot) return
        val app = activity.applicationContext
        prefs(app).edit().putBoolean(KEY_EN_PRIMER_PLANO, false).putLong(KEY_FONDO_DESDE, 0L).commit()
        reportar(app, "app_cierre", null)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private const val TRABAJO_FONDO = "mosi-ciclo-fondo"

    /**
     * Pone un evento de la app en cola. Publico porque no solo lo usa el ciclo
     * de vida: la medicion que se queda a medias entra por aqui, y el mecanismo
     * -- WorkManager con request_id idempotente -- es el mismo.
     */
    fun reportar(context: Context, tipo: String, detalle: String?) {
        encolar(context, tipo, detalle, 0L, null)
    }

    /**
     * Siempre por WorkManager, nunca una llamada directa: estos eventos ocurren
     * justo cuando la app se esta apagando, que es el peor momento para esperar
     * una respuesta de red. El Worker sobrevive a que el proceso muera.
     */
    private fun encolar(context: Context, tipo: String, detalle: String?, retrasoSegundos: Long, nombre: String?) {
        val datos: Data = workDataOf(
            MosiEventoAppWorker.KEY_TIPO to tipo,
            MosiEventoAppWorker.KEY_DETALLE to detalle,
            MosiEventoAppWorker.KEY_REQUEST_ID to UUID.randomUUID().toString(),
        )
        val peticion = OneTimeWorkRequestBuilder<MosiEventoAppWorker>()
            .setInputData(datos)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .apply { if (retrasoSegundos > 0) setInitialDelay(retrasoSegundos, TimeUnit.SECONDS) }
            .build()
        val wm = WorkManager.getInstance(context.applicationContext)
        if (nombre != null) wm.enqueueUniqueWork(nombre, ExistingWorkPolicy.REPLACE, peticion)
        else wm.enqueue(peticion)
        Log.d(TAG, "Evento de ciclo de vida encolado: $tipo")
    }
}

/** Entrega de un evento de la app, con request_id idempotente. */
class MosiEventoAppWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!MosiSecureStore.estaActivado(applicationContext)) return Result.success()
        val tipo = inputData.getString(KEY_TIPO).orEmpty()
        if (tipo.isBlank()) return Result.failure()
        val requestId = inputData.getString(KEY_REQUEST_ID) ?: UUID.randomUUID().toString()

        return try {
            MosiApiClient(applicationContext).reportarEventoApp(
                evento = tipo,
                detalle = inputData.getString(KEY_DETALLE),
                requestId = requestId,
            )
            Result.success()
        } catch (e: MosiApiException) {
            // 422 es un servidor que todavia no conoce estos eventos: reintentar
            // no lo va a arreglar, y no vale la pena gastar bateria en ello.
            if (e.statusCode == 401 || e.statusCode == 403 || e.statusCode == 422) Result.failure()
            else Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_TIPO = "tipo"
        const val KEY_DETALLE = "detalle"
        const val KEY_REQUEST_ID = "request_id"
    }
}
