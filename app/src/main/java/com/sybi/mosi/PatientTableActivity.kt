package com.sybi.mosi

import android.Manifest
import android.app.DatePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.sybi.mosi.database.AppDatabase
import com.sybi.mosi.database.Paciente
import com.sybi.mosi.helpers.Camera2Helper
import com.sybi.mosi.helpers.FaceBiometricsHelper
import com.sybi.mosi.helpers.MediaPipeFaceHelper
import com.sybi.mosi.repository.PacienteRemoteRepository
import com.sybi.mosi.repository.PacienteSyncHelper
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import android.text.Editable
import android.text.TextWatcher
import android.view.TextureView

class PatientTableActivity : BaseActivity() {

    companion object {
        private const val TAG = "PatientTableActivity"
        private const val CAMERA_PERMISSION_CODE_DIALOG = 300
    }

    private lateinit var patientsContainer: LinearLayout
    private lateinit var btnAddPatient: Button
    private lateinit var btnEditPatient: Button
    private lateinit var btnSyncSelected: Button
    private lateinit var btnDeleteSelected: Button
    private lateinit var topBar: View
    private lateinit var etSearchPatient: EditText

    private val allPatientsList = mutableListOf<Paciente>()
    private val patientsList = mutableListOf<Paciente>()
    private val seleccionados = mutableSetOf<Long>()
    private var currentColor: String = "#0F3E82"

    private var icCardReceiver: BroadcastReceiver? = null
    private var etEditTarjetaIc: EditText? = null

    private var idPacienteEditando: Long = 0L
    private var imgEditPreview: com.google.android.material.imageview.ShapeableImageView? = null
    private var nuevaFotoBase64: String? = null

    // ✅ NUEVO: Fecha de nacimiento
    private val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
    private var fechaNacimientoSeleccionada: Calendar? = null
    private var etEditFechaNacimiento: EditText? = null

    // ✅ Cámara Camera2
    private var camera2Helper: Camera2Helper? = null
    private var capturedBitmap: Bitmap? = null
    private var dialogPreviewView: TextureView? = null
    private var dialogImgPreview: ImageView? = null
    private var dialogTvStatus: TextView? = null
    private var dialogBtnCaptureOrRetake: Button? = null
    private var dialogBtnConfirmPhoto: Button? = null
    private var containerEditData: View? = null
    private var containerCamera: View? = null
    private var currentDialog: android.app.Dialog? = null
    private var isCameraActive = false

