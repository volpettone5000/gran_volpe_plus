package it.granvolpe.nativecameraspike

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
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var panel: TextView
    private lateinit var image: ImageView
    private lateinit var resolution: Spinner
    private lateinit var mode: Spinner
    private lateinit var fps: Spinner
    private lateinit var offset: Spinner
    private lateinit var duration: Spinner
    private lateinit var bufferType: Spinner
    private lateinit var memory: EditText
    private lateinit var roi: EditText
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val copyExecutor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8), ThreadPoolExecutor.AbortPolicy())
    private val statsExecutor = Executors.newSingleThreadScheduledExecutor()
    private val frames = FrameRingBuffer(1_000_000_000L, 64L * 1024 * 1024)
    private val frameId = AtomicLong()
    private val sensorIntervals = ArrayDeque<Long>()
    private val callbackIntervals = ArrayDeque<Long>()
    private val sensorAnalyzerDelays = ArrayDeque<Long>()
    private var prevSensor = 0L; private var prevCallback = 0L
    private var received = 0L; private var processed = 0L; private var appDrops = 0L
    private var active = false; private var sessionStart = 0L; private var lastUi = 0L
    private var frozenDurationNs = 0L
    private var startProcessed = 0L
    @Volatile private var lastLumaMean = Double.NaN
    private var actualSize = "—"; private var requestedFps = "Auto"; private var fpsRanges = "—"; private var timestampSource = "—"
    private var appliedFps = "Auto"
    private val jpegResults = mutableListOf<String>(); private val stressResults = mutableListOf<String>()
    private var lastJpeg: File? = null
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var sensorToElapsedOffsetNs = 0L
    @Volatile private var sourceRealtime = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) initializeCamera() else status("Permesso camera necessario") }

    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); makeUi(); if (hasPermission()) initializeCamera() else permission.launch(Manifest.permission.CAMERA) }
    private fun hasPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun makeUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        root.addView(preview, LinearLayout.LayoutParams(-1, dp(210)))
        val scroll = ScrollView(this); val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(8)) }
        scroll.addView(controls); root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        fun label(text: String) { controls.addView(TextView(this).apply { this.text = text; textSize = 12f }) }
        fun spinner(items: List<String>): Spinner = Spinner(this).also { val a = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items); it.adapter = a; controls.addView(it) }
        label("Risoluzione richiesta"); resolution = spinner(listOf("640x480", "1280x720", "1920x1080")); resolution.setSelection(1)
        label("Modalità"); mode = spinner(listOf("A — Stream puro", "B — Luminanza", "C — Buffer circolare", "D — Estrazione JPEG", "E — Stress cinque passaggi")); mode.setSelection(3)
        label("Target FPS"); fps = spinner(listOf("Auto", "30 FPS", "60 FPS"))
        label("Durata buffer / Offset estrazione (ms)"); duration = spinner(listOf("500", "1000", "2000")); duration.setSelection(1); offset = spinner(listOf("0", "100", "250", "500", "1000"))
        label("Buffer"); bufferType = spinner(listOf("Solo luminanza", "Completo a colori"))
        memory = EditText(this).apply { hint = "Limite memoria buffer MiB"; setText("64"); inputType = 2 }; controls.addView(memory)
        roi = EditText(this).apply { hint = "ROI centrale: percentuale (default 100)"; setText("100"); inputType = 2 }; controls.addView(roi)
        val buttons = LinearLayout(this)
        fun button(text: String, action: () -> Unit) { buttons.addView(Button(this).apply { this.text = text; setOnClickListener { action() } }, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        button("Avvia") { startCapture() }; button("Arresta") { stopCapture() }; button("Azzera") { resetStats() }; controls.addView(buttons)
        val actions = LinearLayout(this)
        fun act(text: String, action: () -> Unit) { actions.addView(Button(this).apply { this.text = text; textSize = 10f; setOnClickListener { action() } }, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        act("Estrai") { extractSelected() }; act("5 passaggi") { simulateGroup() }; act("Copia riepilogo") { copySummary() }; controls.addView(actions)
        image = ImageView(this).apply { adjustViewBounds = true }; controls.addView(image, LinearLayout.LayoutParams(-1, dp(160)))
        panel = TextView(this).apply { textSize = 11f; setTextIsSelectable(true) }; controls.addView(panel); setContentView(root); render()
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun status(s: String) { runOnUiThread { panel.text = s } }
    private fun initializeCamera() { ProcessCameraProvider.getInstance(this).addListener({ cameraProvider = ProcessCameraProvider.getInstance(this).get(); status("CameraX pronta. Premi Avvia per iniziare.") }, ContextCompat.getMainExecutor(this)) }

    private fun startCapture() {
        val provider = cameraProvider ?: return
        if (active) return
        val size = when (resolution.selectedItemPosition) { 0 -> android.util.Size(640, 480); 2 -> android.util.Size(1920, 1080); else -> android.util.Size(1280, 720) }
        requestedFps = fps.selectedItem.toString()
        val pBuilder = Preview.Builder().setTargetResolution(size)
        val aBuilder = ImageAnalysis.Builder().setTargetResolution(size).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        val target = when (fps.selectedItemPosition) { 1 -> 30; 2 -> 60; else -> 0 }
        val manager = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val backId = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val available = backId?.let { manager.getCameraCharacteristics(it).get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() }.orEmpty()
        fpsRanges = available.joinToString().ifEmpty { "non esposti" }
        val selectedRange = available.firstOrNull { it.upper == target }
        if (target > 0 && selectedRange != null) {
            appliedFps = "$selectedRange (limite $target FPS)"
            Camera2Interop.Extender(pBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
            Camera2Interop.Extender(aBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selectedRange)
        } else appliedFps = "Auto (range non supportato)"
        val p = pBuilder.build(); p.setSurfaceProvider(preview.surfaceProvider)
        val analyzer = aBuilder.build()
        analyzer.setAnalyzer(cameraExecutor) { proxy ->
            val entered = SystemClock.elapsedRealtimeNanos(); val sensor = proxy.imageInfo.timestamp
            try {
                synchronized(this) {
                    received++
                    if (prevSensor > 0 && sensor > prevSensor) addInterval(sensorIntervals, sensor - prevSensor)
                    if (prevCallback > 0 && entered > prevCallback) addInterval(callbackIntervals, entered - prevCallback)
                    if (sourceRealtime && entered >= sensor) addInterval(sensorAnalyzerDelays, entered - sensor)
                    prevSensor = sensor; prevCallback = entered
                    sensorToElapsedOffsetNs = entered - sensor
                }
                if (mode.selectedItemPosition == 1) {
                    val img = proxy.image ?: return@setAnalyzer
                    val plane = img.planes[0]; val buf = plane.buffer.duplicate(); val pct = (roi.text.toString().toIntOrNull() ?: 100).coerceIn(1,100) / 100.0
                    val rw = (img.width * pct).toInt().coerceAtLeast(1); val rh = (img.height * pct).toInt().coerceAtLeast(1)
                    val left = (img.width-rw)/2; val top = (img.height-rh)/2; var sum = 0L; var count = 0L
                    for (y in top until top+rh step 2) for (x in left until left+rw step 2) { sum += buf.get(y*plane.rowStride+x*plane.pixelStride).toInt() and 255; count++ }
                    lastLumaMean = if (count > 0) sum.toDouble()/count else Double.NaN
                } else if (mode.selectedItemPosition in 2..4) {
                    val img = proxy.image ?: return@setAnalyzer
                    val luma = bufferType.selectedItemPosition == 0 && mode.selectedItemPosition == 2
                    val copyBegin = SystemClock.elapsedRealtimeNanos()
                    val pixelCount = img.width * img.height
                    val needed = if (luma) pixelCount else pixelCount + pixelCount / 2
                    val bytes = synchronized(frames) { frames.acquireBuffer(needed) }
                    YuvCompact.copyInto(img.planes[0].buffer, img.planes[0].rowStride, img.planes[0].pixelStride,
                        img.planes[1].buffer, img.planes[1].rowStride, img.planes[1].pixelStride,
                        img.planes[2].buffer, img.planes[2].rowStride, img.planes[2].pixelStride,
                        img.width, img.height, luma, bytes)
                    val copyNs = SystemClock.elapsedRealtimeNanos() - copyBegin
                    val b = BufferedFrame(frameId.incrementAndGet(), sensor, entered, img.width, img.height, bytes, luma, copyNs, proxy.imageInfo.rotationDegrees)
                    synchronized(frames) { frames.durationNs = duration.selectedItem.toString().toLong() * 1_000_000L; frames.maxBytes = (memory.text.toString().toLongOrNull() ?: 64) * 1024 * 1024; frames.add(b) }
                }
                processed++
            } catch (_: Throwable) { synchronized(this) { appDrops++ } }
            finally { proxy.close() }
            val now = SystemClock.elapsedRealtimeNanos(); if (now - lastUi > 1_000_000_000L) { lastUi = now; runOnUiThread { render() } }
        }
        provider.unbindAll()
        try {
            val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p, analyzer)
            val c2 = Camera2CameraInfo.from(camera.cameraInfo)
            val chars = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            fpsRanges = chars?.joinToString() ?: "non esposti"
            timestampSource = when (c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) { CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME (boottime)"; CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"; else -> "non dichiarato" }
            sourceRealtime = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            sessionStart = SystemClock.elapsedRealtimeNanos(); frozenDurationNs = 0; startProcessed = processed; active = true; window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); render()
            preview.post { actualSize = "${analyzer.resolutionInfo?.resolution?.width}x${analyzer.resolutionInfo?.resolution?.height}"; render() }
        } catch (e: Exception) { status("Avvio CameraX fallito: ${e.message}") }
    }
    private fun addInterval(q: ArrayDeque<Long>, v: Long) { q.addLast(v); while (q.size > 20000) q.removeFirst() }
    private fun stopCapture() { if (!active) return; frozenDurationNs = SystemClock.elapsedRealtimeNanos() - sessionStart; active = false; prevSensor = 0; prevCallback = 0; cameraProvider?.unbindAll(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); render() }
    private fun resetStats() { stopCapture(); synchronized(this) { received = 0; processed = 0; appDrops = 0; sensorIntervals.clear(); callbackIntervals.clear(); sensorAnalyzerDelays.clear(); prevSensor = 0; prevCallback = 0 }; frozenDurationNs = 0; frames.clear(); jpegResults.clear(); stressResults.clear(); render() }

    private fun extractSelected(requestedNs: Long = estimatedSensorNow() - offset.selectedItem.toString().toLong() * 1_000_000L, label: String = "manual") {
        val requestAt = SystemClock.elapsedRealtimeNanos()
        try { copyExecutor.execute {
            val totalStart = SystemClock.elapsedRealtimeNanos()
            val selectionStart = SystemClock.elapsedRealtimeNanos()
            val chosen = synchronized(frames) { frames.nearest(requestedNs)?.let { it.copy(frame = it.frame.copy(bytes = it.frame.bytes.copyOf())) } }
            if (chosen == null) {
                synchronized(jpegResults) { jpegResults.add("$label: istante non coperto dal buffer") }
                runOnUiThread { render() }; return@execute
            }
            val selected = chosen.frame
            val extractionCopyNs = SystemClock.elapsedRealtimeNanos() - selectionStart
            val conversionStart = SystemClock.elapsedRealtimeNanos()
            val nv21 = if (selected.luminanceOnly) null else selected.bytes
            val out = ByteArrayOutputStream()
            val yuv = nv21?.let { YuvImage(it, ImageFormat.NV21, selected.width, selected.height, null) }
            val rect = Rect(0, 0, selected.width, selected.height)
            val jpegStart = SystemClock.elapsedRealtimeNanos(); yuv?.compressToJpeg(rect, 90, out)
            var jpegBytes = out.toByteArray(); var jpegNs = SystemClock.elapsedRealtimeNanos() - jpegStart
            if (jpegBytes.isNotEmpty() && selected.rotationDegrees % 360 != 0) {
                val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (bitmap != null) {
                    val matrix = Matrix().apply { postRotate(selected.rotationDegrees.toFloat()) }
                    val rotated = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    val oriented = ByteArrayOutputStream(); val rotateJpegStart = SystemClock.elapsedRealtimeNanos()
                    rotated.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, oriented)
                    jpegNs += SystemClock.elapsedRealtimeNanos() - rotateJpegStart
                    jpegBytes = oriented.toByteArray(); bitmap.recycle(); if (rotated !== bitmap) rotated.recycle()
                }
            }
            val conversionNs = SystemClock.elapsedRealtimeNanos() - conversionStart - jpegNs
            val writeStart = SystemClock.elapsedRealtimeNanos(); val file = File(cacheDir, "frame-${selected.id}.jpg")
            if (jpegBytes.isNotEmpty()) file.writeBytes(jpegBytes)
            val writeNs = SystemClock.elapsedRealtimeNanos() - writeStart; val total = SystemClock.elapsedRealtimeNanos() - totalStart
            val requestedOffsetMs = (estimatedSensorNow() - requestedNs) / 1e6
            val effectiveOffsetMs = (estimatedSensorNow() - selected.sensorNs) / 1e6
            val result = "${label}: offset richiesto=${requestedOffsetMs}ms effettivo=${effectiveOffsetMs}ms errore=${chosen.errorNs / 1e6}ms richiestoTs=${requestedNs}ns selezionatoTs=${selected.sensorNs}ns frame=${selected.id} selezione=${(selectionStart-requestAt)/1e6}ms copia estrazione=${extractionCopyNs/1e6}ms copia buffer=${selected.copyNs/1e6}ms conversione/orientamento=${conversionNs/1e6}ms compressione JPEG=${jpegNs/1e6}ms scrittura=${writeNs/1e6}ms totale=${total/1e6}ms"
            synchronized(jpegResults) { jpegResults.add(result) }
            if (file.exists() && file.length() > 0) runOnUiThread { lastJpeg = file; image.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath)); render() } else runOnUiThread { render() }
        } } catch (_: java.util.concurrent.RejectedExecutionException) { jpegResults.add("$label: worker pieno, richiesta rifiutata"); render() }
    }
    private fun estimatedSensorNow(): Long = if (sourceRealtime) SystemClock.elapsedRealtimeNanos() else SystemClock.elapsedRealtimeNanos() - sensorToElapsedOffsetNs
    private fun simulateGroup() {
        val base = estimatedSensorNow() - 470_000_000L
        val ids = mutableListOf<Long>(); val errors = mutableListOf<Long>()
        for ((i, t) in groupOffsets(base).withIndex()) {
            val chosen = synchronized(frames) { frames.nearest(t) }
            if (chosen == null) stressResults.add("richiesta ${i+1}: scoperta").also { } else { ids.add(chosen.frame.id); errors.add(chosen.errorNs); extractSelected(t, "stress-${i+1}") }
        }
        stressResults.add("soddisfatte=${ids.size}/5 distinti=${ids.distinct().size} erroriMs=${errors.map { it/1e6 }}"); render()
    }
    private fun memoryUsed(): Long = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    private fun stats(q: ArrayDeque<Long>) = SpikeStatistics.summarize(q.toList())
    private fun render() {
        val s = stats(sensorIntervals); val c = stats(callbackIntervals); val delay = stats(sensorAnalyzerDelays); val elapsed = if (active) SystemClock.elapsedRealtimeNanos() - sessionStart else frozenDurationNs
        val activeSec = elapsed / 1e9; val text = buildString {
            append("Stato: ${if (active) "acquisizione" else "ferma"} | effettiva: $actualSize | richiesta: ${resolution.selectedItem}\n")
            append("FPS richiesti: $requestedFps | impostazione: $appliedFps | range supportati: $fpsRanges | timestamp source: $timestampSource | offset richiesta in dominio sensore${if (sourceRealtime) " (clock confrontabile boottime)" else " (stimato dal callback; non confrontabile con UTC)"}\n")
            append("FPS osservati (callback): ${if (activeSec > 0) (processed-startProcessed)/activeSec else 0.0} | ricevuti=$received elaborati=$processed scarti app=$appDrops | durata=${activeSec}s | luminanza ROI=${if (lastLumaMean.isNaN()) "—" else "%.1f".format(lastLumaMean)}\n")
            append("Sensore intervalli ms: $s | callback ms: $c\n")
            append("Ritardo sensore→analyzer: ${if (sourceRealtime) delay else "non calcolato: clock non confrontabili"}\n")
            append(" >50/${sensorIntervals.count { it > 50_000_000 }} >100/${sensorIntervals.count { it > 100_000_000 }} >150/${sensorIntervals.count { it > 150_000_000 }} >250/${sensorIntervals.count { it > 250_000_000 }}\n")
            append("Buffer: ${frames.size()} frame, ${frames.bytesUsed/1048576.0} MiB/${memory.text} MiB, copertura=${frames.coverageNs()/1e6}ms | processo=${memoryUsed()/1048576} MiB\n")
            append("Perdite stimate: non deducibili con certezza; confrontare gap timestamp sorgente e callback.\n")
            append("JPEG:\n${synchronized(jpegResults) { jpegResults.takeLast(8).joinToString("\n") }}\nStress:\n${stressResults.takeLast(5).joinToString("\n")}")
        }; panel.text = text
    }
    private fun copySummary() { val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager; cm.setPrimaryClip(ClipData.newPlainText("Native camera spike", panel.text)); Toast.makeText(this, "Riepilogo copiato", Toast.LENGTH_SHORT).show() }
    override fun onPause() { super.onPause(); if (active) { stopCapture(); status("Acquisizione interrotta dal lifecycle; durata congelata") } }
    override fun onDestroy() { cameraExecutor.shutdown(); copyExecutor.shutdown(); statsExecutor.shutdown(); super.onDestroy() }
}
