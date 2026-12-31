package it.granvolpe.nativecameraspike

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.util.zip.CRC32

const val REPLAY_COLOR_WIDTH = 320
const val REPLAY_COLOR_HEIGHT = 180
const val REPLAY_COLOR_FRAME_BYTES = REPLAY_COLOR_WIDTH * REPLAY_COLOR_HEIGHT * 3 / 2
private const val REPLAY_COLOR_MAGIC = 0x47564346 // GVCF
private const val REPLAY_COLOR_VERSION = 1

data class ReplayColorFrame(
    val sessionId: String,
    val frameId: Long,
    val sensorTimestampNs: Long,
    val sampleElapsedNs: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val rotationDegrees: Int,
    val crop: NormalizedCrop,
    val previewToImage: AffineCoordinateTransform?,
    val payloadOffset: Long,
    val payload: ByteArray,
    val crc32: Long,
    val previewWidth:Int=0,
    val previewHeight:Int=0
)

/** Versioned I420 frames. Sensor samples are resized before model-specific preprocessing. */
object ReplayColorFrameCodec {
    fun copyI420(
        y: ByteBuffer, yRowStride: Int, yPixelStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        sourceWidth: Int, sourceHeight: Int, destination: ByteArray
    ) {
        require(sourceWidth > 0 && sourceHeight > 0 && sourceWidth % 2 == 0 && sourceHeight % 2 == 0)
        require(destination.size >= REPLAY_COLOR_FRAME_BYTES)
        require(yRowStride > 0 && yPixelStride > 0 && uRowStride > 0 && uPixelStride > 0 && vRowStride > 0 && vPixelStride > 0)
        val yp = y.duplicate(); val up = u.duplicate(); val vp = v.duplicate()
        val yBase = yp.position(); val uBase = up.position(); val vBase = vp.position()
        for (dy in 0 until REPLAY_COLOR_HEIGHT) {
            val sy = (dy.toLong() * sourceHeight / REPLAY_COLOR_HEIGHT).toInt().coerceIn(0, sourceHeight - 1)
            for (dx in 0 until REPLAY_COLOR_WIDTH) {
                val sx = (dx.toLong() * sourceWidth / REPLAY_COLOR_WIDTH).toInt().coerceIn(0, sourceWidth - 1)
                destination[dy * REPLAY_COLOR_WIDTH + dx] = yp.get(yBase + sy * yRowStride + sx * yPixelStride)
            }
        }
        val chromaOffset = REPLAY_COLOR_WIDTH * REPLAY_COLOR_HEIGHT
        val outChromaWidth = REPLAY_COLOR_WIDTH / 2
        val outChromaHeight = REPLAY_COLOR_HEIGHT / 2
        val sourceChromaWidth = sourceWidth / 2
        val sourceChromaHeight = sourceHeight / 2
        val uOffset = chromaOffset
        val vOffset = uOffset + outChromaWidth * outChromaHeight
        for (cy in 0 until outChromaHeight) {
            val sy = (cy.toLong() * sourceChromaHeight / outChromaHeight).toInt().coerceIn(0, sourceChromaHeight - 1)
            for (cx in 0 until outChromaWidth) {
                val sx = (cx.toLong() * sourceChromaWidth / outChromaWidth).toInt().coerceIn(0, sourceChromaWidth - 1)
                destination[uOffset + cy * outChromaWidth + cx] = up.get(uBase + sy * uRowStride + sx * uPixelStride)
                destination[vOffset + cy * outChromaWidth + cx] = vp.get(vBase + sy * vRowStride + sx * vPixelStride)
            }
        }
    }

    fun writeHeader(output: DataOutputStream) {
        output.writeInt(REPLAY_COLOR_MAGIC); output.writeInt(REPLAY_COLOR_VERSION)
        output.writeInt(REPLAY_COLOR_WIDTH); output.writeInt(REPLAY_COLOR_HEIGHT); output.writeInt(1) // I420
    }

    fun readHeader(input: DataInputStream) {
        require(input.readInt() == REPLAY_COLOR_MAGIC) { "Color replay magic mismatch" }
        require(input.readInt() == REPLAY_COLOR_VERSION) { "Unsupported color replay version" }
        require(input.readInt() == REPLAY_COLOR_WIDTH && input.readInt() == REPLAY_COLOR_HEIGHT) { "Unexpected color replay size" }
        require(input.readInt() == 1) { "Unsupported color replay pixel format" }
    }

    fun crc32(payload: ByteArray): Long = CRC32().also { it.update(payload) }.value

    fun writeFrame(output: DataOutputStream, frame: ReplayColorFrame): Long {
        require(frame.payload.size == REPLAY_COLOR_FRAME_BYTES)
        val start = output.size().toLong()
        output.writeUTF(frame.sessionId)
        output.writeLong(frame.frameId); output.writeLong(frame.sensorTimestampNs); output.writeLong(frame.sampleElapsedNs)
        output.writeInt(frame.sourceWidth); output.writeInt(frame.sourceHeight);output.writeInt(frame.previewWidth);output.writeInt(frame.previewHeight);output.writeInt(frame.rotationDegrees)
        output.writeFloat(frame.crop.left); output.writeFloat(frame.crop.top); output.writeFloat(frame.crop.right); output.writeFloat(frame.crop.bottom)
        val transform = frame.previewToImage
        output.writeBoolean(transform != null)
        if (transform != null) {
            output.writeFloat(transform.scaleX); output.writeFloat(transform.skewX); output.writeFloat(transform.translateX)
            output.writeFloat(transform.skewY); output.writeFloat(transform.scaleY); output.writeFloat(transform.translateY)
        }
        val crc = crc32(frame.payload)
        output.writeInt(frame.payload.size); output.writeInt(crc.toInt()); output.write(frame.payload)
        return start
    }

    fun readFrame(input: DataInputStream, payloadOffset: Long = -1): ReplayColorFrame? {
        val sessionId = try { input.readUTF() } catch (_: EOFException) { return null }
        val frameId = input.readLong(); val timestamp = input.readLong(); val elapsed = input.readLong()
        val sourceWidth = input.readInt(); val sourceHeight = input.readInt();val previewWidth=input.readInt();val previewHeight=input.readInt(); val rotation = input.readInt()
        val crop = NormalizedCrop(input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat())
        val transform = if (input.readBoolean()) AffineCoordinateTransform(input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat()) else null
        val size = input.readInt(); val expectedCrc = input.readInt().toLong() and 0xffffffffL
        require(size == REPLAY_COLOR_FRAME_BYTES) { "Invalid color frame payload size $size" }
        val payload = ByteArray(size); input.readFully(payload)
        val actualCrc = crc32(payload)
        require(actualCrc == expectedCrc) { "Color frame CRC mismatch at frameId $frameId" }
        return ReplayColorFrame(sessionId, frameId, timestamp, elapsed, sourceWidth, sourceHeight, rotation, crop, transform,
            payloadOffset, payload, actualCrc,previewWidth,previewHeight)
    }
}
