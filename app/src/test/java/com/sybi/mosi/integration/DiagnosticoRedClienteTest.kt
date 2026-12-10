package com.sybi.mosi.integration

import com.sybi.mosi.SpeedTestHelper
import com.sybi.mosi.network.ConnectivityStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lo que se comprueba aqui es una sola cosa, repetida de muchas formas: que un
 * dato que no se pudo medir NO viaje como cero.
 *
 * El panel pinta estos numeros tal cual. Un 0 de latencia se lee como un
 * enlace perfecto y un -1 de enlace se lee como basura; las dos cosas son
 * peores que un honesto "no se pudo medir", porque llevan al tecnico a
 * descartar justo el problema que esta buscando.
 */
class DiagnosticoRedClienteTest {

    private fun conectividad(
        ssid: String? = null,
        transport: String = "WiFi",
        signalDbm: Int? = null,
        signalLevel: Int? = null,
        downlinkKbps: Int = -1,
        upstreamKbps: Int = -1,
        interfaceName: String? = null,
        localIp: String? = null,
        macAddress: String? = null
    ) = ConnectivityStatus(
        wifiEnabled = true, wifiConnected = true, ethernetConnected = false,
        internetAvailable = true, ssid = ssid, transport = transport,
        signalDbm = signalDbm, signalLevel = signalLevel,
        downlinkKbps = downlinkKbps, upstreamKbps = upstreamKbps,
        interfaceName = interfaceName, localIp = localIp, macAddress = macAddress
    )

    private fun velocidad(
        bajada: Double? = null, subida: Double? = null,
        latencia: Long? = null, ip: String? = null, error: String? = null
    ) = SpeedTestHelper.ResultadoSpeedTest(bajada, subida, latencia, ip, error)

    // ---------------------------------------------------------------- medicion completa

    @Test
    fun `una medicion completa llega entera`() {
        val m = DiagnosticoRedCliente.armar(
            conectividad(
                ssid = "CLINICA-5G", transport = "WiFi", signalDbm = -58, signalLevel = 3,
                downlinkKbps = 54000, upstreamKbps = 43000,
                interfaceName = "wlan0", localIp = "192.168.1.20", macAddress = "aa:bb:cc:dd:ee:ff"
            ),
            velocidad(bajada = 23.46, subida = 5.2, latencia = 34L, ip = "189.203.1.44"),
            12800L
        )
        assertEquals("189.203.1.44", m.ipPublica)
        assertEquals("192.168.1.20", m.ipLocal)
        assertEquals("aa:bb:cc:dd:ee:ff", m.mac)
        assertEquals("wlan0", m.interfaz)
        assertEquals("WiFi", m.tipoConexion)
        assertEquals("CLINICA-5G", m.nombreRed)
        assertEquals(-58, m.senalDbm)
        assertEquals(3, m.senalNivel)
        assertEquals(54000, m.enlaceBajadaKbps)
        assertEquals(43000, m.enlaceSubidaKbps)
        assertEquals(34L, m.latenciaMs)
        assertEquals(23.46, m.bajadaMbps!!, 0.001)
        assertEquals(5.2, m.subidaMbps!!, 0.001)
        assertEquals(12800L, m.duracionMs)
        assertTrue(m.tieneAlgoUtil)
        assertNull(m.motivoDelFracaso())
    }

    // ---------------------------------------------------------------- el -1 del sistema

    @Test
    fun `el enlace a menos uno no viaja, porque menos uno no es un ancho de banda`() {
        val m = DiagnosticoRedCliente.armar(
            conectividad(downlinkKbps = -1, upstreamKbps = -1, localIp = "10.0.0.5"),
            null, 500L
        )
        assertNull("un -1 en el panel seria basura", m.enlaceBajadaKbps)
        assertNull(m.enlaceSubidaKbps)
    }

    @Test
    fun `el enlace a cero tampoco viaja`() {
        val m = DiagnosticoRedCliente.armar(
            conectividad(downlinkKbps = 0, upstreamKbps = 0, localIp = "10.0.0.5"),
            null, 500L
        )
        assertNull(m.enlaceBajadaKbps)
        assertNull(m.enlaceSubidaKbps)
    }

    @Test
    fun `un enlace de verdad si viaja`() {
        val m = DiagnosticoRedCliente.armar(conectividad(downlinkKbps = 1, upstreamKbps = 72000), null, 1L)
        assertEquals(1, m.enlaceBajadaKbps)
        assertEquals(72000, m.enlaceSubidaKbps)
    }

    // ---------------------------------------------------------------- cero legitimo

