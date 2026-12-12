package com.sybi.mosi.integration

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Base64
import android.util.Log
import com.sybi.mosi.VideoLoopRemote
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Copia de la identidad de la cabina fuera del sandbox de la app.
 *
 * El token de activacion y los ajustes de VideoLoop viven en almacenamiento
 * privado: EncryptedSharedPreferences el primero, DevicePrefs los segundos. Un
 * update normal los conserva, pero hay dos caminos que no son un update aunque
 * lo parezcan, y los dos borran el sandbox entero:
 *
 *  - Instalar un APK firmado con otra llave. Android no puede actualizar por
 *    encima, asi que la unica salida es desinstalar e instalar -- y eso se lleva
 *    los datos. Es lo que pasa cuando el APK manual sale de otra maquina o de
 *    otro keystore que el que tiene puesto la cabina.
 *  - Una reinstalacion forzada con downgrade (forceReinstall), que en builds de
 *    release tambien limpia los datos.
 *
 * En los dos casos la cabina arranca sin token: deja de reportar y hay que ir
 * fisicamente a reactivarla. Esta clase guarda una copia en almacenamiento
 * externo -- que sobrevive a la desinstalacion -- y la restaura sola en el
 * primer arranque despues de una reinstalacion.
 *
 * No sustituye a arreglar la firma del APK, que es la causa de raiz. Es la red
 * para cuando alguien instale el APK equivocado de todas formas.
 */
object RespaldoIdentidad {

    private const val TAG = "RespaldoIdentidad"

    // Misma carpeta que usa BackupManager para pacientes y mediciones.
    private const val CARPETA = "MOSI_Respaldo"
    private const val ARCHIVO = "identidad.dat"
    private const val VERSION_FORMATO = 1

    /** Marca en DevicePrefs para no repetir la restauracion en cada arranque. */
    private const val PREF_RESTAURADO = "identidad_restaurada_v1"

    private const val LARGO_IV = 12
    private const val TAG_BITS = 128

    /**
     * La copia de fuera del sandbox. Sobrevive a desinstalar la app, que es
     * para lo que se invento, pero vive en almacenamiento externo y en Android
     * 7 eso depende de un permiso que se concede en marcha: hasta que alguien
     * no pasa por MainActivity y lo acepta, aqui no se puede ni leer ni
     * escribir.
     */
    private fun archivoExterno(): File =
        File(Environment.getExternalStorageDirectory(), CARPETA).apply { mkdirs() }
            .let { File(it, ARCHIVO) }

    /**
     * La copia de dentro del sandbox.
     *
     * No sobrevive a desinstalar, y no pasa nada: para eso esta la de fuera. Lo
     * que si hace, y la otra no siempre puede, es estar disponible SIEMPRE --
     * sin permisos, desde el primer instante del arranque -- y sobrevivir
     * intacta a una actualizacion normal del APK.
     *
     * Eso es justo lo que hacia falta: lo que se rompe al actualizar no es el
     * sandbox, es la llave del Keystore que cifra el almacen. El token se
     * perdia estando el archivo ahi al lado, y sin este respaldo no habia de
     * donde recuperarlo. Se cifra con la misma llave derivada del equipo, no
     * con el Keystore, asi que lo que rompe al almacen no rompe a esto.
     */
    private fun archivoInterno(context: Context): File =
        File(context.filesDir, ARCHIVO)

    /**
     * El respaldo que haya, mirando primero donde siempre se puede mirar.
     *
     * El orden no es casual: la copia interna no necesita permisos, asi que en
     * un arranque temprano o en una cabina donde nadie acepto el permiso de
     * almacenamiento es la unica que responde.
     */
    private fun leerRespaldo(context: Context): JSONObject? {
        for (file in listOf(archivoInterno(context), archivoExterno())) {
            val json = try {
                if (!file.exists()) null
                else descifrar(context, file.readText())?.let { JSONObject(it) }
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo leer ${file.name} en ${file.parent}: ${e.javaClass.simpleName}")
                null
            }
            if (json != null) return json
        }
        return null
    }

