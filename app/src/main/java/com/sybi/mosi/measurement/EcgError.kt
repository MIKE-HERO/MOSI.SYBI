package com.sybi.mosi.measurement

/**
 * Codigos de error del ECG.
 *
 * Existen porque la app de ECG (com.ecgmac.ecgtab) no devuelve un resultado:
 * escribe un XML y un JPG en ECGDATA/RETURN y nosotros los buscamos. Cuando
 * esa escritura no ocurre, antes se guardaba la ruta del JPG anterior que
 * siguiera en memoria, de modo que el informe mostraba el trazo de OTRA
 * medicion como si fuera la de esta paciente. Ahora cada fallo tiene un
 * codigo propio, se guarda en lugar del resultado, y la ruta de la imagen
 * se deja vacia.
 *
 * [codigo] es lo que se le dice a quien da soporte; [clave] es lo que se
 * guarda en la base y viaja al servidor; [mensaje] es lo que ve la paciente.
 */
enum class EcgError(
    val codigo: String,
    val clave: String,
    val mensaje: String
) {
    /** La app de ECG no esta instalada o no se puede abrir. */
    APP_NO_DISPONIBLE(
        "ECG-01", "ECG_APP_NO_DISPONIBLE",
        "No se pudo abrir el equipo de ECG."
    ),

    /** No hay almacenamiento externo montado: no existe la carpeta ECGDATA. */
    SIN_ALMACENAMIENTO(
        "ECG-02", "ECG_SIN_ALMACENAMIENTO",
        "No se pudo acceder al almacenamiento del ECG."
    ),

    /** La app de ECG nunca escribio el XML de esta medicion. */
    SIN_ARCHIVO(
        "ECG-03", "ECG_SIN_ARCHIVO",
        "El ECG no genero ningun resultado."
    ),

    /** Hay XML pero el JPG del trazo no se escribio o no se puede leer. */
    SIN_IMAGEN(
        "ECG-04", "ECG_SIN_IMAGEN",
        "El ECG no genero la imagen del trazo."
    ),

    /** El XML existe pero esta vacio o no se puede leer. */
    XML_ILEGIBLE(
        "ECG-05", "ECG_XML_ILEGIBLE",
        "El resultado del ECG llego incompleto."
    ),

    /** Llego resultado pero sin frecuencia cardiaca o sin imagen utilizable. */
    DATOS_INCOMPLETOS(
        "ECG-06", "ECG_DATOS_INCOMPLETOS",
        "El ECG no entrego datos validos."
    ),

    /** Se agoto el tiempo de espera sin que apareciera el resultado. */
    TIEMPO_AGOTADO(
        "ECG-07", "ECG_TIEMPO_AGOTADO",
        "El ECG tardo demasiado y se cancelo."
    ),

    /** Excepcion inesperada al leer los archivos. */
    FALLO_LECTURA(
        "ECG-08", "ECG_FALLO_LECTURA",
        "Hubo un fallo al leer el resultado del ECG."
    );

    /** Lo que se muestra en pantalla: mensaje mas codigo para soporte. */
    fun textoParaPantalla(): String = "$mensaje ($codigo)"

    companion object {
        /**
         * Codigo que se guarda cuando se envia una medicion sin ECG y el
         * motivo concreto ya no esta disponible (por ejemplo, al reenviar
         * desde la base un registro viejo).
         */
        const val CLAVE_SIN_ECG = "ECG_SIN_DATOS"

        /** Devuelve el error cuya [clave] coincide, o null. */
        fun porClave(clave: String?): EcgError? =
            values().firstOrNull { it.clave == clave }

        /** true si [valor] es un codigo de error y no un resultado clinico. */
        fun esCodigoDeError(valor: String?): Boolean {
            if (valor.isNullOrBlank()) return false
            return valor == CLAVE_SIN_ECG || porClave(valor) != null
        }

        /**
         * Lo que se imprime donde iria el ritmo. Si [valor] es un codigo de
         * error devuelve una frase que dice que no hay ECG; si es un
         * resultado clinico lo devuelve tal cual.
         */
        fun textoLegible(valor: String?): String? {
            if (valor.isNullOrBlank()) return null
            if (valor == CLAVE_SIN_ECG) return "ECG no disponible"
            val error = porClave(valor) ?: return valor
            return "ECG no disponible: ${error.mensaje} (${error.codigo})"
        }

        /**
         * Version corta para tablas: solo el codigo (ECG-04). Si no es un
         * error, devuelve el valor original.
         */
        fun textoCorto(valor: String?): String {
            if (valor.isNullOrBlank()) return ""
            if (valor == CLAVE_SIN_ECG) return "Sin ECG"
            return porClave(valor)?.codigo ?: valor
        }
    }
}
