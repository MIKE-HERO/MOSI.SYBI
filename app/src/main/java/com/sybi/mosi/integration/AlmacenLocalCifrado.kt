package com.sybi.mosi.integration

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.Log
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Almacen cifrado que NO depende del Keystore de Android.
 *
 * Existe porque en las cabinas, Android 7.1.2, el Keystore es la pieza que se
 * rompe: la llave maestra deja de servir tras un reinicio o una actualizacion
 * del sistema y EncryptedSharedPreferences no vuelve a abrirse, ni siquiera
 * tirando el archivo y la llave. Cuando eso pasa, la cabina se queda sin poder
 * leer NI escribir su token: no se reactiva sola y tampoco tecleando un codigo
 * a mano. Era un callejon sin salida que solo se arreglaba reinstalando.
 *
 * La llave se deriva del propio equipo -- el mismo metodo que [RespaldoIdentidad],
 * que lleva tiempo funcionando -- asi que lo que rompe al Keystore no rompe a
 * esto.
 *
 * Sobre lo que protege y lo que no, para que nadie se confunda: el token ya
 * vive cifrado de esta misma forma en el respaldo de identidad, asi que esto no
 * expone nada que no estuviera expuesto. Protege contra copiar el archivo a
 * otra cabina -- el ANDROID_ID no coincide y GCM falla -- no contra alguien con
 * acceso real al equipo. Es lo mejor disponible cuando el Keystore, que si
 * seria fuerte, no esta operativo.
 *
 * Implementa [SharedPreferences] solo hasta donde lo usa [MosiSecureStore].
 * Lo que no se usa lanza en vez de devolver algo a medias.
 */
internal class AlmacenLocalCifrado(context: Context, nombre: String) : SharedPreferences {

    private companion object {
        const val TAG = "AlmacenLocal"
        const val LARGO_IV = 12
        const val TAG_BITS = 128
    }

    private val app = context.applicationContext
    private val base: SharedPreferences = app.getSharedPreferences(nombre, Context.MODE_PRIVATE)

    private fun llave(): SecretKeySpec {
        val androidId = runCatching {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val semilla = "mosi-almacen-local-v1|$androidId|${Build.MODEL}"
        return SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(semilla.toByteArray()), "AES")
    }

    private fun cifrar(texto: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, llave())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(texto.toByteArray()), Base64.NO_WRAP)
    }

    private fun descifrar(base64: String): String? = try {
        val todo = Base64.decode(base64, Base64.NO_WRAP)
        if (todo.size <= LARGO_IV) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, llave(), GCMParameterSpec(TAG_BITS, todo, 0, LARGO_IV))
            String(cipher.doFinal(todo, LARGO_IV, todo.size - LARGO_IV))
        }
    } catch (e: Exception) {
        Log.w(TAG, "Valor ilegible en el almacén local: ${e.javaClass.simpleName}")
        null
    }

    private fun texto(key: String): String? = base.getString(key, null)?.let { descifrar(it) }

    override fun getString(key: String, defValue: String?): String? = texto(key) ?: defValue
    override fun getInt(key: String, defValue: Int): Int = texto(key)?.toIntOrNull() ?: defValue
    override fun getLong(key: String, defValue: Long): Long = texto(key)?.toLongOrNull() ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = texto(key)?.toFloatOrNull() ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        texto(key)?.toBooleanStrictOrNull() ?: defValue
    override fun contains(key: String): Boolean = base.contains(key)

    override fun getAll(): MutableMap<String, *> =
        throw UnsupportedOperationException("El almacén local no expone todo su contenido")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        throw UnsupportedOperationException("El almacén local no guarda conjuntos")
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = Editor()

    private inner class Editor : SharedPreferences.Editor {
        private val destino = base.edit()

        private fun guardar(key: String, valor: String): SharedPreferences.Editor {
            destino.putString(key, cifrar(valor))
            return this
        }

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            if (value == null) remove(key) else guardar(key, value)
        override fun putInt(key: String, value: Int) = guardar(key, value.toString())
        override fun putLong(key: String, value: Long) = guardar(key, value.toString())
        override fun putFloat(key: String, value: Float) = guardar(key, value.toString())
        override fun putBoolean(key: String, value: Boolean) = guardar(key, value.toString())
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
            throw UnsupportedOperationException("El almacén local no guarda conjuntos")

        override fun remove(key: String): SharedPreferences.Editor { destino.remove(key); return this }
        override fun clear(): SharedPreferences.Editor { destino.clear(); return this }
        override fun commit(): Boolean = destino.commit()
        override fun apply() = destino.apply()
    }
}
