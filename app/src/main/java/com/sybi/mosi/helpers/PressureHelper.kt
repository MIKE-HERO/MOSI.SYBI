package com.sybi.mosi.helpers

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.localbroadcastmanager.content.LocalBroadcastManager

class PressureHelper(private val context: Context) {

    companion object {
        private const val TAG = "PressureHelper"

        // Comandos del baumanómetro Maibobo (Protocolo MBB)
        val COMM_MBB_SET = byteArrayOf(0xCC.toByte(), 0x80.toByte(), 0x03, 0x07, 0x02, 0x02, 0x01, 0x01, 0x01, 0x00, 0x00, 0x05)
        val COMM_MBB_COM = byteArrayOf(0xCC.toByte(), 0x80.toByte(), 0x03, 0x03, 0x01, 0x01, 0x00, 0x00)
        val COMM_MBB_START = byteArrayOf(0xCC.toByte(), 0x80.toByte(), 0x03, 0x03, 0x01, 0x02, 0x00, 0x03)
        val COMM_MBB_STOP = byteArrayOf(0xCC.toByte(), 0x80.toByte(), 0x03, 0x03, 0x01, 0x03, 0x00, 0x02)
    }

    var lastSystolic: Int? = null
    var lastDiastolic: Int? = null
    var lastPulse: Int? = null

    // Callback para responder comandos al puerto serie desde el helper
    var onSendResponse: ((ByteArray) -> Unit)? = null

    // Buffer para el Maibobo
    private var buffer = ByteArray(0)

    // Referencia al Toast activo para evitar acumulación/retraso en cola
    private var liveToast: Toast? = null

    private fun showToast(text: String, duration: Int = Toast.LENGTH_SHORT) {
        Handler(Looper.getMainLooper()).post {
            try {
                liveToast?.cancel()
                liveToast = Toast.makeText(context, text, duration)
                liveToast?.show()
            } catch (e: Exception) {
                Log.e(TAG, "Error al mostrar Toast: ${e.message}")
            }
        }
    }

