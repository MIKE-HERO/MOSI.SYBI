package com.sybi.mosi.integration

import android.content.Context
import android.util.Log
import com.sybi.mosi.DeviceInfoActivity

/**
 * Recupera la activacion de la cabina cuando el panel lo autoriza.
 *
 * El problema: una MOSI que perdio su token no puede llamar a ningun endpoint
 * autenticado, y nadie puede llamarla a ella porque vive detras del NAT de la
 * clinica. Desde el panel la cabina se ve igual que una apagada -- "sin
 * conexion" -- y hasta ahora la unica salida era ir fisicamente al equipo a
 * teclear un codigo de activacion.
 *
 * Lo que hace esto: mientras no hay token, preguntar cada dos minutos si un
 * administrador autorizo reactivar esta cabina. Si lo hizo, el servidor entrega
 * un codigo de activacion recien hecho y la cabina se activa sola con el camino
 * de siempre -- el mismo MosiApiClient.activar() que usa la pantalla de
 * activacion manual, sin ninguna ruta nueva para el token.
 *
 * Por que preguntar en vez de esperar a que nos manden algo: no hay forma de
 * que nos manden nada. Preguntar es la unica direccion que funciona.
 */
object ReactivacionRemota {

    private const val TAG = "ReactivacionRemota"

    /**
     * En que quedo el ultimo intento.
     *
     * Existe porque este proceso corre solo, en segundo plano, y cuando no
     * funciona no deja rastro visible: el panel cuenta hacia atras y la cabina
     * calla. Distinguir "no sabe quien es" de "el panel no ha autorizado nada"
     * costaba conectar un cable USB y leer el log. Ahora se pinta en la
     * pantalla de activacion.
     */
    enum class Estado {
        SIN_INTENTAR,
        ALMACEN_ILEGIBLE,
        SIN_IDENTIDAD,
        SIN_RESPUESTA,
        NO_AUTORIZADA,
        ACTIVACION_FALLIDA,
        ACTIVADA
    }

    data class Intento(
        val estado: Estado,
        val detalle: String = "",
        val instante: Long = 0L
    )

    @Volatile
    private var ultimo = Intento(Estado.SIN_INTENTAR)

    fun ultimoIntento(): Intento = ultimo

    private fun anotar(estado: Estado, detalle: String = ""): Intento {
        val intento = Intento(estado, detalle, System.currentTimeMillis())
        ultimo = intento
        return intento
    }

    /**
     * El numero de serie de esta cabina, buscado donde haya sobrevivido.
     *
     * Hay tres sitios y se miran en orden de fiabilidad. Importa el orden
     * porque cada uno sobrevive a una averia distinta:
     *
     *  1. El almacen cifrado. Lo mas fiable cuando esta, pero es justo lo que
     *     se vacia cuando el servidor contesta 401.
     *  2. DevicePrefs, donde la activacion dejo copia. Sobrevive al borrado del
     *     almacen cifrado, que es el caso que trae aqui a casi todas.
     *  3. El respaldo en almacenamiento externo. El ultimo recurso: sobrevive
     *     incluso a desinstalar la app.
     *
     * Devuelve cadena vacia si no hay ninguna. Eso ya no es el final del
     * camino: el servidor tambien sabe reconocer a la cabina por su
     * identificador de dispositivo.
     */
    fun serieConocida(context: Context): String = primeraSerieUtil(
        MosiSecureStore.serialActivado(context),
        DeviceInfoActivity.getSerie(context),
        RespaldoIdentidad.serieDelRespaldo(context)
    )

    /**
     * De donde salio la serie, en palabras. Solo para la pantalla: saber que
     * una cabina se identifica por el respaldo externo y no por sus
     * preferencias dice en que averia esta.
     */
    fun origenDeLaSerie(context: Context): String = when {
        MosiSecureStore.serialActivado(context).isNotBlank() -> "almacén cifrado"
        DeviceInfoActivity.getSerie(context).isNotBlank() -> "preferencias"
        RespaldoIdentidad.serieDelRespaldo(context).isNotBlank() -> "respaldo externo"
        else -> "ninguno"
    }

    /**
     * La primera candidata que sirva de verdad, ya recortada.
     *
     * Separado para poder probarlo, pero sobre todo porque el caso que importa
     * es facil de escribir mal: una preferencia que existe pero contiene solo
     * espacios no es un numero de serie. Si pasara por buena, la cabina
     * preguntaria por una serie vacia en bucle y nadie entenderia por que no se
     * reactiva nunca.
     */
    internal fun primeraSerieUtil(vararg candidatas: String?): String =
        candidatas.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