    /**
     * Llave derivada del ANDROID_ID del equipo.
     *
     * El archivo queda en almacenamiento externo, donde cualquier app con
     * permiso de lectura puede verlo. Cifrarlo con algo propio del equipo evita
     * que copiar el archivo a otra cabina sirva de algo: el token solo se puede
     * leer en la maquina donde se escribio.
     *
     * Hay que ser claro sobre su alcance: protege contra la copia del archivo,
     * no contra alguien con acceso real al equipo, porque el ANDROID_ID se puede
     * leer desde cualquier app. Es la mejor opcion disponible aqui, porque el
     * Keystore -- que si seria fuerte -- se borra con la desinstalacion y
     * entonces el respaldo no serviria para nada.
     */
    private fun llave(context: Context): SecretKeySpec {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val semilla = "mosi-identidad-v1|$androidId|${Build.MODEL}"
        val bytes = MessageDigest.getInstance("SHA-256").digest(semilla.toByteArray())
        return SecretKeySpec(bytes, "AES")
    }

    private fun cifrar(context: Context, texto: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, llave(context))
        val iv = cipher.iv
        val datos = cipher.doFinal(texto.toByteArray())
        return Base64.encodeToString(iv + datos, Base64.NO_WRAP)
    }

    private fun descifrar(context: Context, base64: String): String? = try {
        val todo = Base64.decode(base64, Base64.NO_WRAP)
        if (todo.size <= LARGO_IV) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                llave(context),
                GCMParameterSpec(TAG_BITS, todo, 0, LARGO_IV)
            )
            String(cipher.doFinal(todo, LARGO_IV, todo.size - LARGO_IV))
        }
    } catch (e: Exception) {
        // Lo normal cuando el archivo viene de otra cabina: el ANDROID_ID no
        // coincide y GCM falla la verificacion. No es un error que reportar.
        Log.w(TAG, "No se pudo descifrar el respaldo de identidad: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Escribe la copia. Se llama cada vez que cambia algo que valga la pena
     * conservar; es barato y asi el respaldo nunca va por detras.
     *
     * Sin token no se escribe nada: un archivo a medias seria peor que ninguno,
     * porque la restauracion lo daria por bueno y la cabina seguiria sin activar.
     */
    fun guardar(context: Context) {
        try {
            val token = MosiSecureStore.token(context)
            if (!token.startsWith("MLMOSI_")) {
                Log.d(TAG, "Sin token todavia: no se respalda la identidad")
                return
            }
            val prefs = context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
            val json = JSONObject()
                .put("version", VERSION_FORMATO)
                .put("token", token)
                .put("serial", MosiSecureStore.serialActivado(context))
                .put("device_id", MosiSecureStore.deviceId(context))
                .put("intervalo", MosiSecureStore.intervaloSegundos(context))
                .put("ruta_telemetria", MosiSecureStore.rutaTelemetria(context))
                .put("ruta_consulta_actualizacion", MosiSecureStore.rutaConsultaActualizacion(context))
                .put("ruta_evento_actualizacion", MosiSecureStore.rutaEventoActualizacion(context))
                .put("videoloop_host", prefs.getString(VideoLoopRemote.PREF_VIDEOLOOP_HOST, "").orEmpty())
                .put("videoloop_port", prefs.getInt(VideoLoopRemote.PREF_VIDEOLOOP_PORT, 0))
                .put("videoloop_key", prefs.getString(VideoLoopRemote.PREF_VIDEOLOOP_KEY, "").orEmpty())
                .put(
                    "videoloop_mute",
                    prefs.getBoolean(VideoLoopRemote.PREF_VIDEOLOOP_MEASUREMENT_MUTE, true)
                )
            val cifrado = cifrar(context, json.toString())
            // Cada copia en su propio try: que falte el permiso de
            // almacenamiento externo no puede impedir la copia interna, que es
            // la que sobrevive a las actualizaciones.
            var escritas = 0
            for (file in listOf(archivoInterno(context), archivoExterno())) {
                try {
                    file.writeText(cifrado)
                    escritas++
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo respaldar en ${file.parent}: ${e.javaClass.simpleName}")
                }
            }
            Log.d(TAG, "💾 Identidad respaldada en $escritas de 2 sitios")
        } catch (e: Exception) {
            // Nunca debe tumbar la app ni interrumpir una activacion: perder el
            // respaldo es malo, pero no poder activar la cabina es peor.
            Log.e(TAG, "No se pudo respaldar la identidad: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Restaura la identidad si la cabina arranca sin token y hay respaldo.
     *
     * Solo una vez por instalacion, marcado en DevicePrefs. Sin ese freno, una
     * cabina a la que el servidor le revoco el token volveria a restaurarlo en
     * cada arranque: el latido daria 401, borraria la activacion, y el siguiente
     * arranque la pondria de vuelta. Un lazo que nadie entenderia mirando el
     * panel.
     *
     * @return true si restauro algo.
     */
    /**
     * Escribe el respaldo si la cabina esta activada y falta en algun sitio.
     *
     * Hasta ahora el respaldo solo se escribia al activar, asi que las cabinas
     * que llevan meses funcionando --activadas antes de que esto existiera-- no
     * tenian ninguno. Cuando a una se le rompia el almacen cifrado no habia de
     * donde recuperarla y acababa en la pantalla de activacion con un tecnico
     * delante.
     *
     * Esto lo arregla sin tocar nada mas: en cada arranque, una cabina sana
     * deja su copia al dia. Es barato --dos escrituras de un par de kilobytes
     * cuando falta algo, y ni eso cuando no-- y convierte el respaldo en algo
     * que de verdad esta ahi el dia que hace falta.
     *
     * @return true si escribio algo.
     */
    fun respaldarSiHaceFalta(context: Context): Boolean {
        return try {
            val token = MosiSecureStore.token(context)
            if (!token.startsWith("MLMOSI_")) return false

            val interno = archivoInterno(context)
            val externo = archivoExterno()
            // Comparar el token y no solo la existencia del archivo: una cabina
            // reactivada tiene token nuevo y un respaldo que apunta al viejo,
            // que no serviria para restaurar nada.
            val alDia = { file: java.io.File ->
                try {
                    file.exists() &&
                        descifrar(context, file.readText())?.let { JSONObject(it) }
                            ?.optString("token") == token
                } catch (e: Exception) {
                    false
                }
            }
            if (alDia(interno) && alDia(externo)) return false

            Log.d(TAG, "El respaldo de identidad falta o va por detrás: se reescribe")
            guardar(context)
            true
        } catch (e: Exception) {
            // Igual que guardar(): esto nunca puede tumbar un arranque.
            Log.w(TAG, "No se pudo revisar el respaldo: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * El numero de serie que haya en el respaldo, sin restaurar nada mas.
     *
     * Hace falta para la reactivacion desde el panel: una cabina que perdio su
     * token necesita decir quien es para poder pedir uno nuevo, y el respaldo es
     * la ultima fuente que queda cuando ya no hay nada en el almacen cifrado ni
     * en DevicePrefs -- el caso de una reinstalacion con otra firma.
     *
     * No restaura el token viejo a proposito, ni toca PREF_RESTAURADO. Ese token
     * es justo el que el servidor revoco: devolverlo a su sitio solo repetiria
     * el 401 que empezo todo. De aqui sale un nombre, nada mas.
     */
    fun serieDelRespaldo(context: Context): String {
        return try {
            val json = leerRespaldo(context) ?: return ""
            json.optString("serial").orEmpty().trim()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer la serie del respaldo: ${e.javaClass.simpleName}")
            ""
        }
    }

    fun restaurarSiHaceFalta(context: Context): Boolean {
        try {
            val prefs = context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)

            // Dos averias distintas se veian igual desde fuera: la cabina nunca
            // se activo, o su almacen cifrado dejo de ser legible. La segunda es
            // la que reportan las cabinas que "piden reactivacion" estando dadas
            // de alta: la llave maestra del Keystore deja de servir -- pasa en
            // Android 7.1.2 tras un reinicio o una actualizacion del sistema -- y
            // a partir de ahi toda lectura falla aunque el archivo este intacto.
            val almacenRoto = !MosiSecureStore.almacenLegible(context)

            if (!almacenRoto) {
                if (prefs.getBoolean(PREF_RESTAURADO, false)) return false
                if (MosiSecureStore.estaActivado(context)) {
                    // Ya viene activada: el update conservo los datos. Se marca
                    // para no volver a mirar el archivo en cada arranque.
                    prefs.edit().putBoolean(PREF_RESTAURADO, true).apply()
                    return false
                }
            }
            // Un almacen roto ignora PREF_RESTAURADO a proposito. Esa marca existe
            // para no repetir la restauracion de una reinstalacion, pero el
            // Keystore puede romperse en cualquier momento, tantas veces como
            // quiera. Si la marca frenara tambien este caso, la cabina se
            // recuperaria la primera vez y nunca mas.
            // Cuando el almacen esta roto y el respaldo no sirve, no hay nada
            // que restaurar, pero si algo que limpiar: un almacen ilegible
            // tampoco se puede ESCRIBIR, asi que la cabina no podria activarse
            // ni tecleando un codigo a mano. Tirarlo no cuesta nada -- lo que
            // hay dentro es ilegible de todas formas -- y deja el equipo en
            // condiciones de volver a activarse, solo o con el instalador
            // delante.
            val rendirse = {
                if (almacenRoto) {
                    Log.w(TAG, "Sin respaldo utilizable: se descarta el almacén ilegible para poder reactivar")
                    MosiSecureStore.asegurarAlmacenUsable(context)
                }
                false
            }

            val json = leerRespaldo(context)
            if (json == null) {
                Log.d(TAG, "Cabina sin activar y sin respaldo de identidad")
                return rendirse()
            }
            val token = json.optString("token")
            if (!token.startsWith("MLMOSI_")) {
                Log.w(TAG, "El respaldo no trae un token valido")
                return rendirse()
            }

            // Solo ahora, con el respaldo ya leido y verificado, se tira el
            // almacen ilegible. Hacerlo antes cambiaria una cabina que no se
            // puede leer por una cabina vacia si el respaldo resultara
            // inservible -- el mismo problema, pero sin vuelta atras.
            if (almacenRoto && !MosiSecureStore.descartarAlmacenIlegible(context)) {
                Log.e(TAG, "No se pudo descartar el almacén ilegible: no se restaura")
                return false
            }

            MosiSecureStore.guardarActivacion(
                context = context,
                token = token,
                serial = json.optString("serial"),
                intervaloSegundos = json.optLong("intervalo", 120L),
                rutaTelemetria = json.optString("ruta_telemetria", "/api/mosi_telemetria.php"),
                rutaConsultaActualizacion = json.optString(
                    "ruta_consulta_actualizacion", "/api/mosi_actualizacion_consultar.php"
                ),
                rutaEventoActualizacion = json.optString(
                    "ruta_evento_actualizacion", "/api/mosi_actualizacion_evento.php"
                )
            )

            val editor = prefs.edit()
            json.optString("videoloop_host").takeIf { it.isNotBlank() }?.let {
                editor.putString(VideoLoopRemote.PREF_VIDEOLOOP_HOST, it)
            }
            json.optInt("videoloop_port", 0).takeIf { it > 0 }?.let {
                editor.putInt(VideoLoopRemote.PREF_VIDEOLOOP_PORT, it)
            }
            json.optString("videoloop_key").takeIf { it.isNotBlank() }?.let {
                editor.putString(VideoLoopRemote.PREF_VIDEOLOOP_KEY, it)
            }
            if (json.has("videoloop_mute")) {
                editor.putBoolean(
                    VideoLoopRemote.PREF_VIDEOLOOP_MEASUREMENT_MUTE,
                    json.optBoolean("videoloop_mute", true)
                )
            }
            editor.putBoolean(PREF_RESTAURADO, true).apply()

            Log.i(TAG, "♻️ Identidad restaurada desde el respaldo: serie ${json.optString("serial")}")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo restaurar la identidad: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
    }
}
