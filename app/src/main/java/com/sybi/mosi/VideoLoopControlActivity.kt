package com.sybi.mosi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.launch

/**
 * Control remoto de VideoLoop: envío de videos (agregar o reemplazar todos) y
 * control de sonido (volumen y silencio) de la pantalla publicitaria.
 * Usa la IP y la clave guardadas en "Telemedicina" (sección Pantalla de video).
 */
class VideoLoopControlActivity : BaseActivity() {

    private lateinit var tvConnection: TextView
    private lateinit var tvVideos: TextView
    private lateinit var btnSendVideo: Button
    private lateinit var btnRefresh: Button
    private lateinit var pbUpload: ProgressBar
    private lateinit var tvUpload: TextView
    private lateinit var etVideoIp: EditText
    private lateinit var etVideoKey: EditText
    private lateinit var btnFindVideo: Button
    private lateinit var btnVolDownVideo: Button
    private lateinit var btnVolUpVideo: Button
    private lateinit var btnMuteVideo: Button
    private lateinit var txtVolVideo: TextView
    private var lastVideoVolume = 70
    private var secondaryMuted = false

    private var uploading = false
    private var colorReceiver: BroadcastReceiver? = null

    private val pickVideo = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) askMode(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_videoloop_control)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)

        tvConnection = findViewById(R.id.tvConnection)
        tvVideos = findViewById(R.id.tvVideos)
        btnSendVideo = findViewById(R.id.btnSendVideo)
        btnRefresh = findViewById(R.id.btnRefresh)
        pbUpload = findViewById(R.id.pbUpload)
        tvUpload = findViewById(R.id.tvUpload)
        etVideoIp = findViewById(R.id.etVideoIp)
        etVideoKey = findViewById(R.id.etVideoKey)
        btnFindVideo = findViewById(R.id.btnFindVideo)
        btnVolDownVideo = findViewById(R.id.btnVolDownVideo)
        btnVolUpVideo = findViewById(R.id.btnVolUpVideo)
        btnMuteVideo = findViewById(R.id.btnMuteVideo)
        txtVolVideo = findViewById(R.id.txtVolVideo)

        // Cargar valores guardados
        etVideoIp.setText(VideoLoopRemote.getSavedHostPort(this))
        etVideoKey.setText(VideoLoopRemote.getSavedKey(this))

        btnFindVideo.setOnClickListener { buscarVideoLoop() }

        // Aplicar color del tema
        val savedColor = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
            .getString("BackgroundColor", "#0F3E82")!!
        aplicarColorTema(savedColor)

        findViewById<View>(R.id.btnBackVideoLoop).setOnClickListener {
            if (uploading) {
                Toast.makeText(this, "Espere a que termine el envío del video", Toast.LENGTH_SHORT).show()
            } else {
                guardarConexionVideo()
                finish()
            }
        }

        btnSendVideo.setOnClickListener { pickVideo.launch("video/*") }
        btnRefresh.setOnClickListener { refresh() }

        // Volumen y silencio de la pantalla publicitaria (misma preferencia que Ajustes Básicos).
        lastVideoVolume = getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
            .getInt("videoloop_last_volume", 70).coerceIn(0, 100)
        secondaryMuted = lastVideoVolume == 0
        txtVolVideo.text = "$lastVideoVolume%"
        actualizarBotonMute()
        btnVolDownVideo.setOnClickListener { aplicarVolumenVideo(lastVideoVolume - 10) }
        btnVolUpVideo.setOnClickListener { aplicarVolumenVideo(lastVideoVolume + 10) }
        btnMuteVideo.setOnClickListener { toggleMuteVideo() }
    }

    override fun onResume() {
        super.onResume()
        // Sincronizar los campos con los valores guardados (pudieron cambiar por descubrimiento)
        if (::etVideoIp.isInitialized) {
            etVideoIp.setText(VideoLoopRemote.getSavedHostPort(this))
            etVideoKey.setText(VideoLoopRemote.getSavedKey(this))
        }
        refresh()

        colorReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val newColor = intent.getStringExtra("new_color") ?: return
                aplicarColorTema(newColor)
            }
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(colorReceiver!!, IntentFilter("ACTION_UPDATE_THEME"))
    }

    override fun onPause() {
        super.onPause()
        guardarConexionVideo()
        colorReceiver?.let {
            try { LocalBroadcastManager.getInstance(this).unregisterReceiver(it) } catch (_: Exception) {}
        }
        colorReceiver = null
    }

    private fun aplicarColorTema(hex: String) {
        val colorInt = Color.parseColor(hex)
        val colorStateList = android.content.res.ColorStateList.valueOf(colorInt)
        findViewById<View>(R.id.themeAccentBar).setBackgroundColor(colorInt)
        btnFindVideo.backgroundTintList = colorStateList
        btnSendVideo.backgroundTintList = colorStateList
        btnRefresh.backgroundTintList = colorStateList
        btnVolDownVideo.backgroundTintList = colorStateList
        btnVolUpVideo.backgroundTintList = colorStateList
        btnMuteVideo.backgroundTintList = colorStateList
    }

    /** Aplica un volumen a la pantalla: lo guarda, lo refleja y lo manda a VideoLoop. */
    private fun aplicarVolumenVideo(nuevo: Int) {
        val vol = nuevo.coerceIn(0, 100)
        lastVideoVolume = vol
        txtVolVideo.text = "$vol%"
        getSharedPreferences("DevicePrefs", Context.MODE_PRIVATE)
            .edit().putInt("videoloop_last_volume", vol).apply()
        secondaryMuted = vol == 0
        actualizarBotonMute()
        val hostPort = VideoLoopRemote.getSavedHostPort(this)
        if (hostPort.isBlank()) {
            Toast.makeText(this, "Configura primero la IP de la pantalla", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val result = VideoLoopRemote.setVolume(this@VideoLoopControlActivity, vol)
            if (!result.ok) Toast.makeText(this@VideoLoopControlActivity, "No se pudo cambiar el volumen: ${result.error}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Alterna el silencio de la pantalla publicitaria. */
    private fun toggleMuteVideo() {
        val hostPort = VideoLoopRemote.getSavedHostPort(this)
        if (hostPort.isBlank()) {
            Toast.makeText(this, "Configura primero la IP de la pantalla", Toast.LENGTH_SHORT).show()
            return
        }
        val objetivo = !secondaryMuted
        lifecycleScope.launch {
            val ok = VideoLoopRemote.sendMuted(this@VideoLoopControlActivity, objetivo)
            if (ok.ok) {
                secondaryMuted = objetivo
                actualizarBotonMute()
            } else {
                Toast.makeText(this@VideoLoopControlActivity, "No se pudo cambiar el silencio de la pantalla", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun actualizarBotonMute() {
        btnMuteVideo.text = if (secondaryMuted) "🔊  Activar sonido" else "🔇  Silenciar"
    }

    private fun refresh() {
        tvConnection.setTextColor(Color.parseColor("#757575"))
        tvConnection.text = "Conectando con VideoLoop (${VideoLoopRemote.getSavedHostPort(this)})…"
        lifecycleScope.launch { show(VideoLoopRemote.getStatus(this@VideoLoopControlActivity)) }
    }

    /** Muestra el resultado de una orden: el estado de VideoLoop, o el error. */
    private fun show(result: VideoLoopRemote.Result) {
        val ip = VideoLoopRemote.getSavedHostPort(this)
        val status = result.status
        if (!result.ok || status == null) {
            tvConnection.setTextColor(Color.parseColor("#C62828"))
            tvConnection.text = "❌ VideoLoop ($ip): ${result.error ?: "respuesta no válida"}"
            return
        }
        tvConnection.setTextColor(Color.parseColor("#2E7D32"))
        tvConnection.text = "✅ Conectado con VideoLoop ($ip)"

        tvVideos.text = if (status.videos.isEmpty()) {
            "(sin videos)"
        } else {
            status.videos.joinToString("\n") { "• ${it.name}  (${"%.1f".format(it.size / 1_048_576.0)} MB)" }
        }
    }

    private fun askMode(uri: Uri) {
        val options = arrayOf(
            "Agregar a la lista de reproducción",
            "Reemplazar todos (quedará solo este video)",
        )
        AlertDialog.Builder(this)
            .setTitle("¿Cómo enviar el video a VideoLoop?")
            .setItems(options) { _, which ->
                if (which == 0) upload(uri, replace = false) else confirmReplace(uri)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmReplace(uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("Reemplazar todos los videos")
            .setMessage("Se borrarán todos los videos actuales de VideoLoop y quedará solo el nuevo. ¿Continuar?")
            .setPositiveButton("Reemplazar") { _, _ -> upload(uri, replace = true) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun upload(uri: Uri, replace: Boolean) {
        uploading = true
        btnSendVideo.isEnabled = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pbUpload.progress = 0
        pbUpload.visibility = View.VISIBLE
        tvUpload.visibility = View.VISIBLE
        tvUpload.text = "Enviando… 0%"

        lifecycleScope.launch {
            val result = VideoLoopRemote.uploadVideo(this@VideoLoopControlActivity, uri, replace) { percent ->
                pbUpload.progress = percent
                tvUpload.text = "Enviando… $percent%"
            }
            uploading = false
            btnSendVideo.isEnabled = true
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            pbUpload.visibility = View.GONE
            if (result.ok) {
                tvUpload.text = if (replace) "✅ Video enviado. Ahora es el único en VideoLoop." else "✅ Video agregado a la lista de VideoLoop."
                show(result)
            } else {
                tvUpload.text = "❌ No se pudo enviar el video: ${result.error}"
            }
        }
    }

    /** Guarda la IP:puerto y la clave de VideoLoop escritas en pantalla. */
    private fun guardarConexionVideo() {
        val videoIpVal = etVideoIp.text.toString().trim()
        if (videoIpVal.isNotBlank()) {
            VideoLoopRemote.saveHostPort(this, videoIpVal)
            // Que el respaldo no se quede con la IP vieja: si hay que reinstalar,
            // la cabina debe volver apuntando a la pantalla correcta.
            com.sybi.mosi.integration.RespaldoIdentidad.guardar(this)
        }
        VideoLoopRemote.saveKey(this, etVideoKey.text.toString())
    }

    /**
     * Recupera el enlace con VideoLoop y deja su dirección guardada.
     *
     * Es la misma función que el panel dispara en remoto, para que el botón de
     * aquí y el de allá no puedan comportarse distinto. Prueba la dirección
     * guardada antes de buscar: si no se había perdido nada, termina al momento.
     */
    private fun buscarVideoLoop() {
        // Si el técnico acaba de teclear la clave que ve en la pantalla, esa
        // manda sobre la guardada: para eso la escribió.
        val escrita = etVideoKey.text.toString().trim()
        if (escrita.isNotEmpty()) VideoLoopRemote.saveKey(this, escrita)
        if (VideoLoopRemote.getSavedKey(this).isEmpty()) {
            Toast.makeText(this, "Escribe primero la clave que muestra VideoLoop", Toast.LENGTH_SHORT).show()
            return
        }

        btnFindVideo.isEnabled = false
        btnFindVideo.text = "Buscando…"
        lifecycleScope.launch {
            val r = VideoLoopRemote.recuperar(this@VideoLoopControlActivity)
            btnFindVideo.isEnabled = true
            btnFindVideo.text = "🔎  Buscar automáticamente"
            if (r.encontrado) {
                val donde = "${r.host}:${r.puerto}"
                etVideoIp.setText(donde)
                guardarConexionVideo()
                Toast.makeText(this@VideoLoopControlActivity, "✅ VideoLoop en $donde", Toast.LENGTH_SHORT).show()
                refresh()
            } else {
                Toast.makeText(
                    this@VideoLoopControlActivity,
                    "❌ ${r.detalle ?: "No se encontró VideoLoop"}. Verifica que esté encendido, en la misma red y con la misma clave.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}