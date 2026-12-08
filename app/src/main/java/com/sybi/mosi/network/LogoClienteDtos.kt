package com.sybi.mosi.network

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName
import java.lang.reflect.Type

/**
 * Logos y razón social del cliente (subrogado) para el encabezado/pie de página
 * del PDF de resultados. Endpoint nuevo, independiente de usuariosWeb/buscar.
 *
 * GET usuariosWeb/logosCliente?id_cliente={idCliente}
 *
 * Si el cliente no tiene logos registrados, el servidor responde
 * success=true, codigo="200" y SIN el objeto "logos".
 */
data class LogosClienteResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("codigo") val codigo: String? = null,
    @SerializedName("mensaje") val mensaje: String? = null,
    @SerializedName("logos") val logos: LogoClienteDto? = null
)

/**
 * Imagen de un lado (izquierdo/derecho) tal como la devuelve HOY el servidor.
 *
 * El 2026-11-03 el endpoint cambió logoIzquierdo/logoDerecho de ser un STRING con la URL
 * a ser un OBJETO {url, archivo, tipo, origen}, para poder priorizar el SVG que esté en la
 * carpeta del cliente sobre la ruta guardada en la columna logoI/logoD — es decir, para
 * permitir reemplazar un logo dejando el archivo nuevo en la carpeta, sin tocar la tabla.
 *
 * La app NO se actualizó con ese cambio: siguió declarando el campo como String, así que
 * Gson reventaba al parsear ("Expected a string but was BEGIN_OBJECT"), la excepción se
 * tragaba en ClienteLogoCache.obtenerDto y el kiosco caía al DTO cacheado de antes del
 * 2026-11-03. Resultado: los logos quedaron congelados en la versión vieja y reemplazarlos
 * en el servidor no tenía ningún efecto visible.
 *
 * [LogoImagenDeserializer] acepta las DOS formas a propósito: el GET manda el objeto, pero
 * el POST de subida (subirLogoCliente) sigue devolviendo un string, y las cachés que ya
 * están escritas en los kioscos también son strings.
 */
data class LogoImagenDto(
    @SerializedName("url") val url: String? = null,
    @SerializedName("archivo") val archivo: String? = null,
    /** Extensión real del archivo ("svg", "png"…). Es la del servidor, no una adivinada. */
    @SerializedName("tipo") val tipo: String? = null,
    /** "svg" (archivo encontrado en la carpeta) o "bd" (ruta de la columna). Solo para depurar. */
    @SerializedName("origen") val origen: String? = null
)

class LogoImagenDeserializer : JsonDeserializer<LogoImagenDto> {
    override fun deserialize(
        json: JsonElement?,
        typeOfT: Type?,
        context: JsonDeserializationContext?
    ): LogoImagenDto? {
        if (json == null || json.isJsonNull) return null
        if (json.isJsonPrimitive) {
            return LogoImagenDto(url = json.asString?.trim()?.ifBlank { null })
        }
        if (!json.isJsonObject) return null
        val obj = json.asJsonObject
        fun campo(nombre: String): String? =
            obj.get(nombre)?.takeIf { !it.isJsonNull }?.asString?.trim()?.ifBlank { null }
        return LogoImagenDto(
            url = campo("url"),
            archivo = campo("archivo"),
            tipo = campo("tipo"),
            origen = campo("origen")
        )
    }
}

/**
 * Gson de la app: el de siempre más el adaptador que tolera las dos formas de
 * [LogoImagenDto]. Lo usan tanto Retrofit (respuestas del servidor) como la caché en
 * disco de ClienteLogoCache — si solo lo usara uno de los dos, la caché volvería a
 * romperse al releerse.
 */
object ApiGson {
    val instance: Gson = GsonBuilder()
        .registerTypeAdapter(LogoImagenDto::class.java, LogoImagenDeserializer())
        .create()
}

data class LogoClienteDto(
    @SerializedName("idCliente") val idCliente: Int? = null,
    @SerializedName("razonSocial") val razonSocial: String? = null,
    // Dirección del NEGOCIO/cliente (no la del paciente).
    @SerializedName("direccion") val direccion: String? = null,
    @SerializedName("codigoPostal") val codigoPostal: String? = null,
    @SerializedName("estado") val estado: String? = null,
    @SerializedName("rfc") val rfc: String? = null,
    // Objeto {url, archivo, tipo, origen} desde 2026-11-03; también se acepta el string
    // suelto que mandan el POST de subida y las cachés viejas. Cualquiera puede venir null.
    @SerializedName("logoIzquierdo") val logoIzquierdo: LogoImagenDto? = null,
    @SerializedName("logoDerecho") val logoDerecho: LogoImagenDto? = null,
    // La firma NO cambió de forma: sigue siendo una URL suelta.
    @SerializedName("firma") val firma: String? = null,
    @SerializedName("nombreFirma") val nombreFirma: String? = null,
    @SerializedName("puesto") val puesto: String? = null
)

/**
 * POST usuariosWeb/logosCliente (multipart/form-data): sube/actualiza la imagen de un cliente
 * en un slot ("izquierdo" | "derecho" | "firma"). En éxito, el servidor devuelve el mismo shape
 * que el GET (con las URLs ya actualizadas) más el slot guardado, para refrescar sin otra llamada.
 */
data class ActualizarLogoResponse(
    @SerializedName("success") val success: Boolean = false,
    @SerializedName("codigo") val codigo: String? = null,
    @SerializedName("mensaje") val mensaje: String? = null,
    @SerializedName("slot") val slot: String? = null,
    @SerializedName("logos") val logos: LogoClienteDto? = null
)
