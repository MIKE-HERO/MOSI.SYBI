package com.sybi.mosi.measurement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprueba los codigos de error del ECG.
 *
 * Lo que de verdad importa aqui: un codigo de error jamas debe pasar por un
 * resultado clinico, y un resultado clinico jamas debe tomarse por un codigo
 * de error. Si eso se confunde, el informe miente en una de las dos
 * direcciones.
 */
class EcgErrorTest {

    @Test
    fun `cada codigo y cada clave son unicos`() {
        val codigos = EcgError.values().map { it.codigo }
        val claves = EcgError.values().map { it.clave }
        assertEquals("Hay codigos repetidos", codigos.size, codigos.toSet().size)
        assertEquals("Hay claves repetidas", claves.size, claves.toSet().size)
    }

    @Test
    fun `toda clave empieza por ECG_ y todo codigo por ECG-`() {
        EcgError.values().forEach {
            assertTrue("Clave inesperada: ${it.clave}", it.clave.startsWith("ECG_"))
            assertTrue("Codigo inesperado: ${it.codigo}", it.codigo.startsWith("ECG-"))
            assertTrue("Mensaje vacio en ${it.clave}", it.mensaje.isNotBlank())
        }
    }

    @Test
    fun `porClave encuentra cada error y nada mas`() {
        EcgError.values().forEach {
            assertEquals(it, EcgError.porClave(it.clave))
        }
        assertNull(EcgError.porClave(null))
        assertNull(EcgError.porClave(""))
        assertNull(EcgError.porClave("Sinus rhythm"))
        assertNull(EcgError.porClave("ECG_INVENTADO"))
    }

    @Test
    fun `esCodigoDeError distingue fallo de resultado clinico`() {
        EcgError.values().forEach {
            assertTrue(it.clave, EcgError.esCodigoDeError(it.clave))
        }
        assertTrue(EcgError.esCodigoDeError(EcgError.CLAVE_SIN_ECG))

        // Resultados clinicos reales que devuelve el equipo: no son errores.
        listOf(
            "Sinus rhythm",
            "Sinus bradycardia",
            "Ritmo sinusal normal",
            "0",
            "",
            null
        ).forEach {
            assertFalse("Se tomo por error: $it", EcgError.esCodigoDeError(it))
        }
    }

    @Test
    fun `textoLegible traduce el fallo y respeta el diagnostico`() {
        val texto = EcgError.textoLegible(EcgError.SIN_IMAGEN.clave)!!
        assertTrue("Falta el codigo de soporte", texto.contains("ECG-04"))
        assertFalse("Se filtro la clave cruda", texto.contains("ECG_SIN_IMAGEN"))
        assertTrue(texto.startsWith("ECG no disponible"))

        assertEquals("Sin ECG en absoluto", "ECG no disponible", EcgError.textoLegible(EcgError.CLAVE_SIN_ECG))
        assertEquals("Sinus rhythm", EcgError.textoLegible("Sinus rhythm"))
        assertNull(EcgError.textoLegible(null))
        assertNull(EcgError.textoLegible(""))
    }

    @Test
    fun `textoCorto cabe en una celda de tabla`() {
        assertEquals("ECG-07", EcgError.textoCorto(EcgError.TIEMPO_AGOTADO.clave))
        assertEquals("Sin ECG", EcgError.textoCorto(EcgError.CLAVE_SIN_ECG))
        assertEquals("Sinus rhythm", EcgError.textoCorto("Sinus rhythm"))
        assertEquals("", EcgError.textoCorto(null))
        EcgError.values().forEach {
            assertTrue(
                "Demasiado largo para la columna: ${it.codigo}",
                EcgError.textoCorto(it.clave).length <= 10
            )
        }
    }

    @Test
    fun `el texto de pantalla lleva mensaje y codigo`() {
        EcgError.values().forEach {
            val t = it.textoParaPantalla()
            assertTrue(t.contains(it.mensaje))
            assertTrue(t.contains(it.codigo))
        }
    }

    @Test
    fun `la clave generica no choca con ningun error concreto`() {
        assertNull(
            "CLAVE_SIN_ECG no debe coincidir con un error del enum",
            EcgError.porClave(EcgError.CLAVE_SIN_ECG)
        )
    }
}
