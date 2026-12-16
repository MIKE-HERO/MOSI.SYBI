package com.sybi.mosi

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.sybi.mosi.integration.AlmacenLocalCifrado
import com.sybi.mosi.integration.RespaldoIdentidad
import java.io.File
import java.util.Properties
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

/**
 * Envío de correo por SMTP directo desde la app (JavaMail). La configuración (servidor,
 * puerto, usuario, contraseña, remitente) la ingresa el administrador en la pantalla de
 * ajustes y se guarda en DevicePrefs; NO va escrita en el código.
 *
 * Aviso de seguridad: al ir las credenciales en el dispositivo (DevicePrefs), quien tenga
 * acceso root al equipo podría leerlas. Si eso llegara a pasar, rota la contraseña del buzón
 * en el panel del correo y vuelve a configurarla aquí.
 *
 * [enviar] es bloqueante (hace red): llámalo siempre desde un hilo de fondo, nunca en el
 * hilo principal.
 */
object EmailSender {

    private const val TAG = "EmailSender"

    const val PREF_HOST = "smtp_host"
    const val PREF_PORT = "smtp_port"
    const val PREF_USER = "smtp_user"
    const val PREF_PASS = "smtp_pass"
    const val PREF_FROM = "smtp_from"
    const val PREF_FROM_NAME = "smtp_from_name"
    const val PREF_SSL = "smtp_ssl"

    private const val DEFAULT_HOST = "mail.medicallife.com.mx"
    private const val DEFAULT_PORT = 465
    private const val DEFAULT_USER = "teleconsulta@medicallife.com.mx"
    data class Config(
        val host: String,
        val port: Int,
        val user: String,
        val pass: String,
        val from: String,
        val fromName: String,
        val useSsl: Boolean
    ) {
        fun esValida(): Boolean =
            host.isNotBlank() && port in 1..65535 && user.isNotBlank() && pass.isNotBlank() && from.isNotBlank()
    }

