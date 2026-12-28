package com.sybi.mosi

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color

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
    /** Que figura se dibuja. El motor es el mismo para todas: cosas que caen. */
    val figura: Figura,
    /**
     * Cuanto tarda una particula en cruzar la pantalla, en segundos. Mas alto es
     * mas lento: la nieve cae despacio, el confeti no.
     */
    val caidaMin: Float,
    val caidaMax: Float,
    /** Cuantas particulas a la vez. Pocas a proposito: ver [TemporadaView]. */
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
    NINGUNA("ninguna", intArrayOf(), Figura.COPO, 1f, 1f, 0, 0, 0),

    NAVIDAD(
        "navidad",
        intArrayOf(Color.WHITE, 0xFFE8F4FF.toInt(), 0xFFCFE6FF.toInt()),
        Figura.COPO, 9f, 16f, 28,
        // rojo <-> verde
        0xFFB3261E.toInt(), 0xFF1E7A3C.toInt()
    ),

    /*
     * 2026-12-28: eran destellos sobre azul de noche. Ahora campanitas, y la
     * paleta entera en blanco, amarillo y dorado, que es lo que se pidio para
     * el ano nuevo.
     *
     * Son MENOS que las demas (16 contra 20-28) y caen mas despacio a
     * proposito: una campana es una silueta reconocible, no una mota. Muchas y
     * rapidas se leen como ruido; pocas y lentas, como un adorno.
     */
    ANO_NUEVO(
        "ano_nuevo",
        intArrayOf(Color.WHITE, 0xFFFFE066.toInt(), 0xFFD4AF37.toInt()),
        Figura.CAMPANA, 8f, 15f, 16,
        // dorado <-> amarillo calido
        0xFFD4AF37.toInt(), 0xFFF2C94C.toInt()
    ),

    DIA_MUERTOS(
        "dia_muertos",
        intArrayOf(0xFFFF8A00.toInt(), 0xFFFFB74D.toInt(), 0xFFD84315.toInt()),
        Figura.PETALO, 6f, 11f, 24,
        // morado <-> naranja
        0xFF5B2A86.toInt(), 0xFFD2601A.toInt()
    ),

    PATRIO(
        "patrio",
        intArrayOf(0xFF006847.toInt(), Color.WHITE, 0xFFCE1126.toInt()),
        Figura.CONFETI, 4f, 8f, 26,
        // verde <-> rojo de la bandera
        0xFF006847.toInt(), 0xFFCE1126.toInt()
    ),

    SAN_VALENTIN(
        "san_valentin",
        intArrayOf(0xFFE8536F.toInt(), 0xFFFF93A8.toInt(), 0xFFFFD1DA.toInt()),
        Figura.CORAZON, 7f, 13f, 20,
        // rojo <-> rosa
        0xFFB3254A.toInt(), 0xFFE87DA0.toInt()
    ),

    PRIMAVERA(
        "primavera",
        intArrayOf(0xFFFFC2D4.toInt(), 0xFFFFE0EA.toInt(), 0xFFF7A8C0.toInt()),
        Figura.PETALO, 7f, 13f, 22,
        // rosa <-> verde tierno
        0xFFE88AAE.toInt(), 0xFF5FA85F.toInt()
    );

    enum class Figura { COPO, PETALO, CONFETI, CORAZON, DESTELLO, CAMPANA }

    companion object {

        private const val PREFS = "AppPrefs"
        private const val PREF_TEMPORADA = "TemporadaVisual"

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
            alCambiar: (Temporada) -> Unit
        ): SharedPreferences.OnSharedPreferenceChangeListener {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val oyente = SharedPreferences.OnSharedPreferenceChangeListener { p, clave ->
                // clave llega null cuando se vacian las preferencias de golpe.
                if (clave == null || clave == PREF_TEMPORADA) {
                    alCambiar(de(p.getString(PREF_TEMPORADA, null)))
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

        fun actual(context: Context): Temporada =
            de(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_TEMPORADA, null))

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
        fun guardar(context: Context, clave: String?): Boolean {
            if (clave == null) return false
            val nueva = de(clave)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (nueva == de(prefs.getString(PREF_TEMPORADA, null))) return false
            prefs.edit().putString(PREF_TEMPORADA, nueva.clave).apply()
            return true
        }
    }
}