    fun parseData(data: ByteArray) {
        val hexStr = data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        Log.d(TAG, "📥 RX Presión (${data.size} bytes): $hexStr")

        // Notificar recepción de tramas en tiempo real a la Activity
        val rawIntent = Intent("DEVICE_DATA_RECEIVED")
        rawIntent.putExtra("type", "PRESION_RAW")
        rawIntent.putExtra("data_hex", hexStr)
        rawIntent.putExtra("bytes_count", data.size)
        LocalBroadcastManager.getInstance(context).sendBroadcast(rawIntent)

        // 1. DETECCIÓN DEL BAUMANÓMETRO VIEJO / ESTÁNDAR (Empieza con D0 C2)
        if (data.size >= 8 && data[0] == 0xD0.toByte() && data[1] == 0xC2.toByte()) {
            try {
                // Trama de presión en vivo (8 bytes): D0 C2 04 CB 00 <mmHg> 00 <CKS>
                if (data.size == 8 || data[2] == 0x04.toByte()) {
                    val pressure = data[5].toInt() and 0xFF
                    if (pressure in 1..300) {
                        Log.d(TAG, "🩺 Presión en vivo (Viejo): $pressure mmHg")

                        val liveIntent = Intent("DEVICE_DATA_RECEIVED")
                        liveIntent.putExtra("type", "PRESION_LIVE")
                        liveIntent.putExtra("pressure", pressure)
                        LocalBroadcastManager.getInstance(context).sendBroadcast(liveIntent)

                        showToast("🩺 Presión: $pressure mmHg")
                    }
                } else {
                    // Trama de resultado final (16 bytes): D0 C2 0C CC <sys> <dia> <pulse> ...
                    val systolic = data[4].toInt() and 0xFF
                    val diastolic = data[5].toInt() and 0xFF
                    val pulse = data[6].toInt() and 0xFF

                    if (systolic in 60..250 && diastolic in 30..180 && pulse in 30..200) {
                        enviarResultado(systolic, diastolic, pulse, "Viejo")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error al parsear presión vieja: ${e.message}")
            }
            return // Si era el viejo, terminamos aquí
        }

        // 2. DETECCIÓN DEL MAIBOBO (Empieza con AA 80)
        buffer += data

        var index = 0
        while (index < buffer.size) {
            if (buffer[index] == 0xAA.toByte()) {
                if (buffer.size < index + 4) break

                if (buffer[index + 1] == 0x80.toByte() && buffer[index + 2] == 0x03.toByte()) {
                    val size = buffer[index + 3].toInt() and 0xFF

                    if (buffer.size < index + size + 5) break

                    var sum = 3 xor size
                    for (i in 0 until size) {
                        sum = sum xor (buffer[index + i + 4].toInt() and 0xFF)
                    }
                    val cks = buffer[index + size + 4].toInt() and 0xFF

                    if ((sum and 0xFF) == cks) {
                        val type1 = buffer[index + 4].toInt() and 0xFF
                        val type2 = buffer[index + 5].toInt() and 0xFF
                        val d = buffer[index + 6].toInt() and 0xFF

                        if (size == 3) {
                            if (type1 == 1 && type2 == 1 && d == 0) {
                                Log.d(TAG, "🩺 Maibobo ACK Handshake (1,1,0) recibido")
                            } else if (type1 == 1 && type2 == 2 && d == 0) {
                                Log.d(TAG, "🩺 Maibobo ACK Start (1,2,0) recibido -> Medición de presión iniciada")
                            } else if (type1 == 1 && type2 == 3 && d == 0) {
                                Log.d(TAG, "🩺 Maibobo ACK Stop (1,3,0) recibido -> Medición detenida")
                            } else if (type1 == 1 && type2 == 7) {
                                Log.w(TAG, "⚠️ Maibobo Error ACK (1,7) recibido")
                            }
                        } else if (size == 4 && type1 == 1 && type2 == 5) {
                            val pressure = (d shl 8) or (buffer[index + 7].toInt() and 0xFF)
                            Log.d(TAG, "🩺 Maibobo Presión en manguito: $pressure mmHg")

                            // Notificar datos en vivo a la Activity
                            val liveIntent = Intent("DEVICE_DATA_RECEIVED")
                            liveIntent.putExtra("type", "PRESION_LIVE")
                            liveIntent.putExtra("pressure", pressure)
                            LocalBroadcastManager.getInstance(context).sendBroadcast(liveIntent)

                            // Toast en vivo durante el inflado
                            showToast("Presión: $pressure mmHg")
                        } else if (size == 15 && type1 == 1 && type2 == 6) {
                            val sys1 = buffer[index + 13].toInt() and 0xFF
                            val sys2 = buffer[index + 14].toInt() and 0xFF
                            val dia1 = buffer[index + 15].toInt() and 0xFF
                            val dia2 = buffer[index + 16].toInt() and 0xFF
                            val pul1 = buffer[index + 17].toInt() and 0xFF
                            val pul2 = buffer[index + 18].toInt() and 0xFF

                            val systolic = (sys1 shl 8) or sys2
                            val diastolic = (dia1 shl 8) or dia2
                            val pulse = (pul1 shl 8) or pul2

                            if (systolic in 60..250 && diastolic in 30..180 && pulse in 30..200) {
                                enviarResultado(systolic, diastolic, pulse, "Maibobo")
                            }
                        }

                        buffer = buffer.copyOfRange(index + size + 5, buffer.size)
                        index = 0
                        continue
                    }
                }
            }
            index++
        }

        if (buffer.size > 1024) {
            buffer = ByteArray(0)
        }
    }

    private fun enviarResultado(sys: Int, dia: Int, pul: Int, modelo: String) {
        lastSystolic = sys
        lastDiastolic = dia
        lastPulse = pul

        val intent = Intent("DEVICE_DATA_RECEIVED")
        intent.putExtra("type", "PRESION")
        intent.putExtra("systolic", sys)
        intent.putExtra("diastolic", dia)
        intent.putExtra("pulse", pul)
        LocalBroadcastManager.getInstance(context).sendBroadcast(intent)

        Log.d(TAG, "✅ Presión recibida ($modelo): $sys/$dia, Pulso: $pul")
    }

    fun resetAllResults() {
        lastSystolic = null
        lastDiastolic = null
        lastPulse = null
        buffer = ByteArray(0)
    }
}