    // Config no sensible (servidor, puerto, usuario, remitente) en prefs normales.
    private fun prefs(context: Context) =
        context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)

    /** Archivo del almacen que no depende del Keystore, para cuando ese falle. */
    private const val SMTP_LOCAL = "SmtpLocal"

    /**
     * La contrasena SMTP va cifrada: la llave vive en el Android Keystore del
     * equipo, no en el APK ni en las prefs.
     *
     * Cuando el Keystore no esta operativo -- lo que les pasa a estas cabinas
     * con Android 7.1.2 tras un reinicio o una actualizacion del sistema --
     * antes se caia a DevicePrefs, que es texto plano: la contrasena del correo
     * quedaba legible para cualquiera con acceso al equipo, y en silencio.
     * Ahora se cae a [AlmacenLocalCifrado], que deriva su llave del propio
     * equipo y por tanto no se rompe por lo mismo. Se sigue pudiendo enviar
     * correo y no se degrada la proteccion.
     *
     * Si el almacen local ya guarda una contrasena, manda el aunque el Keystore
     * vuelva: si no, la cabina veria un almacen bueno y vacio y se quedaria sin
     * poder enviar nada hasta que alguien volviera a teclearla.
     */
    private fun securePrefs(context: Context): SharedPreferences {
        val local = AlmacenLocalCifrado(context, SMTP_LOCAL)
        if (runCatching { local.getString(PREF_PASS, "").orEmpty() }.getOrDefault("").isNotBlank()) {
            return local
        }
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                "SmtpSecure",
                masterKeyAlias,
                context.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Throwable) {
            // Throwable y no Exception: por aqui pasa Tink, que al leer un
            // keyset corrupto lanza cosas que no heredan de Exception.
            Log.e(TAG, "⚠️ No se pudo abrir el almacén cifrado, se usa el almacén local: ${e.javaClass.simpleName}")
            rescatarContrasenaEnClaro(context, local)
            local
        }
    }

    /**
     * Recoge la contrasena que una version anterior pudo dejar en texto plano.
     *
     * Mientras el Keystore estuvo roto, guardarConfig escribia la contrasena en
     * DevicePrefs sin cifrar. Donde eso haya pasado, el archivo sigue ahi con
     * la contrasena a la vista: se mueve al almacen local y se borra del plano.
     */
    private fun rescatarContrasenaEnClaro(context: Context, local: SharedPreferences) {
        runCatching {
            val plano = prefs(context)
            val enClaro = plano.getString(PREF_PASS, "").orEmpty()
            if (enClaro.isBlank()) return@runCatching
            local.edit().putString(PREF_PASS, enClaro).apply()
            plano.edit().remove(PREF_PASS).apply()
            Log.w(TAG, "🔐 Contraseña SMTP que estaba en texto plano movida al almacén local")
        }
    }

    fun cargarConfig(context: Context): Config {
        val p = prefs(context)
        return Config(
            host = p.getString(PREF_HOST, DEFAULT_HOST) ?: DEFAULT_HOST,
            port = p.getInt(PREF_PORT, DEFAULT_PORT),
            user = p.getString(PREF_USER, DEFAULT_USER) ?: DEFAULT_USER,
            pass = securePrefs(context).getString(PREF_PASS, "") ?: "",
            from = p.getString(PREF_FROM, p.getString(PREF_USER, DEFAULT_USER) ?: DEFAULT_USER) ?: DEFAULT_USER,
            fromName = p.getString(PREF_FROM_NAME, "") ?: "",
            useSsl = p.getBoolean(PREF_SSL, true)
        )
    }

    fun guardarConfig(context: Context, config: Config) {
        prefs(context).edit()
            .putString(PREF_HOST, config.host.trim())
            .putInt(PREF_PORT, config.port)
            .putString(PREF_USER, config.user.trim())
            .putString(PREF_FROM, config.from.trim())
            .putString(PREF_FROM_NAME, config.fromName.trim())
            .putBoolean(PREF_SSL, config.useSsl)
            .apply()
        securePrefs(context).edit().putString(PREF_PASS, config.pass).apply()
        // Respaldo inmediato: si el Keystore se rompe o alguien reinstala el
        // APK, esta es la unica copia de la contrasena que queda. Escribirla
        // aqui y no en el arranque significa que una cabina que se configura y
        // se apaga el mismo dia ya la tiene a salvo.
        //
        // Tambien cubre el caso contrario: si se guarda sin contrasena --porque
        // alguien la borro a proposito-- el respaldo se reescribe sin ella, asi
        // que no reaparece sola en el siguiente arranque.
        runCatching { RespaldoIdentidad.guardar(context, conservarCorreo = false) }
            .onFailure { Log.w(TAG, "No se pudo respaldar la config de correo: ${it.javaClass.simpleName}") }
    }

    fun estaConfigurado(context: Context): Boolean = cargarConfig(context).esValida()

    /**
     * Envía un correo con un adjunto opcional. Bloqueante: ejecutar en un hilo de fondo.
     * Devuelve Result.success si se entregó al servidor SMTP, o Result.failure con el error.
     */
    fun enviar(
        config: Config,
        destino: String,
        asunto: String,
        cuerpoHtml: String,
        adjunto: File? = null,
        nombreAdjunto: String = "informe.pdf"
    ): Result<Unit> {
        if (!config.esValida()) return Result.failure(IllegalStateException("Configuración SMTP incompleta"))
        if (destino.isBlank()) return Result.failure(IllegalStateException("Destinatario vacío"))

        return try {
            val props = Properties().apply {
                put("mail.smtp.host", config.host)
                put("mail.smtp.port", config.port.toString())
                put("mail.smtp.auth", "true")
                // Tiempos de espera para no colgar la app si el servidor no responde.
                put("mail.smtp.connectiontimeout", "15000")
                put("mail.smtp.timeout", "20000")
                put("mail.smtp.writetimeout", "20000")
                if (config.useSsl) {
                    // SMTPS (puerto 465): SSL/TLS desde el inicio.
                    put("mail.smtp.ssl.enable", "true")
                    put("mail.smtp.socketFactory.port", config.port.toString())
                    put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
                    put("mail.smtp.socketFactory.fallback", "false")
                } else {
                    // STARTTLS (p. ej. puerto 587).
                    put("mail.smtp.starttls.enable", "true")
                }
            }

            val session = Session.getInstance(props, object : Authenticator() {
                override fun getPasswordAuthentication() =
                    PasswordAuthentication(config.user, config.pass)
            })

            val message = MimeMessage(session).apply {
                setFrom(
                    if (config.fromName.isNotBlank()) InternetAddress(config.from, config.fromName)
                    else InternetAddress(config.from)
                )
                setRecipient(Message.RecipientType.TO, InternetAddress(destino))
                subject = asunto
            }

            val cuerpoParte = MimeBodyPart().apply { setContent(cuerpoHtml, "text/html; charset=utf-8") }
            val multipart = MimeMultipart().apply { addBodyPart(cuerpoParte) }

            if (adjunto != null && adjunto.exists()) {
                val adjParte = MimeBodyPart().apply {
                    dataHandler = DataHandler(FileDataSource(adjunto))
                    fileName = nombreAdjunto
                }
                multipart.addBodyPart(adjParte)
            }

            message.setContent(multipart)
            Transport.send(message)
            Log.d(TAG, "✉️ Correo enviado a $destino")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error enviando correo: ${e.message}", e)
            Result.failure(e)
        }
    }
}
