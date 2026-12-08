package com.sybi.mosi.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * El contrato de GET usuariosWeb/logosCliente cambió el 2026-11-03 (logoIzquierdo/logoDerecho
 * pasaron de string a objeto) y la app no se enteró: Gson reventaba, la excepción se tragaba
 * y el kiosco se quedaba con el DTO cacheado de antes de esa fecha. Estas pruebas fijan que
 * AMBAS formas se siguen entendiendo, porque en producción conviven las tres fuentes:
 * el GET (objeto), el POST de subida (string) y las cachés ya escritas en los kioscos (string).
 */
class LogoClienteDtoTest {

    private fun parsear(json: String): LogoClienteDto? =
        ApiGson.instance.fromJson(json, LogosClienteResponse::class.java).logos

    @Test
    fun `objeto con url y tipo (GET actual)`() {
        val logos = parsear(
            """{"success":true,"codigo":"0","logos":{
                 "idCliente":155,
                 "logoIzquierdo":{"url":"https://www.sybiml.com/system/uploads/subrogados_logos/155/izquierdo_20261203101500.svg",
                                  "archivo":"izquierdo_20261203101500.svg","tipo":"svg","origen":"svg"},
                 "logoDerecho":null,
                 "firma":"https://www.sybiml.com/f.png"}}"""
        )
        assertEquals(
            "https://www.sybiml.com/system/uploads/subrogados_logos/155/izquierdo_20261203101500.svg",
            logos?.logoIzquierdo?.url
        )
        assertEquals("svg", logos?.logoIzquierdo?.tipo)
        assertEquals("svg", logos?.logoIzquierdo?.origen)
        assertNull(logos?.logoDerecho)
        assertEquals("https://www.sybiml.com/f.png", logos?.firma)
    }

    @Test
    fun `string suelto (POST de subida y cache vieja)`() {
        val logos = parsear(
            """{"success":true,"logos":{"idCliente":155,
                 "logoIzquierdo":"https://www.sybiml.com/viejo.png","logoDerecho":""}}"""
        )
        assertEquals("https://www.sybiml.com/viejo.png", logos?.logoIzquierdo?.url)
        // Cadena vacía = sin logo, no una URL en blanco que luego se intente descargar.
        assertNull(logos?.logoDerecho?.url)
    }

    @Test
    fun `lo que la cache escribe se vuelve a leer igual`() {
        val original = parsear(
            """{"logos":{"idCliente":155,"logoIzquierdo":{"url":"https://x/a.svg","tipo":"svg"}}}"""
        )
        val roundTrip = ApiGson.instance.fromJson(
            ApiGson.instance.toJson(original), LogoClienteDto::class.java
        )
        assertEquals("https://x/a.svg", roundTrip.logoIzquierdo?.url)
        assertEquals("svg", roundTrip.logoIzquierdo?.tipo)
    }
}
