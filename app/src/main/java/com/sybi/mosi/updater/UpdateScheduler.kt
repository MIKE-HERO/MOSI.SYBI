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
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Decide CUANDO se aplica una actualizacion opcional.
 *
 * Una obligatoria no pasa por aqui: se instala y punto. Una lanzada desde el panel a una
 * cabina concreta tampoco pasa por el aviso, pero si por las ventanas: si el encargo
 * caduco con la cabina apagada, la asignacion sigue viva en el servidor y se recoge en la
 * siguiente ventana. Para las opcionales se le muestra al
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
    private const val TRABAJO_VENTANAS = "mosi-update-ventanas"

    private const val KEY_APK_PENDIENTE = "apk_pendiente"
    private const val KEY_VERSION_PENDIENTE = "version_pendiente"
    private const val KEY_LIMITE_REINTENTOS = "limite_reintentos"

    /**
     * Horas a las que el quiosco revisa el canal por su cuenta, ademas del arranque.
     *
     * Son las dos ventanas que pidio operacion. El arranque es la tercera revision y no vive
     * aqui: lo dispara [com.sybi.mosi.MosiApp] al encender la cabina.
     */
    val HORAS_REVISION = listOf(14, 16)

    /** Cuanto se insiste tras una ventana que encontro el quiosco ocupado, antes de rendirse. */
    private const val HORAS_MAX_REINTENTO = 2L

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

        val motivo = EstadoQuiosco.motivoParaEsperar(ctx)
        if (motivo != null) {
            Log.i(TAG, "Aviso de actualizacion omitido: $motivo")
            return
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

    // ── Ventanas diarias (14:00 y 16:00) ───────────────────────────────────────────────

    /**
     * Proxima hora de [HORAS_REVISION] que aun no ha pasado hoy; si ya pasaron todas, la
     * primera de manana.
     */
    fun proximaVentana(ahora: Long = System.currentTimeMillis()): Long {
        val candidatos = HORAS_REVISION.sorted().map { hora ->
            Calendar.getInstance().apply {
                timeInMillis = ahora
                set(Calendar.HOUR_OF_DAY, hora)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
        return candidatos.firstOrNull { it > ahora }
            ?: candidatos.first() + TimeUnit.DAYS.toMillis(1)
    }

    /**
     * Deja armada la revision de la siguiente ventana.
     *
     * Se llama al arrancar la app y despues de cada ventana, de modo que la cadena se mantiene
     * sola. Es trabajo unico: volver a llamar no duplica nada, reemplaza.
     */
    fun programarVentanasDiarias(context: Context) {
        val objetivo = proximaVentana()
        prefs(context).edit().remove(KEY_LIMITE_REINTENTOS).apply()
        encolarVentana(context, objetivo - System.currentTimeMillis())
        Log.i(TAG, "Proxima revision de actualizaciones programada para " + java.util.Date(objetivo))
    }

    private fun encolarVentana(context: Context, retrasoMs: Long) {
        val peticion = OneTimeWorkRequestBuilder<VentanaRevisionWorker>()
            .setInitialDelay(retrasoMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            TRABAJO_VENTANAS,
            ExistingWorkPolicy.REPLACE,
            peticion
        )
    }

    // ── Instalacion diferida ───────────────────────────────────────────────────────────

    /**
     * Guarda un APK ya descargado y verificado para instalarlo en cuanto el quiosco vuelva a la
     * pantalla inicial.
     *
     * No se borra el archivo: bajarlo otra vez en el proximo intento seria tirar varios MB y
     * varios minutos de enlace por nada.
     */
    fun dejarInstalacionPendiente(context: Context, apk: File, versionTag: String) {
        prefs(context).edit()
            .putString(KEY_APK_PENDIENTE, apk.absolutePath)
            .putString(KEY_VERSION_PENDIENTE, versionTag)
            .apply()
        Log.i(TAG, "Instalacion de $versionTag aplazada: queda pendiente en ${apk.absolutePath}")
    }

    fun hayInstalacionPendiente(context: Context): Boolean =
        !prefs(context).getString(KEY_APK_PENDIENTE, "").isNullOrBlank()

    private fun olvidarPendiente(context: Context) {
        prefs(context).edit()
            .remove(KEY_APK_PENDIENTE)
            .remove(KEY_VERSION_PENDIENTE)
            .apply()
    }

    /**
     * Instala lo que quedo pendiente, si el quiosco esta libre.
     *
     * Lo llama la pantalla inicial al reanudarse: ese es el momento exacto que pidio operacion,
     * "cuando regrese a la pantalla inicial". Devuelve true si lanzo la instalacion.
     */
    fun instalarPendienteSiProcede(context: Context): Boolean {
        val ctx = context.applicationContext
        val ruta = prefs(ctx).getString(KEY_APK_PENDIENTE, "").orEmpty()
        if (ruta.isBlank()) return false

        val apk = File(ruta)
        if (!apk.exists() || apk.length() <= 0L) {
            Log.w(TAG, "El APK pendiente ya no esta en disco; se descarta")
            olvidarPendiente(ctx)
            return false
        }

        val motivo = EstadoQuiosco.motivoParaEsperar(ctx)
        if (motivo != null) {
            Log.d(TAG, "Instalacion pendiente sigue en espera: $motivo")
            return false
        }

        val version = prefs(ctx).getString(KEY_VERSION_PENDIENTE, "").orEmpty()
        Log.i(TAG, "Quiosco en la pantalla inicial: se aplica la actualizacion pendiente $version")
        olvidarPendiente(ctx)
        return UpdateManager(ctx).installApkAuto(apk, forceReinstall = false)
    }

    /**
     * Revision de ventana: 14:00 y 16:00.
     *
     * Si el quiosco esta ocupado no toca nada y vuelve dentro de unos minutos, hasta
     * [HORAS_MAX_REINTENTO]. Pasado ese margen se deja para la siguiente ventana: insistir toda
     * la tarde con una cabina en uso no aporta y llena la bitacora.
     */
    class VentanaRevisionWorker(appContext: Context, params: WorkerParameters) :
        CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            val ctx = applicationContext
            val p = prefs(ctx)

            // Primero lo pendiente de una ventana anterior: ya esta descargado.
            if (hayInstalacionPendiente(ctx) && instalarPendienteSiProcede(ctx)) {
                programarVentanasDiarias(ctx)
                return Result.success()
            }

            val motivo = EstadoQuiosco.motivoParaEsperar(ctx)
            if (motivo != null) {
                val limite = p.getLong(KEY_LIMITE_REINTENTOS, 0L).takeIf { it > 0L }
                    ?: (System.currentTimeMillis() + TimeUnit.HOURS.toMillis(HORAS_MAX_REINTENTO))
                        .also { p.edit().putLong(KEY_LIMITE_REINTENTOS, it).apply() }

                if (System.currentTimeMillis() >= limite) {
                    Log.i(TAG, "Ventana abandonada tras $HORAS_MAX_REINTENTO h ocupado ($motivo); se deja para la siguiente")
                    programarVentanasDiarias(ctx)
                } else {
                    Log.i(TAG, "Ventana aplazada $MINUTOS_REINTENTO_SI_OCUPADO min: $motivo")
                    encolarVentana(ctx, TimeUnit.MINUTES.toMillis(MINUTOS_REINTENTO_SI_OCUPADO))
                }
                return Result.success()
            }

            val release = try {
                UpdateManager(ctx).buscarActualizacionPendiente()
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo consultar el canal en la ventana: ${e.message}")
                programarVentanasDiarias(ctx)
                return Result.success()
            }

            val motivoPost = EstadoQuiosco.motivoParaEsperar(ctx)
            if (motivoPost != null) {
                Log.i(TAG, "Ventana: el estado del quiosco cambio durante la consulta ($motivoPost); se reintentara mas tarde")
                encolarVentana(ctx, TimeUnit.MINUTES.toMillis(MINUTOS_REINTENTO_SI_OCUPADO))
                return Result.success()
            }

            if (release == null) {
                Log.d(TAG, "Ventana sin novedades: el quiosco ya esta al dia")
            } else if (release.seAplicaSinPreguntar()) {
                // Asignada cuenta igual que obligatoria: si el encargo del panel caduco
                // porque la cabina estaba apagada, la asignacion sigue viva en el
                // servidor y es aqui donde se recoge. Sin esta rama, una version
                // opcional lanzada a una cabina apagada acabaria en el aviso al
                // operador y el boton del panel no habria servido de nada.
                val porQue = release.motivoDeAplicacion()
                Log.i(TAG, "Ventana: se aplica la actualizacion $porQue ${release.tagName}")
                UpdateActivity.start(
                    context = ctx,
                    downloadUrl = release.downloadUrl,
                    versionTag = release.tagName,
                    sha256 = release.sha256,
                    updateId = release.updateId,
                    requestId = release.requestId
                )
            } else {
                avisarSiProcede(ctx, release)
            }

            programarVentanasDiarias(ctx)
            return Result.success()
        }
    }

    /**
     * Aplica la actualizacion agendada. Si justo en ese momento el quiosco esta ocupado NO se
     * instala: la instalacion reinicia la app y le cortaria al paciente la medicion o la
     * videoconsulta. Se reintenta en [MINUTOS_REINTENTO_SI_OCUPADO] minutos, las veces que haga
     * falta, hasta que [EstadoQuiosco] lo vea de vuelta en la pantalla inicial.
     */
    class ScheduledUpdateWorker(appContext: Context, params: WorkerParameters) :
        CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            val ctx = applicationContext

            val motivo = EstadoQuiosco.motivoParaEsperar(ctx)
            if (motivo != null) {
                Log.i(TAG, "La actualizacion programada se aplaza unos minutos: $motivo")
                encolar(ctx, TimeUnit.MINUTES.toMillis(MINUTOS_REINTENTO_SI_OCUPADO))
                return Result.success()
            }

            val release = try {
                UpdateManager(ctx).buscarActualizacionPendiente()
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo consultar el canal a la hora programada: ${e.message}")
                return Result.retry()
            }

            val motivoPost = EstadoQuiosco.motivoParaEsperar(ctx)
            if (motivoPost != null) {
                Log.i(TAG, "Actualizacion programada aplazada: el estado del quiosco cambio durante la consulta ($motivoPost)")
                encolar(ctx, TimeUnit.MINUTES.toMillis(MINUTOS_REINTENTO_SI_OCUPADO))
                return Result.success()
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
