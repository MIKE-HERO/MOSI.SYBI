package com.sybi.mosi.helpers

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.sybi.mosi.measurement.EcgError
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Locale

class ECGHelper(private val callback: ECGCallback) {

    companion object {
        private const val TAG = "ECGHelper"
        private const val REQUEST_CODE_ECG = 1
        private const val MAX_RETRIES = 30          // ~60s de reintentos
        private const val RETRY_DELAY_MS = 2000L
    }

    private var isRead = false
    private var isMeasure = false
    private var currentFileName: String? = null
    private var currentPatientId: String? = null
    private var measurementStartTime: Long = 0

    // ✅ Referencia débil a la Activity para poder traerla al frente
    //    cuando se detecten los archivos de resultado en ECGDATA/RETURN/.
    private var activityRef: WeakReference<Activity>? = null

    /**
     * Ruta del JPG de la medicion EN CURSO. Se pone a null al empezar cada
     * medicion y cuando una falla: si se conservara, una medicion fallida
     * devolveria el trazo de la anterior y el informe mostraria el ECG de
     * otra paciente.
     */
    var lastJpgPath: String? = null
        private set

    /** Ultimo motivo de fallo, para que EcgManager lo pueda consultar. */
    var ultimoError: EcgError? = null
        private set

    private val handler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            1 -> {
                val data = msg.data
                val heartRate = data.getInt("HeartRate", 0)
                val pAxis = data.getString("PAxis") ?: ""
                val qrsAxis = data.getString("QRSAxis") ?: ""
                val tAxis = data.getString("TAxis") ?: ""
                val prInterval = data.getString("PRInterval") ?: ""
                val qrsDuration = data.getString("QRSDuration") ?: ""
                val qtd = data.getString("QTD") ?: ""
                val qtc = data.getString("QTC") ?: ""
                val rv5 = data.getString("RV5") ?: ""
                val sv1 = data.getString("SV1") ?: ""
                val resCode = data.getString("ResCode") ?: ""
                val ecgImage = data.getParcelable<Bitmap>("ECGImg")

                if (heartRate > 0 && ecgImage != null) {
                    callback.onMeasureResult(
                        heartRate, pAxis, qrsAxis, tAxis, prInterval,
                        qrsDuration, qtd, qtc, rv5, sv1, resCode, ecgImage
                    )
                } else {
                    callback.onMeasureError(
                        EcgError.DATOS_INCOMPLETOS,
                        "HeartRate=$heartRate, imagen=${if (ecgImage == null) "nula" else "ok"}"
                    )
                }
                true
            }
            2 -> {
                val clave = msg.data?.getString("ErrorClave")
                val error = EcgError.porClave(clave) ?: EcgError.SIN_ARCHIVO
                callback.onMeasureError(error, msg.data?.getString("ErrorDetalle") ?: "")
                true
            }
            else -> false
        }
    }

    fun openECG6(
        activity: Activity,
        name: String, id: String, gender: String, age: Int,
        year: Int, month: Int, day: Int
    ): Boolean {
        currentPatientId = id
        measurementStartTime = System.currentTimeMillis()
        return openECG(activity, 1, name, id, gender, age, year, month, day)
    }

    fun openECG12(
        activity: Activity,
        name: String, id: String, gender: String, age: Int,
        year: Int, month: Int, day: Int
    ): Boolean {
        currentPatientId = id
        measurementStartTime = System.currentTimeMillis()
        return openECG(activity, 0, name, id, gender, age, year, month, day)
    }

    private fun openECG(
        activity: Activity, mode: Int,
        name: String, id: String, gender: String, age: Int,
        year: Int, month: Int, day: Int
    ): Boolean {
        val launchIntent = activity.packageManager.getLaunchIntentForPackage("com.ecgmac.ecgtab")
        if (launchIntent == null) {
            Log.e(TAG, "App de ECG no encontrada")
            ultimoError = EcgError.APP_NO_DISPONIBLE
            return false
        }

        // ✅ Guardar referencia débil a la activity para poder traerla al frente
        //    cuando se detecten los archivos de resultado.
        activityRef = WeakReference(activity)

        val bundle = Bundle().apply {
            putInt("ECG_MODE", mode)
            putString("Patient_Name", name)
            putString("Patient_ID", id)
            putString("Patient_Gender", gender)
            putInt("Patient_Age", age)
            putInt("Birth_Year", year)
            putInt("Birth_Month", month)
            putInt("Birth_Day", day)
            putBoolean("StartAD", false)
            putString("Export_Mode", "JPEG")
        }

        launchIntent.putExtras(bundle)
        activity.startActivityForResult(launchIntent, REQUEST_CODE_ECG)

        // ✅ Resetear archivo previo para permitir repeticiones rápidas
        currentFileName = null
        // La medicion que empieza todavia no tiene trazo propio: sin esto,
        // un fallo devolveria el JPG de la medicion anterior.
        lastJpgPath = null
        ultimoError = null
        isRead = true
        isMeasure = true
        Log.d(TAG, "App de ECG iniciada para paciente=$id, startTime=$measurementStartTime")
        return true
    }

    /**
     * ✅ Se llama desde Activity.onResume() cuando la app vuelve al frente.
     *    Ya NO depende de isRead: mientras haya una medición en curso
     *    (isMeasure && currentPatientId != null), siempre relanza la búsqueda.
     *    Esto es clave: si la app externa NO cierra sola y el usuario vuelve
     *    manualmente a MeasurementActivity, la búsqueda se reanuda igual.
     */
    fun onResume() {
        if (isMeasure && currentPatientId != null) {
            Log.d(TAG, "onResume: buscando archivos para paciente=$currentPatientId")
            handler.postDelayed({ readFileData() }, 2000)
        }
    }

    /**
     * ✅ Cancela la búsqueda de archivos y limpia tareas pendientes.
     */
    fun cancel() {
        // Solo se borra el trazo si habia una medicion a medias. cancel()
        // tambien se llama en onDestroy y al cambiar de pestana, cuando el
        // trazo ya es de una medicion terminada y hay que conservarlo para
        // guardarlo en la base.
        if (isMeasure) {
            lastJpgPath = null
            if (ultimoError == null) ultimoError = EcgError.TIEMPO_AGOTADO
        }
        isRead = false
        isMeasure = false
        handler.removeCallbacksAndMessages(null)
    }

    /**
     * Reanuda la búsqueda de resultados para una medición iniciada antes de
     * que esta instancia existiera (ver EcgManager.resumePendingMeasurement).
     */
    fun resumePolling(patientId: String, startTime: Long) {
        currentPatientId = patientId
        measurementStartTime = startTime
        currentFileName = null
        lastJpgPath = null
        ultimoError = null
        isRead = false
        isMeasure = true
        Log.d(TAG, "Reenganchando búsqueda de ECG para paciente=$patientId, startTime=$startTime")
        handler.postDelayed({ readFileData() }, 500)
    }

    /**
     * Método legacy. Ya no se usa desde MeasurementActivity pero se deja por compatibilidad.
     */
    @Deprecated("Usar onResume() en su lugar")
    fun handleActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        Log.d(TAG, "handleActivityResult legacy: requestCode=$requestCode, resultCode=$resultCode")
        if (requestCode == REQUEST_CODE_ECG && isRead) {
            isRead = false
            handler.postDelayed({ readFileData() }, 2000)
        }
    }

    private fun readFileData(attempt: Int = 0) {
        Thread {
            try {
                val dir = getECGDirectory() ?: run {
                    handleError(EcgError.SIN_ALMACENAMIENTO, "No hay almacenamiento externo montado")
                    return@Thread
                }
                val returnDir = File(dir, "RETURN")
                if (!returnDir.exists()) {
                    handleError(EcgError.SIN_ARCHIVO, "No existe ${returnDir.absolutePath}")
                    return@Thread
                }

                val patientId = currentPatientId
                val xmlFiles = returnDir.listFiles { file ->
                    file.extension == "xml" &&
                            file.name.startsWith("SN004_") &&
                            (patientId == null || file.name.contains("_${patientId}_"))
                }

                if (xmlFiles.isNullOrEmpty()) {
                    retryOrFail(attempt, EcgError.SIN_ARCHIVO, "No hay XMLs para paciente=$patientId")
                    return@Thread
                }

                // ✅ Filtrar solo archivos creados DESPUÉS de iniciar la medición
                val newFiles = xmlFiles.filter { file ->
                    val ts = extractTimestampFromName(file.nameWithoutExtension)
                    ts != null && ts >= measurementStartTime
                }

                if (newFiles.isEmpty()) {
                    Log.d(TAG, "⏳ Sin archivos nuevos (intento $attempt, startTime=$measurementStartTime)")
                    retryOrFail(attempt, EcgError.SIN_ARCHIVO, "Sin archivos nuevos desde startTime=$measurementStartTime")
                    return@Thread
                }

                // De los nuevos, el de mayor timestamp
                val latestXml = newFiles.maxByOrNull {
                    extractTimestampFromName(it.nameWithoutExtension)!!
                } ?: run {
                    handleError(EcgError.SIN_ARCHIVO, "No se pudo elegir el XML mas reciente")
                    return@Thread
                }
                // 🛡️ VALIDACIÓN EXTRA: Asegurar que el archivo físico se haya modificado
                // después de que el paciente inició la medición. Esto evita leer archivos
                // "fantasma" de consultas anteriores si el reloj se desfasa.
                if (latestXml.lastModified() < measurementStartTime - 2000) {
                    Log.w(TAG, "⚠️ Archivo ignorado porque es muy viejo (${latestXml.lastModified()} < $measurementStartTime)")
                    retryOrFail(attempt, EcgError.SIN_ARCHIVO, "Archivo físico anterior al inicio de la medición")
                    return@Thread
                }

                val actualFileName = latestXml.nameWithoutExtension
                Log.d(TAG, "📄 Archivo seleccionado: $actualFileName")

                if (currentFileName == actualFileName) {
                    Log.d(TAG, "Archivo ya procesado, esperando nuevo...")
                    retryOrFail(attempt, EcgError.SIN_ARCHIVO, "Archivo ya procesado: $actualFileName")
                    return@Thread
                }

                // ✅ Verificar que existan ambos archivos (XML + JPG)
                val xmlFile = File(returnDir, "$actualFileName.xml")
                val jpgFile = File(returnDir, "$actualFileName.jpg")

                if (!xmlFile.exists()) {
                    Log.d(TAG, "⏳ XML aún no existe: $actualFileName, reintentando...")
                    retryOrFail(attempt, EcgError.SIN_ARCHIVO, "XML aún no escrito: $actualFileName")
                    return@Thread
                }

                if (!jpgFile.exists()) {
                    Log.d(TAG, "⏳ XML encontrado pero JPG aún no existe: $actualFileName, reintentando...")
                    retryOrFail(attempt, EcgError.SIN_IMAGEN, "JPG aún no escrito: $actualFileName")
                    return@Thread
                }

                val xmlContent = readFile(xmlFile) ?: run {
                    Log.e(TAG, "XML vacío o no legible")
                    retryOrFail(attempt, EcgError.XML_ILEGIBLE, "XML vacío o ilegible: $actualFileName")
                    return@Thread
                }

                val ecgImage = BitmapFactory.decodeFile(jpgFile.absolutePath)
                if (ecgImage == null) {
                    Log.e(TAG, "No se pudo decodificar el JPG: $actualFileName, reintentando...")
                    retryOrFail(attempt, EcgError.SIN_IMAGEN, "JPG no decodificable: $actualFileName")
                    return@Thread
                }

                lastJpgPath = jpgFile.absolutePath
                Log.d(TAG, "✅ Imagen cargada: ${jpgFile.absolutePath}")

                val heartRate = extractInt(xmlContent, "HeartRate")
                val pAxis = extractString(xmlContent, "PAxis")
                val qrsAxis = extractString(xmlContent, "QRSAxis")
                val tAxis = extractString(xmlContent, "TAxis")
                val prInterval = extractString(xmlContent, "PRInterval")
                val qrsDuration = extractString(xmlContent, "QRSDuration")
                val qtd = extractString(xmlContent, "QTD")
                val qtc = extractString(xmlContent, "QTC")
                val rv5 = extractString(xmlContent, "RV5")
                val sv1 = extractString(xmlContent, "SV1")
                val resCode = extractResCode(xmlContent)

                currentFileName = actualFileName

                // ✅ NUEVO: los archivos ya existen y están completos.
                //    Traer MeasurementActivity al frente AHORA, antes de entregar
                //    el resultado, para que el usuario vea la pantalla de medición
                //    en la pestaña ECG y la imagen se pinte en cuanto llegue el callback.
                traerActivityAlFrente()

                handleResult(
                    heartRate, pAxis, qrsAxis, tAxis, prInterval,
                    qrsDuration, qtd, qtc, rv5, sv1, resCode, ecgImage
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error leyendo datos de ECG", e)
                handleError(EcgError.FALLO_LECTURA, e.message ?: e.javaClass.simpleName)
            }
        }.start()
    }

    private fun retryOrFail(attempt: Int, error: EcgError, reason: String) {
        if (attempt >= MAX_RETRIES) {
            Log.e(TAG, "❌ Se agotaron los reintentos ($MAX_RETRIES) [${error.codigo}]: $reason")
            handleError(error, reason)
            return
        }
        handler.postDelayed({ readFileData(attempt + 1) }, RETRY_DELAY_MS)
    }

    /**
     * Convierte el timestamp del nombre (YYYYMMDDHHmmss) a epoch ms.
     */
    private fun extractTimestampFromName(nameWithoutExtension: String): Long? {
        return try {
            val parts = nameWithoutExtension.split("_")
            if (parts.size < 3) return null
            val timestampStr = parts.last()
            if (timestampStr.length != 14) return null

            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            fmt.parse(timestampStr)?.time
        } catch (e: Exception) {
            null
        }
    }

    private fun handleResult(
        heartRate: Int, pAxis: String, qrsAxis: String, tAxis: String,
        prInterval: String, qrsDuration: String, qtd: String, qtc: String,
        rv5: String, sv1: String, resCode: String, ecgImage: Bitmap
    ) {
        val msg = handler.obtainMessage(1)
        msg.data = Bundle().apply {
            putInt("HeartRate", heartRate)
            putString("PAxis", pAxis)
            putString("QRSAxis", qrsAxis)
            putString("TAxis", tAxis)
            putString("PRInterval", prInterval)
            putString("QRSDuration", qrsDuration)
            putString("QTD", qtd)
            putString("QTC", qtc)
            putString("RV5", rv5)
            putString("SV1", sv1)
            putString("ResCode", resCode)
            putParcelable("ECGImg", ecgImage)
        }
        ultimoError = null
        handler.sendMessage(msg)
        isMeasure = false
        currentPatientId = null
        measurementStartTime = 0
    }

    /**
     * Cierra la medicion en curso con un codigo de error.
     *
     * Deja [lastJpgPath] en null a proposito: una medicion fallida no tiene
     * trazo, y devolver el de la anterior es lo que hacia que el informe
     * mostrara el ECG de otra paciente.
     */
    private fun handleError(error: EcgError, detalle: String = "") {
        Log.e(TAG, "❌ ECG fallido [${error.codigo} ${error.clave}] $detalle")
        ultimoError = error
        lastJpgPath = null
        if (isMeasure) {
            val msg = handler.obtainMessage(2)
            msg.data = Bundle().apply {
                putString("ErrorClave", error.clave)
                putString("ErrorDetalle", detalle)
            }
            handler.sendMessage(msg)
        }
        isMeasure = false
        currentPatientId = null
        measurementStartTime = 0
    }

    /**
     * ✅ Trae MeasurementActivity al frente cuando los archivos de resultado
     *    ya están completos en ECGDATA/RETURN/. Funciona aunque la app externa
     *    de ECG no haya llamado finish() todavía.
     */
    private fun traerActivityAlFrente() {
        val act = activityRef?.get() ?: run {
            Log.w(TAG, "⚠️ activityRef nula, no se puede traer MeasurementActivity al frente")
            return
        }
        try {
            val intent = Intent(act, act.javaClass).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            act.startActivity(intent)
            Log.d(TAG, "✅ MeasurementActivity traída al frente desde ECGHelper")
        } catch (e: Exception) {
            Log.e(TAG, "⚠️ No se pudo traer MeasurementActivity al frente: ${e.message}", e)
        }
    }

    private fun getECGDirectory(): File? {
        return if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
            Environment.getExternalStorageDirectory()?.let { File(it, "ECGDATA") }
        } else null
    }

    private fun readFile(file: File): String? = try {
        if (file.exists() && file.isFile) file.readText() else null
    } catch (e: Exception) {
        Log.e(TAG, "Error leyendo archivo: ${file.absolutePath}", e)
        null
    }

    private fun extractInt(xml: String, key: String): Int =
        extractString(xml, key).toIntOrNull() ?: 0

    private fun extractString(xml: String, key: String): String {
        val pattern = "$key=\""
        val index = xml.indexOf(pattern)
        if (index >= 0) {
            val start = index + pattern.length
            val end = xml.indexOf("\"", start)
            if (end > start) return xml.substring(start, end)
        }
        return ""
    }

    private fun extractResCode(xml: String): String {
        val startTag = "<ResCode"
        val endTag = "</ResCode>"
        val startIndex = xml.indexOf(startTag)
        if (startIndex >= 0) {
            val start = xml.indexOf(">", startIndex) + 1
            val end = xml.indexOf(endTag, start)
            if (end > start) return xml.substring(start, end).trim()
        }
        return ""
    }
}