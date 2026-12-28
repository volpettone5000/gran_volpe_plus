package it.granvolpe.nativecameraspike

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Local, debug-build-only offline replay. It reads only files already on this device. */
class AiDebugActivity : Activity() {
    private data class Input(val rgb: ByteArray, val padX: Float, val padY: Float, val drawW: Float, val drawH: Float)
    private data class Output(val classes: FloatArray, val scores: FloatArray, val boxes: Array<FloatArray>, val count: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread({ runDiagnostic() }, "ai-local-png-diagnostic").start()
    }

    private fun runDiagnostic() {
        try {
            val dir = File(getExternalFilesDir(null), "ai-debug")
            val samples = listOf("preview-02.png", "preview-10.png", "preview-14.png", "preview-24.png", "preview-26.png", "preview-06.png", "preview-08.png")
            val model = assets.open(AiPersonDetector.MODEL_ASSET).use { it.readBytes() }
            val modelBuffer = ByteBuffer.allocateDirect(model.size).order(ByteOrder.nativeOrder()).put(model).apply { rewind() }
            Interpreter(modelBuffer, Interpreter.Options().setNumThreads(2)).use { interpreter ->
                val inputTensor = interpreter.getInputTensor(0)
                Log.i(TAG, "MODEL asset=${AiPersonDetector.MODEL_ASSET} bytes=${model.size} input=${inputTensor.shape().contentToString()} type=${inputTensor.dataType()} scale=${inputTensor.quantizationParams().scale} zeroPoint=${inputTensor.quantizationParams().zeroPoint}")
                val indexes = (0 until interpreter.outputTensorCount).associateBy { interpreter.getOutputTensor(it).name() }
                val bi = indexes["TFLite_Detection_PostProcess"] ?: error("boxes tensor missing")
                val ci = indexes["TFLite_Detection_PostProcess:1"] ?: error("classes tensor missing")
                val si = indexes["TFLite_Detection_PostProcess:2"] ?: error("scores tensor missing")
                val ni = indexes["TFLite_Detection_PostProcess:3"] ?: error("count tensor missing")
                for (name in samples) {
                    val file = File(dir, name)
                    check(file.isFile) { "missing $file" }
                    val bitmap = BitmapFactory.decodeFile(file.path).copy(Bitmap.Config.ARGB_8888, false)
                    try {
                        val rgb = prepare(bitmap)
                        val nv21 = prepareThroughNv21(bitmap)
                        saveInput(File(dir, "input-rgb-${name.removePrefix("preview-")}"), rgb.rgb)
                        saveInput(File(dir, "input-nv21-${name.removePrefix("preview-")}"), nv21.rgb)
                        val directOutput = run(interpreter, rgb.rgb, bi, ci, si, ni)
                        val yuvOutput = run(interpreter, nv21.rgb, bi, ci, si, ni)
                        dump(name, "png_rgb", directOutput, rgb)
                        dump(name, "yuv420_nv21", yuvOutput, nv21)
                        runProductionPlanes(bitmap, name, directOutput)
                        val scoreDelta = if (directOutput.count != yuvOutput.count) Float.POSITIVE_INFINITY else
                            (0 until directOutput.count).maxOfOrNull { abs(directOutput.scores[it] - yuvOutput.scores[it]) } ?: 0f
                        Log.i(TAG, "COMPARE sample=$name maxScoreDelta=$scoreDelta directCount=${directOutput.count} yuvCount=${yuvOutput.count}")
                    } finally { bitmap.recycle() }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "DIAGNOSTIC_FAILED", t)
        } finally { runOnUiThread { finish() } }
    }

    /** Runs the exact detector entry point used by CameraX on equivalent packed YUV planes. */
    private fun runProductionPlanes(bitmap: Bitmap, sample: String, raw: Output) {
        val w = bitmap.width; val h = bitmap.height
        val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
        for (row in 0 until h) for (col in 0 until w) {
            val c = bitmap.getPixel(col, row); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            y[row * w + col] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte()
        }
        for (row in 0 until h step 2) for (col in 0 until w step 2) {
            val c = bitmap.getPixel(col, row); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val at = (row / 2) * (w / 2) + col / 2
            u[at] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
            v[at] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
        }
        val latch = CountDownLatch(1); var delivered: AiFrameResult? = null
        AiPersonDetector(this, onResult = { delivered = it; latch.countDown() }).use { detector ->
            detector.inferenceHz = 15
            detector.submitPlanes(ByteBuffer.wrap(y), w, 1, ByteBuffer.wrap(u), w / 2, 1,
                ByteBuffer.wrap(v), w / 2, 1, w, h, 1L, 7L,
                AffineCoordinateTransform(1f, 0f, 0f, 0f, 1f, 0f), w, h)
            check(latch.await(15, TimeUnit.SECONDS)) { "production planes inference timed out for $sample" }
        }
        val result = delivered ?: error("missing CameraX path output for $sample")
        val confidence = result.people.maxOfOrNull { it.confidence } ?: 0f
        val directPerson = (0 until raw.count).filter { raw.classes[it].toInt() == AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX }.maxOfOrNull { raw.scores[it] } ?: 0f
        val expectedPositive = sample in setOf("preview-02.png", "preview-10.png", "preview-14.png", "preview-24.png", "preview-26.png")
        check(if (expectedPositive) confidence >= .35f else confidence < .35f) {
            "production planes path disagrees for $sample: confidence=$confidence expectedPositive=$expectedPositive"
        }
        Log.i(TAG, "PRODUCTION_PLANES sample=$sample source=YUV_420_888-equivalent rowStrideY=$w pixelStrideY=1 rowStrideUV=${w/2} pixelStrideUV=1 path=AiPersonDetector.submitPlanes directRgbPersonConfidence=$directPerson planePersonConfidence=$confidence people=${result.people.size}")
    }

    private fun prepare(bitmap: Bitmap): Input {
        val ratio = min(300f / bitmap.width, 300f / bitmap.height)
        val drawW = bitmap.width * ratio; val drawH = bitmap.height * ratio
        val padX = (300 - drawW) / 2f; val padY = (300 - drawH) / 2f
        val bytes = ByteArray(300 * 300 * 3)
        for (y in 0 until 300) for (x in 0 until 300) {
            val px = (x - padX) / ratio; val py = (y - padY) / ratio
            if (px < 0 || py < 0 || px >= bitmap.width || py >= bitmap.height) continue
            val color = bitmap.getPixel(px.toInt(), py.toInt()); val at = (y * 300 + x) * 3
            bytes[at] = (color shr 16).toByte(); bytes[at + 1] = (color shr 8).toByte(); bytes[at + 2] = color.toByte()
        }
        return Input(bytes, padX, padY, drawW, drawH)
    }

    /** Same compact VU NV21 layout as YuvCompact.copyInto, then AiPersonDetector's BT.601 decoder. */
    private fun prepareThroughNv21(bitmap: Bitmap): Input {
        val w = bitmap.width; val h = bitmap.height; check(w % 2 == 0 && h % 2 == 0)
        val yPlane = ByteArray(w * h); val uPlane = ByteArray(w * h / 4); val vPlane = ByteArray(w * h / 4)
        for (y in 0 until h) for (x in 0 until w) {
            val c = bitmap.getPixel(x, y); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            yPlane[y * w + x] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte()
        }
        for (y in 0 until h step 2) for (x in 0 until w step 2) {
            val c = bitmap.getPixel(x, y); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
            val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
            val at = (y / 2) * (w / 2) + x / 2
            uPlane[at] = u.coerceIn(0, 255).toByte(); vPlane[at] = v.coerceIn(0, 255).toByte()
        }
        val nv21 = YuvCompact.copy(yPlane, w, 1, uPlane, w / 2, 1, vPlane, w / 2, 1, w, h, false)
        val ratio = min(300f / w, 300f / h); val drawW = w * ratio; val drawH = h * ratio
        val padX = (300 - drawW) / 2f; val padY = (300 - drawH) / 2f; val rgb = ByteArray(300 * 300 * 3)
        for (my in 0 until 300) for (mx in 0 until 300) {
            val px = (mx - padX) / ratio; val py = (my - padY) / ratio
            if (px < 0 || py < 0 || px >= w || py >= h) continue
            val ix = px.toInt().coerceIn(0, w - 1); val iy = py.toInt().coerceIn(0, h - 1)
            val yp = nv21[iy * w + ix].toInt() and 255; val uv = w * h + (iy / 2) * w + (ix / 2) * 2
            val v = (nv21[uv].toInt() and 255) - 128; val u = (nv21[uv + 1].toInt() and 255) - 128; val c = max(0, yp - 16); val at = (my * 300 + mx) * 3
            rgb[at] = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255).toByte()
            rgb[at + 1] = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255).toByte()
            rgb[at + 2] = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255).toByte()
        }
        return Input(rgb, padX, padY, drawW, drawH)
    }

    private fun run(it: Interpreter, rgb: ByteArray, bi: Int, ci: Int, si: Int, ni: Int): Output {
        val input = ByteBuffer.allocateDirect(rgb.size).order(ByteOrder.nativeOrder()).put(rgb).apply { rewind() }
        val capacity = it.getOutputTensor(bi).shape()[1]
        val boxes = Array(1) { Array(capacity) { FloatArray(4) } }; val classes = Array(1) { FloatArray(capacity) }; val scores = Array(1) { FloatArray(capacity) }; val count = FloatArray(1)
        it.runForMultipleInputsOutputs(arrayOf(input), mapOf(bi to boxes, ci to classes, si to scores, ni to count))
        return Output(classes[0], scores[0], boxes[0], count[0].toInt().coerceIn(0, capacity))
    }

    private fun dump(name: String, path: String, o: Output, input: Input) {
        var classRejected = 0; var confidenceRejected = 0; var geometryRejected = 0; var final = 0
        val raw = (0 until o.count).joinToString(";") { i ->
            val b = o.boxes[i]; val geom = b.all { it.isFinite() } && b[2] > b[0] && b[3] > b[1]
            val reason = when { o.classes[i].toInt() != AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX -> { classRejected++; "class" }; o.scores[i] < .35f -> { confidenceRejected++; "confidence" }; !geom -> { geometryRejected++; "geometry" }; else -> { final++; "kept" } }
            "#$i class=${o.classes[i]} confidence=${"%.6f".format(o.scores[i])} box=${b.contentToString()} excludedBy=$reason"
        }
        val best = (0 until o.count).maxByOrNull { o.scores[it] }
        Log.i(TAG, "RAW sample=$name path=$path numDetections=${o.count} classes=${(0 until o.count).map { o.classes[it] }} confidences=${(0 until o.count).map { o.scores[it] }} boxes=${(0 until o.count).map { o.boxes[it].contentToString() }} best=${best?.let { "index=$it class=${o.classes[it]} confidence=${o.scores[it]} box=${o.boxes[it].contentToString()}" } ?: "none"} rejects(class=$classRejected confidence=$confidenceRejected geometry=$geometryRejected) final=$final rawItems={$raw}")
        Log.i(TAG, "INPUT sample=$name path=$path source=${input.drawW/input.drawH} model=300x300x3 RGB UINT8 range=0..255 padding=${input.padX},${input.padY},${300-input.drawW-input.padX},${300-input.drawH-input.padY} draw=${input.drawW}x${input.drawH}")
    }

    private fun saveInput(file: File, rgb: ByteArray) {
        val bitmap = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        for (y in 0 until 300) for (x in 0 until 300) {
            val at = (y * 300 + x) * 3
            bitmap.setPixel(x, y, (0xff shl 24) or ((rgb[at].toInt() and 255) shl 16) or ((rgb[at + 1].toInt() and 255) shl 8) or (rgb[at + 2].toInt() and 255))
        }
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }

    companion object { private const val TAG = "AI_DIAG_RAW" }
}
