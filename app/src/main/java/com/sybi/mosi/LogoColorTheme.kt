package com.sybi.mosi

import android.graphics.Bitmap
import android.graphics.Color
import androidx.palette.graphics.Palette
import kotlin.random.Random

/**
 * Genera los 5 colores del modo multicolor. Todos son colores primarios o tonalidades
 * muy vivas y alegres (alta saturación y brillo), evitando completamente grises, cafés
 * y tonos oscuros o apagados.
 */
object LogoColorTheme {

    private const val SATURATION_MIN = 0.75f
    private const val SATURATION_MAX = 1.00f
    private const val VALUE_MIN = 0.80f
    private const val VALUE_MAX = 1.00f

    // Espectros de tonos vivos y primarios
    private val HUES_VIVOS = listOf(
        -10f..15f,   // Rojo / Carmesí primario (envuelve a través de 0°)
        30f..50f,    // Naranja vivo
        55f..65f,    // Amarillo intenso
        110f..145f,  // Verde brillante / Esmeralda
        175f..200f,  // Cian / Turquesa vivo
        215f..245f,  // Azul primario / Azul rey
        265f..290f,  // Violeta / Púrpura vivo
        310f..335f   // Rosa / Magenta intenso
    )

    // Desfases de tono (en grados) para generar contraste armonioso desde un color semilla
    private val DESFASES_TONO = listOf(0f, 72f, 144f, 216f, 288f)

    /**
     * Genera la paleta de 5 colores vivos a partir del logo cargado.
     * Si no se extrae un tono utilizable, utiliza la paleta primaria aleatoria.
     */
    fun generatePaletteFromBitmap(bitmap: Bitmap): List<Int> {
        val palette = runCatching {
            Palette.from(bitmap).maximumColorCount(32).generate()
        }.getOrNull() ?: return generateRandomPalette()

        val dominante = palette.vibrantSwatch
            ?: palette.lightVibrantSwatch
            ?: palette.dominantSwatch
            ?: palette.darkVibrantSwatch
            ?: return generateRandomPalette()

        val hueBase = FloatArray(3).also { Color.colorToHSV(dominante.rgb, it) }[0]

        return DESFASES_TONO.map { desfase ->
            val hue = (hueBase + desfase + 360f) % 360f
            val sat = randomInRange(SATURATION_MIN, SATURATION_MAX)
            val valVal = randomInRange(VALUE_MIN, VALUE_MAX)
            Color.HSVToColor(floatArrayOf(hue, sat, valVal))
        }
    }

    /**
     * Genera 5 colores primarios y vivos completamente aleatorios y distintos entre sí.
     */
    fun generateRandomPalette(): List<Int> {
        val selectedHues = HUES_VIVOS.shuffled().take(5)
        return selectedHues.map { range ->
            val rawHue = randomInRange(range.start, range.endInclusive)
            val hue = (rawHue + 360f) % 360f
            val saturation = randomInRange(SATURATION_MIN, SATURATION_MAX)
            val value = randomInRange(VALUE_MIN, VALUE_MAX)
            Color.HSVToColor(floatArrayOf(hue, saturation, value))
        }
    }

    private fun randomInRange(min: Float, max: Float): Float {
        return Random.nextFloat() * (max - min) + min
    }
}
