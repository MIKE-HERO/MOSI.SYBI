package com.sybi.mosi.updater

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
import com.sybi.mosi.integration.MosiTelemedicineSession
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Decide CUANDO se aplica una actualizacion opcional.
 *
 * Una obligatoria no pasa por aqui: se instala y punto. Para las opcionales se le muestra al
 * operador el aviso de tres opciones ([UpdatePromptActivity]):
 *
 *   - Actualizar ahora -> va directo a [UpdateActivity].
 *   - Posponer         -> no se vuelve a preguntar durante [HORAS_POSPONER].
 *   - Programar        -> queda agendada a [HORA_PROGRAMADA_POR_DEFECTO]:00 del dia en curso
 *                         si aun no ha pasado esa hora, o del dia siguiente si ya paso.
 *
 * La agenda vive en WorkManager, que la conserva entre reinicios del quiosco: no hace falta un
 * receptor de BOOT_COMPLETED propio ni una alarma exacta. A cambio el disparo es aproximado y
 * puede retrasarse algunos minutos; para una actualizacion diaria a las 14:00 sobra.
 */
object UpdateScheduler {

    private const val TAG = "UpdateScheduler"
    private const val PREFS = "MosiUpdateScheduler"

    private const val KEY_POSPUESTA_HASTA = "pospuesta_hasta"
    private const val KEY_PROGRAMADA_PARA = "programada_para"
    private const val KEY_VERSION_AGENDADA = "version_agendada"

    private const val TRABAJO_PROGRAMADO = "mosi-update-programada"

    /** Hora por defecto de una actualizacion programada: 14:00:00. */
    const val HORA_PROGRAMADA_POR_DEFECTO = 14

    /** Cuanto silencio compra el boton "Posponer". */
    const val HORAS_POSPONER = 4L

    /** Si al dispararse hay una consulta en curso, se reintenta dentro de este rato. */
    private const val MINUTOS_REINTENTO_SI_OCUPADO = 10L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Momento del proximo disparo: hoy a [HORA_PROGRAMADA_POR_DEFECTO]:00:00 si esa hora aun no
     * ha pasado, o manana a la misma hora si ya paso.
     */
    fun proximaHoraProgramada(ahora: Long = System.currentTimeMillis()): Long {
        val objetivo = Calendar.getInstance().apply {
            timeInMillis = ahora
            set(Calendar.HOUR_OF_DAY, HORA_PROGRAMADA_POR_DEFECTO)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (objetivo.timeInMillis <= ahora) objetivo.add(Calendar.DAY_OF_MONTH, 1)
        return objetivo.timeInMillis
    }

    /** Instante agendado, o null si no hay nada programado. */
    fun programadaPara(context: Context): Long? =
        prefs(context).getLong(KEY_PROGRAMADA_PARA, 0L).takeIf { it > 0L }

    /**
     * Muestra el aviso, salvo que el operador ya haya decidido algo para ESTA misma version: un
     * aplazo vigente o una programacion pendiente. Una version mas nueva que la decidida
     * invalida la decision y vuelve a preguntar.
     */
    fun avisarSiProcede(context: Context, release: MosiRelease) {
        val ctx = context.applicationContext
        val p = prefs(ctx)
        val ahora = System.currentTimeMillis()
        val versionDecidida = p.getLong(KEY_VERSION_AGENDADA, 0L)
        val mismaVersion = release.versionCode > 0L && release.versionCode == versionDecidida

        if (mismaVersion) {
            if (p.getLong(KEY_POSPUESTA_HASTA, 0L) > ahora) {
                Log.d(TAG, "Aviso omitido: ${release.tagName} sigue pospuesta")
                return
            }
            if (p.getLong(KEY_PROGRAMADA_PARA, 0L) > ahora) {
                Log.d(TAG, "Aviso omitido: ${release.tagName} ya esta programada")
                return
            }
        }

        UpdatePromptActivity.start(ctx, release)
    }

    /** "Posponer": silencia el aviso de esta version durante [HORAS_POSPONER]. */
    fun posponer(context: Context, release: MosiRelease) {
        val hasta = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(HORAS_POSPONER)
        prefs(context).edit()
            .putLong(KEY_POSPUESTA_HASTA, hasta)
            .putLong(KEY_VERSION_AGENDADA, release.versionCode)
            .remove(KEY_PROGRAMADA_PARA)
            .apply()
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(TRABAJO_PROGRAMADO)
        Log.i(TAG, "Actualizacion ${release.tagName} pospuesta $HORAS_POSPONER h")
    }

    /** "Programar": agenda la instalacion y devuelve el instante elegido. */
    fun programar(context: Context, release: MosiRelease): Long {
        val ctx = context.applicationContext
        val objetivo = proximaHoraProgramada()
        prefs(ctx).edit()
            .putLong(KEY_PROGRAMADA_PARA, objetivo)
            .putLong(KEY_VERSION_AGENDADA, release.versionCode)
            .remove(KEY_POSPUESTA_HASTA)
            .apply()
        encolar(ctx, objetivo - System.currentTimeMillis())
        Log.i(TAG, "Actualizacion ${release.tagName} programada")
        return objetivo
    }

    /** Olvida cualquier decision pendiente (tras instalar, o al cancelar). */
    fun limpiar(context: Context) {
        prefs(context).edit().clear().apply()
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(TRABAJO_PROGRAMADO)
    }

    private fun encolar(context: Context, retrasoMs: Long) {
        val peticion = OneTimeWorkRequestBuilder<ScheduledUpdateWorker>()
            .setInitialDelay(retrasoMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            TRABAJO_PROGRAMADO,
            ExistingWorkPolicy.REPLACE,
            peticion
        )
    }

    /**
     * Aplica la actualizacion agendada. Si justo en ese momento hay una consulta en curso NO se
     * instala: la instalacion reinicia la app y le cortaria la videoconsulta al paciente. Se
     * reintenta en [MINUTOS_REINTENTO_SI_OCUPADO] minutos, las veces que haga falta.
     */
    class ScheduledUpdateWorker(appContext: Context, params: WorkerParameters) :
        CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            val ctx = applicationContext

            if (MosiTelemedicineSession.hayConsultaActiva(ctx)) {
                Log.i(TAG, "Consulta en curso: la actualizacion programada se aplaza unos minutos")
                encolar(ctx, TimeUnit.MINUTES.toMillis(MINUTOS_REINTENTO_SI_OCUPADO))
                return Result.success()
            }

            val release = try {
                UpdateManager(ctx).buscarActualizacionPendiente()
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo consultar el canal a la hora programada: ${e.message}")
                return Result.retry()
            }

            if (release == null) {
                // El quiosco ya se actualizo por otra via, o la version se retiro del canal.
                Log.i(TAG, "A la hora programada ya no habia nada que instalar")
                limpiar(ctx)
                return Result.success()
            }

            Log.i(TAG, "Aplicando la actualizacion programada ${release.tagName}")
            limpiar(ctx)
            UpdateActivity.start(
                context = ctx,
                downloadUrl = release.downloadUrl,
                versionTag = release.tagName,
                sha256 = release.sha256,
                updateId = release.updateId,
                requestId = release.requestId
            )
            return Result.success()
        }
    }
}
