package com.sybi.mosi.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * La MAC es el campo mas facil de reportar mal. Android entrega una MAC
 * anonima en vez de negarse, asi que una app descuidada manda 02:00:00:00:00:00
 * y el panel acaba con todas las cabinas compartiendo "identificador unico".
 */
class ConnectivityMacTest {

    @Test
    fun `formatea los seis bytes en minusculas con dos puntos`() {
        val bytes = byteArrayOf(0x00, 0x1A, 0x2B, 0x3C, 0x4D, 0x5E)
        assertEquals("00:1a:2b:3c:4d:5e", ConnectivityStatusProvider.formatearMac(bytes))
    }

    @Test
    fun `los bytes con el bit alto no se vuelven negativos`() {
        // "%02x".format(byte) sobre 0xFF da "ffffffff" si el byte se promueve
        // a Int con signo. Este es el caso que lo delata.
        val bytes = byteArrayOf(-1, -2, 0x00, 0x11, -128, 0x7F)
        assertEquals("ff:fe:00:11:80:7f", ConnectivityStatusProvider.formatearMac(bytes))
    }

    @Test
    fun `descarta la MAC anonima de Android 11`() {
        val anonima = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x00)
        assertNull(ConnectivityStatusProvider.formatearMac(anonima))
    }

    @Test
    fun `descarta la MAC toda en ceros`() {
        assertNull(ConnectivityStatusProvider.formatearMac(ByteArray(6)))
    }

    @Test
    fun `sin interfaz o con longitud rara devuelve null`() {
        assertNull(ConnectivityStatusProvider.formatearMac(null))
        assertNull(ConnectivityStatusProvider.formatearMac(ByteArray(0)))
        // Algunas interfaces virtuales reportan 8 bytes (EUI-64) o 20 (InfiniBand).
        assertNull(ConnectivityStatusProvider.formatearMac(ByteArray(8)))
    }
}
