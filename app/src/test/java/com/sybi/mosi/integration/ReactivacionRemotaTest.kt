package com.sybi.mosi.integration

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * La precedencia con la que una cabina sin token averigua su propio numero de
 * serie para pedir que la reactiven.
 *
 * El orden no es cosmetico: cada sitio sobrevive a una averia distinta. El
 * almacen cifrado es el mas fiable pero es justo lo que se vacia con un 401;
 * DevicePrefs sobrevive a eso; el respaldo en almacenamiento externo sobrevive
 * incluso a desinstalar la app. Si la precedencia se invirtiera, una cabina que
 * cambio de serie usaria la vieja del respaldo y pediria token para otra ficha.
 */
class ReactivacionRemotaTest {

    @Test
    fun `gana la primera fuente que trae algo`() {
        assertEquals("MOSI-1", ReactivacionRemota.primeraSerieUtil("MOSI-1", "MOSI-2", "MOSI-3"))
    }

    @Test
    fun `una fuente vacia se salta`() {
        assertEquals("MOSI-2", ReactivacionRemota.primeraSerieUtil("", "MOSI-2", "MOSI-3"))
    }

    @Test
    fun `una preferencia con solo espacios no es un numero de serie`() {
        // El caso real: la clave existe en DevicePrefs pero quedo en blanco.
        // Darla por buena dejaria a la cabina preguntando por una serie vacia.
        assertEquals("MOSI-3", ReactivacionRemota.primeraSerieUtil("   ", "\t\n ", "MOSI-3"))
    }

    @Test
    fun `un null se salta igual que una cadena vacia`() {
        assertEquals("MOSI-3", ReactivacionRemota.primeraSerieUtil(null, null, "MOSI-3"))
    }

    @Test
    fun `la serie se devuelve recortada`() {
        // Viaja al servidor tal cual y alli se compara contra la ficha. Un
        // espacio de mas al teclearla no puede impedir la reactivacion.
        assertEquals("MOSI-0042", ReactivacionRemota.primeraSerieUtil("  MOSI-0042 "))
    }

    @Test
    fun `sin ninguna fuente devuelve vacio y no inventa nada`() {
        // Una cabina que no sabe quien es no puede pedir que la reactiven, y
        // tiene que decirlo claramente en vez de mandar algo a medias.
        assertEquals("", ReactivacionRemota.primeraSerieUtil(null, "", "  "))
    }
}
