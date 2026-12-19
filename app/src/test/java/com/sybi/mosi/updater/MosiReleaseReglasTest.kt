package com.sybi.mosi.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * La regla de QUE se aplica sin preguntarle al operador.
 *
 * Se prueba aqui porque esta misma decision se perdio una vez: el canal mandaba
 * `obligatoria`, el arranque no la miraba, y la casilla del panel no hacia nada.
 * Ahora la regla esta en un solo sitio y estas pruebas la fijan.
 *
 * Ojo con lo que NO prueba esto: el *cuando*. Que el quiosco este libre, las
 * ventanas de las 14:00 y 16:00 y el posponer del operador los deciden
 * EstadoQuiosco y UpdateScheduler, y siguen aplicando a todo lo de aqui.
 */
class MosiReleaseReglasTest {

    private fun release(obligatoria: Boolean = false, asignada: Boolean = false) = MosiRelease(
        tagName = "1.0.80",
        name = "1.0.80",
        downloadUrl = "https://sybiml.com/apk",
        versionCode = 80,
        mandatory = obligatoria,
        asignada = asignada
    )

    @Test
    fun `una obligatoria se aplica sin preguntar`() {
        assertTrue(release(obligatoria = true).seAplicaSinPreguntar())
    }

    @Test
    fun `una lanzada desde el panel se aplica sin preguntar aunque sea opcional`() {
        assertTrue(release(obligatoria = false, asignada = true).seAplicaSinPreguntar())
    }

    @Test
    fun `una opcional sin asignar NO se aplica sin preguntar`() {
        assertFalse(release().seAplicaSinPreguntar())
    }

    @Test
    fun `obligatoria y asignada a la vez tambien se aplica`() {
        assertTrue(release(obligatoria = true, asignada = true).seAplicaSinPreguntar())
    }

    @Test
    fun `el motivo distingue las tres situaciones`() {
        assertEquals("obligatoria", release(obligatoria = true).motivoDeAplicacion())
        assertEquals("lanzada desde el panel", release(asignada = true).motivoDeAplicacion())
        assertEquals("opcional", release().motivoDeAplicacion())
    }

    @Test
    fun `obligatoria manda sobre asignada en el motivo`() {
        // Si la version es obligatoria para todo el parque, da igual que ademas se
        // le lanzara a esta cabina: lo que explica la instalacion es lo primero.
        assertEquals("obligatoria", release(obligatoria = true, asignada = true).motivoDeAplicacion())
    }

    @Test
    fun `por defecto una version no se aplica sin preguntar`() {
        // El valor por defecto importa: el canal de GitHub no manda ninguno de los
        // dos campos, y una version de ahi no debe instalarse sola.
        val deGithub = MosiRelease(tagName = "1.0.81", name = "1.0.81", downloadUrl = "x", source = "github")
        assertFalse(deGithub.seAplicaSinPreguntar())
        assertEquals("opcional", deGithub.motivoDeAplicacion())
    }
}
