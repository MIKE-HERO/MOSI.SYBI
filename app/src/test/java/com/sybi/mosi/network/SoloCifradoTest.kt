package com.sybi.mosi.network

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Comprueba que un cliente marcado como solo cifrado se niega de verdad.
 *
 * No hace falta servidor: la negativa ocurre antes de abrir el socket, asi que
 * basta con pedirle una URL sin cifrar y ver que no llega a salir a la red.
 */
class SoloCifradoTest {

    private fun pedir(cliente: OkHttpClient, url: String) {
        cliente.newCall(Request.Builder().url(url).build()).execute().close()
    }

    @Test
    fun `rechaza una url sin cifrar sin tocar la red`() {
        val cliente = OkHttpClient.Builder().soloCifrado().build()
        try {
            // Una IP que no existe en ninguna red: si la peticion llegara a
            // salir, fallaria por tiempo de espera y no por el motivo que se
            // quiere comprobar.
            pedir(cliente, "http://192.0.2.1/lo-que-sea")
            fail("El cliente dejo pasar una peticion sin cifrar")
        } catch (e: IOException) {
            assertTrue(
                "Fallo, pero por otro motivo: ${e.javaClass.simpleName}: ${e.message}",
                e.message.orEmpty().contains("CLEARTEXT", ignoreCase = true)
            )
        }
    }

    @Test
    fun `un cliente normal si la dejaria pasar`() {
        // El contraste importa: si este tambien fallara con CLEARTEXT, la prueba
        // de arriba no estaria demostrando nada.
        val cliente = OkHttpClient.Builder().build()
        try {
            pedir(cliente, "http://192.0.2.1/lo-que-sea")
        } catch (e: IOException) {
            assertTrue(
                "Un cliente sin la politica no deberia quejarse del texto plano",
                !e.message.orEmpty().contains("CLEARTEXT", ignoreCase = true)
            )
        }
    }

    @Test
    fun `admite https`() {
        val cliente = OkHttpClient.Builder().soloCifrado().build()
        val especificaciones = cliente.connectionSpecs
        assertEquals(1, especificaciones.size)
        assertTrue("Deberia quedar una especificacion de TLS", especificaciones[0].isTls)
    }
}
