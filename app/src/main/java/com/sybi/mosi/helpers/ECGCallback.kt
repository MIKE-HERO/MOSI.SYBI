package com.sybi.mosi.helpers

import android.graphics.Bitmap
import com.sybi.mosi.measurement.EcgError

interface ECGCallback {
    fun onMeasureResult(
        heartRate: Int,
        pAxis: String,
        qrsAxis: String,
        tAxis: String,
        prInterval: String,
        qrsDuration: String,
        qtd: String,
        qtc: String,
        rv5: String,
        sv1: String,
        resCode: String,
        ecgImage: Bitmap
    )

    /**
     * Se llama cuando la medicion no produjo un trazo utilizable.
     * [error] dice por que fallo; [detalle] es el texto tecnico para el log.
     */
    fun onMeasureError(error: EcgError, detalle: String = "")
}