package com.sybi.mosi

import android.app.Application
import android.content.Context
import com.sybi.mosi.helpers.FaceBiometricsCache
import com.sybi.mosi.helpers.LocaleHelper
import com.sybi.mosi.integration.MedicionesSyncWorker
import com.sybi.mosi.integration.MosiStartupReporter
import com.sybi.mosi.integration.MosiOrdenesPoller
import com.sybi.mosi.integration.MosiTelemetryWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MosiApp : Application() {

    companion object {
        lateinit var instance: MosiApp
            private set
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.applyLanguage(base))
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        LocaleHelper.applyLanguage(this)
        // Asegurar que existan los puertos seriales por defecto en SharedPreferences desde el inicio
        val devicePrefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        DeviceDefaults.ensureDefaultPorts(devicePrefs)

        // Iniciar precarga de biometría de todos los pacientes desde que inicia la app
        FaceBiometricsCache.preload(this)

        // Limpieza de respaldo de logs antiguos (> 7 días)
        ErrorLogHelper.limpiarLogsAntiguos(this)

        // Limpieza de imágenes de ECG antiguas (> 3 meses) en ECGDATA/RETURN al arrancar la app
        com.sybi.mosi.measurement.EcgStorage.limpiarArchivosAntiguos(this)

        // Iniciar el servicio Serial en primer plano para mantener vivo el proceso durante llamadas de telemedicina
        startService(android.content.Intent(this, SerialService::class.java))

        // Programar el envío automático del log de arranque a los 3 minutos del inicio
        AutoLogHelper.programarLogArranque(this)

        // Registrar incidente de reencendido/arranque y monitoreo de conectividad para el reporte diario
        DailyReportManager.recordBootIncident(this)
        com.sybi.mosi.network.NetworkMonitor.start(this)
        // Si la conexion volvio mientras la cabina estaba apagada, el corte
        // quedo abierto en disco y nadie lo cerro: se reporta ahora. Fuera del
        // hilo principal porque revisa las interfaces de red.
        CoroutineScope(Dispatchers.IO).launch {
            com.sybi.mosi.integration.MosiIntermitenciaRed.revisarPendiente(this@MosiApp)
        }

        // Estos trabajos no se programan hasta que la cabina tiene un token individual.
        MosiTelemetryWorker.schedule(this)
        MedicionesSyncWorker.schedule(this, 20L)
        MosiStartupReporter.reportInstalledUpdate(this)

        // El sondeo de ordenes del panel. No es un Worker a proposito: el
        // periodo minimo de WorkManager son 15 minutos, y aqui hacen falta 30
        // segundos para que el tecnico no se quede mirando la pantalla.
        MosiOrdenesPoller.iniciar(this)

        // Autorizar la tarea bloqueada, que es lo que deja INICIO y RECIENTES
        // inactivos de verdad. Sin esto solo se pueden ocultar.
        ModoQuiosco.preparar(this)

        // Dejar la opcion de Android que oculta los botones de navegacion como
        // la dejo el interruptor de Ajustes. Solo abre un shell si no coincide.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            NavegacionSistema.reconciliar(this@MosiApp)
        }

        // Los cuatro momentos de la app -- arranque, segundo plano, vuelta al
        // frente y cierre -- a la bitacora del panel. Se registra aqui, antes
        // que nada que pueda tardar, para que el arranque quede anotado aunque
        // algo de lo de abajo falle.
        com.sybi.mosi.integration.MosiCicloVida.registrar(this)

        // Saber en que pantalla esta el quiosco. Lo consulta el actualizador antes de instalar
        // nada: una instalacion reinicia la app, y hacerlo con un paciente en la toma de signos
        // o en teleconsulta le corta la sesion a mitad.
        com.sybi.mosi.updater.EstadoQuiosco.registrar(this)

        // El quiosco revisa el canal en las ventanas diarias de UpdateScheduler.HORAS_REVISION (14:00 y 16:00)
        // y al estar en MainActivity. Nunca busca actualizaciones desde Application ni fuera de MainActivity.
        com.sybi.mosi.updater.UpdateScheduler.programarVentanasDiarias(this)

        // Si la cabina viene de una reinstalacion -- APK firmado con otra llave, o
        // un downgrade forzado -- el sandbox se borro y con el el token. Esto lo
        // devuelve desde la copia en almacenamiento externo antes de que nada mas
        // pregunte si esta activada; en particular antes del latido, que si no se
        // programaria creyendo que no hay cabina.
        com.sybi.mosi.integration.RespaldoIdentidad.restaurarSiHaceFalta(this)

        // Y al reves: una cabina sana deja su copia al dia. Hasta ahora el
        // respaldo solo se escribia al activar, asi que las que llevan meses
        // funcionando no tenian ninguno y el dia que se les rompia el almacen
        // cifrado no habia de donde recuperarlas. Fuera del hilo principal
        // porque toca disco, y nada de lo que viene detras lo necesita.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            // Primero recuperar y despues respaldar, no al reves: el respaldo
            // rutinario ya no borra la contrasena del correo, pero el orden
            // correcto es que la cabina se recupere antes de volver a escribir.
            com.sybi.mosi.integration.RespaldoIdentidad.restaurarCorreoSiHaceFalta(this@MosiApp)
            com.sybi.mosi.integration.RespaldoIdentidad.respaldarSiHaceFalta(this@MosiApp)
        }

        // Latido periodico de respaldo. La cadena normal se rompe para siempre si el
        // servidor contesta 401/403, y en una cabina desatendida nadie vuelve a la
        // pantalla principal a reactivarla. Esto le pone un suelo de 15 minutos que no
        // depende de ninguna pantalla. Con KEEP, repetir la llamada en cada arranque no
        // reinicia el que ya este corriendo.
        com.sybi.mosi.integration.MosiTelemetryWorker.programarPeriodico(this)

        // Asegurar que Launcher3 sea la aplicacion HOME del sistema en cada arranque
        CoroutineScope(Dispatchers.IO).launch {
            ConfiguracionHome.asegurarLauncher3ComoHome(this@MosiApp)
        }
    }
}
