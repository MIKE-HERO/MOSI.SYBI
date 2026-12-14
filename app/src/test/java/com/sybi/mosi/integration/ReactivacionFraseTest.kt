package com.sybi.mosi.integration

import com.sybi.mosi.integration.ReactivacionRemota.Estado
import com.sybi.mosi.integration.ReactivacionRemota.Intento
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * La linea que la pantalla de activacion pone debajo de la version.
 *
 * Importa que sea exacta porque es lo unico que un tecnico delante de la cabina
 * va a leer: antes de esto, distinguir "la cabina no sabe quien es" de "nadie
 * la ha autorizado" obligaba a conectar un cable USB y leer el log.
 */
class ReactivacionFraseTest {

    private val ahora = 1_700_000_000_000L

    @Test
    fun `sin intentos todavia no inventa una antiguedad`() {
        val frase = ReactivacionRemota.frase(Intento(Estado.SIN_INTENTAR), ahora)
        assertEquals("esperando la primera consulta", frase)
        assertTrue(!frase.contains("hace"))
    }

    @Test
    fun `cada estado dice algo distinto`() {
        val frases = Estado.values().map {
            ReactivacionRemota.frase(Intento(it, "", ahora - 1_000L), ahora)
        }
        assertEquals(frases.size, frases.toSet().size)
    }

    @Test
    fun `el almacen ilegible se nombra, que es el caso que nadie adivina`() {
        val frase = ReactivacionRemota.frase(Intento(Estado.ALMACEN_ILEGIBLE, "", ahora - 5_000L), ahora)
        // Ya no basta con decir "no es legible": ahora que hay un almacen de
        // respaldo, este estado solo aparece si han fallado los dos, y la frase
        // tiene que decirlo o manda a mirar donde no es.
        assertTrue(frase.contains("Keystore"))
        assertTrue(frase.contains("almacén local"))
        assertTrue(frase.endsWith("hace 5 s"))
    }

    @Test
    fun `no autorizada no se confunde con no reconocida`() {
        val sinIdentidad = ReactivacionRemota.frase(Intento(Estado.SIN_IDENTIDAD, "", ahora), ahora)
        val noAutorizada = ReactivacionRemota.frase(Intento(Estado.NO_AUTORIZADA, "", ahora), ahora)
        assertTrue(sinIdentidad.contains("no reconoce"))
        assertTrue(noAutorizada.contains("no ha autorizado"))
    }

    @Test
    fun `el detalle del fallo se arrastra entre parentesis`() {
        val frase = ReactivacionRemota.frase(
            Intento(Estado.SIN_RESPUESTA, "timeout", ahora - 60_000L),
            ahora
        )
        assertTrue(frase.contains("(timeout)"))
    }

    @Test
    fun `un detalle vacio no deja parentesis huerfanos`() {
        val frase = ReactivacionRemota.frase(Intento(Estado.SIN_RESPUESTA, "", ahora), ahora)
        assertTrue(!frase.contains("("))
    }

    @Test
    fun `la antiguedad cambia de unidad y nunca es negativa`() {
        assertEquals("0 s", ReactivacionRemota.haceCuanto(ahora, ahora))
        assertEquals("59 s", ReactivacionRemota.haceCuanto(ahora - 59_000L, ahora))
        assertEquals("1 min", ReactivacionRemota.haceCuanto(ahora - 60_000L, ahora))
        assertEquals("59 min", ReactivacionRemota.haceCuanto(ahora - 3_599_000L, ahora))
        assertEquals("1 h", ReactivacionRemota.haceCuanto(ahora - 3_600_000L, ahora))
        // Reloj del equipo movido hacia atras: no puede salir "-3 s".
        assertEquals("0 s", ReactivacionRemota.haceCuanto(ahora + 3_000L, ahora))
    }
}
