package com.sybi.mosi.updater

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.CountDownTimer
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.sybi.mosi.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Aviso de actualizacion OPCIONAL con tres salidas: actualizar ahora, posponer o programar.
 *
 * Solo llegan aqui las versiones no obligatorias. Una obligatoria se instala sin preguntar
 * (ver [UpdateManager.checkAndAutoUpdateOnStartup]), porque si el operador pudiera rechazarla
 * dejaria de ser obligatoria.
 *
 * A diferencia de [UpdateActivity], aqui SI se puede salir: es una pregunta, no un proceso en
 * marcha. El boton atras equivale a posponer, para que un toque accidental no deje el quiosco
 * atrapado en esta pantalla.
 */
class UpdatePromptActivity : AppCompatActivity() {

    private lateinit var release: MosiRelease
    private var cuentaAtras: CountDownTimer? = null

    companion object {
        private const val TAG = "UpdatePromptActivity"

        /**
         * El aviso aparece al arrancar la app, o sea cuando enciende el quiosco — un momento en
         * el que puede no haber nadie delante. Sin un limite, la pregunta se quedaria tapando la
         * pantalla de inicio y ningun paciente podria usar el equipo. Si nadie responde en este
         * tiempo se asume "posponer", que es la salida que no cambia nada.
         */
        private const val SEGUNDOS_PARA_RESPONDER = 60L

        private const val EXTRA_VERSION_TAG = "extra_version_tag"
        private const val EXTRA_DOWNLOAD_URL = "extra_download_url"
        private const val EXTRA_SHA256 = "extra_sha256"
        private const val EXTRA_UPDATE_ID = "extra_update_id"
        private const val EXTRA_REQUEST_ID = "extra_request_id"
        private const val EXTRA_VERSION_CODE = "extra_version_code"
        private const val EXTRA_SOURCE = "extra_source"

        fun start(context: Context, release: MosiRelease) {
            val intent = Intent(context, UpdatePromptActivity::class.java).apply {
                putExtra(EXTRA_VERSION_TAG, release.tagName)
                putExtra(EXTRA_DOWNLOAD_URL, release.downloadUrl)
                putExtra(EXTRA_SHA256, release.sha256)
                putExtra(EXTRA_UPDATE_ID, release.updateId)
                putExtra(EXTRA_REQUEST_ID, release.requestId)
                putExtra(EXTRA_VERSION_CODE, release.versionCode)
                putExtra(EXTRA_SOURCE, release.source)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            context.startActivity(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_update_prompt)

        release = leerRelease(intent)
        if (release.downloadUrl.isBlank()) {
            Log.w(TAG, "Aviso abierto sin URL de descarga; se cierra")
            finish()
            return
        }

        pintar()

        // Atras = posponer. Nunca dejar al operador encerrado en una pregunta.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = posponer()
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        release = leerRelease(intent)
        pintar()
    }

    private fun leerRelease(intent: Intent) = MosiRelease(
        tagName = intent.getStringExtra(EXTRA_VERSION_TAG).orEmpty(),
        name = intent.getStringExtra(EXTRA_VERSION_TAG).orEmpty(),
        downloadUrl = intent.getStringExtra(EXTRA_DOWNLOAD_URL).orEmpty(),
        updateId = intent.getStringExtra(EXTRA_UPDATE_ID).orEmpty(),
        versionCode = intent.getLongExtra(EXTRA_VERSION_CODE, 0L),
        sha256 = intent.getStringExtra(EXTRA_SHA256).orEmpty(),
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty(),
        source = intent.getStringExtra(EXTRA_SOURCE) ?: "sybiml",
        mandatory = false
    )

    private fun pintar() {
        val instalada = try {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        } catch (e: Exception) {
            ""
        }

        findViewById<TextView>(R.id.tvPromptVersiones).text = buildString {
            if (instalada.isNotBlank()) append("Instalada v$instalada   ·   ")
            append("Disponible ${release.tagName}")
        }

        findViewById<TextView>(R.id.tvPromptDetalle).text =
            "La instalación reinicia la aplicación y tarda unos minutos. " +
                "No la hagas con un paciente en consulta."

        findViewById<Button>(R.id.btnPromptActualizar).setOnClickListener { actualizarAhora() }
        findViewById<Button>(R.id.btnPromptProgramar).setOnClickListener { programar() }
        findViewById<Button>(R.id.btnPromptPosponer).setOnClickListener { posponer() }

        iniciarCuentaAtras()
    }

    private fun iniciarCuentaAtras() {
        val hora = SimpleDateFormat("HH:mm", Locale.getDefault())
            .format(Date(UpdateScheduler.proximaHoraProgramada()))
        val nota = findViewById<TextView>(R.id.tvPromptNota)

        cuentaAtras?.cancel()
        cuentaAtras = object : CountDownTimer(SEGUNDOS_PARA_RESPONDER * 1000L, 1000L) {
            override fun onTick(restanteMs: Long) {
                val s = (restanteMs / 1000L).coerceAtLeast(0L)
                nota.text = "Programar la instala a las $hora. " +
                    "Si no respondes, se pospone en $s s."
            }

            override fun onFinish() {
                Log.i(TAG, "Nadie respondio al aviso: se pospone ${release.tagName}")
                posponer()
            }
        }.start()
    }

    override fun onDestroy() {
        cuentaAtras?.cancel()
        cuentaAtras = null
        super.onDestroy()
    }

    private fun actualizarAhora() {
        UpdateScheduler.limpiar(this)
        UpdateActivity.start(
            context = this,
            downloadUrl = release.downloadUrl,
            versionTag = release.tagName,
            sha256 = release.sha256,
            updateId = release.updateId,
            requestId = release.requestId
        )
        finish()
    }

    private fun programar() {
        val momento = UpdateScheduler.programar(this, release)
        val texto = SimpleDateFormat("EEEE d 'a las' HH:mm", Locale.getDefault()).format(Date(momento))
        Log.i(TAG, "Actualizacion ${release.tagName} programada para $texto")
        finish()
    }

    private fun posponer() {
        UpdateScheduler.posponer(this, release)
        finish()
    }
}
