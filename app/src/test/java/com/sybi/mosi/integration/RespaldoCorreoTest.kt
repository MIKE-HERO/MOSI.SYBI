package com.sybi.mosi.integration

import com.sybi.mosi.EmailSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Las dos decisiones que deciden si una cabina recupera su correo o lo pierde.
 *
 * Las cabinas perdian la contrasena del correo y nadie se enteraba hasta que un
 * paciente reclamaba su resultado. De las dos funciones que arreglan eso, una
 * elige con que configuracion se queda el equipo y la otra decide cuando se
 * reescribe el respaldo -- y reescribirlo en el momento equivocado destruye la
 * unica copia que quedaba.
 */
class RespaldoCorreoTest {

    private val actual = EmailSender.Config(
        host = "mail.hoy.mx",
        port = 587,
        user = "hoy@medicallife.com.mx",
        pass = "",
        from = "hoy@medicallife.com.mx",
        fromName = "MOSI Hoy",
        useSsl = false
    )

    private fun delRespaldo(
        host: String = "mail.viejo.mx",
        port: Int = 465,
        user: String = "viejo@medicallife.com.mx",
        pass: String = "la-de-antes",
        from: String = "viejo@medicallife.com.mx",
        fromName: String = "MOSI Viejo",
        useSsl: Boolean = true
    ) = EmailSender.Config(host, port, user, pass, from, fromName, useSsl)

    // ---------- fusionarCorreo ----------

    @Test
    fun `la contrasena siempre viene del respaldo`() {
        val r = RespaldoIdentidad.fusionarCorreo(delRespaldo(), actual, true)
        assertEquals("la-de-antes", r.pass)
        assertTrue(r.esValida())
    }

    @Test
    fun `un respaldo completo manda sobre lo que hay`() {
        val r = RespaldoIdentidad.fusionarCorreo(delRespaldo(), actual, true)
        assertEquals("mail.viejo.mx", r.host)
        assertEquals(465, r.port)
        assertEquals("viejo@medicallife.com.mx", r.user)
        assertEquals("MOSI Viejo", r.fromName)
        assertTrue(r.useSsl)
    }

    @Test
    fun `un respaldo con huecos no pisa la configuracion de hoy`() {
        val r = RespaldoIdentidad.fusionarCorreo(
            delRespaldo(host = "", port = 0, user = "", from = "", fromName = ""),
            actual,
            respaldoTraeSsl = false
        )
        assertEquals("mail.hoy.mx", r.host)
        assertEquals(587, r.port)
        assertEquals("hoy@medicallife.com.mx", r.user)
        assertEquals("hoy@medicallife.com.mx", r.from)
        assertEquals("MOSI Hoy", r.fromName)
        assertFalse(r.useSsl)
        // Lo unico que se recupera cuando el respaldo no sabe nada mas.
        assertEquals("la-de-antes", r.pass)
    }

    @Test
    fun `un puerto imposible en el respaldo no se usa`() {
        for (malo in listOf(0, -1, 65536, 99999)) {
            val r = RespaldoIdentidad.fusionarCorreo(delRespaldo(port = malo), actual, true)
            assertEquals("puerto $malo", 587, r.port)
        }
    }

    @Test
    fun `ssl solo se pisa si el respaldo lo trae`() {
        val conSsl = RespaldoIdentidad.fusionarCorreo(
            delRespaldo(useSsl = true), actual, respaldoTraeSsl = true
        )
        assertTrue(conSsl.useSsl)
        val sinDato = RespaldoIdentidad.fusionarCorreo(
            delRespaldo(useSsl = true), actual, respaldoTraeSsl = false
        )
        assertFalse("sin el dato manda lo de hoy", sinDato.useSsl)
    }

    // ---------- respaldoAlDia ----------

    @Test
    fun `al dia cuando token y clave coinciden`() {
        assertTrue(
            RespaldoIdentidad.respaldoAlDia("MLMOSI_a", "clave", "MLMOSI_a", "clave")
        )
    }

    @Test
    fun `otro token obliga a reescribir`() {
        assertFalse(
            RespaldoIdentidad.respaldoAlDia("MLMOSI_viejo", "clave", "MLMOSI_nuevo", "clave")
        )
    }

    @Test
    fun `una clave nueva obliga a reescribir`() {
        assertFalse(
            RespaldoIdentidad.respaldoAlDia("MLMOSI_a", "vieja", "MLMOSI_a", "nueva")
        )
    }

    @Test
    fun `un respaldo sin clave se reescribe cuando el equipo ya tiene una`() {
        assertFalse(
            RespaldoIdentidad.respaldoAlDia("MLMOSI_a", "", "MLMOSI_a", "recien-tecleada")
        )
    }

    /**
     * El caso de la averia: el Keystore se rompio y la cabina ya no puede leer
     * su contrasena. Si eso contara como "va por detras", el respaldo se
     * reescribiria sin la contrasena y se perderia la unica copia.
     */
    @Test
    fun `un equipo que perdio la clave no invalida el respaldo`() {
        assertTrue(
            RespaldoIdentidad.respaldoAlDia("MLMOSI_a", "la-buena", "MLMOSI_a", "")
        )
    }

    @Test
    fun `sin clave en ningun lado solo cuenta el token`() {
        assertTrue(RespaldoIdentidad.respaldoAlDia("MLMOSI_a", "", "MLMOSI_a", ""))
        assertFalse(RespaldoIdentidad.respaldoAlDia("MLMOSI_a", "", "MLMOSI_b", ""))
    }
}
