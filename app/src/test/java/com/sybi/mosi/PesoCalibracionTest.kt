package com.sybi.mosi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * La aritmética de la corrección de peso, que es lo único que no se puede comprobar en campo
 * sin una báscula delante. El caso que motivó todo esto (2026-12-08) es el primero: ~10 kg de
 * desviación constante que la calibración de pendiente no arreglaba.
 */
class PesoCalibracionTest {

    private val delta = 0.0005

    @Test
    fun `sin correccion el peso pasa tal cual`() {
        assertEquals(42.846, PesoCalibracion.corregir(42.846, 0.0, 1.0), delta)
    }

    @Test
    fun `un cero desplazado se descuenta igual en todo el rango`() {
        // Es la firma del fallo reportado: la plataforma marca 10 kg de más esté quien esté.
        assertEquals(20.0, PesoCalibracion.corregir(30.0, 10.0, 1.0), delta)
        assertEquals(80.0, PesoCalibracion.corregir(90.0, 10.0, 1.0), delta)
    }

    @Test
    fun `el factor escala despues de descontar el cero, no antes`() {
        // (60 - 10) * 1.1 = 55, no 60*1.1 - 10 = 56.
        assertEquals(55.0, PesoCalibracion.corregir(60.0, 10.0, 1.1), delta)
    }

    @Test
    fun `nunca devuelve un peso negativo`() {
        // Plataforma vacía con el cero ya aplicado: la celda oscila y puede dar algo por debajo.
        assertEquals(0.0, PesoCalibracion.corregir(9.8, 10.0, 1.0), delta)
    }

    @Test
    fun `el factor se deduce sobre la carga, descontando el cero`() {
        // La placa marca 48.0 con 2.0 de cero; el técnico valida 50.0 reales.
        val f = PesoCalibracion.factorPara(validadoKg = 50.0, crudoKg = 48.0, ceroKg = 2.0)!!
        assertEquals(50.0 / 46.0, f, delta)
        assertEquals(50.0, PesoCalibracion.corregir(48.0, 2.0, f), delta)
    }

    @Test
    fun `sin carga suficiente no se deduce factor`() {
        // Si el técnico pulsa Finalizar con la plataforma vacía, un factor salido de ahí
        // multiplicaría el ruido de la celda por cualquier cosa.
        assertNull(PesoCalibracion.factorPara(validadoKg = 50.0, crudoKg = 0.3, ceroKg = 0.0))
    }

    @Test
    fun `un factor absurdo no se acepta`() {
        // Marcar 5 kg cuando de verdad hay 50 es un problema mecánico, no de calibración.
        assertNull(PesoCalibracion.factorPara(validadoKg = 50.0, crudoKg = 5.0, ceroKg = 0.0))
        assertNull(PesoCalibracion.factorPara(validadoKg = 10.0, crudoKg = 90.0, ceroKg = 0.0))
    }

    @Test
    fun `una calibracion que la placa acepta deja la correccion inerte`() {
        // Caso bueno: la placa obedece el cero y la pendiente, y la app no toca nada.
        assertEquals(50.0, PesoCalibracion.corregir(50.0, 0.0, 1.0), delta)
    }
}
