package com.sybi.mosi

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.IBinder
import android.util.Log
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.sybi.mosi.helpers.HWFatHelper
import com.sybi.mosi.helpers.HWFatState
import com.sybi.mosi.helpers.IcCardHelper
import com.sybi.mosi.helpers.OxigenHelper
import com.sybi.mosi.helpers.PressureHelper
import com.sybi.mosi.helpers.TemperHelper
import java.io.File
import android.serialport.api.SerialPort
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class SerialService : Service() {

    private val openStreams = ConcurrentHashMap<String, InputStream>()
    private val openOutStreams = ConcurrentHashMap<String, OutputStream>()
    private val serialPorts = ConcurrentHashMap<String, SerialPort>()
    private val readingThreads = ConcurrentHashMap<String, Thread>()
    private val isReadingActive = ConcurrentHashMap<String, Boolean>()

    // CopyOnWriteArrayList: la báscula se abre en el hilo principal y el resto de puertos
    // se abren en un hilo de fondo, así que puede haber escrituras concurrentes.
    private val activePorts = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val TAG = "SerialService"

    // Armado de tramas: un hilo único entrega los datos completos a los helpers, en orden
    private val frameScheduler = Executors.newSingleThreadScheduledExecutor()
    private val assemblers = ConcurrentHashMap<String, SerialFrameAssembler>()
    private val IDLE_SLEEP_MS = 20L
    private val ERROR_SLEEP_MS = 500L

    private val localReceivers = mutableListOf<BroadcastReceiver>()
    @Volatile private var destroyed = false

    private var alturaPesoPortPath: String = ""
    private var presionPortPath: String = ""
    private var temperaturaPortPath: String = ""
    private var icCardPortPath: String = ""

    // Helpers
    private lateinit var hwFatHelper: HWFatHelper
    private lateinit var temperHelper: TemperHelper
    private lateinit var pressureHelper: PressureHelper
    private lateinit var oxigenHelper: OxigenHelper
    private lateinit var icCardHelper: IcCardHelper
    private var usbOxygenManager: UsbOxygenManager? = null

    // ✅ Flag para saber si hay una calibración en curso
    @Volatile private var calibracionEnCurso = false
    // Que se pidió calibrar: "altura", "peso" o "cero".
    @Volatile private var tipoCalibracionEnCurso = ""
    @Volatile private var valorCalibracionEnCurso = 0.0

    private var timeoutCalibracionRunnable: Runnable? = null

    private val binder = SerialBinder()

    inner class SerialBinder : Binder() {
        fun getService(): SerialService = this@SerialService
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "Servicio Serial iniciado")

        iniciarServicioForeground()

        // Inicializar helpers
        hwFatHelper = HWFatHelper(this).apply {
            onHWFatState = { state -> onHWFatStateCalibracion(state) }
        }
        temperHelper = TemperHelper(this)
        pressureHelper = PressureHelper(this).apply {
            onSendResponse = { bytes ->
                sendBytesToPort(presionPortPath, bytes, "Maibobo Helper Response")
            }
        }
        oxigenHelper = OxigenHelper(this)
        icCardHelper = IcCardHelper(this)

        // Inicializar USB Oxygen Manager antes de abrir puertos
        val prefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("device_oxigeno", true)) {
            usbOxygenManager = UsbOxygenManager.getInstance(this)
            usbOxygenManager?.init()
        }

        // Registrar receivers
        registerReceivers()

        openAllConfiguredPorts()
    }

    private fun onHWFatStateCalibracion(state: HWFatState) {
        Log.i(TAG, "✅ ACK calibración tipo=$tipoCalibracionEnCurso valor=$valorCalibracionEnCurso kg estado=$state")
        if (!calibracionEnCurso) return
        when (state) {
            HWFatState.RESPONSE_0_DIAN, HWFatState.RESPONSE_CLEAR -> {
                val t = if (tipoCalibracionEnCurso == "cero") "cero" else tipoCalibracionEnCurso
                val v = valorCalibracionEnCurso
                limpiarCalibracion()
                enviarResultadoCalibracion(t, "OK", v)
            }
            HWFatState.RESPONSE_WEIGHT -> {
                val t = if (tipoCalibracionEnCurso == "cero") "cero" else "peso"
                val v = valorCalibracionEnCurso
                limpiarCalibracion()
                enviarResultadoCalibracion(t, "OK", v)
            }
            HWFatState.RESPONSE_HEIGHT -> {
                val v = valorCalibracionEnCurso
                limpiarCalibracion()
                enviarResultadoCalibracion("altura", "OK", v)
            }
            HWFatState.FAT_ERR -> {
                val t = tipoCalibracionEnCurso
                val v = valorCalibracionEnCurso
                limpiarCalibracion()
                enviarResultadoCalibracion(t, "ERROR", v, "Error del dispositivo")
            }
            else -> {}
        }
    }

    private fun iniciarTimeoutCalibracion(tipo: String, valor: Double) {
        cancelarTimeoutCalibracion()
        val runnable = Runnable {
            if (calibracionEnCurso) {
                Log.w(TAG, "⚠️ TIMEOUT ACK calibración tipo=$tipo, valor=$valor kg")
                val t = tipoCalibracionEnCurso
                val v = valorCalibracionEnCurso
                limpiarCalibracion()
                enviarResultadoCalibracion(t, "ERROR", v, "Timeout esperando ACK del dispositivo")
            }
        }
        timeoutCalibracionRunnable = runnable
        mainHandler.postDelayed(runnable, 10000L)
    }

    private fun cancelarTimeoutCalibracion() {
        timeoutCalibracionRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutCalibracionRunnable = null
    }

    private fun limpiarCalibracion() {
        calibracionEnCurso = false
        tipoCalibracionEnCurso = ""
        valorCalibracionEnCurso = 0.0
        cancelarTimeoutCalibracion()
    }

    private fun iniciarServicioForeground() {
        val channelId = "mosi_serial_service_channel"
        val notificationId = 1001

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "Servicio Quiosco MOSI",
                android.app.NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene los servicios del quiosco activos en segundo plano"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            manager?.createNotificationChannel(channel)
        }

        val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setContentTitle("Quiosco MOSI")
            .setContentText("Servicio del quiosco activo")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    notificationId,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(notificationId, notification)
            }
            Log.i(TAG, "✅ SerialService promovido a Foreground Service exitosamente")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error al iniciar Foreground Service en SerialService: ${e.message}")
        }
    }

    /**
     * Registra un receptor y lo recuerda para darlo de baja en onDestroy.
     */
    private fun registerLocalReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        LocalBroadcastManager.getInstance(this).registerReceiver(receiver, filter)
        localReceivers.add(receiver)
    }

    private var pendingUpdateRunnable: Runnable? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun scheduleUpdateSerialPorts() {
        pendingUpdateRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable { updateSerialPorts() }
        pendingUpdateRunnable = runnable
        mainHandler.postDelayed(runnable, 300)
    }

    private fun registerReceivers() {
        val updateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "UPDATE_SERIAL_PORTS") {
                    scheduleUpdateSerialPorts()
                }
            }
        }
        registerLocalReceiver(updateReceiver, IntentFilter("UPDATE_SERIAL_PORTS"))

        val resetReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "RESET_SERIAL_RESULTS") {
                    hwFatHelper.resetAllResults()
                    temperHelper.resetAllResults()
                    pressureHelper.resetAllResults()
                    oxigenHelper.resetAllResults()
                    Log.d(TAG, "🔄 Todos los resultados reseteados")
                }
            }
        }
        registerLocalReceiver(resetReceiver, IntentFilter("RESET_SERIAL_RESULTS"))

        val commandReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "SEND_READ_COMMAND") {
                    val commandType = intent.getStringExtra("command_type") ?: return
                    sendReadCommand(commandType)
                }
            }
        }
        registerLocalReceiver(commandReceiver, IntentFilter("SEND_READ_COMMAND"))

        val calibrationOpenCloseReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val outStream = openOutStreams[alturaPesoPortPath] ?: return
                if (intent.action == "SEND_OPEN_COMMAND") {
                    hwFatHelper.sendOpenMeasureCommand(outStream, alturaPesoPortPath)
                } else if (intent.action == "SEND_CLOSE_COMMAND") {
                    hwFatHelper.sendCloseMeasureCommand(outStream, alturaPesoPortPath)
                }
            }
        }
        registerLocalReceiver(calibrationOpenCloseReceiver, IntentFilter().apply {
            addAction("SEND_OPEN_COMMAND")
            addAction("SEND_CLOSE_COMMAND")
        })

        val releaseReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "RELEASE_SERIAL_PORTS") {
                    releaseAllPorts()
                }
            }
        }
        registerLocalReceiver(releaseReceiver, IntentFilter("RELEASE_SERIAL_PORTS"))

        val startReadingReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "START_SERIAL_READING") {
                    startReading()
                }
            }
        }
        registerLocalReceiver(startReadingReceiver, IntentFilter("START_SERIAL_READING"))

        val stopReadingReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "STOP_SERIAL_READING") {
                    stopReading()
                }
            }
        }
        registerLocalReceiver(stopReadingReceiver, IntentFilter("STOP_SERIAL_READING"))

        val oxygenDataReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "OXYGEN_RAW_DATA") {
                    val data = intent.getByteArrayExtra("data") ?: return
                    oxigenHelper.parseData(data)
                }
            }
        }
        registerLocalReceiver(oxygenDataReceiver, IntentFilter("OXYGEN_RAW_DATA"))

        val stopCommandReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "SEND_STOP_COMMAND") {
                    val commandType = intent.getStringExtra("command_type") ?: return
                    sendStopCommand(commandType)
                }
            }
        }
        registerLocalReceiver(stopCommandReceiver, IntentFilter("SEND_STOP_COMMAND"))

        val stopOxygenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "STOP_OXYGEN_MEASURE") {
                    sendStopOxygenCommand()
                }
            }
        }
        registerLocalReceiver(stopOxygenReceiver, IntentFilter("STOP_OXYGEN_MEASURE"))

        val startOxygenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "START_OXYGEN_MEASURE") {
                    Log.d(TAG, "📨 Iniciando medición de oxígeno...")
                    usbOxygenManager?.startMeasure()
                }
            }
        }
        registerLocalReceiver(startOxygenReceiver, IntentFilter("START_OXYGEN_MEASURE"))

        val oxygenResultReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "OXYGEN_RESULT_RECEIVED") {
                    Log.d(TAG, "✅ Resultado de oxígeno recibido, deteniendo lectura...")
                    usbOxygenManager?.stopMeasure()
                }
            }
        }
        registerLocalReceiver(oxygenResultReceiver, IntentFilter("OXYGEN_RESULT_RECEIVED"))

        val resetOxygenReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "RESET_OXYGEN_MEASURE") {
                    Log.d(TAG, "🧹 Limpiando oxímetro para nueva medición")
                    oxigenHelper.resetForNewMeasurement()
                }
            }
        }
        registerLocalReceiver(resetOxygenReceiver, IntentFilter("RESET_OXYGEN_MEASURE"))

        val patientDataReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "SET_PATIENT_DATA") {
                    val birthDate = intent.getStringExtra("birth_date") ?: "01/01/1990"
                    val isMan = intent.getStringExtra("gender") == "M"

                    hwFatHelper.setUserData(birthDate, isMan)

                    Log.d(TAG, "✅ Datos del paciente actualizados: FechaNacimiento=$birthDate, Hombre=$isMan")
                }
            }
        }
        registerLocalReceiver(patientDataReceiver, IntentFilter("SET_PATIENT_DATA"))

        val queryDevicesReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "QUERY_CONNECTED_DEVICES") {
                    if (openStreams.isEmpty() && !destroyed) {
                        Log.w(TAG, "⚠️ QUERY_CONNECTED_DEVICES recibido pero openStreams está vacío. Reabriendo puertos...")
                        openAllConfiguredPorts()
                    } else {
                        sendConnectedDevicesResponse()
                    }
                }
            }
        }
        registerLocalReceiver(queryDevicesReceiver, IntentFilter("QUERY_CONNECTED_DEVICES"))

        // ✅ RECEIVER DE CALIBRACIÓN
        val calibrationReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "SEND_CALIBRATION_COMMAND") {
                    val tipo = intent.getStringExtra("tipo") ?: return  // "altura", "peso" o "cero"
                    val valor = intent.getDoubleExtra("valor", 0.0)

                    Log.i(TAG, "📨 Comando calibración recibido: tipo=$tipo, valor=$valor kg")

                    val outStream = openOutStreams[alturaPesoPortPath]
                    if (outStream == null) {
                        Log.e(TAG, "❌ No hay stream para calibración")
                        enviarResultadoCalibracion(tipo, "ERROR", valor, "Puerto serie no disponible")
                        return
                    }

                    calibracionEnCurso = true
                    tipoCalibracionEnCurso = tipo
                    valorCalibracionEnCurso = valor

                    val ok = if (tipo == "altura") {
                        hwFatHelper.calibrateHeight(outStream, alturaPesoPortPath, valor)
                    } else if (tipo == "cero") {
                        val ok1 = hwFatHelper.reset0Dian(outStream, alturaPesoPortPath)
                        try { Thread.sleep(50) } catch (_: Exception) {}
                        val ok2 = hwFatHelper.clearWeight(outStream, alturaPesoPortPath)
                        ok1 || ok2
                    } else {
                        hwFatHelper.calibrateWeight(outStream, alturaPesoPortPath, valor)
                    }

                    if (ok) {
                        iniciarTimeoutCalibracion(tipo, valor)
                    } else {
                        limpiarCalibracion()
                        enviarResultadoCalibracion(tipo, "ERROR", valor, "Error al enviar comando")
                    }
                }
            }
        }
        registerLocalReceiver(calibrationReceiver, IntentFilter("SEND_CALIBRATION_COMMAND"))
    }

    /**
     * Envía el resultado de la calibración (OK / ERROR) a la activity.
     */
    private fun enviarResultadoCalibracion(tipo: String, status: String, valor: Double = 0.0, message: String? = null) {
        val intent = Intent("CALIBRATION_RESULT")
        intent.putExtra("tipo", tipo)          // "altura", "peso" o "cero"
        intent.putExtra("status", status)      // "OK" o "ERROR"
        intent.putExtra("valor", valor)        // Valor numérico enviado para calibrar
        if (message != null) intent.putExtra("message", message)
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
        Log.i(TAG, "MB 📤 CALIBRATION_RESULT: tipo=$tipo, status=$status, valor=$valor kg, msg=$message")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        iniciarServicioForeground()
        return START_STICKY
    }

    private fun openAllConfiguredPorts() {
        val prefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        activePorts.clear()

        // Altura/Peso (báscula) — síncrono
        alturaPesoPortPath = prefs.getString("device_altura_peso_port", null) ?: ""
        if (prefs.getBoolean("device_altura_peso", true) &&
            alturaPesoPortPath.isNotEmpty() &&
            alturaPesoPortPath != "No se encontraron puertos") {
            if (openPortInternalSimple(alturaPesoPortPath, SerialBaudConfig.get(prefs, "device_altura_peso"))) {
                activePorts.add(alturaPesoPortPath)
                Log.i(TAG, "✅ Puerto abierto para Altura/Peso: $alturaPesoPortPath")
                openOutStreams[alturaPesoPortPath]?.let { out ->
                    hwFatHelper.sendStopMeasureCommand(out, alturaPesoPortPath)
                }
            }
        }
        sendConnectionStatus()
        sendConnectedDevicesResponse()

        openRemainingPortsAsync(prefs)
    }

    private fun openRemainingPortsAsync(prefs: android.content.SharedPreferences) {
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            if (destroyed) return@Thread

            // Presión
            presionPortPath = prefs.getString("device_presion_port", null) ?: ""
            if (prefs.getBoolean("device_presion", true) &&
                presionPortPath.isNotEmpty() &&
                presionPortPath != "No se encontraron puertos") {
                if (openPortInternalSimple(presionPortPath, SerialBaudConfig.get(prefs, "device_presion"))) {
                    activePorts.add(presionPortPath)
                    Log.i(TAG, "✅ Puerto abierto para Presión: $presionPortPath")
                }
            }

            // Temperatura
            temperaturaPortPath = prefs.getString("device_temperatura_port", null) ?: ""
            if (prefs.getBoolean("device_temperatura", true) &&
                temperaturaPortPath.isNotEmpty() &&
                temperaturaPortPath != "No se encontraron puertos") {
                if (openPortInternalSimple(temperaturaPortPath, SerialBaudConfig.get(prefs, "device_temperatura"))) {
                    activePorts.add(temperaturaPortPath)
                    Log.i(TAG, "✅ Puerto abierto para Temperatura: $temperaturaPortPath")
                }
            }

            // Lector Tarjeta IC
            icCardPortPath = prefs.getString("device_ic_card_port", null) ?: ""
            if (prefs.getBoolean("device_ic_card", true) &&
                icCardPortPath.isNotEmpty() &&
                icCardPortPath != "No se encontraron puertos") {
                if (openPortInternalSimple(icCardPortPath, SerialBaudConfig.get(prefs, "device_ic_card"))) {
                    activePorts.add(icCardPortPath)
                    Log.i(TAG, "✅ Puerto abierto para Lector IC: $icCardPortPath")
                }
            }

            // Impresora Térmica
            val thermalPortPath = prefs.getString("device_thermal_printer_port", null) ?: ""
            if (prefs.getBoolean("device_thermal_printer", true) &&
                thermalPortPath.isNotEmpty() &&
                thermalPortPath != "No se encontraron puertos") {
                if (openPortInternalSimple(thermalPortPath, SerialBaudConfig.get(prefs, "device_thermal_printer"))) {
                    activePorts.add(thermalPortPath)
                    Log.i(TAG, "✅ Puerto abierto para Impresora Térmica: $thermalPortPath")
                }
            }

            // Oxígeno (USB)
            if (prefs.getBoolean("device_oxigeno", true)) {
                activePorts.add("USB_OXYGEN")
                Log.i(TAG, "✅ Oxímetro USB activo")
            }

            if (destroyed) return@Thread
            sendConnectionStatus()
            sendConnectedDevicesResponse()
        }.start()
    }

    private fun sendConnectionStatus() {
        val intent = Intent("SERIAL_SERVICE_STATUS")
        intent.putExtra("active_ports", activePorts.toTypedArray())
        intent.putExtra("port_count", activePorts.size)
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    fun hasAnyDeviceConnected(): Boolean {
        if (openStreams.isNotEmpty()) return true
        if (UsbOxygenManager.isDeviceReady()) return true
        return false
    }

    private fun sendConnectedDevicesResponse() {
        val connected = mutableListOf<String>()

        for (portPath in openStreams.keys) {
            connected.add(portPath)
        }

        val oxygenReady = UsbOxygenManager.isDeviceReady()
        val oxygenPresent = UsbOxygenManager.isDevicePresent(this)

        if (oxygenReady) {
            connected.add("USB_OXYGEN_READY")
        } else if (oxygenPresent) {
            connected.add("USB_OXYGEN_PRESENT")
        }

        val response = Intent("CONNECTED_DEVICES_RESPONSE")
        response.putExtra("active_ports", connected.toTypedArray())
        response.putExtra("port_count", connected.size)
        response.putExtra("serial_count", openStreams.size)
        response.putExtra("oxygen_ready", oxygenReady)
        response.putExtra("oxygen_present", oxygenPresent)
        LocalBroadcastManager.getInstance(this).sendBroadcast(response)

        Log.d(TAG, "📡 Respuesta dispositivos: serial=${openStreams.size}, oxygenReady=$oxygenReady, oxygenPresent=$oxygenPresent")
    }

    @Synchronized
    fun openPortInternalSimple(portPath: String, baudRate: Int): Boolean {
        if (openStreams.containsKey(portPath)) {
            return true
        }

        val file = File(portPath)
        if (!file.exists()) {
            Log.e(TAG, "El puerto $portPath no existe")
            DailyReportManager.recordPortIncident(this, portPath, "El puerto no existe o fue desconectado")
            return false
        }

        try {
            val serialPort = SerialPort.getSerialPort(portPath, baudRate)
            serialPorts[portPath] = serialPort
            openStreams[portPath] = serialPort.inputStream
            openOutStreams[portPath] = serialPort.outputStream
            Log.i(TAG, "🔧 $portPath configurado: $baudRate baudios, 8N1, modo binario")

            if (portPath == presionPortPath) {
                sendBytesToPort(presionPortPath, PressureHelper.COMM_MBB_SET, "Maibobo SET (Init)")
            }

            startReadingLoop(portPath)
            return true
        } catch (e: Throwable) {
            val hint = if (!SerialBaudConfig.isStandard(baudRate)) " — $baudRate no es una velocidad estándar del puerto" else ""
            Log.e(TAG, "⚠️ No se pudo configurar $portPath a $baudRate baudios (${e.javaClass.simpleName}: ${e.message})$hint; se abre sin configurar")
        }

        return try {
            openStreams[portPath] = FileInputStream(file)
            openOutStreams[portPath] = FileOutputStream(file)

            if (portPath == presionPortPath) {
                sendBytesToPort(presionPortPath, PressureHelper.COMM_MBB_SET, "Maibobo SET (Fallback)")
            }

            startReadingLoop(portPath)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error al abrir puerto $portPath: ${e.message}")
            DailyReportManager.recordPortIncident(this, portPath, "Error al abrir puerto: ${e.message}")
            false
        }
    }

    private fun startReadingLoop(portPath: String) {
        if (isReadingActive[portPath] == true && readingThreads[portPath]?.isAlive == true) {
            return
        }

        isReadingActive[portPath] = true

        val myStream = openStreams[portPath] ?: return

        var assembler = assemblers[portPath]
        if (assembler == null) {
            assembler = SerialFrameAssembler(frameScheduler) { burst -> processBurst(portPath, burst) }
            assemblers[portPath] = assembler
        }

        val thread = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(4096)
            while (!destroyed && isReadingActive[portPath] == true && openStreams[portPath] === myStream) {
                try {
                    val bytesRead = myStream.read(buffer)

                    if (bytesRead > 0) {
                        val receivedData = buffer.copyOf(bytesRead)

                        val rawIntent = Intent("SERIAL_RAW_DATA")
                        rawIntent.putExtra("port", portPath)
                        rawIntent.putExtra("data", bytesToHex(receivedData))
                        rawIntent.putExtra("type", "RX")
                        LocalBroadcastManager.getInstance(this).sendBroadcast(rawIntent)

                        assembler.append(receivedData)
                    } else {
                        Thread.sleep(IDLE_SLEEP_MS)
                    }
                } catch (e: InterruptedException) {
                    Log.d(TAG, "Thread interrumpido para $portPath")
                    break
                } catch (e: Exception) {
                    if (destroyed || isReadingActive[portPath] != true || openStreams[portPath] !== myStream) break
                    Log.e(TAG, "Error en bucle de $portPath: ${e.message}")
                    try { Thread.sleep(ERROR_SLEEP_MS) } catch (_: InterruptedException) { break }
                }
            }
        }
        readingThreads[portPath] = thread
        thread.start()
    }

    /** Entrega una trama completa (ya armada) al helper del puerto correspondiente. */
    private fun processBurst(portPath: String, data: ByteArray) {
        if (destroyed) return
        Log.d(TAG, "📥 RX $portPath (${data.size} bytes): ${bytesToHex(data)}")
        try {
            when (portPath) {
                alturaPesoPortPath -> {
                    if (calibracionEnCurso) {
                        Log.d(TAG, "🔍 [BURST CALIBRACIÓN] (${data.size} bytes): ${bytesToHex(data)}")
                    }
                    hwFatHelper.parseData(data)
                }
                presionPortPath -> pressureHelper.parseData(data)
                temperaturaPortPath -> temperHelper.parseData(data)
                icCardPortPath -> icCardHelper.parseData(data)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error procesando datos de $portPath: ${e.message}")
        }
    }

    fun sendReadCommand(commandType: String) {
        Log.d(TAG, "📨 sendReadCommand: $commandType")
        val prefs = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)

        when (commandType) {
            "ALTURA_PESO" -> {
                if (calibracionEnCurso) {
                    Log.w(TAG, "⚠️ Calibración en curso: no se envía comando ALTURA_PESO")
                    return
                }
                var outStream = openOutStreams[alturaPesoPortPath]
                if (outStream == null) {
                    Log.w(TAG, "⚠️ Stream de Altura/Peso ausente; reintentando apertura")
                    if (alturaPesoPortPath.isNotEmpty() &&
                        openPortInternalSimple(alturaPesoPortPath, SerialBaudConfig.get(prefs, "device_altura_peso"))) {
                        if (!activePorts.contains(alturaPesoPortPath)) activePorts.add(alturaPesoPortPath)
                        outStream = openOutStreams[alturaPesoPortPath]
                    }
                }
                if (outStream != null) {
                    hwFatHelper.resetAlturaPesoResults()
                    hwFatHelper.sendAlturaPesoCommand(outStream, alturaPesoPortPath)
                } else {
                    Log.e(TAG, "❌ No hay stream para Altura/Peso tras reintento")
                }
            }
            "COMPOSICION" -> {
                if (calibracionEnCurso) {
                    Log.w(TAG, "⚠️ Calibración en curso: no se envía comando COMPOSICION")
                    return
                }
                var outStream = openOutStreams[alturaPesoPortPath]
                if (outStream == null) {
                    Log.w(TAG, "⚠️ Stream de Composición ausente; reintentando apertura")
                    if (alturaPesoPortPath.isNotEmpty() &&
                        openPortInternalSimple(alturaPesoPortPath, SerialBaudConfig.get(prefs, "device_altura_peso"))) {
                        if (!activePorts.contains(alturaPesoPortPath)) activePorts.add(alturaPesoPortPath)
                        outStream = openOutStreams[alturaPesoPortPath]
                    }
                }
                if (outStream != null) {
                    hwFatHelper.sendComposicionCommand(outStream, alturaPesoPortPath)
                } else {
                    Log.e(TAG, "❌ No hay stream para Composición tras reintento")
                }
            }
            "TEMPERATURA" -> {
                temperHelper.resetAllResults()
                Log.d(TAG, "Termómetro: esperando datos...")
                if (temperaturaPortPath.isNotEmpty() && !openStreams.containsKey(temperaturaPortPath)) {
                    Log.w(TAG, "⚠️ Puerto de Temperatura ausente; reintentando apertura")
                    openPortInternalSimple(temperaturaPortPath, SerialBaudConfig.get(prefs, "device_temperatura"))
                }
            }
            "PRESION" -> {
                pressureHelper.resetAllResults()
                Log.d(TAG, "Presión: esperando transmisión de datos (inicio manual en el baumanómetro)...")
                if (presionPortPath.isNotEmpty() && !openStreams.containsKey(presionPortPath)) {
                    Log.w(TAG, "⚠️ Puerto de Presión ausente; reintentando apertura")
                    openPortInternalSimple(presionPortPath, SerialBaudConfig.get(prefs, "device_presion"))
                }
            }
            "OXIGENO" -> {
                oxigenHelper.resetAllResults()
                Log.d(TAG, "Oxímetro: esperando datos...")
                usbOxygenManager?.startMeasure()
            }
        }
    }

    fun sendStopCommand(commandType: String) {
        Log.d(TAG, "📨 sendStopCommand: $commandType")

        when (commandType) {
            "ALTURA_PESO", "COMPOSICION" -> {
                val outStream = openOutStreams[alturaPesoPortPath]
                if (outStream != null) {
                    hwFatHelper.sendStopMeasureCommand(outStream, alturaPesoPortPath)
                } else {
                    Log.e(TAG, "❌ No hay stream para Altura/Peso")
                }
            }
            "PRESION" -> {
                sendBytesToPort(presionPortPath, PressureHelper.COMM_MBB_STOP, "COMM_MBB_STOP")
            }
        }
    }

    fun sendBytesToPort(portPath: String, bytes: ByteArray, tag: String) {
        val outStream = openOutStreams[portPath]
        if (outStream != null) {
            try {
                outStream.write(bytes)
                outStream.flush()
                val hexStr = bytesToHex(bytes)
                Log.d(TAG, "📤 TX $portPath ($tag): $hexStr")
                val txIntent = Intent("SERIAL_RAW_DATA")
                txIntent.putExtra("port", portPath)
                txIntent.putExtra("data", hexStr)
                txIntent.putExtra("type", "TX")
                LocalBroadcastManager.getInstance(this).sendBroadcast(txIntent)
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error al enviar datos a $portPath ($tag): ${e.message}")
            }
        } else {
            Log.e(TAG, "❌ No hay stream de salida para $portPath ($tag)")
        }
    }

    fun sendStopOxygenCommand() {
        Log.d(TAG, "📨 Deteniendo oxímetro...")
        usbOxygenManager?.stopMeasure()
    }

    fun sendStartOxygenCommand() {
        Log.d(TAG, "📨 Iniciando oxímetro...")
        usbOxygenManager?.startMeasure()
    }

    private fun updateSerialPorts() {
        Log.i(TAG, "Actualizando puertos seriales...")
        closeAllPorts()
        openAllConfiguredPorts()
        sendConnectedDevicesResponse()
    }

    fun startReading() {
        if (destroyed) return
        Log.d(TAG, "▶️ Iniciando lectura en puertos seriales...")
        for (portPath in openStreams.keys) {
            startReadingLoop(portPath)
        }
    }

    fun stopReading() {
        Log.d(TAG, "⏹️ Deteniendo hilos de lectura en puertos seriales (descriptores permanecen abiertos)...")
        for (portPath in openStreams.keys) {
            isReadingActive[portPath] = false
            readingThreads[portPath]?.interrupt()
        }
        readingThreads.clear()
    }

    fun releaseAllPorts() {
        Log.i(TAG, "⏹️ Pausando hilos de lectura en puertos seriales (puertos permanecen abiertos)...")
        stopReading()
        sendConnectedDevicesResponse()
        Log.i(TAG, "✅ Lectura pausada correctamente")
    }

    private fun bytesToHex(bytes: ByteArray): String {
        return bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    }

    fun closeAllPorts() {
        Log.i(TAG, "🔒 Cerrando todos los puertos...")
        for (portPath in openStreams.keys.toList()) {
            try {
                isReadingActive[portPath] = false
                readingThreads[portPath]?.interrupt()
                val serialPort = serialPorts.remove(portPath)
                if (serialPort != null) {
                    serialPort.close()
                } else {
                    openStreams[portPath]?.close()
                    openOutStreams[portPath]?.close()
                }
                openStreams.remove(portPath)
                openOutStreams.remove(portPath)
                Log.i(TAG, "✅ Puerto cerrado: $portPath")
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error al cerrar puerto $portPath: ${e.message}")
            }
        }
        openStreams.clear()
        openOutStreams.clear()
        serialPorts.clear()
        readingThreads.clear()
        isReadingActive.clear()
        activePorts.clear()
        assemblers.values.forEach { it.clear() }
        assemblers.clear()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        destroyed = true
        cancelarTimeoutCalibracion()
        val lbm = LocalBroadcastManager.getInstance(this)
        localReceivers.forEach { try { lbm.unregisterReceiver(it) } catch (_: Exception) {} }
        localReceivers.clear()
        usbOxygenManager?.destroy()
        usbOxygenManager = null
        closeAllPorts()
        frameScheduler.shutdownNow()
        Log.i(TAG, "Servicio destruido")
    }

    companion object {
        @Volatile
        private var instance: SerialService? = null

        fun isPortOpen(portPath: String): Boolean {
            return instance?.openStreams?.containsKey(portPath) == true
        }

        fun obtenerEstadoPuertos(context: Context): String {
            val prefs = context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
            val sb = StringBuilder()

            data class DeviceSpec(val nombre: String, val prefKey: String, val defaultBaud: Int)
            val dispositivos = listOf(
                DeviceSpec("Báscula (Altura/Peso)", "device_altura_peso", 9600),
                DeviceSpec("Baumanómetro (Presión)", "device_presion", 9600),
                DeviceSpec("Termómetro (Temperatura)", "device_temperatura", 9600),
                DeviceSpec("Lector Tarjeta IC", "device_ic_card", 9600),
                DeviceSpec("Impresora Térmica", "device_thermal_printer", 115200)
            )

            for (dev in dispositivos) {
                val enabled = prefs.getBoolean(dev.prefKey, true)
                val portPath = prefs.getString("${dev.prefKey}_port", "") ?: ""
                val baud = SerialBaudConfig.get(prefs, dev.prefKey)

                sb.append("• ${dev.nombre}: ")
                if (!enabled) {
                    sb.appendLine("DESHABILITADO")
                    continue
                }
                if (portPath.isBlank() || portPath == "No se encontraron puertos") {
                    sb.appendLine("NO CONFIGURADO")
                    continue
                }

                val existe = try { File(portPath).exists() } catch (_: Exception) { false }
                val abierto = isPortOpen(portPath)

                val estado = when {
                    abierto -> "ABIERTO (OK)"
                    existe -> "PUERTO DETECTADO (NO ABIERTO)"
                    else -> "ERROR (Puerto no encontrado: $portPath)"
                }
                sb.appendLine("$portPath @ $baud baud → $estado")
            }

            // Oxímetro USB
            val oxigenoEnabled = prefs.getBoolean("device_oxigeno", true)
            sb.append("• Oxímetro (USB): ")
            if (!oxigenoEnabled) {
                sb.appendLine("DESHABILITADO")
            } else {
                val ready = UsbOxygenManager.isDeviceReady()
                val present = UsbOxygenManager.isDevicePresent(context)
                val estadoOx = when {
                    ready -> "CONECTADO Y LISTO (OK)"
                    present -> "DETECTADO EN USB (INICIALIZANDO)"
                    else -> "NO DETECTADO / DESCONECTADO"
                }
                sb.appendLine("PL2303 USB @ 38400 baud → $estadoOx")
            }

            return sb.toString().trimEnd()
        }
    }
}