    /**
     * Una vuelta. Devuelve true solo si la cabina quedo activada.
     *
     * No lanza nada: la llama el sondeo, que no puede morirse por esto.
     */
    fun intentar(context: Context): Boolean {
        // Si el almacen cifrado no se puede leer, tampoco se puede escribir: sin
        // arreglar eso primero, activar seria conseguir un token para perderlo
        // en el acto, y hasta teclear el codigo a mano fallaria.
        if (!MosiSecureStore.almacenLegible(context)) {
            // El respaldo va primero. Si trae el token bueno, la cabina queda
            // restaurada y no hay nada que pedirle al panel.
            // Ojo con dar por buena la restauracion: el respaldo guarda el
            // token que la cabina tenia, y si el panel autorizo reactivarla es
            // porque revoco justo ese. Restaurarlo y cantar victoria dejaba la
            // cabina fuera de la pantalla de activacion con un token muerto.
            if (RespaldoIdentidad.restaurarSiHaceFalta(context) &&
                MosiSecureStore.activacionUtilizable(context)
            ) {
                Log.w(TAG, "✅ Cabina restaurada desde el respaldo de identidad")
                anotar(Estado.ACTIVADA, "restaurada desde el respaldo")
                return true
            }
            // Y si no habia respaldo utilizable, ya se descarto el almacen roto:
            // queda comprobar que el nuevo si sirve antes de seguir.
            if (!MosiSecureStore.asegurarAlmacenUsable(context)) {
                Log.w(TAG, "El almacén cifrado no es legible: la reactivación no podría guardarse")
                anotar(Estado.ALMACEN_ILEGIBLE)
                return false
            }
            Log.w(TAG, "♻️ Almacén cifrado reconstruido; se continúa con la reactivación")
        }

        val serie = serieConocida(context)
        val api = MosiApiClient(context)

        // Aunque la serie venga vacia se pregunta igual. Una cabina reinstalada
        // desde cero no sabe quien es, y antes eso la dejaba fuera para
        // siempre; el servidor puede reconocerla por su identificador de
        // dispositivo y devolverle su propia serie.
        val autorizada = try {
            api.consultarReactivacion(serie)
        } catch (e: Exception) {
            // Sin ruido: esto corre en bucle y lo normal es que falle por no
            // haber internet.
            Log.d(TAG, "No se pudo preguntar por la reactivación: ${e.message}")
            anotar(Estado.SIN_RESPUESTA, e.message.orEmpty())
            return false
        }
        if (autorizada == null) {
            anotar(if (serie.isBlank()) Estado.SIN_IDENTIDAD else Estado.NO_AUTORIZADA)
            return false
        }

        // La serie buena es la de la ficha, no la que creiamos tener: si la
        // cabina llego aqui sin saber quien era, esta es la unica que hay.
        val serieFinal = autorizada.numeroSerie.ifBlank { serie }
        if (serieFinal.isBlank()) {
            Log.w(TAG, "El servidor autorizó pero no dijo con qué número de serie activar")
            anotar(Estado.ACTIVACION_FALLIDA, "sin número de serie")
            return false
        }

        Log.w(TAG, "🔑 El panel autorizó reactivar esta cabina ($serieFinal). Activando…")
        return try {
            api.activar(autorizada.codigo, serieFinal)
            Log.w(TAG, "✅ Cabina reactivada sin que nadie tecleara nada")
            anotar(Estado.ACTIVADA, serieFinal)
            true
        } catch (e: Exception) {
            // El codigo sigue siendo valido hasta que caduque, y la ventana
            // sigue abierta en el servidor: el siguiente intento lo repite.
            Log.e(TAG, "El código llegó pero la activación falló: ${e.message}")
            anotar(Estado.ACTIVACION_FALLIDA, e.message.orEmpty())
            false
        }
    }

    /**
     * Una linea para la pantalla de activacion, en castellano llano.
     *
     * La escribe quien sabe la respuesta -- este objeto -- en vez de dejar que
     * la pantalla adivine a partir de un enum.
     */
    fun resumen(context: Context): String {
        val serie = serieConocida(context)
        val identidad = if (serie.isBlank()) {
            "Esta cabina no sabe su número de serie"
        } else {
            "Serie $serie (${origenDeLaSerie(context)})"
        }
        // Que se vea en pantalla cuando la cabina esta tirando del almacen que
        // no depende del Keystore: explica por si sola una cabina que perdio su
        // token sin que nadie tocara nada.
        val almacen = if (MosiSecureStore.usandoAlmacenLocal()) " · Almacén local (Keystore no operativo)" else ""
        // Tener token y que sirva no es lo mismo, y es la diferencia que
        // explica una cabina que parece activada y el panel da por muerta.
        val rechazado = if (MosiSecureStore.tokenRechazado(context)) " · El servidor rechaza este token" else ""
        return "$identidad · Reactivación: ${frase(ultimo)}$rechazado$almacen"
    }

    /**
     * La mitad de la linea que no depende del equipo, separada para poder
     * probarla: es la que un tecnico va a leer a las ocho de la manana y la que
     * decide si llama a soporte o se va a la siguiente cabina.
     */
    internal fun frase(intento: Intento, ahora: Long = System.currentTimeMillis()): String {
        val estado = when (intento.estado) {
            Estado.SIN_INTENTAR -> "esperando la primera consulta"
            Estado.ALMACEN_ILEGIBLE ->
                "este equipo no puede guardar su activación (ni el Keystore ni el almacén local)"
            Estado.SIN_IDENTIDAD -> "el servidor no reconoce a esta cabina"
            Estado.SIN_RESPUESTA -> "sin respuesta del servidor" +
                (if (intento.detalle.isBlank()) "" else " (${intento.detalle})")
            Estado.NO_AUTORIZADA -> "el panel no ha autorizado reactivarla"
            Estado.ACTIVACION_FALLIDA -> "autorizada, pero la activación falló" +
                (if (intento.detalle.isBlank()) "" else " (${intento.detalle})")
            Estado.ACTIVADA -> "activada"
        }
        // Sin instante no hubo intento todavia: decir "hace 0 s" seria mentir.
        if (intento.instante == 0L) return estado
        return "$estado · hace ${haceCuanto(intento.instante, ahora)}"
    }

    internal fun haceCuanto(instante: Long, ahora: Long): String {
        val segundos = ((ahora - instante) / 1000L).coerceAtLeast(0L)
        return when {
            segundos < 60 -> "$segundos s"
            segundos < 3600 -> "${segundos / 60} min"
            else -> "${segundos / 3600} h"
        }
    }
}
