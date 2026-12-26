package it.granvolpe.nativecameraspike

import android.app.AlertDialog
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.Matrix
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Debug
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var previewFrame: FrameLayout
    private lateinit var motionOverlay: MotionOverlayView
    private lateinit var panel: TextView
    private lateinit var operatorStatus: TextView
    private lateinit var photoProfileQuick: Button
    private lateinit var overlayQuick: Button
    private lateinit var image: ImageView
    private lateinit var resolution: Spinner
    private lateinit var mode: Spinner
    private lateinit var fps: Spinner
    private lateinit var offset: Spinner
    private lateinit var duration: Spinner
    private lateinit var bufferType: Spinner
    private lateinit var memory: EditText
    private lateinit var roi: EditText
    private lateinit var motionControls: LinearLayout
    private lateinit var photoOffsets: EditText
    private lateinit var photoProfile: Spinner
    private lateinit var storageLimit: EditText
    private lateinit var hardwarePanel: TextView
    private lateinit var diagnosticsToggle: CheckBox
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val jpegExecutor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, java.util.concurrent.PriorityBlockingQueue(), ThreadPoolExecutor.AbortPolicy())
    private val photoScheduler = ScheduledThreadPoolExecutor(1)
    private val eventIoExecutor = Executors.newSingleThreadExecutor()
    private val eventSavePending = AtomicBoolean(false)
    private val eventSaveDirty = AtomicBoolean(false)
    private val photoSlots = BoundedRequestGate(30)
    private val jpegTaskSlots = BoundedRequestGate(JpegQueuePolicy.CAPACITY)
    private val accessoryJpegSlots = BoundedRequestGate(JpegQueuePolicy.ACCESSORY_LIMIT)
    private val detector = MotionDetector()
    private val motionDiagnosticsByTimestamp = ConcurrentHashMap<Long, MotionFrameDiagnostic>()
    private val motionDiagnosticTimestampOrder = ConcurrentLinkedQueue<Long>()
    private val motionAnalysisNs = ArrayDeque<Long>()
    private val eventLock = Any()
    private val events = ArrayList<StoredMotionEvent>()
    private val eventSequence = AtomicLong()
    private val candidateEvents = AtomicLong(); private val confirmedEvents = AtomicLong(); private val ambiguousEvents = AtomicLong()
    private val uncertainEvents = AtomicLong(); private val singleEvents = AtomicLong()
    private val imageRequests = AtomicLong(); private val imagesObtained = AtomicLong(); private val missingImages = AtomicLong()
    private val maxJpegDepth = AtomicInteger()
    private val jpegRejectedCenter = AtomicLong(); private val jpegRejectedAccessory = AtomicLong()
    private val centerPhotoFailed = AtomicLong(); private val accessoryPhotoFailed = AtomicLong(); private val jpegReusedCount = AtomicLong()
    private val jpegWaitTotalNs = AtomicLong(); private val jpegWaitMaxNs = AtomicLong(); private val jpegWaitSamples = AtomicLong()
    private val protectedFrameRefs = HashMap<Long, Pair<Int, Int>>()
    private val protectedFrameBytes = AtomicLong()
    private val droppedMotionRegions = AtomicLong()
    private var startSensorTimestampNs = 0L
    private var latestMotionResult: MotionFrameResult? = null
    private var lastMotionOverlayUpdateNs = 0L
    private var lastDetailRenderNs = 0L
    private var lastMotionStatsUpdateNs = 0L
    private var detailedDiagnostics = true
    private var autoDetecting = false
    @Volatile private var stopping = false
    @Volatile private var cachedMotionStats: Percentiles? = null
    @Volatile private var activePhotoOffsets = listOf(-300,-150,0,150,300)
    @Volatile private var activeStorageLimitMiB = 512L
    private var lineAxis = MotionLineAxis.VERTICAL
    private var lineDirection = MotionDirection.BOTH
    private var linePosition = .5f
    private val encodedPhotos = ConcurrentHashMap<Long, StoredEncoding>()
    private data class StoredEncoding(val file: File, val jpegNs: Long)
    private data class StoredPhoto(
        val offsetMs: Int, val requestedTimestampNs: Long, val frameId: Long, val frameTimestampNs: Long,
        val effectiveOffsetMs: Double, val errorMs: Double, val jpegNs: Long, val file: File, val reused: Boolean = false,
        val diagnostic: MotionFrameDiagnostic? = null
    )
    private data class StoredPhotoRequest(
        val offsetMs: Int, val requestedTimestampNs: Long, var selectedTimestampNs: Long? = null,
        var frameId: Long? = null, var effectiveOffsetMs: Double? = null, var errorMs: Double? = null,
        var status: PhotoRequestStatus = PhotoRequestStatus.WAITING, var reason: PhotoFailureReason? = null,
        var jpegNs: Long? = null, var reused: Boolean = false
    )
    private data class StoredMotionEvent(
        val sequence: Long, val source: MotionEvent, val relativeNs: Long, val kind: String,
        val direction: MotionDirection, val intensity: Double, val regionCount: Int, val ambiguous: Boolean,
        val photos: MutableList<StoredPhoto> = mutableListOf(), val requests: MutableList<StoredPhotoRequest> = mutableListOf(), var missing: Int = 0,
        val photoProfile: String = "STANDARD"
    )
    private data class AutoPhotoTask(val event: StoredMotionEvent, val request: StoredPhotoRequest, val lease: FrameLease, val requestedAt: Long)
    private data class PrioritizedJpegTask(val priority: Int, val sequence: Long, val enqueuedNs: Long, val action: () -> Unit, val release: () -> Unit, val waited: (Long) -> Unit) : Runnable, Comparable<PrioritizedJpegTask> {
        override fun run() { waited((SystemClock.elapsedRealtimeNanos()-enqueuedNs).coerceAtLeast(0)); try { action() } finally { release() } }
        override fun compareTo(other: PrioritizedJpegTask) = compareValuesBy(this, other, PrioritizedJpegTask::priority, PrioritizedJpegTask::sequence)
    }
    private val eventImageDirectory: File by lazy { File(filesDir, "motion-events").apply { mkdirs() } }
    private val sessionFileToken = System.currentTimeMillis()
    private val frames = FrameRingBuffer(1_000_000_000L, 64L * 1024 * 1024)
    private val frameId = AtomicLong()
    private val requestId = AtomicLong()
    private val simulationId = AtomicLong()
    private val statsLock = Any()
    private val captureFrameByTimestamp = ConcurrentHashMap<Long, Long>()
    private val captureTimestampOrder = ConcurrentLinkedQueue<Long>()
    private val deliveredSensorTimestamps = ConcurrentHashMap.newKeySet<Long>()
    private val deliveredTimestampOrder = ConcurrentLinkedQueue<Long>()
    private val temporalGaps = ArrayDeque<TemporalGap>()
    private val jpegBusy = AtomicBoolean(false)
    private val sensorIntervals = ArrayDeque<Long>()
    private val callbackIntervals = ArrayDeque<Long>()
    private val sensorAnalyzerDelays = ArrayDeque<Long>()
    private var prevSensor = 0L; private var prevCallback = 0L
    private var previousCopyNs = 0L; private var previousProxyHoldNs = 0L
    private var captureResults = 0L; private var captureCorrelated = 0L; private var lastAnalyzerCaptureFrame = -1L
    private var captureFrameHoles = 0L; private var ringLockWaitNs = 0L; private var longGapCount = 0L
    private var received = 0L; private var processed = 0L; private var completed = 0L; private var appDrops = 0L
    @Volatile private var active = false
    private var sessionStart = 0L; private var lastUi = 0L
    private var frozenDurationNs = 0L
    private var startProcessed = 0L
    @Volatile private var lastLumaMean = Double.NaN
    private var actualSize = "—"; private var previewSize = "—"; private var requestedFps = "Auto"; private var fpsRanges = "—"; private var timestampSource = "—"
    private var appliedFps = "Auto (CameraX)"; @Volatile private var observedFps = "in attesa di CaptureResult"
    private val jpegResults = mutableListOf<String>(); private val stressResults = mutableListOf<String>()
    private var lastJpeg: File? = null
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var sensorToElapsedOffsetNs = 0L
    @Volatile private var sourceRealtime = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) initializeCamera() else status("Permesso camera necessario") }

    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); makeUi(); loadEvents(); if (hasPermission()) initializeCamera() else permission.launch(Manifest.permission.CAMERA) }
    private fun hasPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun makeUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        previewFrame = FrameLayout(this)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        motionOverlay = MotionOverlayView(this) { next -> detector.config = next.copy(lineAxis = lineAxis, direction = lineDirection, linePosition = linePosition) }
        motionOverlay.visibility = View.GONE
        previewFrame.addView(motionOverlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(previewFrame, LinearLayout.LayoutParams(-1, dp(230)))
        operatorStatus = TextView(this).apply { textSize = 14f; text = "Pronto"; setPadding(dp(8),dp(4),dp(8),dp(4)) }
        root.addView(operatorStatus)
        val quickMotion=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL;visibility=View.GONE }
        photoProfileQuick=Button(this).apply { text="PROFILO FOTOGRAFICO\nSTANDARD · 5 offset";textSize=10f;setOnClickListener {
            val labels=listOf("STANDARD · -300, -150, 0, +150, +300 ms","RAPIDO · -200, -100, 0, +100, +200 ms","SPRINT · -100, -50, 0, +50, +100 ms","Personalizzato")
            AlertDialog.Builder(this@MainActivity).setTitle("PROFILO FOTOGRAFICO").setItems(labels.toTypedArray()) { _,which -> photoProfile.setSelection(which) }.show()
        } }
        overlayQuick=Button(this).apply { text="Overlay diagnostico: OFF";textSize=10f;setOnClickListener { diagnosticsToggle.isChecked=!diagnosticsToggle.isChecked } }
        quickMotion.addView(photoProfileQuick,LinearLayout.LayoutParams(0,dp(54),1f));quickMotion.addView(overlayQuick,LinearLayout.LayoutParams(0,dp(54),1f));root.addView(quickMotion)
        val scroll = ScrollView(this); val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(8)) }
        scroll.addView(controls); root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        fun label(text: String) { controls.addView(TextView(this).apply { this.text = text; textSize = 12f }) }
        fun spinner(items: List<String>): Spinner = Spinner(this).also { val a = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items); it.adapter = a; controls.addView(it) }
        label("Risoluzione richiesta"); resolution = spinner(listOf("640x480", "1280x720", "1920x1080")); resolution.setSelection(1)
        label("Modalità"); mode = spinner(listOf("A — Stream puro", "B — Luminanza", "C — Buffer circolare", "D — Estrazione JPEG", "E — Stress cinque passaggi")); mode.setSelection(3)
        mode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("A", "B", "C", "D", "E", "F — Rilevamento automatico movimento"))
        mode.setSelection(3)
        label("Target FPS"); fps = spinner(listOf("Auto", "15 FPS fissi", "20 FPS fissi", "24 FPS fissi", "30 FPS fissi"))
        label("Durata buffer / Offset estrazione (ms)"); duration = spinner(listOf("500", "1000", "2000")); duration.setSelection(1); offset = spinner(listOf("0", "100", "250", "500", "1000"))
        label("Buffer"); bufferType = spinner(listOf("Solo luminanza", "Completo a colori"))
        memory = EditText(this).apply { hint = "Limite memoria buffer MiB"; setText("64"); inputType = 2 }; controls.addView(memory)
        roi = EditText(this).apply { hint = "ROI centrale: percentuale (default 100)"; setText("100"); inputType = 2 }; controls.addView(roi)
        val buttons = LinearLayout(this)
        fun button(text: String, action: () -> Unit) { buttons.addView(Button(this).apply { this.text = text; setOnClickListener { action() } }, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        startButton=Button(this).apply { text="Avvia"; setOnClickListener { if(mode.selectedItemPosition==5) { autoDetecting=true; detector.resetModel() }; startCapture() } }
        stopButton=Button(this).apply { text="Arresta"; setOnClickListener { autoDetecting=false; stopCapture() } }
        buttons.addView(startButton,LinearLayout.LayoutParams(0,dp(48),1f)); buttons.addView(stopButton,LinearLayout.LayoutParams(0,dp(48),1f))
        button("Azzera") { autoDetecting=false; resetStats() }; controls.addView(buttons)
        val actions = LinearLayout(this)
        fun act(text: String, action: () -> Unit) { actions.addView(Button(this).apply { this.text = text; textSize = 10f; setOnClickListener { action() } }, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        act("Estrai") { extractSelected() }; act("5 passaggi") { simulateGroup() }; act("Storico") { showEventHistory() }; act("Copia riepilogo") { copySummary() }; controls.addView(actions)
        image = ImageView(this).apply { adjustViewBounds = true }; controls.addView(image, LinearLayout.LayoutParams(-1, dp(160)))
        panel = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }
        motionControls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(4),dp(6),dp(4),dp(6)) }
        controls.addView(motionControls)
        motionControls.addView(TextView(this).apply { text = "Trascina la zona; trascina la maniglia in basso a destra per ridimensionare." })
        fun slider(title: String, maximum: Int, initial: Int, changed: (Int) -> Unit): SeekBar {
            motionControls.addView(TextView(this).apply { text=title })
            return SeekBar(this).apply { max=maximum; progress=initial; setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) { changed(value) }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            }); motionControls.addView(this) }
        }
        slider("Sensibilità",99,54) { detector.config=detector.config.copy(sensitivity=it+1) }
        slider("Area minima (%)",49,1) { detector.config=detector.config.copy(minimumAreaPercent=it+1) }
        slider("Linea nella zona (%)",90,45) { linePosition=.05f+it/100f; detector.config=detector.config.copy(linePosition=linePosition); motionOverlay.updateConfig(detector.config) }
        motionControls.addView(TextView(this).apply { text="Passo campionamento spaziale" })
        val sampleSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("4 px (più sensibile)","8 px (bilanciato)","12 px","16 px (più leggero)")); setSelection(1); motionControls.addView(this) }
        sampleSpinner.onItemSelectedListener=simpleSelection { detector.config=detector.config.copy(sampleStep=listOf(4,8,12,16)[it]) }
        slider("Conferma movimento (frame consecutivi)",5,1) { detector.config=detector.config.copy(confirmationFrames=it+1) }
        motionControls.addView(TextView(this).apply { text="Orientamento linea" })
        val axisSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("Verticale","Orizzontale")); motionControls.addView(this) }
        axisSpinner.onItemSelectedListener=simpleSelection { lineAxis=if(it==0) MotionLineAxis.VERTICAL else MotionLineAxis.HORIZONTAL; detector.config=detector.config.copy(lineAxis=lineAxis); motionOverlay.updateConfig(detector.config) }
        motionControls.addView(TextView(this).apply { text="Direzione" })
        val directionSpinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("Entrambe","Sinistra → destra","Destra → sinistra","Alto → basso","Basso → alto")); motionControls.addView(this) }
        directionSpinner.onItemSelectedListener=simpleSelection { i -> lineDirection=when(i){1->MotionDirection.LEFT_TO_RIGHT;2->MotionDirection.RIGHT_TO_LEFT;3->MotionDirection.TOP_TO_BOTTOM;4->MotionDirection.BOTTOM_TO_TOP;else->MotionDirection.BOTH}; detector.config=detector.config.copy(direction=lineDirection) }
        motionControls.addView(TextView(this).apply { text="PROFILO FOTOGRAFICO"; textSize=16f; setPadding(0,dp(8),0,dp(4)) })
        photoProfile=Spinner(this).apply { contentDescription="Profilo fotografico attivo"; minimumHeight=dp(48); adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("STANDARD · -300, -150, 0, +150, +300 ms","RAPIDO · -200, -100, 0, +100, +200 ms","SPRINT · -100, -50, 0, +50, +100 ms","Personalizzato")); motionControls.addView(this) }
        motionControls.addView(TextView(this).apply { text="Offset del profilo fotografico"; textSize=12f })
        photoOffsets=EditText(this).apply { hint="Offset foto evento (ms, virgole)"; setText("-300,-150,0,150,300"); inputType=android.text.InputType.TYPE_CLASS_TEXT; isFocusable=false; isClickable=false }; motionControls.addView(photoOffsets)
        photoProfile.onItemSelectedListener=simpleSelection { index ->
            if(index < PhotoProfile.entries.size) { photoOffsets.setText(PhotoProfile.entries[index].offsetsMs.joinToString(",")); photoOffsets.isFocusable=false; photoOffsets.isClickable=false }
            else { photoOffsets.isFocusableInTouchMode=true; photoOffsets.isClickable=true; photoOffsets.hint="Offset personalizzati (ms, virgole)" }
            val profileName=if(index<PhotoProfile.entries.size) PhotoProfile.entries[index].name else "Personalizzato"
            photoProfileQuick.text="PROFILO FOTOGRAFICO\n$profileName · ${photoOffsets.text} ms"
        }
        storageLimit=EditText(this).apply { hint="Limite immagini MiB"; setText("512"); inputType=2 }; motionControls.addView(storageLimit)
        motionControls.addView(Button(this).apply { text="Ricalibra sfondo"; setOnClickListener { detector.resetModel(); operatorStatus.text="Calibrazione sfondo…" } })
        motionControls.addView(Button(this).apply { text="Storico eventi"; setOnClickListener { showEventHistory() } })
        diagnosticsToggle=CheckBox(this).apply { text="Overlay diagnostico e report dettagliato"; isChecked=false; setOnCheckedChangeListener { _, checked -> detailedDiagnostics=checked; panel.visibility=if(checked) View.VISIBLE else View.GONE;overlayQuick.text=if(checked) "Overlay diagnostico: ON" else "Overlay diagnostico: OFF" } }
        motionControls.addView(diagnosticsToggle)
        val hardwareButton=Button(this).apply { text="Capacità fotocamere Camera2"; setOnClickListener { hardwarePanel.visibility=if(hardwarePanel.visibility==View.VISIBLE) View.GONE else View.VISIBLE; if(hardwarePanel.visibility==View.VISIBLE) hardwarePanel.text=hardwareReport() } }
        motionControls.addView(hardwareButton)
        hardwarePanel=TextView(this).apply { textSize=11f; setTextIsSelectable(true); visibility=View.GONE }; motionControls.addView(hardwarePanel)
        motionControls.addView(Button(this).apply { text="Copia report hardware"; setOnClickListener { copyText("Capacità Camera2",hardwareReport()) } })
        controls.addView(panel)
        mode.onItemSelectedListener=simpleSelection { selected ->
            val isMotion=selected==5
            previewFrame.layoutParams=previewFrame.layoutParams.apply { height=dp(if(isMotion) 340 else 230) }
            motionOverlay.visibility=if(isMotion) View.VISIBLE else View.GONE
            motionControls.visibility=if(isMotion) View.VISIBLE else View.GONE
            quickMotion.visibility=if(isMotion) View.VISIBLE else View.GONE
            panel.visibility=if(isMotion && !detailedDiagnostics) View.GONE else View.VISIBLE
            startButton.text=if(isMotion) "Avvia rilevamento" else "Avvia"
            stopButton.text=if(isMotion) "Arresta rilevamento" else "Arresta"
            render()
        }
        setContentView(root); detailedDiagnostics=false; panel.visibility=View.GONE; render()
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun simpleSelection(action: (Int) -> Unit) = object : android.widget.AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = action(position)
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
    }
    private fun status(s: String) { runOnUiThread { panel.text = s } }
    private fun initializeCamera() { ProcessCameraProvider.getInstance(this).addListener({ cameraProvider = ProcessCameraProvider.getInstance(this).get(); status("CameraX pronta. Premi Avvia per iniziare.") }, ContextCompat.getMainExecutor(this)) }

    private fun startCapture() {
        val provider = cameraProvider ?: return
        if (active) return
        activePhotoOffsets=parsePhotoOffsets()
        activeStorageLimitMiB=storageLimit.text.toString().toLongOrNull()?.coerceIn(16,2048)?:512
        val size = when (resolution.selectedItemPosition) { 0 -> android.util.Size(640, 480); 2 -> android.util.Size(1920, 1080); else -> android.util.Size(1280, 720) }
        requestedFps = fps.selectedItem.toString()
        val ratio = if (size.width * 9 == size.height * 16) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        val pBuilder = Preview.Builder().setResolutionSelector(selector)
        val aBuilder = ImageAnalysis.Builder().setResolutionSelector(selector).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        val target = when (fps.selectedItemPosition) { 1 -> 15; 2 -> 20; 3 -> 24; 4 -> 30; 5 -> 60; else -> 0 }
        val manager = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val backId = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val available = backId?.let { manager.getCameraCharacteristics(it).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() }.orEmpty()
        fpsRanges = available.joinToString().ifEmpty { "non esposti" }
        val fpsChoices = mutableListOf("Auto", "15 FPS fissi", "20 FPS fissi", "24 FPS fissi", "30 FPS fissi")
        if (available.any { it.lower == 60 && it.upper == 60 }) fpsChoices += "60 FPS fissi"
        val priorTarget = target
        fps.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fpsChoices)
        fps.setSelection(when (priorTarget) { 15 -> 1; 20 -> 2; 24 -> 3; 30 -> 4; 60 -> 5; else -> 0 }.coerceAtMost(fpsChoices.lastIndex))
        val selectedChoice = FpsRangeSelector.choose(target.takeIf { it > 0 }, available.map { FpsRange(it.lower, it.upper) })
        val selectedRange = selectedChoice?.let { choice -> available.firstOrNull { it.lower == choice.lower && it.upper == choice.upper } }
        if (target > 0 && selectedRange != null) {
            appliedFps = "richiesto [$target,$target], configurato $selectedRange"
            Camera2Interop.Extender(pBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
            Camera2Interop.Extender(aBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
        } else if (target > 0) appliedFps = "richiesto [$target,$target], nessun range compatibile; Auto CameraX"
        else appliedFps = "Auto intenzionale; range deciso da CameraX"
        Camera2Interop.Extender(pBuilder).setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)?.let { observedFps = "CaptureResult $it" }
                val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
                synchronized(statsLock) {
                    captureResults++
                    if (sensorTimestamp != null) {
                        if (deliveredSensorTimestamps.remove(sensorTimestamp)) noteCaptureCorrelation(result.frameNumber)
                        else {
                            captureFrameByTimestamp[sensorTimestamp] = result.frameNumber
                            captureTimestampOrder.add(sensorTimestamp)
                            while (captureFrameByTimestamp.size > 512) captureTimestampOrder.poll()?.let(captureFrameByTimestamp::remove)
                        }
                    }
                }
            }
        })
        val p = pBuilder.build(); p.setSurfaceProvider(preview.surfaceProvider)
        val analyzer = aBuilder.build()
        analyzer.setAnalyzer(cameraExecutor) { proxy ->
            val entered = SystemClock.elapsedRealtimeNanos()
            val imageInfo = proxy.imageInfo
            val sensor = imageInfo.timestamp
            val activeMode = mode.selectedItemPosition
            var copyNs = 0L
            var acquired = false
            var failed = false
            var gapRecorded = false
            var deferredFrame: BufferedFrame? = null
            var motionEventsThisFrame: List<MotionEvent> = emptyList()
            var motionResult: MotionFrameResult? = null
            synchronized(statsLock) {
                received++
                if (startSensorTimestampNs == 0L) startSensorTimestampNs = sensor
                val matchedCaptureFrame = captureFrameByTimestamp.remove(sensor)
                if (matchedCaptureFrame != null) noteCaptureCorrelation(matchedCaptureFrame) else {
                    deliveredSensorTimestamps.add(sensor)
                    deliveredTimestampOrder.add(sensor)
                    while (deliveredSensorTimestamps.size > 512) deliveredTimestampOrder.poll()?.let(deliveredSensorTimestamps::remove)
                }
                if (prevSensor > 0 && sensor > prevSensor) {
                    val gap = sensor - prevSensor
                    addInterval(sensorIntervals, gap)
                    if (gap > 100_000_000L) {
                        gapRecorded = true
                        longGapCount++
                        if (temporalGaps.size == 20) temporalGaps.removeFirst()
                        temporalGaps.addLast(TemporalGap(entered - sessionStart, gap, modeName(activeMode), previousCopyNs,
                            previousProxyHoldNs, jpegBusy.get(), jpegExecutor.queue.size, 0L))
                    }
                }
                if (prevCallback > 0 && entered > prevCallback) addInterval(callbackIntervals, entered - prevCallback)
                if (sourceRealtime && entered >= sensor) addInterval(sensorAnalyzerDelays, entered - sensor)
                prevSensor = sensor; prevCallback = entered
                sensorToElapsedOffsetNs = entered - sensor
            }
            try {
                val img = proxy.image ?: throw IllegalStateException("ImageProxy senza immagine")
                if (activeMode == 1) {
                    val plane = img.planes[0]
                    val buf = plane.buffer.duplicate()
                    val pct = (roi.text.toString().toIntOrNull() ?: 100).coerceIn(1, 100) / 100.0
                    val rw = (img.width * pct).toInt().coerceAtLeast(1); val rh = (img.height * pct).toInt().coerceAtLeast(1)
                    val left = (img.width - rw) / 2; val top = (img.height - rh) / 2
                    var sum = 0L; var count = 0L
                    for (y in top until top + rh step 2) for (x in left until left + rw step 2) { sum += buf.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 255; count++ }
                    lastLumaMean = if (count > 0) sum.toDouble() / count else Double.NaN
                } else if (activeMode == 5) {
                    val plane=img.planes[0]
                    val result=detector.processY(plane.buffer,plane.rowStride,plane.pixelStride,img.width,img.height,
                        imageInfo.rotationDegrees,preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1),sensor)
                    motionResult=result
                    motionEventsThisFrame=result.events
                    motionDiagnosticsByTimestamp[sensor]=MotionFrameDiagnostic(detector.config.zone,detector.config.lineAxis,
                        detector.config.linePosition,result.regions.toList(),result.events.toList(),img.width,img.height,
                        imageInfo.rotationDegrees,preview.width.coerceAtLeast(1),preview.height.coerceAtLeast(1),sensor)
                    motionDiagnosticTimestampOrder.add(sensor)
                    while(motionDiagnosticsByTimestamp.size>512) motionDiagnosticTimestampOrder.poll()?.let(motionDiagnosticsByTimestamp::remove)
                    if(result.droppedRegions>0) droppedMotionRegions.addAndGet(result.droppedRegions.toLong())
                    synchronized(statsLock) { motionAnalysisNs.addLast(result.analysisNs); while(motionAnalysisNs.size>2000) motionAnalysisNs.removeFirst() }
                    if(result.readiness==MotionReadiness.CANDIDATE) candidateEvents.incrementAndGet()
                    val motionNow=SystemClock.elapsedRealtimeNanos()
                    if(motionNow-lastMotionOverlayUpdateNs>100_000_000L) {
                        lastMotionOverlayUpdateNs=motionNow
                        latestMotionResult=result
                        runOnUiThread {
                            motionOverlay.update(result)
                            operatorStatus.text=when(result.readiness) {
                                MotionReadiness.CALIBRATING -> "Calibrazione sfondo…"
                                MotionReadiness.READY -> "Pronto · eventi ${eventSequence.get()}"
                                MotionReadiness.CANDIDATE -> "Movimento candidato"
                                MotionReadiness.CONFIRMED -> "Evento movimento confermato"
                            }
                        }
                    }
                }
                if (activeMode in 2..5) {
                    val luma = bufferType.selectedItemPosition == 0 && activeMode == 2
                    val copyBegin = SystemClock.elapsedRealtimeNanos()
                    val pixelCount = img.width * img.height
                    val needed = if (luma) pixelCount else pixelCount + pixelCount / 2
                    val waitStart = SystemClock.elapsedRealtimeNanos()
                    val bytes = synchronized(frames) { frames.acquireBuffer(needed) }
                    val acquireWaitNs = SystemClock.elapsedRealtimeNanos() - waitStart
                    YuvCompact.copyInto(img.planes[0].buffer, img.planes[0].rowStride, img.planes[0].pixelStride,
                        img.planes[1].buffer, img.planes[1].rowStride, img.planes[1].pixelStride,
                        img.planes[2].buffer, img.planes[2].rowStride, img.planes[2].pixelStride,
                        img.width, img.height, luma, bytes)
                    copyNs = SystemClock.elapsedRealtimeNanos() - copyBegin
                    deferredFrame = BufferedFrame(frameId.incrementAndGet(), sensor, entered, img.width, img.height, bytes, luma, copyNs, imageInfo.rotationDegrees)
                    synchronized(statsLock) {
                        ringLockWaitNs += acquireWaitNs
                        if (gapRecorded && temporalGaps.isNotEmpty()) {
                            val last = temporalGaps.removeLast()
                            temporalGaps.addLast(last.copy(measuredWaitNs = acquireWaitNs))
                        }
                    }
                    acquired = true
                }
            } catch (_: Throwable) { failed = true }
            finally {
                proxy.close()
                val holdNs = SystemClock.elapsedRealtimeNanos() - entered
                if (acquired && deferredFrame != null) synchronized(frames) {
                    frames.durationNs = duration.selectedItem.toString().toLong() * 1_000_000L
                    frames.maxBytes = (memory.text.toString().toLongOrNull() ?: 64) * 1024 * 1024
                    frames.add(deferredFrame!!)
                }
                synchronized(statsLock) {
                    completed++
                    if (failed) appDrops++ else processed++
                    previousCopyNs = copyNs
                    previousProxyHoldNs = holdNs
                }
            }
            if (activeMode == 5 && autoDetecting) motionEventsThisFrame.forEach { acceptMotionEvent(it,sensor) }
            val now = SystemClock.elapsedRealtimeNanos()
            if (now - lastUi > 1_000_000_000L) { lastUi = now; runOnUiThread { render() } }
        }
        provider.unbindAll()
        synchronized(statsLock) {
            sensorIntervals.clear(); callbackIntervals.clear(); sensorAnalyzerDelays.clear(); temporalGaps.clear()
            received = 0; processed = 0; completed = 0; appDrops = 0
            captureResults = 0; captureCorrelated = 0; captureFrameHoles = 0; ringLockWaitNs = 0; longGapCount = 0
            previousCopyNs = 0; previousProxyHoldNs = 0; lastAnalyzerCaptureFrame = -1
            prevSensor = 0; prevCallback = 0; startProcessed = 0
            motionAnalysisNs.clear()
        }
        startSensorTimestampNs=0L
        cachedMotionStats=null
        candidateEvents.set(0); confirmedEvents.set(0); ambiguousEvents.set(0); uncertainEvents.set(0); singleEvents.set(0)
        imageRequests.set(0); imagesObtained.set(0); missingImages.set(0); maxJpegDepth.set(0)
        jpegRejectedCenter.set(0);jpegRejectedAccessory.set(0);centerPhotoFailed.set(0);accessoryPhotoFailed.set(0);jpegReusedCount.set(0)
        jpegWaitTotalNs.set(0);jpegWaitMaxNs.set(0);jpegWaitSamples.set(0);synchronized(protectedFrameRefs){protectedFrameRefs.clear();protectedFrameBytes.set(0)}
        droppedMotionRegions.set(0)
        if(mode.selectedItemPosition==5) detector.resetModel()
        captureFrameByTimestamp.clear(); captureTimestampOrder.clear(); deliveredSensorTimestamps.clear(); deliveredTimestampOrder.clear()
        frames.clear()
        sessionStart = SystemClock.elapsedRealtimeNanos(); frozenDurationNs = 0
        synchronized(statsLock) { startProcessed = processed }
        active = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p, analyzer)
            val c2 = Camera2CameraInfo.from(camera.cameraInfo)
            val chars = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            fpsRanges = chars?.joinToString() ?: "non esposti"
            timestampSource = when (c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) { CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME (boottime)"; CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"; else -> "non dichiarato" }
            sourceRealtime = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            render()
            preview.post {
                analyzer.resolutionInfo?.resolution?.let {
                    actualSize = "${it.width}x${it.height}" + if (it == size) "" else " (fallback da $size)"
                }
                p.resolutionInfo?.resolution?.let {
                    previewSize = "${it.width}x${it.height}" + if (it == size) "" else " (fallback da $size)"
                }
                render()
            }
        } catch (e: Exception) { active = false; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); status("Avvio CameraX fallito: ${e.message}") }
    }
    private fun addInterval(q: ArrayDeque<Long>, v: Long) { q.addLast(v); while (q.size > 20000) q.removeFirst() }
    private fun noteCaptureCorrelation(frameNumber: Long) {
        captureCorrelated++
        if (lastAnalyzerCaptureFrame >= 0 && frameNumber > lastAnalyzerCaptureFrame + 1) captureFrameHoles += frameNumber - lastAnalyzerCaptureFrame - 1
        if (frameNumber > lastAnalyzerCaptureFrame) lastAnalyzerCaptureFrame = frameNumber
    }
    private fun modeName(index: Int) = when (index) { 0 -> "A"; 1 -> "B"; 2 -> "C"; 3 -> "D"; 4 -> "E"; else -> "?" }
    private fun stopCapture(afterDrain: () -> Unit = {}) {
        if (!active) { afterDrain(); return }
        if(mode.selectedItemPosition==5) autoDetecting=false
        active = false
        stopping = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val finishStop = {
            val stoppedAt=SystemClock.elapsedRealtimeNanos()
            cameraProvider?.unbindAll()
            cameraExecutor.execute {
                runOnUiThread {
                    frozenDurationNs = stoppedAt - sessionStart
                    synchronized(statsLock) { prevSensor = 0; prevCallback = 0 }
                    afterDrain()
                    stopping = false
                    render()
                }
            }
        }
        if(mode.selectedItemPosition==5) {
            operatorStatus.text="Chiusura acquisizione · attendo foto successive"
            val graceMs=(activePhotoOffsets.maxOrNull()?.coerceAtLeast(0)?:0)+100L
            photoScheduler.schedule(finishStop,graceMs,TimeUnit.MILLISECONDS)
        } else finishStop()
    }
    private fun resetStats() = stopCapture {
        synchronized(statsLock) {
            received = 0; processed = 0; completed = 0; appDrops = 0
            sensorIntervals.clear(); callbackIntervals.clear(); sensorAnalyzerDelays.clear(); temporalGaps.clear()
            captureResults = 0; captureCorrelated = 0; captureFrameHoles = 0; ringLockWaitNs = 0; longGapCount = 0
            prevSensor = 0; prevCallback = 0; previousCopyNs = 0; previousProxyHoldNs = 0
            lastAnalyzerCaptureFrame = -1
        }
        captureFrameByTimestamp.clear(); captureTimestampOrder.clear(); deliveredSensorTimestamps.clear(); deliveredTimestampOrder.clear()
        frozenDurationNs = 0
        frames.clear()
        synchronized(jpegResults) { jpegResults.clear() }
        synchronized(stressResults) { stressResults.clear() }
        render()
    }

    private data class PendingJpeg(
        val id: Long, val label: String, val requestedSensorNs: Long, val configuredOffsetMs: Long?,
        val estimatedOffsetMs: Double, val latestFrameDeltaMs: Double?, val requestedAtNs: Long,
        val enqueuedAtNs: Long, val selectionNs: Long, val lease: FrameLease
    )
    private data class EncodedFrame(val file: File, val conversionNs: Long, val compressionNs: Long, val writeNs: Long)
    private data class DiagnosticsSnapshot(
        val sensor: Percentiles?, val callback: Percentiles?, val delay: Percentiles?,
        val received: Long, val processed: Long, val completed: Long, val drops: Long,
        val captureResults: Long, val correlated: Long, val frameHoles: Long, val ringWaitNs: Long,
        val longGapCount: Long, val gaps: List<TemporalGap>
    )

    private fun extractSelected() {
        val requestAt = SystemClock.elapsedRealtimeNanos()
        val sensorNow = estimatedSensorNow()
        val configuredOffsetMs = offset.selectedItem.toString().toLong()
        val requestedNs = sensorNow - configuredOffsetMs * 1_000_000L
        enqueueJpeg(prepareJpeg("manual", requestedNs, configuredOffsetMs, requestAt))
    }

    private fun prepareJpeg(label: String, requestedNs: Long, configuredOffsetMs: Long?, requestedAtNs: Long): PendingJpeg? {
        val selectionStart = SystemClock.elapsedRealtimeNanos()
        val latest = synchronized(frames) { frames.latestSensorNs() }
        val lease = synchronized(frames) { frames.leaseNearest(requestedNs) }
        val selectedAt = SystemClock.elapsedRealtimeNanos()
        if (lease == null) {
            synchronized(jpegResults) { jpegResults.add("$label: istante non coperto dal buffer") }
            return null
        }
        val nowSensor = estimatedSensorNow()
        return PendingJpeg(requestId.incrementAndGet(), label, requestedNs, configuredOffsetMs,
            (nowSensor - requestedNs) / 1e6, latest?.let { (it - requestedNs) / 1e6 }, requestedAtNs,
            selectedAt, selectedAt - selectionStart, lease)
    }

    private fun enqueueJpeg(request: PendingJpeg?) {
        if (request == null) { render(); return }
        val accepted=submitJpeg(10,request.id,listOf(request.lease.selected.frame)) {
                val encoded = HashMap<Long, EncodedFrame>()
                jpegBusy.set(true)
                try { processJpeg(request, encoded, SystemClock.elapsedRealtimeNanos()) }
                finally { jpegBusy.set(false); request.lease.close() }
        }
        if(accepted) {
            recordJpegQueueDepth()
        } else {
            jpegRejectedAccessory.incrementAndGet()
            request.lease.close()
            synchronized(jpegResults) { jpegResults.add("${request.label} #${request.id}: coda JPEG piena, richiesta rifiutata") }
            render()
        }
    }

    private fun submitJpeg(priority:Int, sequence:Long, protectedFrames:List<BufferedFrame> = emptyList(), central:Boolean=false, action:()->Unit):Boolean {
        if(!central && !accessoryJpegSlots.tryAcquire()) return false
        if(!jpegTaskSlots.tryAcquire()) { if(!central) accessoryJpegSlots.release();return false }
        maxJpegDepth.updateAndGet { maxOf(it,jpegTaskSlots.inFlight()) }
        val uniqueFrames=protectedFrames.distinctBy { it.id }
        synchronized(protectedFrameRefs) { uniqueFrames.forEach { frame -> val prior=protectedFrameRefs[frame.id];if(prior==null) protectedFrameBytes.addAndGet(frame.bytes.size.toLong());protectedFrameRefs[frame.id]=frame.bytes.size to ((prior?.second?:0)+1) } }
        val enqueuedNs=SystemClock.elapsedRealtimeNanos()
        return try {
            jpegExecutor.execute(PrioritizedJpegTask(priority,sequence,enqueuedNs,action, {
                synchronized(protectedFrameRefs) { uniqueFrames.forEach { frame -> val prior=protectedFrameRefs[frame.id] ?: return@forEach;if(prior.second<=1){protectedFrameRefs.remove(frame.id);protectedFrameBytes.addAndGet(-prior.first.toLong())}else protectedFrameRefs[frame.id]=prior.copy(second=prior.second-1) } }
                if(!central) accessoryJpegSlots.release()
                jpegTaskSlots.release()
            }, { wait -> jpegWaitTotalNs.addAndGet(wait);jpegWaitSamples.incrementAndGet();jpegWaitMaxNs.updateAndGet { maxOf(it,wait) } }) )
            true
        } catch(_:java.util.concurrent.RejectedExecutionException) {
            synchronized(protectedFrameRefs) { uniqueFrames.forEach { frame -> val prior=protectedFrameRefs[frame.id] ?: return@forEach;if(prior.second<=1){protectedFrameRefs.remove(frame.id);protectedFrameBytes.addAndGet(-prior.first.toLong())}else protectedFrameRefs[frame.id]=prior.copy(second=prior.second-1) } }
            if(!central) accessoryJpegSlots.release()
            jpegTaskSlots.release(); false
        }
    }

    private fun processJpeg(request: PendingJpeg, encoded: MutableMap<Long, EncodedFrame>, taskStartedNs: Long) {
        val selected = request.lease.selected.frame
        val queueWaitNs = taskStartedNs - request.enqueuedAtNs
        val existing = encoded[selected.id]
        val reusedEncoding = existing != null
        val output = existing ?: run {
            val conversionStart = SystemClock.elapsedRealtimeNanos()
            val out = ByteArrayOutputStream()
            val yuv = if (selected.luminanceOnly) null else YuvImage(selected.bytes, ImageFormat.NV21, selected.width, selected.height, null)
            val jpegStart = SystemClock.elapsedRealtimeNanos()
            yuv?.compressToJpeg(Rect(0, 0, selected.width, selected.height), 90, out)
            var jpegBytes = out.toByteArray()
            var jpegNs = SystemClock.elapsedRealtimeNanos() - jpegStart
            if (jpegBytes.isNotEmpty() && selected.rotationDegrees % 360 != 0) {
                val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (bitmap != null) {
                    val matrix = Matrix().apply { postRotate(selected.rotationDegrees.toFloat()) }
                    val rotated = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    val oriented = ByteArrayOutputStream(); val rotateStart = SystemClock.elapsedRealtimeNanos()
                    rotated.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, oriented)
                    jpegNs += SystemClock.elapsedRealtimeNanos() - rotateStart
                    jpegBytes = oriented.toByteArray(); bitmap.recycle(); if (rotated !== bitmap) rotated.recycle()
                }
            }
            val conversionNs = SystemClock.elapsedRealtimeNanos() - conversionStart - jpegNs
            val writeStart = SystemClock.elapsedRealtimeNanos()
            val file = File(cacheDir, "frame-${selected.id}-request-${request.id}.jpg")
            if (jpegBytes.isNotEmpty()) file.writeBytes(jpegBytes)
            val writeNs = SystemClock.elapsedRealtimeNanos() - writeStart
            EncodedFrame(file, conversionNs, jpegNs, writeNs).also { encoded[selected.id] = it }
        }
        val processingNs = SystemClock.elapsedRealtimeNanos() - taskStartedNs
        val totalNs = SystemClock.elapsedRealtimeNanos() - request.requestedAtNs
        val errorMs = request.lease.selected.errorNs / 1e6
        val result = "${request.label} #${request.id}: configurato=${request.configuredOffsetMs?.let { "${it}ms" } ?: "stress"} offsetStimato=${"%.3f".format(request.estimatedOffsetMs)}ms deltaUltimoFrame=${request.latestFrameDeltaMs?.let { "%.3f".format(it) + "ms" } ?: "n/d"} erroreSelezione=${"%.3f".format(errorMs)}ms targetTs=${request.requestedSensorNs} frame=${selected.id} tsFrame=${selected.sensorNs} jpeg=${if (reusedEncoding) "riusato" else "codificato"} coda=${formatMillis(queueWaitNs)} selezione=${formatMillis(request.selectionNs)} copiaEstrazione=0.000 ms copiaYUV=${formatMillis(selected.copyNs)} conversione=${formatMillis(output.conversionNs)} JPEG=${formatMillis(output.compressionNs)} scrittura=${formatMillis(output.writeNs)} elaborazione=${formatMillis(processingNs)} totaleDaRichiesta=${formatMillis(totalNs)}"
        synchronized(jpegResults) { jpegResults.add(result) }
        runOnUiThread {
            if (output.file.exists() && output.file.length() > 0) {
                lastJpeg = output.file
                image.setImageBitmap(BitmapFactory.decodeFile(output.file.absolutePath))
            }
            render()
        }
    }
    private fun estimatedSensorNow(): Long = if (sourceRealtime) SystemClock.elapsedRealtimeNanos() else SystemClock.elapsedRealtimeNanos() - sensorToElapsedOffsetNs
    private fun simulateGroup() {
        val simulation = simulationId.incrementAndGet()
        val requestAt = SystemClock.elapsedRealtimeNanos()
        val base = estimatedSensorNow() - 470_000_000L
        val requested = groupOffsets(base)
        val selected = requested.mapIndexed { i, t -> prepareJpeg("sim-$simulation-r${i + 1}", t, null, requestAt) }
        val valid = selected.filterNotNull()
        synchronized(stressResults) {
            val chosen = valid.joinToString { "r#${it.id}=f${it.lease.selected.frame.id}/err${"%.3f".format(it.lease.selected.errorNs / 1e6)}ms" }
            stressResults.add("sim-$simulation: selezionate=${valid.size}/5 frameDistinti=${valid.map { it.lease.selected.frame.id }.distinct().size} $chosen")
        }
        if (valid.isEmpty()) { render(); return }
        val requests = valid
        val accepted=submitJpeg(20,simulation,requests.map { it.lease.selected.frame }) {
                val encoded = HashMap<Long, EncodedFrame>()
                jpegBusy.set(true)
                val workerStarted = SystemClock.elapsedRealtimeNanos()
                try { requests.forEach { processJpeg(it, encoded, workerStarted) } }
                finally { requests.forEach { it.lease.close() }; jpegBusy.set(false) }
        }
        if(accepted) {
            recordJpegQueueDepth()
        } else {
            jpegRejectedAccessory.incrementAndGet()
            requests.forEach { it.lease.close() }
            synchronized(jpegResults) { jpegResults.add("sim-$simulation: coda JPEG piena, richieste rifiutate") }
        }
        render()
    }

    private fun parsePhotoOffsets(): List<Int> = photoOffsets.text.toString().split(',').mapNotNull { it.trim().toIntOrNull() }
        .filter { it in -1000..1000 }.distinct().take(9).ifEmpty { listOf(-300,-150,0,150,300) }

    private fun acceptMotionEvent(source: MotionEvent, currentSensorTimestampNs: Long) {
        val sequence=eventSequence.incrementAndGet()
        val relative=(source.eventTimestampNs-startSensorTimestampNs).coerceAtLeast(0)
        val kind=when(source.classification) {
            MotionClassification.SINGLE_PASS -> "Passaggio singolo"
            MotionClassification.POSSIBLE_GROUP -> "Possibile gruppo"
            MotionClassification.UNCERTAIN -> "Rilevamento incerto"
        }
        val profile=photoProfile.selectedItemPosition.takeIf { it in PhotoProfile.entries.indices }?.let { PhotoProfile.entries[it].name } ?: "Personalizzato"
        val record=StoredMotionEvent(sequence,source,relative,kind,source.direction,source.intensity,source.regions,
            source.classification != MotionClassification.SINGLE_PASS, photoProfile=profile)
        PhotoCapturePolicy.prioritizeOffsets(activePhotoOffsets)
            .forEach { record.requests.add(StoredPhotoRequest(it,source.eventTimestampNs+it*1_000_000L)) }
        synchronized(eventLock) {
            events.add(record)
            while(events.size>250) events.removeAt(0)
        }
        scheduleEventSave()
        confirmedEvents.incrementAndGet()
        when(source.classification) {
            MotionClassification.SINGLE_PASS -> singleEvents.incrementAndGet()
            MotionClassification.POSSIBLE_GROUP -> ambiguousEvents.incrementAndGet()
            MotionClassification.UNCERTAIN -> uncertainEvents.incrementAndGet()
        }
        for(request in record.requests) {
            val offsetMs=request.offsetMs
            imageRequests.incrementAndGet()
            if(!photoSlots.tryAcquire()) { if(offsetMs==0) jpegRejectedCenter.incrementAndGet() else jpegRejectedAccessory.incrementAndGet();markPhotoMissing(record,request,PhotoFailureReason.QUEUE_FULL); continue }
            val waitNs=PhotoRequestPlanner.waitNs(request.requestedTimestampNs,currentSensorTimestampNs)
            if(waitNs==0L) requestAutoPhoto(record,request)
            else try { photoScheduler.schedule({ requestAutoPhoto(record,request) },waitNs+20_000_000L,TimeUnit.NANOSECONDS) }
                catch(_:java.util.concurrent.RejectedExecutionException) { photoSlots.release(); markPhotoMissing(record,request,PhotoFailureReason.ACQUISITION_STOPPED) }
        }
        runOnUiThread { operatorStatus.text="Evento #$sequence · ${record.kind} · ${record.direction}"; render() }
    }

    private fun requestAutoPhoto(event: StoredMotionEvent, request: StoredPhotoRequest) {
        val requestedAt=SystemClock.elapsedRealtimeNanos()
        val lease=synchronized(frames) { frames.leaseNearestWithin(request.requestedTimestampNs,PhotoCapturePolicy.DEFAULT_TOLERANCE_NS) }
        if(lease==null) {
            photoSlots.release()
            val snapshot=synchronized(frames) { frames.snapshot() }
            val selection=PhotoCapturePolicy.choose(snapshot,request.requestedTimestampNs)
            val reason=when {
                stopping && request.offsetMs>0 -> PhotoFailureReason.ACQUISITION_STOPPED
                request.offsetMs>0 && (snapshot.isEmpty() || request.requestedTimestampNs > snapshot.last().sensorNs) -> PhotoFailureReason.TIMEOUT
                else -> selection.reason ?: PhotoFailureReason.TIMEOUT
            }
            markPhotoMissing(event,request,reason); return
        }
        val frame=lease.selected.frame
        val timing=PhotoCapturePolicy.timing(event.source.eventTimestampNs,frame.sensorNs,request.offsetMs)
        synchronized(eventLock) {
            request.selectedTimestampNs=frame.sensorNs; request.frameId=frame.id
            request.effectiveOffsetMs=timing.effectiveOffsetMs; request.errorMs=timing.errorMs
            request.status=PhotoRequestStatus.LEASED; request.reason=null
        }
        scheduleEventSave()
        val task=AutoPhotoTask(event,request,lease,requestedAt)
        val accepted=submitJpeg(JpegQueuePolicy.priority(request.offsetMs),event.sequence*10L+request.offsetMs.toLong()+1000L,listOf(frame),central=request.offsetMs==0) {
                try { saveAutoPhoto(task) }
                catch(_:Exception) { markPhotoMissing(event,request,PhotoFailureReason.PERSISTENCE_ERROR) }
                finally { lease.close(); photoSlots.release() }
        }
        if(accepted) {
            recordJpegQueueDepth()
        } else {
            if(request.offsetMs==0) jpegRejectedCenter.incrementAndGet() else jpegRejectedAccessory.incrementAndGet()
            lease.close(); photoSlots.release(); markPhotoMissing(event,request,PhotoFailureReason.QUEUE_FULL)
        }
    }

    private fun saveAutoPhoto(task: AutoPhotoTask) {
        val frame=task.lease.selected.frame
        val cached=encodedPhotos[frame.id]
        val reusedEncoding=cached!=null
        if(reusedEncoding) jpegReusedCount.incrementAndGet()
        val encoding=cached ?: run {
            val started=SystemClock.elapsedRealtimeNanos()
            val out=ByteArrayOutputStream()
            val yuv=if(frame.luminanceOnly) null else YuvImage(frame.bytes,ImageFormat.NV21,frame.width,frame.height,null)
            try { yuv?.compressToJpeg(Rect(0,0,frame.width,frame.height),90,out) }
            catch(_:Exception) { markPhotoMissing(task.event,task.request,PhotoFailureReason.ENCODING_ERROR); return }
            var bytes=out.toByteArray()
            if(bytes.isNotEmpty() && frame.rotationDegrees%360!=0) {
                val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
                if(bitmap!=null) {
                    val matrix=Matrix().apply { postRotate(frame.rotationDegrees.toFloat()) }
                    val rotated=android.graphics.Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true)
                    val rotatedOut=ByteArrayOutputStream(); rotated.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,rotatedOut)
                    bytes=rotatedOut.toByteArray(); bitmap.recycle(); if(rotated!==bitmap) rotated.recycle()
                }
            }
            val jpegNs=SystemClock.elapsedRealtimeNanos()-started
            if(bytes.isEmpty()) { markPhotoMissing(task.event,task.request,PhotoFailureReason.NO_COLOR_DATA); return }
            val limitMb=activeStorageLimitMiB
            if(directoryBytes(eventImageDirectory)+bytes.size>limitMb*1024L*1024L) { markPhotoMissing(task.event,task.request,PhotoFailureReason.PERSISTENCE_ERROR); return }
            val file=File(eventImageDirectory,"frame-${sessionFileToken}-${frame.id}.jpg")
            val temp=File(eventImageDirectory,"frame-${sessionFileToken}-${frame.id}.tmp")
            temp.writeBytes(bytes)
            if(!temp.renameTo(file)) { temp.delete(); markPhotoMissing(task.event,task.request,PhotoFailureReason.PERSISTENCE_ERROR); return }
            val value=StoredEncoding(file,jpegNs)
            if(encodedPhotos.size<256) encodedPhotos[frame.id]=value
            value
        }
        val timing=PhotoCapturePolicy.timing(task.event.source.eventTimestampNs,frame.sensorNs,task.request.offsetMs)
        val photo=StoredPhoto(task.request.offsetMs,task.request.requestedTimestampNs,frame.id,frame.sensorNs,
            timing.effectiveOffsetMs,timing.errorMs,encoding.jpegNs,encoding.file,reusedEncoding,motionDiagnosticsByTimestamp[frame.sensorNs])
        synchronized(eventLock) {
            task.event.photos.add(photo); task.event.photos.sortBy { it.offsetMs }
            task.request.status=PhotoRequestStatus.SAVED; task.request.jpegNs=encoding.jpegNs; task.request.reused=reusedEncoding
        }
        scheduleEventSave()
        imagesObtained.incrementAndGet()
        synchronized(jpegResults) { jpegResults.add("evento #${task.event.sequence} offset=${task.request.offsetMs}ms tsRichiesto=${task.request.requestedTimestampNs} tsSelezionato=${frame.sensorNs} offsetEffettivo=${"%.3f".format(timing.effectiveOffsetMs)}ms errore=${"%.3f".format(timing.errorMs)}ms stato=SALVATO${if(reusedEncoding) " JPEG condiviso" else " JPEG nuovo"}") }
        runOnUiThread { render() }
    }

    private fun markPhotoMissing(event: StoredMotionEvent, request: StoredPhotoRequest, reason: PhotoFailureReason) {
        synchronized(eventLock) {
            if(request.status != PhotoRequestStatus.FAILED) { event.missing++;if(request.offsetMs==0) centerPhotoFailed.incrementAndGet() else accessoryPhotoFailed.incrementAndGet() }
            request.status=PhotoRequestStatus.FAILED; request.reason=reason
        }
        scheduleEventSave()
        missingImages.incrementAndGet()
        synchronized(jpegResults) { jpegResults.add("evento #${event.sequence} offset=${request.offsetMs}ms tsRichiesto=${request.requestedTimestampNs} tsSelezionato=${request.selectedTimestampNs ?: "n/d"} errore=${request.errorMs?.let { "%.3f".format(it)+"ms" } ?: "n/d"} stato=FALLITO motivo=$reason") }
        runOnUiThread { render() }
    }
    private fun recordJpegQueueDepth() { val depth=jpegTaskSlots.inFlight(); maxJpegDepth.updateAndGet { maxOf(it,depth) } }
    private fun directoryBytes(dir: File): Long = dir.listFiles()?.sumOf { if(it.isFile) it.length() else 0L } ?: 0L
    private fun scheduleEventSave() {
        eventSaveDirty.set(true)
        if(!eventSavePending.compareAndSet(false,true)) return
        try {
            eventIoExecutor.execute {
                do {
                    eventSaveDirty.set(false)
                    val snapshot=synchronized(eventLock) { events.map { it.copy(photos=it.photos.toMutableList()) } }
                    persistEvents(snapshot)
                } while(eventSaveDirty.get())
                eventSavePending.set(false)
                if(eventSaveDirty.get()) scheduleEventSave()
            }
        } catch(_:java.util.concurrent.RejectedExecutionException) { eventSavePending.set(false) }
    }
    private fun persistEvents(snapshot:List<StoredMotionEvent>) {
        try {
            val array=org.json.JSONArray()
            for(e in snapshot) {
                val obj=org.json.JSONObject().put("sequence",e.sequence).put("relativeNs",e.relativeNs).put("kind",e.kind)
                    .put("direction",e.direction.name).put("intensity",e.intensity).put("regionCount",e.regionCount)
                    .put("ambiguous",e.ambiguous).put("eventTimestampNs",e.source.eventTimestampNs)
                    .put("firstFrameTimestampNs",e.source.firstFrameTimestampNs).put("secondFrameTimestampNs",e.source.secondFrameTimestampNs).put("missing",e.missing)
                    .put("classification",e.source.classification.name).put("classificationReason",e.source.classificationReason)
                    .put("photoProfile",e.photoProfile).put("trackIds",org.json.JSONArray(e.source.trackIds)).put("trackState",e.source.trackState.name).put("reassociated",e.source.reassociated)
                val photos=org.json.JSONArray()
                for(p in e.photos) photos.put(org.json.JSONObject().put("offsetMs",p.offsetMs).put("requestedTimestampNs",p.requestedTimestampNs)
                    .put("frameId",p.frameId).put("frameTimestampNs",p.frameTimestampNs).put("effectiveOffsetMs",p.effectiveOffsetMs)
                    .put("errorMs",p.errorMs).put("jpegNs",p.jpegNs).put("file",p.file.name).put("reused",p.reused)
                    .put("diagnostic",p.diagnostic?.let(::diagnosticToJson) ?: org.json.JSONObject.NULL))
                val requests=org.json.JSONArray()
                for(r in e.requests) requests.put(org.json.JSONObject().put("offsetMs",r.offsetMs).put("requestedTimestampNs",r.requestedTimestampNs)
                    .put("selectedTimestampNs",r.selectedTimestampNs ?: org.json.JSONObject.NULL).put("frameId",r.frameId ?: org.json.JSONObject.NULL)
                    .put("effectiveOffsetMs",r.effectiveOffsetMs ?: org.json.JSONObject.NULL).put("errorMs",r.errorMs ?: org.json.JSONObject.NULL)
                    .put("status",r.status.name).put("reason",r.reason?.name ?: org.json.JSONObject.NULL).put("jpegNs",r.jpegNs ?: org.json.JSONObject.NULL).put("reused",r.reused))
                obj.put("photos",photos).put("requests",requests); array.put(obj)
            }
            val file=File(eventImageDirectory,"events.json"); val temp=File(eventImageDirectory,"events.json.tmp")
            temp.writeText(array.toString()); temp.renameTo(file)
        } catch (_: Exception) { }
    }
    private fun loadEvents() {
        try {
            val file=File(eventImageDirectory,"events.json"); if(!file.exists()) return
            val array=org.json.JSONArray(file.readText())
            for(i in 0 until array.length()) {
                val o=array.getJSONObject(i); val classification=runCatching { MotionClassification.valueOf(o.optString("classification")) }.getOrDefault(if(o.optBoolean("ambiguous")) MotionClassification.UNCERTAIN else MotionClassification.SINGLE_PASS)
                val trackArray=o.optJSONArray("trackIds") ?: org.json.JSONArray();val trackIds=(0 until trackArray.length()).mapNotNull { trackArray.optLong(it).takeIf { id -> id>0 } }
                val source=MotionEvent(o.getLong("sequence"),o.getLong("eventTimestampNs"),o.getLong("firstFrameTimestampNs"),o.getLong("secondFrameTimestampNs"),MotionDirection.valueOf(o.getString("direction")),o.getDouble("intensity"),o.getInt("regionCount"),o.getBoolean("ambiguous"),classification,o.optString("classificationReason"),trackIds=trackIds,trackState=runCatching { TrackState.valueOf(o.optString("trackState")) }.getOrDefault(TrackState.CROSSED),reassociated=o.optBoolean("reassociated"))
                val e=StoredMotionEvent(o.getLong("sequence"),source,o.getLong("relativeNs"),o.getString("kind"),source.direction,source.intensity,source.regions,source.ambiguous,missing=o.optInt("missing"),photoProfile=o.optString("photoProfile","STANDARD"))
                val photos=o.getJSONArray("photos")
                for(j in 0 until photos.length()) { val p=photos.getJSONObject(j); val fileRef=File(eventImageDirectory,p.getString("file")); if(fileRef.exists()) e.photos.add(StoredPhoto(p.getInt("offsetMs"),p.getLong("requestedTimestampNs"),p.getLong("frameId"),p.getLong("frameTimestampNs"),p.getDouble("effectiveOffsetMs"),p.getDouble("errorMs"),p.getLong("jpegNs"),fileRef,p.optBoolean("reused"),if(p.isNull("diagnostic")) null else readDiagnostic(p.getJSONObject("diagnostic")))) }
                val requests=o.optJSONArray("requests") ?: org.json.JSONArray()
                for(j in 0 until requests.length()) { val r=requests.getJSONObject(j); val requested=r.getLong("requestedTimestampNs")
                    val nullableLong=if(r.isNull("selectedTimestampNs")) null else r.getLong("selectedTimestampNs")
                    e.requests.add(StoredPhotoRequest(r.getInt("offsetMs"),requested,nullableLong,if(r.isNull("frameId")) null else r.getLong("frameId"),
                        if(r.isNull("effectiveOffsetMs")) null else r.getDouble("effectiveOffsetMs"),if(r.isNull("errorMs")) null else r.getDouble("errorMs"),
                        runCatching { PhotoRequestStatus.valueOf(r.getString("status")) }.getOrDefault(PhotoRequestStatus.FAILED),
                        if(r.isNull("reason")) null else runCatching { PhotoFailureReason.valueOf(r.getString("reason")) }.getOrNull(),
                        if(r.isNull("jpegNs")) null else r.getLong("jpegNs"),r.optBoolean("reused"))) }
                events.add(e); eventSequence.updateAndGet { maxOf(it,e.sequence) }
            }
        } catch (_: Exception) { }
    }
    private fun diagnosticToJson(d:MotionFrameDiagnostic):org.json.JSONObject {
        val zone=org.json.JSONArray(listOf(d.zone.left,d.zone.top,d.zone.right,d.zone.bottom))
        val regions=org.json.JSONArray(); d.regions.forEach { regions.put(org.json.JSONObject().put("id",it.temporaryId).put("left",it.left).put("top",it.top).put("right",it.right).put("bottom",it.bottom).put("intensity",it.intensity).put("area",it.areaPercent).put("state",it.state.name)) }
        val events=org.json.JSONArray(); d.events.forEach { events.put(org.json.JSONObject().put("id",it.id).put("timestamp",it.eventTimestampNs).put("direction",it.direction.name).put("x",it.crossingX).put("y",it.crossingY).put("classification",it.classification.name).put("trackIds",org.json.JSONArray(it.trackIds)).put("trackState",it.trackState.name).put("reassociated",it.reassociated)) }
        return org.json.JSONObject().put("zone",zone).put("lineAxis",d.lineAxis.name).put("linePosition",d.linePosition).put("regions",regions).put("events",events)
            .put("imageWidth",d.imageWidth).put("imageHeight",d.imageHeight).put("rotation",d.rotation).put("previewWidth",d.previewWidth).put("previewHeight",d.previewHeight).put("sensorTimestampNs",d.sensorTimestampNs)
    }
    private fun readDiagnostic(o:org.json.JSONObject):MotionFrameDiagnostic {
        val z=o.getJSONArray("zone"); val zone=NormalizedZone(z.getDouble(0).toFloat(),z.getDouble(1).toFloat(),z.getDouble(2).toFloat(),z.getDouble(3).toFloat())
        val regionsJson=o.getJSONArray("regions"); val regions=ArrayList<MotionRegion>()
        for(i in 0 until regionsJson.length()) { val r=regionsJson.getJSONObject(i); regions.add(MotionRegion(r.getLong("id"),r.getDouble("left").toFloat(),r.getDouble("top").toFloat(),r.getDouble("right").toFloat(),r.getDouble("bottom").toFloat(),r.getDouble("intensity"),r.getDouble("area"),runCatching { TrackState.valueOf(r.optString("state")) }.getOrDefault(TrackState.TRACKING))) }
        val eventsJson=o.getJSONArray("events"); val eventList=ArrayList<MotionEvent>()
        for(i in 0 until eventsJson.length()) { val e=eventsJson.getJSONObject(i); val classification=MotionClassification.valueOf(e.getString("classification"));val ids=e.optJSONArray("trackIds")?:org.json.JSONArray();eventList.add(MotionEvent(e.getLong("id"),e.getLong("timestamp"),e.getLong("timestamp"),e.getLong("timestamp"),MotionDirection.valueOf(e.getString("direction")),0.0,regions.size,classification!=MotionClassification.SINGLE_PASS,classification,"",e.getDouble("x").toFloat(),e.getDouble("y").toFloat(),(0 until ids.length()).map { ids.getLong(it) },runCatching { TrackState.valueOf(e.optString("trackState")) }.getOrDefault(TrackState.CROSSED),e.optBoolean("reassociated"))) }
        return MotionFrameDiagnostic(zone,MotionLineAxis.valueOf(o.getString("lineAxis")),o.getDouble("linePosition").toFloat(),regions,eventList,o.getInt("imageWidth"),o.getInt("imageHeight"),o.getInt("rotation"),o.getInt("previewWidth"),o.getInt("previewHeight"),o.getLong("sensorTimestampNs"))
    }

    private fun showEventHistory() {
        val snapshot=synchronized(eventLock) { events.toList() }
        val list=ListView(this)
        list.adapter=object: android.widget.BaseAdapter() {
            override fun getCount()=snapshot.size
            override fun getItem(position:Int)=snapshot[position]
            override fun getItemId(position:Int)=snapshot[position].sequence
            override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup?):View {
                val e=snapshot[position]
                val row=LinearLayout(this@MainActivity).apply { orientation=LinearLayout.HORIZONTAL; setPadding(dp(6),dp(6),dp(6),dp(6)) }
                val thumb=ImageView(this@MainActivity).apply { scaleType=ImageView.ScaleType.CENTER_CROP; layoutParams=LinearLayout.LayoutParams(dp(72),dp(60)); e.photos.firstOrNull()?.let { setImageBitmap(BitmapFactory.decodeFile(it.file.absolutePath)) } }
                row.addView(thumb)
                val previous=snapshot.getOrNull(position-1)
                val comparison=previous?.let { "Δ=${formatMillis(e.source.eventTimestampNs-it.source.eventTimestampNs)} · ${it.direction} → ${e.direction}" } ?: "primo evento"
                row.addView(TextView(this@MainActivity).apply { text="#${e.sequence} +${formatMillis(e.relativeNs)} ${e.kind}\n${e.direction} · $comparison · profilo=${e.photoProfile}\ntracce=${e.source.trackIds} riassociata=${e.source.reassociated} · ${e.source.classificationReason}\nfoto=${e.photos.size} mancanti=${e.missing}"; setPadding(dp(8),0,0,0) })
                return row
            }
        }
        list.setOnItemClickListener { _,_,position,_ -> showEventDetail(snapshot[position]) }
        AlertDialog.Builder(this).setTitle("Storico eventi movimento").setView(list)
            .setNeutralButton("Cancella prove") { _,_ -> confirmClearTrials() }.setPositiveButton("Chiudi",null).show()
    }
    private fun showEventDetail(event: StoredMotionEvent) {
        if(event.photos.isEmpty()) { AlertDialog.Builder(this).setMessage("Evento #${event.sequence}: nessuna immagine disponibile; profilo=${event.photoProfile}; mancanti=${event.missing}\n"+event.requests.joinToString("\n") { "${it.offsetMs}ms: ${it.status} ${it.reason ?: ""}" }).setPositiveButton("OK",null).show(); return }
        var index=event.photos.indices.minByOrNull { kotlin.math.abs(event.photos[it].offsetMs) } ?: 0
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(8),dp(8),dp(8),dp(8)) }
        val view=ImageView(this).apply { adjustViewBounds=true; scaleType=ImageView.ScaleType.FIT_CENTER }
        val overlay=PhotoDiagnosticOverlay(this).apply { visibility=View.GONE }
        val imageFrame=FrameLayout(this).apply { addView(view,FrameLayout.LayoutParams(-1,-1)); addView(overlay,FrameLayout.LayoutParams(-1,-1)) }
        val info=TextView(this)
        val requestInfo=TextView(this).apply { textSize=11f }
        val thumbs=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        fun update() {
            val p=event.photos[index]; val bitmap=BitmapFactory.decodeFile(p.file.absolutePath); view.setImageBitmap(bitmap)
            overlay.bitmapWidth=bitmap?.width ?: 1; overlay.bitmapHeight=bitmap?.height ?: 1
            overlay.data=p.diagnostic?.let(PhotoDiagnosticMapping::map); overlay.invalidate()
            requestInfo.text=event.requests.joinToString("\n") { r -> "offset ${r.offsetMs}ms · richiesto=${r.requestedTimestampNs} · selezionato=${r.selectedTimestampNs ?: "n/d"} · errore=${r.errorMs?.let { "%.3f ms".format(it) } ?: "n/d"} · ${r.status}${r.reason?.let { " ($it)" } ?: ""}${if(r.reused) " · JPEG condiviso" else ""}" }
            info.text="Evento #${event.sequence} · foto ${index+1}/${event.photos.size} · profilo=${event.photoProfile}\ntracce=${event.source.trackIds} direzione=${event.direction} riassociata=${event.source.reassociated}\n${event.source.classification}: ${event.source.classificationReason}\nframe=${p.frameId} ts=${p.frameTimestampNs}\noffset richiesto=${p.offsetMs}ms effettivo=${"%.3f".format(p.effectiveOffsetMs)}ms errore=${"%.3f".format(p.errorMs)}ms JPEG=${formatMillis(p.jpegNs)}"
        }
        view.setOnTouchListener(ZoomTouchListener(view) { scale -> overlay.scaleX=scale;overlay.scaleY=scale })
        root.addView(imageFrame,LinearLayout.LayoutParams(-1,dp(360))); root.addView(info)
        root.addView(requestInfo)
        root.addView(Button(this).apply { text="Mostra/nascondi overlay diagnostico"; setOnClickListener { overlay.visibility=if(overlay.visibility==View.VISIBLE) View.GONE else View.VISIBLE } })
        val nav=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        nav.addView(Button(this).apply { text="‹"; setOnClickListener { index=(index-1+event.photos.size)%event.photos.size; update() } },LinearLayout.LayoutParams(0,dp(48),1f))
        nav.addView(Button(this).apply { text="›"; setOnClickListener { index=(index+1)%event.photos.size; update() } },LinearLayout.LayoutParams(0,dp(48),1f))
        root.addView(nav); event.photos.forEachIndexed { i,p -> thumbs.addView(ImageView(this).apply { setImageBitmap(BitmapFactory.decodeFile(p.file.absolutePath)); scaleType=ImageView.ScaleType.CENTER_CROP; layoutParams=LinearLayout.LayoutParams(dp(64),dp(56)); setOnClickListener { index=i; update() } }) }; root.addView(thumbs)
        update()
        AlertDialog.Builder(this).setTitle(event.kind).setView(root).setPositiveButton("Chiudi",null).show()
    }
    private fun confirmClearTrials() { AlertDialog.Builder(this).setMessage("Cancellare immagini e storico delle prove locali?").setNegativeButton("Annulla",null).setPositiveButton("Cancella") { _,_ -> clearTrials() }.show() }
    private fun clearTrials() {
        if(active || photoSlots.inFlight()>0) { Toast.makeText(this,"Arresta la prova e attendi le immagini pendenti",Toast.LENGTH_LONG).show(); return }
        autoDetecting=false
        try {
            eventIoExecutor.execute {
                synchronized(eventLock) { events.clear(); eventImageDirectory.listFiles()?.forEach { it.delete() } }
                encodedPhotos.clear(); eventSequence.set(0); confirmedEvents.set(0); ambiguousEvents.set(0); uncertainEvents.set(0); singleEvents.set(0); candidateEvents.set(0); imagesObtained.set(0); imageRequests.set(0); missingImages.set(0)
                runOnUiThread { render(); operatorStatus.text="Prove cancellate" }
            }
        } catch(_:java.util.concurrent.RejectedExecutionException) { Toast.makeText(this,"Pulizia storage non disponibile",Toast.LENGTH_SHORT).show() }
    }

    private fun hardwareReport(): String {
        val manager=getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val out=StringBuilder("CAPACITÀ DICHIARATE DAL DISPOSITIVO\n")
        for(id in manager.cameraIdList) try {
            val chars=manager.getCameraCharacteristics(id)
            if(chars.get(CameraCharacteristics.LENS_FACING)!=CameraCharacteristics.LENS_FACING_BACK) continue
            val level=when(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) { CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY->"LEGACY";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED->"LIMITED";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL->"FULL";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3->"LEVEL_3";CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL->"EXTERNAL";else->"UNKNOWN" }
            val map=chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes=map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().sortedByDescending { it.width.toLong()*it.height }
            val fps=chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().joinToString()
            out.append("\nCamera ID $id · supporto $level · timestamp ${chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)}\n")
            out.append("YUV ImageAnalysis compatibili dichiarate: ${sizes.joinToString { s -> "${s.width}x${s.height}(minFrame=${formatMillis(map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888,s)?:0L)})" }}\nAE FPS dichiarati: $fps\n")
            val highSizes=map?.highSpeedVideoSizes.orEmpty()
            out.append("High-speed video: ${highSizes.joinToString { s -> "$s=${map?.getHighSpeedVideoFpsRangesFor(s)?.joinToString()}" }.ifEmpty { "non dichiarato" }}\n")
            out.append("60+ dichiarati: ${chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().any { it.upper>=60 }}\n")
        } catch(e:Exception) { out.append("\nCamera ID $id non accessibile: ${e.message}\n") }
        out.append("\nVERIFICATO NELLO SPIKE: Preview=$previewSize · ImageAnalysis=$actualSize · AE=$observedFps · sorgente=$timestampSource\n")
        out.append("Compatibilità ImageAnalysis: risoluzioni di output YUV dichiarate sopra; configurazione realmente verificata indicata separatamente.")
        return out.toString()
    }
    private fun copyText(label:String,text:String) { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label,text)); Toast.makeText(this,"Report copiato",Toast.LENGTH_SHORT).show() }
    private fun processMemory(): Debug.MemoryInfo = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
    private fun stats(q: ArrayDeque<Long>) = SpikeStatistics.summarize(q.toList())
    private fun render() {
        if (mode.selectedItemPosition == 5 && !detailedDiagnostics) {
            val now=SystemClock.elapsedRealtimeNanos()
            if(cachedMotionStats==null || now-lastMotionStatsUpdateNs>=1_000_000_000L) {
                cachedMotionStats=synchronized(statsLock) { stats(motionAnalysisNs) }; lastMotionStatsUpdateNs=now
            }
            val ms=cachedMotionStats
            val elapsedNow=if(active) now-sessionStart else frozenDurationNs
            val effectiveFps=if(elapsedNow>0) synchronized(statsLock) { (processed-startProcessed)*1e9/elapsedNow } else 0.0
            val counts=synchronized(eventLock) { Pair(events.sumOf { e -> e.requests.count { it.offsetMs==0 && it.status==PhotoRequestStatus.SAVED } },events.sumOf { it.photos.size }) }
            panel.text = "F: ${if(autoDetecting) "rilevamento attivo" else "fermo"} · eventi=${eventSequence.get()} candidati=${candidateEvents.get()} confermati=${confirmedEvents.get()} ambigui=${ambiguousEvents.get()} · immagini ${imagesObtained.get()}/${imageRequests.get()} mancanti=${missingImages.get()} · profilo=${photoProfile.selectedItemPosition.let { if(it<PhotoProfile.entries.size) PhotoProfile.entries[it].name else "Personalizzato" }} · JPEG ${jpegTaskSlots.inFlight()}/30"
            panel.append(" · analisi media=${ms?.let { formatMillis(it.mean) } ?: "n/d"} P95=${ms?.let { formatMillis(it.p95) } ?: "n/d"} max=${ms?.let { formatMillis(it.max) } ?: "n/d"} regioniScartate=${droppedMotionRegions.get()}")
            panel.append(" FPS=${formatFps(effectiveFps)} singoli=${singleEvents.get()} incerti=${uncertainEvents.get()} fotoCentrali=${counts.first}/${eventSequence.get()} fotoTotali=${counts.second}/${imageRequests.get()}")
            return
        }
        val snapshot = synchronized(statsLock) {
            DiagnosticsSnapshot(stats(sensorIntervals), stats(callbackIntervals), stats(sensorAnalyzerDelays),
                received, processed, completed, appDrops, captureResults, captureCorrelated, captureFrameHoles,
                ringLockWaitNs, longGapCount, temporalGaps.toList())
        }
        val s = snapshot.sensor; val c = snapshot.callback; val delay = snapshot.delay
        val elapsed = if (active) SystemClock.elapsedRealtimeNanos() - sessionStart else frozenDurationNs
        val activeSec = elapsed / 1e9; val text = buildString {
            append("Stato: ${if (active) "acquisizione" else "ferma"} | Preview: $previewSize | ImageAnalysis: $actualSize | richiesta: ${resolution.selectedItem}\n")
            append("FPS richiesti: $requestedFps | impostazione: $appliedFps | osservato: $observedFps | range supportati: $fpsRanges | timestamp source: $timestampSource | offset richiesta in dominio sensore${if (sourceRealtime) " (clock confrontabile boottime)" else " (stimato dal callback; non confrontabile con UTC)"}\n")
            append("FPS osservati (callback): ${formatFps(if (activeSec > 0) (snapshot.processed-startProcessed)/activeSec else 0.0)} | ricevuti=${snapshot.received} completati=${snapshot.completed} elaborati=${snapshot.processed} scarti=${snapshot.drops} pendenti=${snapshot.received-snapshot.completed} | durata=${formatMillis(elapsed)} | luminanza ROI=${if (lastLumaMean.isNaN()) "—" else "%.1f".format(lastLumaMean)}\n")
            append("Sensore intervalli ms: ${s?.let { "media=${formatMillis(it.mean * 1_000_000.0)} min=${formatMillis(it.min)} max=${formatMillis(it.max)} p50=${formatMillis(it.p50)} p95=${formatMillis(it.p95)} p99=${formatMillis(it.p99)}" } ?: "nessun dato"} | callback ms: ${c?.let { "media=${formatMillis(it.mean * 1_000_000.0)} min=${formatMillis(it.min)} max=${formatMillis(it.max)} p50=${formatMillis(it.p50)} p95=${formatMillis(it.p95)} p99=${formatMillis(it.p99)}" } ?: "nessun dato"}\n")
            append("Ritardo sensore→analyzer: ${if (sourceRealtime) delay else "non calcolato: clock non confrontabili"}\n")
            val over50 = synchronized(statsLock) { sensorIntervals.count { it > 50_000_000 } }
            val over100 = synchronized(statsLock) { sensorIntervals.count { it > 100_000_000 } }
            val over150 = synchronized(statsLock) { sensorIntervals.count { it > 150_000_000 } }
            val over250 = synchronized(statsLock) { sensorIntervals.count { it > 250_000_000 } }
            append("Intervalli >50=$over50 >100=$over100 >150=$over150 >250=$over250 | >100/min=${if (activeSec > 0) "%.2f".format(snapshot.longGapCount * 60.0 / activeSec) else "0.00"}\n")
            val runtime = Runtime.getRuntime(); val mem = processMemory()
            val (bufferFrames, bufferBytes, bufferCoverage) = synchronized(frames) { Triple(frames.size(), frames.bytesUsed, frames.coverageNs()) }
            append("Buffer: $bufferFrames frame, ${"%.2f".format(bufferBytes/1048576.0)} MiB/${memory.text} MiB, copertura=${formatMillis(bufferCoverage)}\n")
            append("Memoria Java/Kotlin: usata=${"%.2f".format((runtime.totalMemory()-runtime.freeMemory())/1048576.0)} MiB allocata=${"%.2f".format(runtime.totalMemory()/1048576.0)} MiB max=${"%.2f".format(runtime.maxMemory()/1048576.0)} MiB | heap nativo PSS=${"%.2f".format(mem.nativePss/1024.0)} MiB | processo totale PSS=${"%.2f".format(mem.totalPss/1024.0)} MiB\n")
            val runtimeStats = Debug.getRuntimeStats()
            append("GC count=${runtimeStats["art.gc.gc-count"] ?: "n/d"} pause=${runtimeStats["art.gc.gc-time"] ?: "n/d"}ms | CaptureResult=${snapshot.captureResults} correlati=${snapshot.correlated} gapFrameNumberCorrelati=${snapshot.frameHoles} ringLockWait=${formatMillis(snapshot.ringWaitNs)} jpegBusy=$jpegBusy codaJPEG=${jpegExecutor.queue.size}\n")
            val motionStats=synchronized(statsLock) { stats(motionAnalysisNs) }
            append("Movimento analisi media=${motionStats?.let { formatMillis(it.mean) } ?: "n/d"} P95=${motionStats?.let { formatMillis(it.p95) } ?: "n/d"} max=${motionStats?.let { formatMillis(it.max) } ?: "n/d"} · candidati=${candidateEvents.get()} confermati=${confirmedEvents.get()} ambigui=${ambiguousEvents.get()} regioniScartate=${droppedMotionRegions.get()} · immagini richieste/ottenute=${imageRequests.get()}/${imagesObtained.get()} mancanti=${missingImages.get()}\n")
            append("Coda JPEG: capacità=${JpegQueuePolicy.CAPACITY} (riserva accessorie=${JpegQueuePolicy.ACCESSORY_LIMIT}, ${JpegQueuePolicy.CENTRAL_RESERVE} slot centrali) occupazione=${jpegTaskSlots.inFlight()} massimo=${maxJpegDepth.get()} rifiutiCentro=${jpegRejectedCenter.get()} rifiutiAccessori=${jpegRejectedAccessory.get()} centraliFallite=${centerPhotoFailed.get()} accessorieFallite=${accessoryPhotoFailed.get()} attesaMedia=${if(jpegWaitSamples.get()>0) formatMillis(jpegWaitTotalNs.get().toDouble()/jpegWaitSamples.get()) else "n/d"} attesaMassima=${formatMillis(jpegWaitMaxNs.get())} JPEGriusati=${jpegReusedCount.get()} byteFrameProtetti=${protectedFrameBytes.get()}\n")
            val central=synchronized(eventLock) { events.sumOf { e -> e.requests.count { it.offsetMs==0 && it.status==PhotoRequestStatus.SAVED } } }
            val directionCounts=synchronized(eventLock) { events.groupingBy { it.direction }.eachCount() }
            val failures=synchronized(eventLock) { events.flatMap { it.requests }.filter { it.status==PhotoRequestStatus.FAILED }.groupingBy { it.reason ?: PhotoFailureReason.TIMEOUT }.eachCount() }
            append("Eventi: singoli=${singleEvents.get()} possibiliGruppi=${ambiguousEvents.get()} incerti=${uncertainEvents.get()} direzioni=$directionCounts · foto centrali=$central/${eventSequence.get()} · JPEG totali=${imagesObtained.get()}/${imageRequests.get()} · fallimenti=$failures\n")
            val appInfo=packageManager.getPackageInfo(packageName,0)
            val versionCode=if(android.os.Build.VERSION.SDK_INT>=28) appInfo.longVersionCode else appInfo.versionCode.toLong()
            append("Profilo fotografico=${photoProfile.selectedItemPosition.let { if(it<PhotoProfile.entries.size) PhotoProfile.entries[it].name else "Personalizzato" }} offset=$activePhotoOffsets · APK=${appInfo.versionName} ($versionCode) · tracce create=${detector.totalTracksCreated} riassociate=${detector.totalReassociations} · duplicati soppressi=0 (nessun cooldown; evidenze mantenute per traccia)\n")
            append("Perdite stimate: non deducibili con certezza; confrontare gap timestamp sorgente e callback.\n")
            append("Gap temporali >100 ms (ultimi ${snapshot.gaps.size}):\n")
            append(snapshot.gaps.joinToString("\n") { "t+=${formatMillis(it.relativeNs)} gap=${formatMillis(it.intervalNs)} modo=${it.mode} copiaPrec=${formatMillis(it.previousCopyNs)} proxyPrec=${formatMillis(it.previousProxyHoldNs)} JPEGbusy=${it.jpegBusy} coda=${it.jpegQueueDepth} attesa=${formatMillis(it.measuredWaitNs)}" })
            append("\nJPEG:\n${synchronized(jpegResults) { jpegResults.takeLast(8).joinToString("\n") }}\nStress:\n${synchronized(stressResults) { stressResults.takeLast(5).joinToString("\n") }}")
        }; panel.text = text
    }
    private fun copySummary() {
        val previous=detailedDiagnostics
        detailedDiagnostics=true
        render()
        copyText("Native camera spike",panel.text.toString())
        detailedDiagnostics=previous
        panel.visibility=if(mode.selectedItemPosition==5 && !previous) View.GONE else View.VISIBLE
    }
    override fun onPause() { super.onPause(); if (active) { autoDetecting=false; stopCapture(); status("Acquisizione interrotta dal lifecycle; durata congelata") } }
    override fun onDestroy() { autoDetecting=false; cameraExecutor.shutdown(); jpegExecutor.shutdown(); photoScheduler.shutdown(); eventIoExecutor.shutdown(); super.onDestroy() }
}
