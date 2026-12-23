package com.sybi.mosi.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Helper de cámara basado en Camera2 nativo.
 * Diseñado para quioscos con cámaras USB externas (RK3288 y similares).
 *
 * Características:
 *  - Detecta primero cámaras con LENS_FACING_EXTERNAL (USB).
 *  - Hace fallback a cualquier cámara disponible si falla.
 *  - Elige un tamaño de preview soportado por el StreamConfigurationMap.
 *  - Reintenta abrir otras cámaras si la primera falla.
 *  - Evita dependencias de CameraX (CameraValidator / LensFacing).
 */
class Camera2Helper(
    private val context: Context,
    private val textureView: TextureView,
    private val targetCameraId: String? = null,
    private val isMirrored: Boolean? = null,
    private val onFrameAvailable: ((Bitmap) -> Unit)? = null
) {

    companion object {
        private const val TAG = "Camera2Helper"
        private const val DEFAULT_PREVIEW_WIDTH = 640
        private const val DEFAULT_PREVIEW_HEIGHT = 480

        // ════════════════════════════════════════════════════════════════
        // CÁMARA OCUPADA POR OTRO PROCESO
        // ════════════════════════════════════════════════════════════════
        // En Android el acceso a la cámara es EXCLUSIVO: un solo cliente a la
        // vez, y en 7.1 no existe el modo compartido. En el quiosco la
        // videollamada se abre en Custom Tabs, y TelemedicineActivity.
        // abrirConsulta() ya hace unbindAll() más 250 ms de margen al HAL
        // justo por este motivo: para cederle el dispositivo al navegador.
        //
        // Lo que faltaba era el camino de vuelta. Una llamada WebRTC mantiene
        // la cámara tomada a propósito mientras la pestaña siga viva, así que
        // al regresar a la app openCamera() devuelve ERROR_CAMERA_IN_USE hasta
        // que el navegador la suelta.
        //
        // Antes ese error saltaba a la siguiente cámara de la lista y, al
        // agotarla, se abandonaba PARA SIEMPRE: un bloqueo temporal se volvía
        // permanente hasta reiniciar la app. Ahora se espera y se reintenta.
        private const val MAX_REINTENTOS_OCUPADA = 6
        private const val ESPERA_BASE_OCUPADA_MS = 500L   // 500, 1000 ... 3000 = 10.5 s en total
        private const val MAX_BARRIDOS_LISTA = 3
        private const val ESPERA_ENTRE_BARRIDOS_MS = 1500L

        // Cuanto se mantiene vivo el hilo de fondo tras stopCamera() cuando hay
        // una apertura en vuelo, para que el callback pueda llegar y cerrar el
        // dispositivo. Matar el looper antes descarta ese callback y la camara
        // se queda abierta hasta que muera el proceso.
        private const val ESPERA_APERTURA_EN_VUELO_MS = 3000L

        // ════════════════════════════════════════════════════════════════
        // QUIEN TIENE LA CAMARA, A NIVEL DE PROCESO
        // ════════════════════════════════════════════════════════════════
        // Para cederle el dispositivo al navegador hay que cerrar el cliente
        // que lo tiene, y ese cliente es una instancia de esta clase viva en
        // alguna activity de la pila -- no necesariamente la de encima.
        //
        // TelemedicineActivity no puede alcanzarla: no tiene referencia a las
        // demas activities. De ahi este registro.
        //
        // WeakHashMap a proposito: si una activity se destruye sin pasar por
        // stopCamera(), su helper se recoge igual y no se queda aqui dentro
        // manteniendo viva la activity entera.
        private val ACTIVAS: MutableSet<Camera2Helper> =
            Collections.newSetFromMap(WeakHashMap<Camera2Helper, Boolean>())

        /**
         * Cierra TODAS las camaras abiertas por la app y devuelve cuantas
         * cerro. Se llama antes de abrir la videollamada en el navegador: en
         * Android el acceso es exclusivo, asi que mientras la app la tenga
         * abierta el navegador no la ve -- ni siquiera enumerada, con camaras
         * USB.
         *
         * El criterio NO es isCameraRunning. Esa bandera dice si el helper
         * quiere la camara, no si la tiene: openCamera() es asincrono, asi que
         * entre la peticion y onOpened hay un hueco en el que la bandera ya
         * puede estar en false y el dispositivo abrirse igual. Si ahi no se
         * mira tambien [cameraDevice] y [aperturaEnVuelo], se deja un
         * dispositivo abierto que nadie va a cerrar, y con camaras USB eso no
         * se nota como "ocupada": se nota como que el navegador NO VE NINGUNA.
         */
        fun cerrarTodas(): Int {
            val vivas = synchronized(ACTIVAS) { ACTIVAS.toList() }
            var cerradas = 0
            vivas.forEach { helper ->
                if (helper.tieneCamara()) {
                    runCatching { helper.stopCamera() }
                        .onSuccess { cerradas++ }
                        .onFailure { Log.w(TAG, "No se pudo cerrar un Camera2Helper: ${it.message}") }
                }
            }
            return cerradas
        }

        /** Cuantas instancias tienen la camara abierta ahora mismo. */
        fun cuantasAbiertas(): Int =
            synchronized(ACTIVAS) { ACTIVAS.count { it.tieneCamara() } }

        fun getAvailableCameraIds(context: Context): List<String> {
            return try {
                val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                manager?.cameraIdList?.toList().orEmpty()
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var isProcessingFrame = false
    private var isCameraRunning = false

    private var activeCameraId: String = "0"
    private var previewWidth: Int = DEFAULT_PREVIEW_WIDTH
    private var previewHeight: Int = DEFAULT_PREVIEW_HEIGHT

    // Lista de IDs de cámara ordenados por prioridad (EXTERNAL primero)
    private var cameraPriorityList: List<String> = emptyList()
    private var currentCameraIndex: Int = 0

    // Reintentos cuando la cámara está tomada por otro proceso (ver companion)
    private var intentosOcupada: Int = 0
    private var barridosLista: Int = 0

    /**
     * Hay una llamada a openCamera() pedida y todavia sin respuesta.
     *
     * Volatil porque se escribe desde el hilo que pide la apertura y se lee
     * desde [cerrarTodas], que corre en el hilo principal de otra activity.
     */
    @Volatile private var aperturaEnVuelo: Boolean = false

    /** true si este helper tiene la camara, la esta abriendo, o cree tenerla. */
    private fun tieneCamara(): Boolean =
        isCameraRunning || cameraDevice != null || aperturaEnVuelo

    /**
     * Inicia la cámara. Si el TextureView ya está listo abre de inmediato,
     * de lo contrario espera al listener de la superficie.
     */
    fun startCamera() {
        if (isCameraRunning) return
        isCameraRunning = true
        synchronized(ACTIVAS) { ACTIVAS.add(this) }

        val prefs = context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        val configuredMirror = isMirrored ?: prefs.getBoolean("pref_main_camera_mirror", true)
        textureView.scaleX = if (configuredMirror) 1f else -1f

        startBackgroundThread()
        intentosOcupada = 0
        barridosLista = 0
        enumerarYPriorizarCamaras()

        if (textureView.isAvailable) {
            openNextCameraInternal()
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: SurfaceTexture, width: Int, height: Int
                ) {
                    if (isCameraRunning && cameraDevice == null) {
                        openNextCameraInternal()
                    }
                }
                override fun onSurfaceTextureSizeChanged(
                    surface: SurfaceTexture, width: Int, height: Int
                ) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    /**
     * Construye la lista de cámaras priorizando las EXTERNAL (USB),
     * y luego el resto.
     */
    private fun buildCameraPriorityList() {
        try {
            val cameraIds = cameraManager.cameraIdList
            if (cameraIds.isEmpty()) {
                Log.e(TAG, "❌ No se encontraron cámaras en el dispositivo")
                cameraPriorityList = emptyList()
                return
            }

            val external = mutableListOf<String>()
            val others = mutableListOf<String>()

            for (id in cameraIds) {
                try {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    val lensFacing = chars.get(CameraCharacteristics.LENS_FACING)
                    val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)

                    val facingStr = when (lensFacing) {
                        CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                        CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                        else -> "UNKNOWN($lensFacing)"
                    }
                    Log.d(TAG, "📷 Cámara ID=$id, LENS_FACING=$facingStr, HW_LEVEL=$hwLevel")

                    if (lensFacing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                        external.add(id)
                    } else {
                        others.add(id)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "⚠️ Error leyendo características de cámara $id: ${e.message}")
                    others.add(id)
                }
            }

            cameraPriorityList = external + others
            currentCameraIndex = 0
            Log.d(TAG, "🎯 Orden de cámaras: $cameraPriorityList (EXTERNAL primero)")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Error construyendo lista de cámaras: ${e.message}")
            cameraPriorityList = emptyList()
        }
    }

    /**
     * Enumera las cámaras del sistema y aplica la prioridad configurada
     * (targetCameraId explícito, o la guardada en DevicePrefs), dejando el
     * índice en el primer candidato.
     *
     * Se extrajo de startCamera() para poder repetir la enumeración en un
     * barrido posterior: si la cámara USB no estaba presente en el primer
     * intento (por ejemplo, el navegador aún no la había soltado o el HAL no
     * la había reexpuesto), al reintentar hay que volver a preguntarle al
     * CameraManager en vez de reusar una lista vieja.
     */
    private fun enumerarYPriorizarCamaras() {
        buildCameraPriorityList()

        val prefs = context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
        val preferida = targetCameraId ?: prefs.getString("pref_main_camera_id", null)

        if (preferida != null && cameraPriorityList.contains(preferida)) {
            val list = cameraPriorityList.toMutableList()
            list.remove(preferida)
            list.add(0, preferida)
            cameraPriorityList = list
        }
        currentCameraIndex = 0
    }

    /**
     * La cámara activa está tomada por otro proceso. Se espera y se reintenta
     * la MISMA cámara, en vez de saltar a otra: si el navegador tiene la USB,
     * ninguna otra de la lista es la que queremos, y rendirse deja la app sin
     * cámara hasta reiniciarla.
     */
    private fun reintentarMismaCamara() {
        if (!isCameraRunning) return

        if (intentosOcupada >= MAX_REINTENTOS_OCUPADA) {
            Log.e(TAG, "❌ La cámara $activeCameraId sigue ocupada tras $MAX_REINTENTOS_OCUPADA reintentos; probando el resto de la lista")
            intentosOcupada = 0
            tryNextCamera()
            return
        }

        intentosOcupada++
        val espera = ESPERA_BASE_OCUPADA_MS * intentosOcupada
        Log.w(TAG, "⏳ Cámara $activeCameraId ocupada por otro proceso; reintento $intentosOcupada/$MAX_REINTENTOS_OCUPADA en ${espera} ms")

        backgroundHandler?.postDelayed({
            // currentCameraIndex no cambia, así que se reabre la misma cámara.
            if (isCameraRunning) openNextCameraInternal()
        }, espera)
    }

    /**
     * Intenta abrir la siguiente cámara de la lista. Si falla, pasa a la siguiente.
     */
    private fun openNextCameraInternal() {
        if (cameraPriorityList.isEmpty()) {
            // Con camaras USB la lista vacia es el caso NORMAL mientras otro
            // proceso las tiene: no se enumeran siquiera. Antes se volvia aqui
            // en silencio, sin reenumerar nunca y dejando isCameraRunning en
            // true, de modo que toda llamada posterior a startCamera() salia
            // por su guardia: la camara no volvia hasta destruir la activity.
            Log.e(TAG, "❌ Lista de cámaras vacía, no se puede abrir")
            if (!programarBarrido("lista vacía")) rendirse("ninguna cámara apareció en el sistema")
            return
        }
        if (currentCameraIndex >= cameraPriorityList.size) {
            Log.e(TAG, "❌ Todas las cámaras fallaron.")
            if (!programarBarrido("índice agotado")) rendirse("todas las cámaras fallaron")
            return
        }

        activeCameraId = cameraPriorityList[currentCameraIndex]
        Log.d(TAG, "▶️ Intentando abrir cámara ID=$activeCameraId (${currentCameraIndex + 1}/${cameraPriorityList.size})")

        // Elegir tamaño de preview soportado
        choosePreviewSize()

        // Configurar ImageReader si hay callback de frames
        if (onFrameAvailable != null) {
            try {
                imageReader?.close()
                imageReader = ImageReader.newInstance(
                    previewWidth, previewHeight, ImageFormat.YUV_420_888, 2
                )
                imageReader?.setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (!isProcessingFrame) {
                            isProcessingFrame = true
                            val bitmap = imageToBitmap(image)
                            image.close()
                            if (bitmap != null) onFrameAvailable.invoke(bitmap)
                            isProcessingFrame = false
                        } else {
                            image.close()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error procesando cuadro: ${e.message}")
                        runCatching { image.close() }
                        isProcessingFrame = false
                    }
                }, backgroundHandler)
            } catch (e: Exception) {
                Log.e(TAG, "⚠️ No se pudo crear ImageReader: ${e.message}")
                imageReader = null
            }
        }

        try {
            aperturaEnVuelo = true
            cameraManager.openCamera(activeCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    aperturaEnVuelo = false

                    // La camara se pidio y, mientras llegaba, alguien decidio que
                    // ya no la queremos: lo normal es que sea la teleconsulta
                    // cediendosela al navegador. Si aqui se guardara el
                    // dispositivo, quedaria abierto sin nadie que lo cierre --
                    // stopCamera() ya paso -- y el navegador no veria ninguna
                    // camara USB. Se cierra en el acto.
                    if (!isCameraRunning) {
                        Log.w(TAG, "📸 Cámara $activeCameraId abrió cuando ya no se quería; se cierra en el acto")
                        runCatching { device.close() }
                        cameraDevice = null
                        return
                    }

                    Log.d(TAG, "✅ Cámara $activeCameraId abierta correctamente")
                    intentosOcupada = 0
                    barridosLista = 0
                    cameraDevice = device
                    createCameraPreviewSession()
                }

                override fun onDisconnected(device: CameraDevice) {
                    aperturaEnVuelo = false
                    // Pasa cuando se desconecta el USB o cuando otro cliente de
                    // mayor prioridad se lleva el dispositivo (p. ej. el
                    // navegador al iniciar la videollamada).
                    Log.w(TAG, "⚠️ Cámara $activeCameraId desconectada")
                    device.close()
                    cameraDevice = null
                    tryNextCamera()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    aperturaEnVuelo = false
                    val motivo = when (error) {
                        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE (otro proceso tiene la cámara)"
                        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE (límite de cámaras abiertas)"
                        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED (deshabilitada por política del dispositivo)"
                        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE (fallo del dispositivo)"
                        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE (fallo del servicio de cámara)"
                        else -> "código desconocido"
                    }
                    Log.e(TAG, "❌ Error en cámara $activeCameraId: $error — $motivo")
                    device.close()
                    cameraDevice = null

                    // Que esté ocupada es transitorio: hay que esperar a que el
                    // otro proceso la suelte, no descartarla. Los demás errores
                    // sí justifican probar otra cámara.
                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                        error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
                    ) {
                        reintentarMismaCamara()
                    } else {
                        tryNextCamera()
                    }
                }
            }, backgroundHandler)
        } catch (e: SecurityException) {
            aperturaEnVuelo = false
            Log.e(TAG, "❌ Error de permisos: ${e.message}")
        } catch (e: Exception) {
            aperturaEnVuelo = false
            Log.e(TAG, "❌ Excepción abriendo cámara $activeCameraId: ${e.message}")
            tryNextCamera()
        }
    }

    private fun tryNextCamera() {
        currentCameraIndex++
        if (isCameraRunning && currentCameraIndex < cameraPriorityList.size) {
            Log.d(TAG, "🔁 Reintentando con siguiente cámara...")
            openNextCameraInternal()
            return
        }

        // Lista agotada. Antes se abandonaba aquí definitivamente, de modo que
        // cualquier causa pasajera (el navegador todavía con la cámara, el USB
        // aún sin reenumerar) dejaba la app sin cámara hasta reiniciarla.
        // Ahora se vuelve a barrer la lista completa unas pocas veces,
        // reenumerando el CameraManager en cada barrido.
        if (programarBarrido("lista agotada")) return

        rendirse("no quedan más cámaras por probar")
    }

    /**
     * Programa un barrido completo: reenumera el CameraManager y vuelve a
     * intentarlo desde el principio. Devuelve false si ya se gastaron los
     * barridos o la camara dejo de quererse.
     */
    private fun programarBarrido(motivo: String): Boolean {
        if (!isCameraRunning || barridosLista >= MAX_BARRIDOS_LISTA) return false

        barridosLista++
        Log.w(TAG, "🔁 $motivo; barrido completo $barridosLista/$MAX_BARRIDOS_LISTA en ${ESPERA_ENTRE_BARRIDOS_MS} ms")
        val programado = backgroundHandler?.postDelayed({
            if (!isCameraRunning) return@postDelayed
            intentosOcupada = 0
            enumerarYPriorizarCamaras()
            openNextCameraInternal()
        }, ESPERA_ENTRE_BARRIDOS_MS) ?: false

        // Sin hilo de fondo no hay a donde programar nada: no se puede decir que
        // quede un reintento en marcha.
        if (!programado) barridosLista--
        return programado
    }

    /**
     * Se agotaron los reintentos. Deja [isCameraRunning] en false a proposito:
     * es lo que permite que un startCamera() posterior -- al volver de la
     * teleconsulta, por ejemplo -- vuelva a enumerar en vez de salir por su
     * guardia de la primera linea.
     */
    private fun rendirse(motivo: String) {
        Log.e(TAG, "❌ Sin cámara: $motivo. Se libera el estado para poder reintentar más tarde.")
        isCameraRunning = false
    }

    /**
     * Elige un tamaño de preview soportado por la cámara activa.
     */
    private fun choosePreviewSize() {
        try {
            val chars = cameraManager.getCameraCharacteristics(activeCameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

            val sizes: Array<Size>? = map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?: map?.getOutputSizes(SurfaceTexture::class.java)

            if (sizes.isNullOrEmpty()) {
                Log.w(TAG, "⚠️ No hay tamaños soportados, usando ${DEFAULT_PREVIEW_WIDTH}x${DEFAULT_PREVIEW_HEIGHT}")
                previewWidth = DEFAULT_PREVIEW_WIDTH
                previewHeight = DEFAULT_PREVIEW_HEIGHT
                return
            }

            Log.d(TAG, "📐 Tamaños disponibles: ${sizes.joinToString { "${it.width}x${it.height}" }}")

            val target = sizes.minByOrNull {
                abs(it.width - DEFAULT_PREVIEW_WIDTH) + abs(it.height - DEFAULT_PREVIEW_HEIGHT)
            } ?: sizes[0]

            previewWidth = target.width
            previewHeight = target.height
            Log.d(TAG, "✅ Preview elegido: ${previewWidth}x${previewHeight}")
        } catch (e: Exception) {
            Log.e(TAG, "⚠️ Error eligiendo tamaño: ${e.message}, usando default")
            previewWidth = DEFAULT_PREVIEW_WIDTH
            previewHeight = DEFAULT_PREVIEW_HEIGHT
        }
    }

    private fun createCameraPreviewSession() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: run {
            Log.e(TAG, "❌ surfaceTexture null al crear sesión")
            return
        }

        try {
            texture.setDefaultBufferSize(previewWidth, previewHeight)
            val previewSurface = Surface(texture)
            val readerSurface = imageReader?.surface

            val surfaces = mutableListOf<Surface>(previewSurface)
            if (readerSurface != null) surfaces.add(readerSurface)

            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                if (readerSurface != null) addTarget(readerSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }

            device.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) return
                    captureSession = session
                    try {
                        session.setRepeatingRequest(requestBuilder.build(), null, backgroundHandler)
                        Log.d(TAG, "🎥 Sesión de vista previa iniciada (${previewWidth}x${previewHeight})")
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ Error en repeating request: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "❌ Falló la configuración de la sesión de preview")
                    tryNextCamera()
                }
            }, backgroundHandler)

        } catch (e: Exception) {
            Log.e(TAG, "❌ Error creando sesión: ${e.message}")
            tryNextCamera()
        }
    }

    // Se llama varias veces por segundo mientras se espera un rostro (ver FaceLoginActivity);
    // reutilizar estos dos bitmaps en vez de crear nuevos en cada llamada evita presión de
    // memoria/GC continua. Es seguro porque solo hay una captura "en vuelo" a la vez (el
    // llamador espera a que termine de procesar el frame anterior antes de pedir el siguiente).
    private var reusableCaptureBitmap: Bitmap? = null
    private var reusableMirrorBitmap: Bitmap? = null

    /**
     * Obtiene una captura del fotograma actual desde el TextureView.
     */
    fun takePhoto(): Bitmap? {
        return try {
            var capture = reusableCaptureBitmap
            if (capture == null || capture.width != previewWidth || capture.height != previewHeight) {
                capture?.recycle()
                capture = Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
                reusableCaptureBitmap = capture
            }
            textureView.getBitmap(capture)

            val prefs = context.getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
            val configuredMirror = isMirrored ?: prefs.getBoolean("pref_main_camera_mirror", true)
            if (configuredMirror) {
                mirrorBitmap(capture)
            } else {
                capture
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error capturando foto: ${e.message}")
            null
        }
    }

    private fun mirrorBitmap(bitmap: Bitmap): Bitmap {
        var mirrored = reusableMirrorBitmap
        if (mirrored == null || mirrored.width != bitmap.width || mirrored.height != bitmap.height) {
            mirrored?.recycle()
            mirrored = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            reusableMirrorBitmap = mirrored
        }
        val matrix = Matrix().apply {
            setScale(-1f, 1f)
            postTranslate(bitmap.width.toFloat(), 0f)
        }
        val canvas = android.graphics.Canvas(mirrored)
        canvas.drawBitmap(bitmap, matrix, null)
        return mirrored
    }

    private fun recycleReusableBitmaps() {
        reusableCaptureBitmap?.recycle()
        reusableCaptureBitmap = null
        reusableMirrorBitmap?.recycle()
        reusableMirrorBitmap = null
    }

    /**
     * Detiene la cámara y libera recursos.
     */
    fun stopCamera() {
        isCameraRunning = false
        try {
            // Cancelar cualquier reintento pendiente antes de soltar el hilo.
            backgroundHandler?.removeCallbacksAndMessages(null)
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            imageReader?.close()
            imageReader = null
            recycleReusableBitmaps()

            if (aperturaEnVuelo) {
                // Hay una apertura pedida y sin responder. El callback llega por
                // [backgroundHandler], y onOpened ya sabe cerrar el dispositivo
                // cuando isCameraRunning es false -- pero solo puede hacerlo si
                // el looper sigue vivo. Matarlo ahora descarta ese callback y
                // deja la camara abierta hasta que muera el proceso, que es
                // justo lo que impide al navegador verla.
                Log.w(TAG, "📸 Apertura en vuelo al detener: el hilo sigue ${ESPERA_APERTURA_EN_VUELO_MS} ms para poder cerrarla")
                backgroundHandler?.postDelayed({ soltarHiloYRegistro() }, ESPERA_APERTURA_EN_VUELO_MS)
            } else {
                soltarHiloYRegistro()
            }

            Log.d(TAG, "🛑 Cámara $activeCameraId detenida")
        } catch (e: Exception) {
            Log.e(TAG, "Error cerrando cámara: ${e.message}")
            runCatching { soltarHiloYRegistro() }
        }
    }

    /**
     * Ultimo paso del cierre: suelta el hilo de fondo y se da de baja del
     * registro de instancias con camara.
     *
     * La baja de [ACTIVAS] se hace AQUI y no al principio de stopCamera porque
     * mientras quede algo que cerrar este helper tiene que seguir siendo
     * alcanzable desde [cerrarTodas]; si se diera de baja antes, un dispositivo
     * abierto a destiempo quedaria fuera del alcance de todos.
     */
    private fun soltarHiloYRegistro() {
        runCatching {
            if (cameraDevice != null) {
                Log.w(TAG, "📸 Cerrando un dispositivo que seguia abierto al soltar el hilo")
                cameraDevice?.close()
                cameraDevice = null
            }
        }
        aperturaEnVuelo = false
        stopBackgroundThread()
        synchronized(ACTIVAS) { ACTIVAS.remove(this) }
    }

    private fun startBackgroundThread() {
        if (backgroundThread == null) {
            backgroundThread = HandlerThread("Camera2Background").apply { start() }
            backgroundHandler = Handler(backgroundThread!!.looper)
        }
    }

    private fun stopBackgroundThread() {
        val hilo = backgroundThread
        hilo?.quitSafely()
        try {
            // join() solo desde fuera: [soltarHiloYRegistro] puede venir de una
            // tarea que corre en este mismo hilo, y unirse a uno mismo es un
            // bloqueo permanente.
            if (hilo != null && Thread.currentThread() !== hilo) hilo.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (e: Exception) {
            Log.e(TAG, "Error deteniendo hilo: ${e.message}")
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        return try {
            val planes = image.planes
            val yBuffer = planes[0].buffer
            val uBuffer = planes[1].buffer
            val vBuffer = planes[2].buffer

            val ySize = yBuffer.remaining()
            val uSize = uBuffer.remaining()
            val vSize = vBuffer.remaining()

            val nv21 = ByteArray(ySize + uSize + vSize)
            yBuffer.get(nv21, 0, ySize)
            vBuffer.get(nv21, ySize, vSize)
            uBuffer.get(nv21, ySize + vSize, uSize)

            val yuvImage = android.graphics.YuvImage(
                nv21, ImageFormat.NV21, image.width, image.height, null
            )
            val out = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 80, out)
            val bytes = out.toByteArray()
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            Log.e(TAG, "Error YUV→Bitmap: ${e.message}")
            null
        }
    }
}