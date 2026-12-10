package com.sybi.mosi

import com.sybi.mosi.ComprobacionBascula.Veredicto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Los criterios con los que se da por buena una báscula. Es la parte que decide si un técnico
 * se va tranquilo o sigue buscando, así que conviene que los umbrales estén fijados por una
 * prueba y no por lo que recuerde quien toque el código el año que viene.
 */
class ComprobacionBasculaTest {

    private val delta = 0.0005

    // ── Peso de comprobación ──────────────────────────────────────────

    @Test
    fun `un error dentro del uno por ciento pasa`() {
        val r = ComprobacionBascula.evaluarPeso(medidoKg = 50.4, realKg = 50.0)
        assertEquals(0.4, r.errorKg, delta)
        assertEquals(0.8, r.errorPct, delta)
        assertEquals(Veredicto.BIEN, r.veredicto)
    }

    @Test
    fun `el error se juzga igual por arriba que por abajo`() {
        assertEquals(
            Veredicto.BIEN,
            ComprobacionBascula.evaluarPeso(medidoKg = 49.6, realKg = 50.0).veredicto
        )
    }

    @Test
    fun `entre una y dos veces la tolerancia queda en el limite`() {
        // 50 kg -> tolerancia 0.5; 0.8 está entre 0.5 y 1.0.
        assertEquals(
            Veredicto.LIMITE,
            ComprobacionBascula.evaluarPeso(medidoKg = 50.8, realKg = 50.0).veredicto
        )
    }

    @Test
    fun `los diez kilos del fallo original salen mal con claridad`() {
        val r = ComprobacionBascula.evaluarPeso(medidoKg = 60.0, realKg = 50.0)
        assertEquals(Veredicto.MAL, r.veredicto)
        assertEquals(20.0, r.errorPct, delta)
    }

    @Test
    fun `con pesos pequenos manda el suelo absoluto y no el porcentaje`() {
        // 5 kg al 1% serían 0.05 kg, una exigencia irreal para esta báscula.
        assertEquals(0.2, ComprobacionBascula.toleranciaKg(5.0), delta)
        assertEquals(
            Veredicto.BIEN,
            ComprobacionBascula.evaluarPeso(medidoKg = 5.15, realKg = 5.0).veredicto
        )
    }

    // ── Vuelta a cero ─────────────────────────────────────────────────

    @Test
    fun `volver a cero con residuo pequeno pasa`() {
        assertEquals(Veredicto.BIEN, ComprobacionBascula.evaluarCero(0.2).veredicto)
    }

    @Test
    fun `un residuo grande al descargar es creep o roce`() {
        assertEquals(Veredicto.MAL, ComprobacionBascula.evaluarCero(1.5).veredicto)
        // También cuenta por debajo de cero: la plataforma se quedó pegada hacia abajo.
        assertEquals(Veredicto.MAL, ComprobacionBascula.evaluarCero(-1.5).veredicto)
    }

    // ── Esquinas ──────────────────────────────────────────────────────

    @Test
    fun `cuatro posiciones parecidas pasan`() {
        val r = ComprobacionBascula.evaluarEsquinas(listOf(50.1, 50.0, 50.2, 49.9))
        assertEquals(0.3, r.dispersionKg, delta)
        assertEquals(Veredicto.BIEN, r.veredicto)
    }

    @Test
    fun `plato torcido se detecta aunque el centro mida bien`() {
        // Media 50.0 clavada, pero 2 kg de diferencia entre un borde y otro.
        val r = ComprobacionBascula.evaluarEsquinas(listOf(51.0, 49.0, 50.5, 49.5))
        assertEquals(2.0, r.dispersionKg, delta)
        assertEquals(Veredicto.MAL, r.veredicto)
    }

    @Test
    fun `con una sola lectura no se opina de las esquinas`() {
        assertEquals(Veredicto.BIEN, ComprobacionBascula.evaluarEsquinas(listOf(50.0)).veredicto)
    }

    // ── Mismo punto que la calibración ────────────────────────────────

    @Test
    fun `comprobar con el mismo peso con el que se calibro no demuestra nada`() {
        assertTrue(ComprobacionBascula.esMismoPuntoQueCalibracion(50.0, 50.0))
        assertTrue(ComprobacionBascula.esMismoPuntoQueCalibracion(55.0, 50.0))
    }

    @Test
    fun `un peso bastante distinto si sirve`() {
        assertFalse(ComprobacionBascula.esMismoPuntoQueCalibracion(20.0, 50.0))
        assertFalse(ComprobacionBascula.esMismoPuntoQueCalibracion(90.0, 50.0))
    }

    @Test
    fun `sin peso de calibracion registrado no se avisa de nada`() {
        assertFalse(ComprobacionBascula.esMismoPuntoQueCalibracion(50.0, 0.0))
    }

    // ── Resumen ───────────────────────────────────────────────────────

    @Test
    fun `el resumen se queda con el peor veredicto`() {
        assertEquals(
            Veredicto.MAL,
            ComprobacionBascula.peor(listOf(Veredicto.BIEN, Veredicto.MAL, Veredicto.LIMITE))
        )
        assertEquals(
            Veredicto.LIMITE,
            ComprobacionBascula.peor(listOf(Veredicto.BIEN, Veredicto.LIMITE))
        )
        assertEquals(Veredicto.BIEN, ComprobacionBascula.peor(listOf(Veredicto.BIEN)))
    }
}
