package com.sybi.mosi

import kotlin.math.abs
import kotlin.math.max

/**
 * Criterios para comprobar una báscula ya calibrada.
 *
 * Por qué existe: una calibración de dos puntos (cero + pendiente) solo define una recta. Eso
 * no garantiza la medida, porque hay cosas que la recta no modela y que ninguna calibración
 * arregla:
 *
 *  - **Reparto entre celdas e inclinación.** Varias celdas sumadas; si el plato está torcido,
 *    una pata es corta o algo roza el chasis, el resultado depende de DÓNDE se pare la
 *    persona. Calibrar en el centro garantiza error en los bordes.
 *  - **No linealidad.** Calibrar con 20 kg y pesar a 90 arrastra la curvatura de la celda.
 *  - **Creep y deriva.** El cero se mueve solo, con el tiempo y con la temperatura.
 *
 * De ahí que comprobar NO sea repetir la calibración: es medir en sitios distintos de la recta
 * y ver si se cumple. Y comprobar en el mismo punto donde se calibró no demuestra nada, por
 * construcción — ver [esMismoPuntoQueCalibracion].
 *
 * Los umbrales son un punto de partida razonable para una báscula de persona, no una norma
 * metrológica: están en un solo sitio para poder ajustarlos con datos de campo.
 */
object ComprobacionBascula {

    /** Error admisible sobre el peso de comprobación. */
    const val TOLERANCIA_PCT = 1.0

    /** Suelo absoluto: por debajo de este peso el porcentaje deja de ser un criterio útil. */
    const val TOLERANCIA_MINIMA_KG = 0.2

    /** Residuo admisible al volver a cero tras retirar la carga. */
    const val TOLERANCIA_CERO_KG = 0.3

    /** Dispersión admisible entre posiciones del plato. */
    const val TOLERANCIA_ESQUINAS_KG = 0.4

    /**
     * Por debajo de esta diferencia relativa, el peso de comprobación es "el mismo" que el de
     * calibración y la comprobación no aporta información sobre la pendiente.
     */
    const val DIFERENCIA_MINIMA_PCT = 20.0

    /** Entre la tolerancia y su doble se considera límite: pasa, pero hay que vigilarla. */
    private const val FACTOR_LIMITE = 2.0

    enum class Veredicto { BIEN, LIMITE, MAL }

    data class ResultadoPeso(
        val medidoKg: Double,
        val realKg: Double,
        val errorKg: Double,
        val errorPct: Double,
        val toleranciaKg: Double,
        val veredicto: Veredicto
    )

    data class ResultadoCero(
        val residualKg: Double,
        val veredicto: Veredicto
    )

    data class ResultadoEsquinas(
        val lecturas: List<Double>,
        val dispersionKg: Double,
        val veredicto: Veredicto
    )

    /** Tolerancia en kg para un peso real dado: el mayor entre el % y el suelo absoluto. */
    fun toleranciaKg(realKg: Double): Double =
        max(TOLERANCIA_MINIMA_KG, abs(realKg) * TOLERANCIA_PCT / 100.0)

    private fun veredictoPor(desviacion: Double, tolerancia: Double): Veredicto = when {
        abs(desviacion) <= tolerancia -> Veredicto.BIEN
        abs(desviacion) <= tolerancia * FACTOR_LIMITE -> Veredicto.LIMITE
        else -> Veredicto.MAL
    }

    fun evaluarPeso(medidoKg: Double, realKg: Double): ResultadoPeso {
        val error = medidoKg - realKg
        val tolerancia = toleranciaKg(realKg)
        val pct = if (realKg != 0.0) error / realKg * 100.0 else 0.0
        return ResultadoPeso(medidoKg, realKg, error, pct, tolerancia, veredictoPor(error, tolerancia))
    }

    fun evaluarCero(residualKg: Double): ResultadoCero =
        ResultadoCero(residualKg, veredictoPor(residualKg, TOLERANCIA_CERO_KG))

    /**
     * Dispersión entre posiciones: max − min. Es lo único que importa aquí; el valor absoluto
     * ya lo juzga [evaluarPeso]. Una dispersión alta con un peso correcto en el centro es el
     * síntoma clásico de plato torcido o pata corta, y no se arregla calibrando.
     */
    fun evaluarEsquinas(lecturas: List<Double>): ResultadoEsquinas {
        if (lecturas.size < 2) return ResultadoEsquinas(lecturas, 0.0, Veredicto.BIEN)
        val dispersion = (lecturas.max() - lecturas.min())
        return ResultadoEsquinas(lecturas, dispersion, veredictoPor(dispersion, TOLERANCIA_ESQUINAS_KG))
    }

    /**
     * Si comprobar con [comprobacionKg] habiendo calibrado con [calibracionKg] no demuestra
     * nada sobre la pendiente, por estar demasiado cerca del punto de calibración.
     * Con [calibracionKg] a 0 (no consta) devuelve false: no hay con qué comparar.
     */
    fun esMismoPuntoQueCalibracion(comprobacionKg: Double, calibracionKg: Double): Boolean {
        if (calibracionKg <= 0.0 || comprobacionKg <= 0.0) return false
        val diferenciaPct = abs(comprobacionKg - calibracionKg) / calibracionKg * 100.0
        return diferenciaPct < DIFERENCIA_MINIMA_PCT
    }

    /** El peor de varios veredictos, para resumir la comprobación entera en uno. */
    fun peor(veredictos: List<Veredicto>): Veredicto = when {
        veredictos.contains(Veredicto.MAL) -> Veredicto.MAL
        veredictos.contains(Veredicto.LIMITE) -> Veredicto.LIMITE
        else -> Veredicto.BIEN
    }
}
