package com.sybi.mosi

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import org.json.JSONObject

/**
 * Temporadas visuales: el adorno que la cabina pinta en su pantalla de inicio y
 * de reposo.
 *
 * Quien decide es el panel, por cabina, y el dato viaja en el latido
 * (mosi_orden_consultar.php) como un campo "temporada". Es DECLARATIVO: viene en
 * cada vuelta, asi que tanto enciende el adorno como lo apaga, y una cabina
 * reinstalada se corrige sola en el siguiente sondeo. Mismo trato que
 * [com.sybi.mosi.integration.LogoInicioRemoto] da al logotipo.
 *
 * Las claves son un contrato con el panel: estan en TemporadaVisual::CATALOGO del
 * lado de PHP. Renombrar una aqui sin tocar alla deja cabinas esperando una
 * temporada que nadie les mandara; al reves, deja al panel ofreciendo un adorno
 * que la cabina no sabe pintar. Por eso [de] cae en [NINGUNA] ante cualquier
 * clave desconocida en lugar de fallar: una cabina vieja que reciba una
 * temporada nueva debe quedarse sin adorno, no romperse.
 */
enum class Temporada(
    /** La clave que viaja en el JSON. No se cambia sin mirar el catalogo de PHP. */
    val clave: String,
    /** Colores de las figuras; se reparten al azar entre las particulas. */
    val colores: IntArray,
    /**
     * Como se mueve lo que se pinta. Ya no hay un unico motor:
     *
     *  - [Motor.CAIDA]      cosas que caen de arriba abajo, con vaiven.
     *  - [Motor.DERIVA]     cosas que cruzan de lado, como las hojas de otono.
     *  - [Motor.PIROTECNIA] dos cohetes que suben, se encuentran y estallan.
     */
    val motor: Motor,
    /** Que figura se dibuja. [Motor.PIROTECNIA] no la usa: pinta estelas y chispas. */
    val figura: Figura,
    /**
     * CAIDA y DERIVA: cuanto tarda una particula en cruzar la pantalla, en
     * segundos. Mas alto es mas lento: la nieve cae despacio, el confeti no.
     *
     * PIROTECNIA: cuanto tardan los cohetes en subir hasta encontrarse.
     */
    val caidaMin: Float,
    val caidaMax: Float,
    /**
     * CAIDA y DERIVA: cuantas particulas a la vez.
     * PIROTECNIA: cuantos cohetes puede haber en el aire a la vez. Salen en
     * tandas de dos o tres cada 5-10 s, no de forma continua.
     *
     * Pocas a proposito en los dos casos: ver [TemporadaView].
     */
    val cuantas: Int,
    /**
     * Los dos colores entre los que va y viene el tinte del fondo. OPACOS a
     * proposito: aqui se dice QUE color, y quien lo pinta decide con cuanta
     * fuerza, porque eso depende del fondo que tenga puesta la cabina.
     *
     * 0 en las dos significa "sin tinte": el fondo se queda como estaba.
     */
    val tinteA: Int,
    val tinteB: Int
) {
    NINGUNA("ninguna", intArrayOf(), Motor.CAIDA, Figura.COPO, 1f, 1f, 0, 0, 0),

    /** 2026-12-31: era nieve cayendo; ahora muerdago que cruza con el viento. */
    NAVIDAD(
        "navidad",
        intArrayOf(Color.WHITE, 0xFFE8F4FF.toInt(), 0xFFCFE6FF.toInt()),
        Motor.DERIVA, Figura.MUERDAGO, 9f, 16f, 28,
        // rojo <-> verde
        0xFFB3261E.toInt(), 0xFF1E7A3C.toInt()
    ),

    /*
     * Pirotecnia de verbena: seis tonos entre amarillo, blanco, rojo, azul y
     * magenta, y cada chispa toma el suyo. El naranja esta ahi para que el salto
     * de amarillo a rojo no quede partido.
     *
     * Los numeros (1.3-1.9 s de subida, 3 cohetes) los lleva [TemporadaView].
     */
    ANO_NUEVO(
        "ano_nuevo",
        intArrayOf(
            Color.WHITE,
            0xFFFFE050.toInt(),   // amarillo
            0xFFFF922A.toInt(),   // naranja
            0xFFE83A3A.toInt(),   // rojo
            0xFF4A82F6.toInt(),   // azul
            0xFFD64AD6.toInt()    // magenta
        ),
        Motor.PIROTECNIA, Figura.COPO, 1.3f, 1.9f, 3,
        // dorado <-> amarillo calido
        0xFFD4AF37.toInt(), 0xFFF2C94C.toInt()
    ),

    DIA_MUERTOS(
        "dia_muertos",
        intArrayOf(0xFFFF8A00.toInt(), 0xFFFFB74D.toInt(), 0xFFD84315.toInt()),
        Motor.CAIDA, Figura.PETALO, 6f, 11f, 24,
        // morado <-> naranja
        0xFF5B2A86.toInt(), 0xFFD2601A.toInt()
    ),

    PATRIO(
        "patrio",
        intArrayOf(0xFF006847.toInt(), Color.WHITE, 0xFFCE1126.toInt()),
        Motor.CAIDA, Figura.CONFETI, 4f, 8f, 26,
        // verde <-> rojo de la bandera
        0xFF006847.toInt(), 0xFFCE1126.toInt()
    ),

    /** 2026-12-28: eran corazones cayendo; ahora pirotecnia rosa y roja. */
    SAN_VALENTIN(
        "san_valentin",
        intArrayOf(0xFFE8536F.toInt(), 0xFFFF93A8.toInt(), 0xFFFFD1DA.toInt()),
        Motor.PIROTECNIA, Figura.CORAZON, 1.3f, 1.9f, 3,
        // rojo <-> rosa
        0xFFB3254A.toInt(), 0xFFE87DA0.toInt()
    ),

    /** 2026-12-28: eran petalos rosas; ahora pirotecnia verde y blanca. */
    PRIMAVERA(
        "primavera",
        intArrayOf(Color.WHITE, 0xFF5FA85F.toInt(), 0xFFA8E0A8.toInt()),
        Motor.PIROTECNIA, Figura.PETALO, 1.3f, 1.9f, 3,
        // verde tierno <-> blanco verdoso
        0xFF5FA85F.toInt(), 0xFFD8F0D8.toInt()
    ),

    /*
     * Temporada nueva (2026-12-28). La unica que NO cae: las hojas cruzan de
     * lado, que es como las lleva el viento. De ahi [Motor.DERIVA].
     *
     * Son mas lentas que cualquier caida (14-24 s de lado a lado) a proposito:
     * una hoja que cruza rapido parece basura volando.
     */
    OTONO(
        "otono",
        intArrayOf(0xFFD98324.toInt(), 0xFFB5651D.toInt(), 0xFFE8C07D.toInt()),
        Motor.DERIVA, Figura.HOJA, 14f, 24f, 14,
        // ambar <-> cobre
        0xFFC9731B.toInt(), 0xFF8C4A1E.toInt()
    ),

    /*
     * Temporada nueva (2026-12-31). Invierno generico, aparte de NAVIDAD:
     * nieve que cruza de lado (DERIVA) en vez de caer, y SIN tinte de fondo
     * (0, 0) para que sirva sobre cualquier fondo que tenga la cabina.
     */
    INVIERNO_SEASON(
        "invierno_season",
        intArrayOf(Color.WHITE, 0xFF9AD0FF.toInt(), 0xFF57CAC7.toInt()),
        Motor.DERIVA, Figura.COPO, 15f, 25f, 32,
        // sin tinte
        0, 0
    );

    /** La definicion visual de esta temporada conocida, lista para la vista. */
    fun visual(): TemporadaVisual =
        TemporadaVisual(clave, colores, motor, figura, caidaMin, caidaMax, cuantas, tinteA, tinteB)

    enum class Motor { CAIDA, DERIVA, PIROTECNIA }

    enum class Figura {
        COPO, PETALO, CONFETI, CORAZON, DESTELLO, HOJA, MUERDAGO,
        FLOR, HOJA_SECA, SOL, CAMPANA, ESTRELLA, LUNA, GOTA,
        CALAVERA, CALABAZA, TREBOL, MARIPOSA, REGALO, BASTON
    }

    companion object {

        private const val PREFS = "AppPrefs"
        private const val PREF_TEMPORADA = "TemporadaVisual"
        private const val PREF_TEMPORADA_JSON = "TemporadaVisualJson"

        /** Traduce la clave del panel; lo desconocido cae en [NINGUNA]. */
        fun de(clave: String?): Temporada {
            val c = clave?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.clave == c } ?: NINGUNA
        }

        /** La temporada puesta ahora mismo en esta cabina. */
        /**
         * Avisa cuando la temporada cambia, con la pantalla ya a la vista.
         *
         * Sin esto el adorno NO entraba hasta la siguiente vuelta a primer
         * plano: el sondeo escribe en las preferencias, pero nadie se lo dice
         * a la vista que ya esta pintando. En una cabina en reposo eso
         * significa que no entra nunca, porque nadie la toca.
         *
         * El oyente devuelto hay que GUARDARLO en un campo: SharedPreferences
         * lo referencia en debil, y uno suelto deja de avisar en cuanto pasa
         * el recolector, sin ruido ni rastro.
         */
        fun observar(
            context: Context,
            alCambiar: (TemporadaVisual) -> Unit
        ): SharedPreferences.OnSharedPreferenceChangeListener {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val oyente = SharedPreferences.OnSharedPreferenceChangeListener { _, clave ->
                // clave llega null cuando se vacian las preferencias de golpe.
                if (clave == null || clave == PREF_TEMPORADA || clave == PREF_TEMPORADA_JSON) {
                    alCambiar(actual(context))
                }
            }
            prefs.registerOnSharedPreferenceChangeListener(oyente)
            return oyente
        }

        fun dejarDeObservar(
            context: Context,
            oyente: SharedPreferences.OnSharedPreferenceChangeListener
        ) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(oyente)
        }

        fun actual(context: Context): TemporadaVisual {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val clave = prefs.getString(PREF_TEMPORADA, null)?.trim()
            val json = prefs.getString(PREF_TEMPORADA_JSON, null)
            if (!json.isNullOrBlank()) {
                val v = parseVisual(json)
                if (v != null && (clave == null || v.clave == clave)) return v
            }
            return de(clave).visual()
        }

        /**
         * Guarda lo que mando el panel.
         *
         * **Quien manda es esta memoria, no la red.** El latido solo avisa de los
         * cambios: la pantalla pinta siempre lo que hay guardado aqui, sin
         * consultar nada, asi que un corte de internet no quita el adorno.
         *
         * Por eso `clave == null` NO apaga nada. En el panel, null significa "no
         * lo se" -- falta la columna, o la base tropezo -- y apagar el adorno de
         * todo el parque por un hipo de base de datos seria el peor desenlace
         * posible para un adorno. Apagarlo de verdad se pide con "ninguna", que
         * es una decision de alguien y si se obedece.
         *
         * @return true solo si cambio respecto a lo que habia, para no rehacer
         *   nada en los casi 3,000 latidos diarios que no traen novedad.
         */
        fun guardar(context: Context, clave: String?, visualJson: String? = null): Boolean {
            if (clave == null) return false
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            // Solo se acepta un def que PARSEA; uno roto no debe pisar lo bueno.
            val jsonNuevo = visualJson?.takeIf { it.isNotBlank() && parseVisual(it) != null }
            // Con def custom se guarda la clave CRUDA; sin el, la canonica conocida.
            val claveNueva = if (jsonNuevo != null) clave.trim() else de(clave).clave
            val claveActual = prefs.getString(PREF_TEMPORADA, null)
            val jsonActual = prefs.getString(PREF_TEMPORADA_JSON, null)
            if (claveNueva == claveActual && jsonNuevo == jsonActual) return false
            val e = prefs.edit().putString(PREF_TEMPORADA, claveNueva)
            if (jsonNuevo != null) e.putString(PREF_TEMPORADA_JSON, jsonNuevo) else e.remove(PREF_TEMPORADA_JSON)
            e.apply()
            return true
        }

        /** Construye una [TemporadaVisual] desde el JSON del latido, o null si no sirve. */
        fun parseVisual(json: String): TemporadaVisual? {
            return try {
                val o = JSONObject(json)
                val clave = o.optString("clave").trim()
                if (clave.isEmpty()) return null
                val arr = o.optJSONArray("colores") ?: return null
                val cols = IntArray(arr.length()) { color(arr.optString(it)) }
                TemporadaVisual(
                    clave,
                    cols,
                    enumOrNull<Motor>(o.optString("motor")) ?: Motor.CAIDA,
                    enumOrNull<Figura>(o.optString("figura")) ?: Figura.COPO,
                    o.optDouble("caidaMin", 6.0).toFloat(),
                    o.optDouble("caidaMax", 10.0).toFloat(),
                    o.optInt("cuantas", 0),
                    color(o.optString("tinteA")),
                    color(o.optString("tinteB"))
                )
            } catch (e: Exception) {
                null
            }
        }

        private fun color(s: String?): Int {
            val v = s?.trim().orEmpty()
            if (v.isEmpty() || v.equals("null", ignoreCase = true)) return 0
            return try { Color.parseColor(if (v.startsWith("#")) v else "#$v") } catch (e: Exception) { 0 }
        }

        private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
            try { if (name.isNullOrBlank()) null else enumValueOf<T>(name.trim().uppercase()) }
            catch (e: Exception) { null }
    }
}

/**
 * Definicion visual YA resuelta de una temporada: o la de una [Temporada]
 * conocida (via [Temporada.visual]) o una que llego entera desde el panel en el
 * latido (via [Temporada.parseVisual]). [TemporadaView] solo conoce esto, nunca
 * el enum, para que una temporada nueva que recombine figuras y colores ya
 * existentes no obligue a recompilar el APK.
 */
class TemporadaVisual(
    val clave: String,
    val colores: IntArray,
    val motor: Temporada.Motor,
    val figura: Temporada.Figura,
    val caidaMin: Float,
    val caidaMax: Float,
    val cuantas: Int,
    val tinteA: Int,
    val tinteB: Int
) {
    /** Huella para detectar cambios sin comparar el IntArray por referencia. */
    val firma: String = buildString {
        append(clave).append('|').append(motor).append('|').append(figura)
        append('|').append(caidaMin).append('|').append(caidaMax)
        append('|').append(cuantas).append('|').append(tinteA).append('|').append(tinteB)
        append('|'); for (c in colores) { append(c); append(',') }
    }
}
