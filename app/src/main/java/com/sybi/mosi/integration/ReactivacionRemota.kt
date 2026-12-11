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
     * Devuelve cadena vacia si no hay ninguna, y entonces no hay nada que
     * hacer: una cabina que no sabe quien es no puede pedir que la reactiven.
     */
    fun serieConocida(context: Context): String = primeraSerieUtil(
        MosiSecureStore.serialActivado(context),
        DeviceInfoActivity.getSerie(context),
        RespaldoIdentidad.serieDelRespaldo(context)
    )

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
        // Si el almacen cifrado no se puede leer, tampoco se podra escribir, y
        // activar seria conseguir un token para perderlo en el acto. Ese caso lo
        // arregla RespaldoIdentidad al arrancar, no esto.
        if (!MosiSecureStore.almacenLegible(context)) {
            Log.w(TAG, "El almacén cifrado no es legible: la reactivación no podría guardarse")
            return false
        }

        val serie = serieConocida(context)
        if (serie.isBlank()) {
            Log.d(TAG, "Esta cabina no sabe su número de serie: no hay nada que pedir")
            return false
        }

        val api = MosiApiClient(context)
        val codigo = try {
            api.consultarReactivacion(serie)
        } catch (e: Exception) {
            // Sin ruido: esto corre en bucle y lo normal es que falle por no
            // haber internet.
            Log.d(TAG, "No se pudo preguntar por la reactivación: ${e.message}")
            return false
        }
        if (codigo == null) return false

        Log.w(TAG, "🔑 El panel autorizó reactivar esta cabina ($serie). Activando…")
        return try {
            api.activar(codigo, serie)
            Log.w(TAG, "✅ Cabina reactivada sin que nadie tecleara nada")
            true
        } catch (e: Exception) {
            // El codigo sigue siendo valido hasta que caduque, y la ventana
            // sigue abierta en el servidor: el siguiente intento lo repite.
            Log.e(TAG, "El código llegó pero la activación falló: ${e.message}")
            false
        }
    }
}