    @Test
    fun `una latencia de cero si se reporta, porque cero milisegundos es un dato`() {
        val m = DiagnosticoRedCliente.armar(null, velocidad(latencia = 0L), 100L)
        assertEquals(0L, m.latenciaMs)
        assertTrue("un 0 medido cuenta como dato util", m.tieneAlgoUtil)
    }

    @Test
    fun `una bajada de cero se reporta tal cual`() {
        val m = DiagnosticoRedCliente.armar(null, velocidad(bajada = 0.0), 100L)
        assertEquals(0.0, m.bajadaMbps!!, 0.0001)
        assertTrue(m.tieneAlgoUtil)
    }

    @Test
    fun `una senial de cero dBm no se confunde con falta de senial`() {
        val m = DiagnosticoRedCliente.armar(conectividad(signalDbm = 0), null, 1L)
        assertEquals(0, m.senalDbm)
        assertTrue(m.tieneAlgoUtil)
    }

    @Test
    fun `un nivel de senial cero se reporta`() {
        val m = DiagnosticoRedCliente.armar(conectividad(signalLevel = 0), null, 1L)
        assertEquals(0, m.senalNivel)
    }

    // ---------------------------------------------------------------- cadenas vacias

    @Test
    fun `un SSID oculto llega en blanco y no viaja`() {
        val m = DiagnosticoRedCliente.armar(conectividad(ssid = "   ", localIp = "10.0.0.5"), null, 1L)
        assertNull("un nombre de red en blanco no es un nombre de red", m.nombreRed)
    }

    @Test
    fun `una IP publica en blanco no viaja`() {
        val m = DiagnosticoRedCliente.armar(null, velocidad(ip = ""), 1L)
        assertNull(m.ipPublica)
    }

    @Test
    fun `los espacios de alrededor se recortan`() {
        val m = DiagnosticoRedCliente.armar(conectividad(ssid = "  CLINICA  "), null, 1L)
        assertEquals("CLINICA", m.nombreRed)
    }

    // ---------------------------------------------------------------- fallos parciales

    @Test
    fun `si solo falla el test de velocidad, lo de la interfaz sigue sirviendo`() {
        val m = DiagnosticoRedCliente.armar(
            conectividad(localIp = "192.168.1.20", macAddress = "aa:bb:cc:dd:ee:ff", interfaceName = "eth0"),
            null, 800L
        )
        assertEquals("192.168.1.20", m.ipLocal)
        assertEquals("aa:bb:cc:dd:ee:ff", m.mac)
        assertNull(m.ipPublica)
        assertNull(m.bajadaMbps)
        assertTrue("media medicion sigue siendo util", m.tieneAlgoUtil)
        assertNull(m.motivoDelFracaso())
    }

    @Test
    fun `si solo falla la conectividad, la velocidad sigue sirviendo`() {
        val m = DiagnosticoRedCliente.armar(null, velocidad(bajada = 11.0, ip = "8.8.8.8"), 9000L)
        assertEquals("8.8.8.8", m.ipPublica)
        assertNull(m.mac)
        assertTrue(m.tieneAlgoUtil)
    }

    @Test
    fun `el speedtest con error pero con IP sigue aportando`() {
        val m = DiagnosticoRedCliente.armar(
            null,
            velocidad(bajada = null, subida = null, latencia = null, ip = "189.1.1.1", error = "Fallo test de bajada"),
            30000L
        )
        assertEquals("189.1.1.1", m.ipPublica)
        assertTrue(m.tieneAlgoUtil)
    }

    // ---------------------------------------------------------------- fallo total

    @Test
    fun `sin nada medido se devuelve un motivo, no una tabla vacia`() {
        val m = DiagnosticoRedCliente.armar(null, null, 240L)
        assertFalse(m.tieneAlgoUtil)
        assertNotNull("el tecnico tiene que ver un motivo", m.motivoDelFracaso())
        assertEquals(240L, m.duracionMs)
    }

    @Test
    fun `una conectividad vacia y un speedtest vacio tampoco cuentan como medicion`() {
        val m = DiagnosticoRedCliente.armar(
            ConnectivityStatus(
                wifiEnabled = false, wifiConnected = false, ethernetConnected = false,
                internetAvailable = false, ssid = null, transport = "",
                downlinkKbps = -1, upstreamKbps = -1
            ),
            velocidad(error = "Sin internet"),
            100L
        )
        assertFalse("un transport en blanco no es un dato", m.tieneAlgoUtil)
        assertNotNull(m.motivoDelFracaso())
    }

    @Test
    fun `la duracion sola nunca hace pasar una medicion por buena`() {
        val m = DiagnosticoRedCliente.armar(null, null, 999999L)
        assertFalse(m.tieneAlgoUtil)
    }
}