    private val CELL_WIDTH_DP = 120

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_patient_table)

        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)

        patientsContainer = findViewById(R.id.patientsContainer)
        btnAddPatient = findViewById(R.id.btnAddPatient)
        btnEditPatient = findViewById(R.id.btnEditPatient)
        btnSyncSelected = findViewById(R.id.btnSyncSelected)
        btnDeleteSelected = findViewById(R.id.btnDeleteSelected)
        topBar = findViewById(R.id.topBar)
        etSearchPatient = findViewById(R.id.etSearchPatient)

        etSearchPatient.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                filterPatients(s?.toString() ?: "")
            }
        })

        findViewById<View>(R.id.btnBackTable).setOnClickListener { finish() }

        btnAddPatient.setOnClickListener {
            startActivity(Intent(this, RegisterActivity::class.java))
        }

        btnEditPatient.setOnClickListener {
            if (seleccionados.size == 1) {
                mostrarDialogoEdicion(seleccionados.first())
            }
        }

        btnSyncSelected.setOnClickListener { sincronizarSeleccionados() }
        btnDeleteSelected.setOnClickListener { confirmarEliminarSeleccionados() }

        val prefs = getSharedPreferences("AppPrefs", Context.MODE_PRIVATE)
        val savedColor = prefs.getString("BackgroundColor", "#0F3E82") ?: "#0F3E82"
        currentColor = savedColor
        applyColorTheme(savedColor)

        val colorReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val newColor = intent.getStringExtra("new_color")
                if (newColor != null) {
                    currentColor = newColor
                    applyColorTheme(newColor)
                }
            }
        }
        LocalBroadcastManager.getInstance(this)
            .registerReceiver(colorReceiver, IntentFilter("ACTION_UPDATE_THEME"))

        icCardReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "DEVICE_DATA_RECEIVED" &&
                    intent.getStringExtra("type") == "IC_CARD"
                ) {
                    val cardNumber = intent.getStringExtra("card_number") ?: return
                    etEditTarjetaIc?.setText(cardNumber)
                    Toast.makeText(
                        this@PatientTableActivity,
                        "Tarjeta IC leída: $cardNumber",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(
            icCardReceiver!!,
            IntentFilter("DEVICE_DATA_RECEIVED")
        )

        actualizarBotones()
        loadPatients()
    }

    private fun applyColorTheme(colorHex: String) {
        val color = Color.parseColor(colorHex)
        topBar.setBackgroundColor(color)
        btnAddPatient.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        btnEditPatient.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        btnSyncSelected.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        btnDeleteSelected.backgroundTintList =
            android.content.res.ColorStateList.valueOf(Color.parseColor("#E53935"))
        findViewById<View>(android.R.id.content).setBackgroundColor(Color.parseColor("#F5F5F5"))
    }

    private fun loadPatients() {
        val database = AppDatabase.getInstance(this)
        val pacienteDao = database.pacienteDao()

        Thread {
            runBlocking {
                val loaded = pacienteDao.obtenerTodosLosPacientes()
                allPatientsList.clear()
                allPatientsList.addAll(loaded)
                Log.d(TAG, "📋 Pacientes cargados: ${allPatientsList.size}")

                runOnUiThread {
                    filterPatients(etSearchPatient.text.toString())
                }
            }
        }.start()
    }

    private fun filterPatients(query: String) {
        patientsList.clear()
        val trimmed = query.trim().lowercase(Locale.getDefault())
        if (trimmed.isEmpty()) {
            patientsList.addAll(allPatientsList)
        } else {
            for (p in allPatientsList) {
                val fullName = "${p.nombre} ${p.apellido_paterno} ${p.apellido_materno}".lowercase(Locale.getDefault())
                val curp = p.curp.lowercase(Locale.getDefault())
                val telefono = p.telefono.lowercase(Locale.getDefault())
                val folio = p.folio.lowercase(Locale.getDefault())
                val tarjeta = p.tarjetaIc.lowercase(Locale.getDefault())
                val correo = p.correo.lowercase(Locale.getDefault())
                val idLocalStr = p.id_local.toString()
                val idWebStr = p.id_usuario_web?.toString() ?: ""

                if (fullName.contains(trimmed) ||
                    curp.contains(trimmed) ||
                    telefono.contains(trimmed) ||
                    folio.contains(trimmed) ||
                    tarjeta.contains(trimmed) ||
                    correo.contains(trimmed) ||
                    idLocalStr.contains(trimmed) ||
                    idWebStr.contains(trimmed)) {
                    patientsList.add(p)
                }
            }
        }

        val idsExistentes = patientsList.map { it.id_local }.toSet()
        seleccionados.retainAll(idsExistentes)
        renderTable()
        actualizarBotones()
    }

    private fun renderTable() {
        patientsContainer.removeAllViews()

        if (patientsList.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No hay pacientes registrados"
                textSize = 14f
                setTextColor(Color.parseColor("#757575"))
                setPadding(24, 24, 24, 24)
            }
            patientsContainer.addView(empty)
            return
        }

        for (paciente in patientsList) {
            patientsContainer.addView(createPatientRow(paciente))
        }
    }

    private fun createPatientRow(paciente: Paciente): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            minimumHeight = dpToPx(48)
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(8, 4, 8, 4)
            setBackgroundColor(
                if (patientsList.indexOf(paciente) % 2 == 0) Color.WHITE
                else Color.parseColor("#F5F5F5")
            )
        }

        val check = CheckBox(this).apply {
            isClickable = false
            isFocusable = false
            buttonTintList =
                android.content.res.ColorStateList.valueOf(Color.parseColor(currentColor))
            layoutParams = LinearLayout.LayoutParams(
                dpToPx(40), LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isChecked = seleccionados.contains(paciente.id_local)
        }
        row.addView(check)

        row.addView(cell(paciente.id_local.toString()))
        row.addView(cell(paciente.id_usuario_web?.toString() ?: "—"))
        row.addView(cell(paciente.folio.ifEmpty { "—" }))
        row.addView(cell(paciente.nombre))
        row.addView(cell(paciente.apellido_paterno))
        row.addView(cell(paciente.apellido_materno))
        row.addView(cell(paciente.fecha_nacimiento))
        row.addView(cell(paciente.genero))
        row.addView(cell(paciente.curp.ifEmpty { "—" }))
        row.addView(cell(paciente.telefono))
        row.addView(cell(paciente.correo.ifEmpty { "—" }))
        row.addView(cell(paciente.tarjetaIc.ifEmpty { "—" }))
        row.addView(cell(paciente.direccion.ifEmpty { "—" }))
        row.addView(cell(paciente.fecha_registro.ifEmpty { "—" }))
        row.addView(cell(paciente.fecha_registro_global.ifEmpty { "—" }))

        row.setOnClickListener {
            toggleSeleccion(paciente.id_local)
            check.isChecked = seleccionados.contains(paciente.id_local)
        }

        return row
    }

    private fun toggleSeleccion(idLocal: Long) {
        if (seleccionados.contains(idLocal)) seleccionados.remove(idLocal)
        else seleccionados.add(idLocal)
        actualizarBotones()
    }

    private fun actualizarBotones() {
        val count = seleccionados.size
        btnAddPatient.isEnabled = count == 0
        btnEditPatient.isEnabled = count == 1
        btnSyncSelected.isEnabled = count > 0
        btnDeleteSelected.isEnabled = count > 0

        val alphaDisabled = 0.5f
        btnAddPatient.alpha = if (btnAddPatient.isEnabled) 1.0f else alphaDisabled
        btnEditPatient.alpha = if (btnEditPatient.isEnabled) 1.0f else alphaDisabled
        btnSyncSelected.alpha = if (btnSyncSelected.isEnabled) 1.0f else alphaDisabled
        btnDeleteSelected.alpha = if (btnDeleteSelected.isEnabled) 1.0f else alphaDisabled
    }

    private fun cell(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.parseColor("#333333"))
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                dpToPx(CELL_WIDTH_DP),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(8, 8, 8, 8)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    private fun dpToPx(dp: Int): Int {
        return android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun sincronizarSeleccionados() {
        if (seleccionados.isEmpty()) return
        Toast.makeText(this, "🔄 Sincronizando pacientes...", Toast.LENGTH_SHORT).show()

        Thread {
            runBlocking {
                val db = AppDatabase.getInstance(this@PatientTableActivity)
                val repo = PacienteRemoteRepository(this@PatientTableActivity)
                var exitos = 0

                for (id in seleccionados) {
                    try {
                        val p = db.pacienteDao().obtenerPacientePorIdLocal(id)
                        if (p != null) {
                            val ok = PacienteSyncHelper.sincronizarPaciente(
                                paciente = p,
                                pacienteDao = db.pacienteDao(),
                                resultadoDao = db.resultadoDao(),
                                repo = repo,
                                forzarSobrescribirAPI = true
                            )
                            if (ok) exitos++
                        }
                    } catch (e: Exception) {
                        // Un paciente con error no debe cancelar la sincronización del resto.
                        Log.e(TAG, "❌ Error sincronizando paciente $id: ${e.message}", e)
                    }
                }

                runOnUiThread {
                    Toast.makeText(
                        this@PatientTableActivity,
                        "✅ Sincronizados $exitos de ${seleccionados.size}",
                        Toast.LENGTH_LONG
                    ).show()
                    loadPatients()
                }
            }
        }.start()
    }

    private fun confirmarEliminarSeleccionados() {
        if (seleccionados.isEmpty()) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Confirmar eliminación")
            .setMessage(
                "¿Eliminar los ${seleccionados.size} pacientes seleccionados?\n\n" +
                        "También se eliminará su historial de mediciones (y sus archivos de ECG). " +
                        "Si quedaron registros duplicados de la misma persona (mismo teléfono, " +
                        "tarjeta IC o CURP), también se eliminarán — para evitar que al buscar " +
                        "otra vez por esos datos reaparezca una copia vieja.\n\n" +
                        "Esta acción no se puede deshacer."
            )
            .setPositiveButton("Eliminar") { _, _ -> eliminarSeleccionados() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /**
     * Elimina completamente a un paciente: sus mediciones (tabla "resultados",
     * que tiene su propio almacenamiento y NO se borra en cascada con Room),
     * los archivos de ECG que esas mediciones referencian en disco, y por
     * último la fila del paciente.
     */
    private suspend fun eliminarPacienteYSusDatos(
        pacienteDao: com.sybi.mosi.database.PacienteDao,
        resultadoDao: com.sybi.mosi.database.ResultadoDao,
        idLocal: Long
    ) {
        val resultados = resultadoDao.obtenerResultadosPorIdLocal(idLocal)
        for (r in resultados) {
            if (r.ruta_ecg.isNotEmpty()) {
                try { File(r.ruta_ecg).delete() } catch (_: Exception) {}
            }
        }
        resultadoDao.eliminarResultadosPorIdLocal(idLocal)
        pacienteDao.eliminarPaciente(idLocal)
    }

    private fun eliminarSeleccionados() {
        Thread {
            runBlocking {
                val db = AppDatabase.getInstance(this@PatientTableActivity)
                val pacienteDao = db.pacienteDao()
                val resultadoDao = db.resultadoDao()
                try {
                    val count = seleccionados.size
                    var duplicadosEliminados = 0

                    for (id in seleccionados) {
                        // Antes de borrar, localizar y borrar también cualquier fila
                        // duplicada de la misma persona (mismo teléfono/tarjetaIc/CURP).
                        // Son casi siempre restos de un bug ya corregido en el que la app
                        // insertaba un registro nuevo en vez de sobrescribir el existente;
                        // dejarlos vivos hace que, tras "eliminar" a alguien, una búsqueda
                        // por esos mismos datos vuelva a encontrar la copia vieja.
                        val p = pacienteDao.obtenerPacientePorIdLocal(id)
                        if (p != null) {
                            val duplicados = pacienteDao.obtenerDuplicadosDe(
                                idLocalExcluir = id,
                                telefono = p.telefono,
                                tarjetaIc = p.tarjetaIc,
                                curp = p.curp
                            )
                            for (dup in duplicados) {
                                // No borrar dos veces algo que ya está en la selección.
                                if (dup.id_local !in seleccionados) {
                                    eliminarPacienteYSusDatos(pacienteDao, resultadoDao, dup.id_local)
                                    duplicadosEliminados++
                                }
                            }
                        }
                        eliminarPacienteYSusDatos(pacienteDao, resultadoDao, id)
                    }

                    runOnUiThread {
                        val mensajeDup = if (duplicadosEliminados > 0) {
                            " (+ $duplicadosEliminados duplicado(s) de la misma persona)"
                        } else ""
                        Toast.makeText(
                            this@PatientTableActivity,
                            "✅ $count paciente(s) eliminado(s)$mensajeDup",
                            Toast.LENGTH_LONG
                        ).show()
                        seleccionados.clear()
                        loadPatients()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(
                            this@PatientTableActivity,
                            "❌ Error: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }.start()
    }

    private fun mostrarDialogoEdicion(idLocal: Long) {
        val db = AppDatabase.getInstance(this)
        Thread {
            val p = runBlocking { db.pacienteDao().obtenerPacientePorIdLocal(idLocal) }
            if (p == null) return@Thread

            runOnUiThread {
                val dialog = android.app.Dialog(this@PatientTableActivity)
                dialog.setContentView(R.layout.dialog_edit_patient)
                dialog.window?.setLayout(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setupDialogKeyboardBehavior(dialog)
                currentDialog = dialog

                idPacienteEditando = idLocal
                nuevaFotoBase64 = p.foto

                containerEditData = dialog.findViewById(R.id.containerEditData)
                containerCamera = dialog.findViewById(R.id.containerCamera)

                containerEditData?.isFocusableInTouchMode = true
                containerEditData?.requestFocus()

                imgEditPreview = dialog.findViewById(R.id.imgEditProfile)
                val btnChange = dialog.findViewById<ImageView>(R.id.btnChangePhoto)
                val etNombre = dialog.findViewById<EditText>(R.id.etEditNombre)
                val etApPaterno = dialog.findViewById<EditText>(R.id.etEditApPaterno)
                val etApMaterno = dialog.findViewById<EditText>(R.id.etEditApMaterno)
                val etTel = dialog.findViewById<EditText>(R.id.etEditTelefono)
                val etCor = dialog.findViewById<EditText>(R.id.etEditCorreo)
                val etCurp = dialog.findViewById<EditText>(R.id.etEditCurp)
                etEditTarjetaIc = dialog.findViewById(R.id.etEditTarjetaIc)
                val etDir = dialog.findViewById<EditText>(R.id.etEditDireccion)

                // ✅ NUEVO: campo de fecha de nacimiento
                etEditFechaNacimiento = dialog.findViewById(R.id.etEditFechaNacimiento)
                etEditFechaNacimiento?.setOnClickListener { mostrarDatePicker() }

                val btnSave = dialog.findViewById<Button>(R.id.btnSaveEdit)
                val btnCancel = dialog.findViewById<Button>(R.id.btnCancelEdit)

                // Cámara (TextureView)
                dialogPreviewView = dialog.findViewById(R.id.dialogPreviewView)
                dialogImgPreview = dialog.findViewById(R.id.dialogImgPhotoPreview)
                dialogTvStatus = dialog.findViewById(R.id.tvCameraStatus)
                dialogBtnCaptureOrRetake = dialog.findViewById(R.id.btnCaptureOrRetake)
                dialogBtnConfirmPhoto = dialog.findViewById(R.id.btnConfirmPhoto)
                val btnCancelCamera = dialog.findViewById<Button>(R.id.btnCancelCamera)

                etNombre.setText(p.nombre)
                etApPaterno.setText(p.apellido_paterno)
                etApMaterno.setText(p.apellido_materno)
                etTel.setText(p.telefono)
                etCor.setText(p.correo)
                etCurp.setText(p.curp)
                etEditTarjetaIc?.setText(p.tarjetaIc)
                etDir.setText(p.direccion)

                // ✅ NUEVO: precargar fecha de nacimiento
                p.fecha_nacimiento?.let { fecha ->
                    try {
                        val cal = Calendar.getInstance()
                        cal.time = dateFormat.parse(fecha)!!
                        fechaNacimientoSeleccionada = cal
                        etEditFechaNacimiento?.setText(fecha)
                        Log.d(
                            TAG,
                            "Fecha nacimiento precargada: $fecha (edad: ${calcularEdad(cal.time)})"
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Error parseando fecha '$fecha': ${e.message}")
                    }
                }

                val editTexts = listOf(
                    etNombre, etApPaterno, etApMaterno, etTel,
                    etCor, etCurp, etEditTarjetaIc!!, etDir
                )
                editTexts.forEach { it.clearFocus() }

                if (p.foto != null) {
                    try {
                        val bytes = android.util.Base64.decode(
                            p.foto, android.util.Base64.DEFAULT
                        )
                        val bmp = android.graphics.BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size
                        )
                        imgEditPreview?.setImageBitmap(bmp)
                    } catch (e: Exception) {
                        imgEditPreview?.setImageResource(R.drawable.ic_launcher_background)
                    }
                }
                imgEditPreview?.strokeColor =
                    android.content.res.ColorStateList.valueOf(Color.parseColor(currentColor))
                btnChange.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(Color.parseColor(currentColor))
                btnSave.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(Color.parseColor(currentColor))

                btnCancel.setOnClickListener { dialog.dismiss() }
                btnChange.setOnClickListener { mostrarCamaraEnDialogo() }
                btnCancelCamera.setOnClickListener { ocultarCamaraEnDialogo() }

                dialogBtnCaptureOrRetake?.setOnClickListener {
                    if (capturedBitmap == null) {
                        takePhotoInDialog()
                    } else {
                        retakePhotoInDialog()
                    }
                }

                dialogBtnConfirmPhoto?.setOnClickListener {
                    capturedBitmap?.let { bmp ->
                        imgEditPreview?.setImageBitmap(bmp)
                        val stream = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 85, stream)
                        nuevaFotoBase64 = android.util.Base64.encodeToString(
                            stream.toByteArray(),
                            android.util.Base64.DEFAULT
                        )
                    }
                    ocultarCamaraEnDialogo()
                }

                // ✅ VALIDACIÓN + GUARDADO CON FECHA DE NACIMIENTO
                btnSave.setOnClickListener {
                    val fechaTexto = etEditFechaNacimiento?.text.toString().trim()

                    if (fechaTexto.isEmpty()) {
                        etEditFechaNacimiento?.error = "Selecciona la fecha de nacimiento"
                        Toast.makeText(
                            this@PatientTableActivity,
                            "⚠️ Debes seleccionar la fecha de nacimiento",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }

                    val fechaParseada = try {
                        dateFormat.parse(fechaTexto)
                    } catch (e: Exception) {
                        null
                    }

                    if (fechaParseada == null) {
                        etEditFechaNacimiento?.error = "Formato inválido. Usa DD/MM/AAAA"
                        return@setOnClickListener
                    }

                    val edad = calcularEdad(fechaParseada)
                    if (edad < 0 || edad > 120) {
                        etEditFechaNacimiento?.error = "Fecha de nacimiento inválida"
                        Toast.makeText(
                            this@PatientTableActivity,
                            "⚠️ Fecha de nacimiento inválida",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnClickListener
                    }

                    androidx.appcompat.app.AlertDialog.Builder(this@PatientTableActivity)
                        .setTitle("Aviso importante")
                        .setMessage("Los cambios se guardarán localmente en el dispositivo. Recuerde que debe ponerse en contacto con el equipo de soporte para corregir esos datos en el sistema.")
                        .setPositiveButton("Aceptar") { _, _ ->
                            val updated = p.copy(
                                nombre = etNombre.text.toString().trim().uppercase(),
                                apellido_paterno = etApPaterno.text.toString().trim().uppercase(),
                                apellido_materno = etApMaterno.text.toString().trim().uppercase(),
                                telefono = etTel.text.toString().trim(),
                                correo = etCor.text.toString().trim().lowercase(),
                                curp = etCurp.text.toString().trim().uppercase(),
                                tarjetaIc = etEditTarjetaIc?.text.toString().trim()
                                    .ifBlank { p.tarjetaIc },
                                direccion = etDir.text.toString().trim().uppercase(),
                                fecha_nacimiento = fechaTexto,
                                foto = nuevaFotoBase64
                            )

                            Log.d(TAG, "💾 Guardando paciente: fecha_nacimiento=$fechaTexto, edad=$edad")

                            Thread {
                                runBlocking { db.pacienteDao().actualizarPaciente(updated) }
                                runOnUiThread {
                                    Toast.makeText(
                                        this@PatientTableActivity,
                                        "✅ Paciente actualizado (edad: $edad años)",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    dialog.dismiss()
                                    loadPatients()
                                }
                            }.start()
                        }
                        .setNegativeButton("Cancelar", null)
                        .show()
                }

                dialog.setOnDismissListener {
                    camera2Helper?.stopCamera()
                    camera2Helper = null
                    capturedBitmap?.recycle()
                    capturedBitmap = null
                    isCameraActive = false
                    currentDialog = null
                    etEditTarjetaIc = null
                    etEditFechaNacimiento = null
                    fechaNacimientoSeleccionada = null
                }

                dialog.show()
            }
        }.start()
    }

    // ==========================================
    // FECHA DE NACIMIENTO
    // ==========================================
    private fun mostrarDatePicker() {
        val calendario = fechaNacimientoSeleccionada ?: Calendar.getInstance()

        // Si no hay fecha previa, partir de hace 30 años
        if (fechaNacimientoSeleccionada == null) {
            calendario.add(Calendar.YEAR, -30)
        }

        val datePicker = DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val seleccionada = Calendar.getInstance().apply {
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month)
                    set(Calendar.DAY_OF_MONTH, dayOfMonth)
                }
                fechaNacimientoSeleccionada = seleccionada
                etEditFechaNacimiento?.setText(dateFormat.format(seleccionada.time))
                etEditFechaNacimiento?.error = null

                val edad = calcularEdad(seleccionada.time)
                Log.d(
                    TAG,
                    "📅 Fecha seleccionada: ${dateFormat.format(seleccionada.time)} (edad: $edad)"
                )
            },
            calendario.get(Calendar.YEAR),
            calendario.get(Calendar.MONTH),
            calendario.get(Calendar.DAY_OF_MONTH)
        )

        // Restringir rango de fechas
        val hoy = Calendar.getInstance()
        datePicker.datePicker.maxDate = hoy.timeInMillis

        val hace120 = Calendar.getInstance().apply { add(Calendar.YEAR, -120) }
        datePicker.datePicker.minDate = hace120.timeInMillis

        datePicker.show()
    }

    private fun calcularEdad(fechaNacimiento: Date): Int {
        val hoy = Calendar.getInstance()
        val nacimiento = Calendar.getInstance().apply { time = fechaNacimiento }

        var edad = hoy.get(Calendar.YEAR) - nacimiento.get(Calendar.YEAR)

        if (hoy.get(Calendar.DAY_OF_YEAR) < nacimiento.get(Calendar.DAY_OF_YEAR)) {
            edad--
        }
        return edad
    }

    // ==========================================
    // MÉTODOS DE CÁMARA EN EL DIÁLOGO (Camera2)
    // ==========================================
    private fun mostrarCamaraEnDialogo() {
        hideKeyboardAndClearFocus()
        containerEditData?.visibility = View.GONE
        containerCamera?.visibility = View.VISIBLE

        capturedBitmap?.recycle()
        capturedBitmap = null
        dialogImgPreview?.visibility = View.GONE
        dialogPreviewView?.visibility = View.VISIBLE
        dialogBtnCaptureOrRetake?.text = "📸 Tomar Foto"
        dialogBtnConfirmPhoto?.visibility = View.GONE
        dialogTvStatus?.text = "Coloque su rostro frente a la cámara"
        dialogTvStatus?.setTextColor(Color.parseColor("#FF9800"))

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_PERMISSION_CODE_DIALOG
            )
            return
        }

        startCameraInDialog()
    }

    private fun startCameraInDialog() {
        val textureView = dialogPreviewView ?: run {
            Log.e(TAG, "dialogPreviewView es null")
            return
        }

        // ✅ Inicializar solo cuando se va a usar
        try {
            FaceBiometricsHelper.init(this)
        } catch (e: Throwable) {
            Log.e(TAG, "No se pudo inicializar MediaPipe/FaceNet: ${e.message}", e)
            // Continuar sin validación facial — solo guardar la foto
        }

        camera2Helper?.stopCamera()
        textureView.scaleX = -1f
        camera2Helper = Camera2Helper(this, textureView).also { it.startCamera() }
        isCameraActive = true
    }

    private fun takePhotoInDialog() {
        val bitmap = camera2Helper?.takePhoto() ?: run {
            Toast.makeText(this, "No se pudo capturar la foto", Toast.LENGTH_SHORT).show()
            return
        }

        val mirrored = mirrorBitmap(bitmap)

        Thread {
            try {
                val mpResult = try {
                    MediaPipeFaceHelper.detect(mirrored)
                } catch (e: Throwable) {
                    Log.e(TAG, "MediaPipe no disponible: ${e.message}")
                    null
                }
                val hasFace = mpResult != null && mpResult.faceLandmarks().isNotEmpty()

                runOnUiThread {
                    capturedBitmap = mirrored
                    dialogPreviewView?.visibility = View.GONE
                    dialogImgPreview?.visibility = View.VISIBLE
                    dialogImgPreview?.setImageBitmap(mirrored)
                    dialogBtnCaptureOrRetake?.text = "🔄 Reintentar"
                    dialogBtnConfirmPhoto?.visibility = View.VISIBLE

                    if (!hasFace || mpResult == null) {
                        dialogTvStatus?.text =
                            "Advertencia: No se detectó rostro. Puede guardar igual."
                        dialogTvStatus?.setTextColor(Color.parseColor("#FF9800"))
                    } else {
                        val biometrics = FaceBiometricsHelper.processFace(mirrored, mpResult)
                        if (biometrics != null) {
                            dialogTvStatus?.text = "Rostro verificado. ¿Usar esta foto?"
                            dialogTvStatus?.setTextColor(Color.parseColor("#4CAF50"))
                        } else {
                            dialogTvStatus?.text =
                                "Advertencia: rostro no óptimo. Puede guardar igual."
                            dialogTvStatus?.setTextColor(Color.parseColor("#FF9800"))
                        }
                    }

                    camera2Helper?.stopCamera()
                    camera2Helper = null
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error procesando rostro: ${e.message}", e)
                runOnUiThread {
                    capturedBitmap = mirrored
                    dialogPreviewView?.visibility = View.GONE
                    dialogImgPreview?.visibility = View.VISIBLE
                    dialogImgPreview?.setImageBitmap(mirrored)
                    dialogBtnCaptureOrRetake?.text = "🔄 Reintentar"
                    dialogBtnConfirmPhoto?.visibility = View.VISIBLE
                    dialogTvStatus?.text = "Error al procesar. Puede guardar la foto igual."
                    dialogTvStatus?.setTextColor(Color.parseColor("#F44336"))
                    camera2Helper?.stopCamera()
                    camera2Helper = null
                }
            }
        }.start()
    }

    private fun retakePhotoInDialog() {
        capturedBitmap?.recycle()
        capturedBitmap = null
        dialogImgPreview?.visibility = View.GONE
        dialogPreviewView?.visibility = View.VISIBLE
        dialogBtnCaptureOrRetake?.text = "📸 Tomar Foto"
        dialogBtnConfirmPhoto?.visibility = View.GONE
        dialogTvStatus?.text = "Coloque su rostro frente a la cámara"
        dialogTvStatus?.setTextColor(Color.parseColor("#FF9800"))

        startCameraInDialog()
    }

    private fun ocultarCamaraEnDialogo() {
        camera2Helper?.stopCamera()
        camera2Helper = null
        isCameraActive = false

        containerCamera?.visibility = View.GONE
        containerEditData?.visibility = View.VISIBLE
        dialogPreviewView?.visibility = View.VISIBLE
        dialogImgPreview?.visibility = View.GONE
    }

    // ==========================================
    // UTILIDADES DE IMAGEN
    // ==========================================
    private fun rotateBitmap(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0) return bitmap
        val matrix = Matrix()
        matrix.postRotate(rotationDegrees.toFloat())
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun mirrorBitmap(bitmap: Bitmap): Bitmap {
        val matrix = Matrix().apply { preScale(-1.0f, 1.0f) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun resizeBitmap(bitmap: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap {
        val originalWidth = bitmap.width
        val originalHeight = bitmap.height
        val scale = minOf(
            targetWidth.toFloat() / originalWidth,
            targetHeight.toFloat() / originalHeight
        )
        val newWidth = (originalWidth * scale).toInt()
        val newHeight = (originalHeight * scale).toInt()
        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
    }

    // ==========================================
    // PERMISOS DE CÁMARA
    // ==========================================
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_CODE_DIALOG) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            ) {
                startCameraInDialog()
            } else {
                Toast.makeText(this, "Se requiere permiso de cámara", Toast.LENGTH_LONG).show()
                ocultarCamaraEnDialogo()
            }
        }
    }

    // ==========================================
    // LIBERAR CÁMARA
    // ==========================================
    override fun onDestroy() {
        super.onDestroy()
        icCardReceiver?.let {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(it)
        }
        camera2Helper?.stopCamera()
        camera2Helper = null
        capturedBitmap?.recycle()
        capturedBitmap = null
    }
}
