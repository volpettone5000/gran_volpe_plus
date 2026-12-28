package it.granvolpe.nativecameraspike

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Local-only replay of legally supplied preview crops; samples are pushed to app external files. */
@RunWith(AndroidJUnit4::class)
class AiPersonPipelineDiagnosticTest {
    private data class Raw(val classes: FloatArray, val scores: FloatArray, val boxes: Array<FloatArray>, val count: Int)
    private data class Prepared(val bytes: ByteArray, val padX: Float, val padY: Float, val drawW: Float, val drawH: Float)

    @Test fun dumpRawOutputsAndCompareRgbWithNv21ForProvidedSamples() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sampleDir=InstrumentationRegistry.getArguments().getString("sampleDir","ai-debug")
        val dir = File(context.getExternalFilesDir(null), sampleDir)
        val names = listOf("preview-02.png", "preview-10.png", "preview-14.png", "preview-24.png", "preview-26.png", "preview-06.png", "preview-08.png")
        val model = context.assets.open(AiPersonDetector.MODEL_ASSET).use { it.readBytes() }
        val mapped = ByteBuffer.allocateDirect(model.size).order(ByteOrder.nativeOrder()).put(model).apply { rewind() }
        Interpreter(mapped, Interpreter.Options().setNumThreads(2)).use { interpreter ->
            val input = interpreter.getInputTensor(0)
            Log.i(TAG, "MODEL sha256_asset_bytes=${model.size} input=${input.shape().contentToString()} type=${input.dataType()} quantScale=${input.quantizationParams().scale} zeroPoint=${input.quantizationParams().zeroPoint}")
            val indexes = (0 until interpreter.outputTensorCount).associateBy { interpreter.getOutputTensor(it).name() }
            val bi = indexes["TFLite_Detection_PostProcess"] ?: error("boxes tensor missing")
            val ci = indexes["TFLite_Detection_PostProcess:1"] ?: error("classes tensor missing")
            val si = indexes["TFLite_Detection_PostProcess:2"] ?: error("scores tensor missing")
            val ni = indexes["TFLite_Detection_PostProcess:3"] ?: error("count tensor missing")
            for (name in names) {
                val file = File(dir, name)
                assertTrue("missing local diagnostic sample: ${file.absolutePath}", file.isFile)
                val bitmap = BitmapFactory.decodeFile(file.absolutePath).copy(Bitmap.Config.ARGB_8888, false)
                try {
                    val direct = prepareRgb(bitmap)
                    val cameraPath = prepareFromNv21(bitmap)
                    saveInput(File(dir, "input-rgb-${name.removePrefix("preview-")}"), direct.bytes)
                    saveInput(File(dir, "input-nv21-${name.removePrefix("preview-")}"), cameraPath.bytes)
                    val rawRgb = run(interpreter, direct.bytes, bi, ci, si, ni)
                    val rawNv21 = run(interpreter, cameraPath.bytes, bi, ci, si, ni)
                    val delta = maxScoreDelta(rawRgb, rawNv21)
                    dump(name, "png_rgb", rawRgb, direct)
                    dump(name, "yuv420_nv21", rawNv21, cameraPath)
                    Log.i(TAG, "COMPARE sample=$name maxScoreDelta=$delta rawCountRgb=${rawRgb.count} rawCountNv21=${rawNv21.count}")
                    val positive = name in setOf("preview-02.png", "preview-10.png", "preview-14.png", "preview-24.png", "preview-26.png")
                    val personConfidence = (0 until rawRgb.count)
                        .filter { rawRgb.classes[it].toInt() == AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX }
                        .maxOfOrNull { rawRgb.scores[it] } ?: 0f
                    assertTrue("$name should ${if (positive) "contain" else "not contain"} a person above threshold; classIndex=${AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX} maxConfidence=$personConfidence",
                        if (positive) personConfidence >= .35f else personConfidence < .35f)
                    verifyProductionPlanesPath(context, bitmap, name, positive, personConfidence)
                } finally { bitmap.recycle() }
            }
        }
    }

    private fun verifyProductionPlanesPath(context: android.content.Context, bitmap: Bitmap, name: String, positive: Boolean, directConfidence: Float) {
        val w = bitmap.width; val h = bitmap.height
        val y = ByteArray(w * h); val u = ByteArray(w * h / 4); val v = ByteArray(w * h / 4)
        for (row in 0 until h) for (col in 0 until w) {
            val color = bitmap.getPixel(col, row); val r = color shr 16 and 255; val g = color shr 8 and 255; val b = color and 255
            y[row * w + col] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte()
        }
        for (row in 0 until h step 2) for (col in 0 until w step 2) {
            val color = bitmap.getPixel(col, row); val r = color shr 16 and 255; val g = color shr 8 and 255; val b = color and 255
            val at = (row / 2) * (w / 2) + col / 2
            u[at] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
            v[at] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
        }
        val latch = CountDownLatch(1); var delivered: AiFrameResult? = null
        AiPersonDetector(context, onResult = { delivered = it; latch.countDown() }).use { detector ->
            detector.inferenceHz = 15
            detector.submitPlanes(java.nio.ByteBuffer.wrap(y), w, 1, java.nio.ByteBuffer.wrap(u), w / 2, 1,
                java.nio.ByteBuffer.wrap(v), w / 2, 1, w, h, 1L, 7L,
                AffineCoordinateTransform(1f, 0f, 0f, 0f, 1f, 0f), w, h)
            assertTrue("CameraX plane path timed out for $name", latch.await(15, TimeUnit.SECONDS))
        }
        val cameraConfidence = delivered!!.people.maxOfOrNull { it.confidence } ?: 0f
        assertTrue("${name} CameraX plane path did not match expected presence (confidence=$cameraConfidence)",
            if (positive) cameraConfidence >= .35f else cameraConfidence < .35f)
        Log.i(TAG, "PLANES sample=$name source=synthetic_packed_YUV420 rowStrideY=$w pixelStrideY=1 rowStrideUV=${w/2} pixelStrideUV=1 directRgbPersonConfidence=$directConfidence planePathPersonConfidence=$cameraConfidence positive=$positive")
    }

    private fun prepareRgb(bitmap: Bitmap): Prepared {
        val ratio = min(300f / bitmap.width, 300f / bitmap.height)
        val drawW = bitmap.width * ratio; val drawH = bitmap.height * ratio
        val padX = (300 - drawW) / 2f; val padY = (300 - drawH) / 2f
        val bytes = ByteArray(300 * 300 * 3)
        for (y in 0 until 300) for (x in 0 until 300) {
            val px = (x - padX) / ratio; val py = (y - padY) / ratio
            val at = (y * 300 + x) * 3
            if (px < 0 || py < 0 || px >= bitmap.width || py >= bitmap.height) continue
            val color = bitmap.getPixel(px.toInt(), py.toInt())
            bytes[at] = ((color shr 16) and 255).toByte()
            bytes[at + 1] = ((color shr 8) and 255).toByte()
            bytes[at + 2] = (color and 255).toByte()
        }
        return Prepared(bytes, padX, padY, drawW, drawH)
    }

    /** Models the app's YUV_420_888 -> VU NV21 -> RGB path with packed, unit-stride planes. */
    private fun prepareFromNv21(bitmap: Bitmap): Prepared {
        val w = bitmap.width; val h = bitmap.height
        require(w % 2 == 0 && h % 2 == 0)
        val yuv = ByteArray(w * h * 3 / 2)
        for (y in 0 until h) for (x in 0 until w) {
            val c = bitmap.getPixel(x, y); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            yuv[y * w + x] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255).toByte()
        }
        for (y in 0 until h step 2) for (x in 0 until w step 2) {
            val c = bitmap.getPixel(x, y); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
            val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
            val at = w * h + (y / 2) * w + x
            yuv[at] = v.coerceIn(0, 255).toByte(); yuv[at + 1] = u.coerceIn(0, 255).toByte()
        }
        val ratio = min(300f / w, 300f / h)
        val drawW = w * ratio; val drawH = h * ratio
        val padX = (300 - drawW) / 2f; val padY = (300 - drawH) / 2f
        val rgb = ByteArray(300 * 300 * 3)
        for (my in 0 until 300) for (mx in 0 until 300) {
            val px = (mx - padX) / ratio; val py = (my - padY) / ratio
            val at = (my * 300 + mx) * 3
            if (px < 0 || py < 0 || px >= w || py >= h) continue
            val ix = px.toInt().coerceIn(0, w - 1); val iy = py.toInt().coerceIn(0, h - 1)
            val yp = yuv[iy * w + ix].toInt() and 255
            val uv = w * h + (iy / 2) * w + (ix / 2) * 2
            val v = (yuv[uv].toInt() and 255) - 128; val u = (yuv[uv + 1].toInt() and 255) - 128
            val c = max(0, yp - 16)
            rgb[at] = ((298 * c + 409 * v + 128 shr 8).coerceIn(0, 255)).toByte()
            rgb[at + 1] = ((298 * c - 100 * u - 208 * v + 128 shr 8).coerceIn(0, 255)).toByte()
            rgb[at + 2] = ((298 * c + 516 * u + 128 shr 8).coerceIn(0, 255)).toByte()
        }
        return Prepared(rgb, padX, padY, drawW, drawH)
    }

    private fun run(interpreter: Interpreter, rgb: ByteArray, bi: Int, ci: Int, si: Int, ni: Int): Raw {
        val input = ByteBuffer.allocateDirect(rgb.size).order(ByteOrder.nativeOrder()).put(rgb).apply { rewind() }
        val capacity = interpreter.getOutputTensor(bi).shape()[1]
        val boxes = Array(1) { Array(capacity) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(capacity) }
        val scores = Array(1) { FloatArray(capacity) }
        val count = FloatArray(1)
        interpreter.runForMultipleInputsOutputs(arrayOf(input), mapOf(bi to boxes, ci to classes, si to scores, ni to count))
        return Raw(classes[0], scores[0], boxes[0], count[0].toInt().coerceIn(0, capacity))
    }

    private fun dump(name: String, path: String, raw: Raw, prepared: Prepared) {
        val classRejected = (0 until raw.count).count { raw.classes[it].toInt() != AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX }
        val confidenceRejected = (0 until raw.count).count { raw.classes[it].toInt() == AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX && raw.scores[it] < .35f }
        val geometryRejected = (0 until raw.count).count {
            val b = raw.boxes[it]; val t = b[0]; val l = b[1]; val bot = b[2]; val r = b[3]
            raw.classes[it].toInt() == AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX && raw.scores[it] >= .35f &&
                (!t.isFinite() || !l.isFinite() || !bot.isFinite() || !r.isFinite() || bot <= t || r <= l)
        }
        val finals = raw.count - classRejected - confidenceRejected - geometryRejected
        val top = (0 until raw.count).maxByOrNull { raw.scores[it] }
        val entries = (0 until raw.count).joinToString(";") { i ->
            val box = raw.boxes[i].joinToString(",") { "%.5f".format(it) }
            val reason = when {
                raw.classes[i].toInt() != AiPersonDetector.PERSON_OUTPUT_CLASS_INDEX -> "class"
                raw.scores[i] < .35f -> "confidence"
                boxGeometryInvalid(raw.boxes[i]) -> "geometry"
                else -> "kept"
            }
            "#$i class=${raw.classes[i]} score=${"%.6f".format(raw.scores[i])} box=[$box] reason=$reason"
        }
        Log.i(TAG, "RAW sample=$name path=$path numDetections=${raw.count} classes=${(0 until raw.count).map { raw.classes[it] }} scores=${(0 until raw.count).map { raw.scores[it] }} boxes=${(0 until raw.count).map { raw.boxes[it].toList() }} best=${top?.let { "index=$it class=${raw.classes[it]} score=${raw.scores[it]} box=${raw.boxes[it].toList()}" } ?: "none"} rejects(class=$classRejected confidence=$confidenceRejected geometry=$geometryRejected) final=$finals")
        Log.i(TAG, "REASONS sample=$name path=$path $entries")
        Log.i(TAG, "INPUT sample=$name path=$path source=720x1078 model=300x300x3 RGB_UINT8 range=0..255 padding=${prepared.padX},${prepared.padY},${300-prepared.drawW-prepared.padX},${300-prepared.drawH-prepared.padY} draw=${prepared.drawW}x${prepared.drawH}")
    }

    private fun boxGeometryInvalid(box: FloatArray): Boolean = !box.all { it.isFinite() } || box[2] <= box[0] || box[3] <= box[1]
    private fun maxScoreDelta(a: Raw, b: Raw): Float = if (a.count != b.count) Float.POSITIVE_INFINITY else (0 until a.count).maxOfOrNull { kotlin.math.abs(a.scores[it] - b.scores[it]) } ?: 0f
    private fun saveInput(file: File, bytes: ByteArray) {
        val bitmap = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        for (y in 0 until 300) for (x in 0 until 300) {
            val at = (y * 300 + x) * 3
            bitmap.setPixel(x, y, (0xff shl 24) or ((bytes[at].toInt() and 255) shl 16) or ((bytes[at + 1].toInt() and 255) shl 8) or (bytes[at + 2].toInt() and 255))
        }
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    companion object { private const val TAG = "AI_DIAG_RAW" }
}
