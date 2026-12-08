package com.sybi.mosi.updater

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.sybi.mosi.integration.MosiTelemedicineSession

/**
 * Sabe si el quiosco esta ocupado con un paciente.
 *
 * Instalar una actualizacion reinicia la app. Hasta ahora nadie comprobaba QUE estaba haciendo
 * el quiosco en ese momento: la revision de arranque descargaba e instalaba en cuanto el APK
 * terminaba de bajar, y en un enlace lento eso cae varios minutos despues de encender, con el
 * paciente ya en la toma de signos. El resultado es el que se vio en cabina: la pantalla de
 * actualizacion encima de una medicion a medias.
 *
 * La regla es la que pidio operacion: solo se actualiza con el quiosco en la pantalla inicial
 * ([com.sybi.mosi.MainActivity]). Cualquier otra pantalla significa que hay alguien usando el
 * equipo — registro, medicion, resultados, ajustes — y se espera.
 *
 * Se registra en [com.sybi.mosi.MosiApp] y no cuesta nada: son dos callbacks de ciclo de vida.
 */
object EstadoQuiosco : Application.ActivityLifecycleCallbacks {

    private const val PANTALLA_INICIAL = "MainActivity"

    /**
     * Nombre simple de la actividad en primer plano, o null si ninguna lo esta.
     *
     * null NO se trata como "libre": tambien es el hueco de unos milisegundos entre que una
     * pantalla se pausa y la siguiente se reanuda. Dar por libre ese hueco seria justo el fallo
     * que esto viene a evitar, asi que lo desconocido cuenta como ocupado.
     */
    @Volatile
    var pantallaActual: String? = null
        private set

    fun registrar(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
    }

    /**
     * Pantallas del propio actualizador. NO cuentan como "la pantalla en la que
     * esta el quiosco": se ponen ENCIMA de lo que hubiera, asi que si tapan una
     * medicion a medias, lo que importa sigue siendo la medicion. Registrarlas
     * borraria justamente el dato que hace falta para decidir.
     */
    private val PANTALLAS_DEL_ACTUALIZADOR = setOf("UpdateActivity", "UpdatePromptActivity")

    /** La pantalla de actualizacion ya esta en marcha. */
    fun actualizando(): Boolean = PANTALLAS_DEL_ACTUALIZADOR.contains(ultimaResumida)

    /** Lo ultimo que se reanudo, incluidas las pantallas del actualizador. */
    @Volatile
    private var ultimaResumida: String? = null

    /**
     * Por que NO se puede actualizar ahora, o null si se puede.
     *
     * Devuelve texto en vez de un booleano para que quede en el log el motivo exacto del
     * aplazamiento; si manana una cabina no se actualiza, la bitacora dice en que pantalla
     * estaba atrapada.
     */
    fun motivoParaEsperar(context: Context): String? {
        if (MosiTelemedicineSession.hayConsultaActiva(context)) {
            return "hay una consulta de telemedicina abierta"
        }
        return when (val pantalla = pantallaActual) {
            PANTALLA_INICIAL -> null
            null -> "no hay ninguna pantalla en primer plano todavia"
            else -> "el quiosco esta en $pantalla, no en la pantalla inicial"
        }
    }

    /** Atajo de [motivoParaEsperar] para los sitios donde el motivo no se registra. */
    fun libreParaActualizar(context: Context): Boolean = motivoParaEsperar(context) == null

    override fun onActivityResumed(activity: Activity) {
        val nombre = activity.javaClass.simpleName
        ultimaResumida = nombre
        if (!PANTALLAS_DEL_ACTUALIZADOR.contains(nombre)) pantallaActual = nombre
    }

    override fun onActivityPaused(activity: Activity) {
        val nombre = activity.javaClass.simpleName
        if (PANTALLAS_DEL_ACTUALIZADOR.contains(nombre)) return
        if (pantallaActual == nombre) pantallaActual = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
