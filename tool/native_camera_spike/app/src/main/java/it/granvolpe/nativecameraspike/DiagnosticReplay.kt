package it.granvolpe.nativecameraspike

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

const val DIAGNOSTIC_REPLAY_SCHEMA_V1 = 1
private const val REPLAY_MAGIC = 0x47565250 // GVRP
private const val MAX_REPLAY_FRAMES = 120_000
private const val MAX_REPLAY_OBSERVATIONS_PER_FRAME = 128
private const val MAX_REPLAY_CROSSINGS_PER_FRAME = 32
private const val MAX_REPLAY_TRAJECTORY_POINTS = 64
private const val MAX_REPLAY_FILE_BYTES = 64 * 1024 * 1024

data class ReplayGeometry(
    val imageWidth:Int,val imageHeight:Int,val rotationDegrees:Int,val previewWidth:Int,val previewHeight:Int,
    val crop:NormalizedCrop,val previewToImage:AffineCoordinateTransform?
)
data class ReplayConfiguration(
    val zone:NormalizedZone,val finishLine:FinishLine,val crossingMode:CrossingMode,
    val sensitivity:Int,val minimumAreaPercent:Int,val sampleStep:Int,val cellSize:Int,
    val confirmationFrames:Int,val lowerReferencePercent:Int,val lineHysteresis:Float
)
data class ReplayObservation(
    val trackId:Long,val bounds:NormalizedZone,val reference:NormalizedPoint,val state:TrackState,
    val origin:ObservationOrigin,val confidence:Double?,val previousReference:NormalizedPoint,
    val velocityX:Float,val velocityY:Float,val stableSide:Int,val trajectory:List<NormalizedPoint>
)
data class ReplayCrossing(
    val eventId:Long,val timestampNs:Long,val firstFrameTimestampNs:Long,val secondFrameTimestampNs:Long,
    val direction:MotionDirection,val point:NormalizedPoint,val trackIds:List<Long>,
    val classification:MotionClassification,val reason:String,val previousSide:Int,val nextSide:Int
)
data class ReplayObservationFrame(
    val frameId:Long,val sensorTimestampNs:Long,val observations:List<ReplayObservation>,val crossings:List<ReplayCrossing>
)
data class DiagnosticReplaySession(
    val schemaVersion:Int=DIAGNOSTIC_REPLAY_SCHEMA_V1,val sessionId:String,val engineVersion:String,
    val configuration:ReplayConfiguration,val geometry:ReplayGeometry,val frames:List<ReplayObservationFrame>
)

/** Versioned, bounded replay of detector observations; it deliberately stores no pixel frames. */
object DiagnosticReplayCodec {
    fun write(file:File,session:DiagnosticReplaySession) {
        val encoded=encode(session);require(encoded.size<=MAX_REPLAY_FILE_BYTES) { "Replay exceeds 64 MiB limit" }
        file.parentFile?.mkdirs();file.writeBytes(encoded)
    }
    fun read(file:File):DiagnosticReplaySession {
        require(file.isFile && file.length()<=MAX_REPLAY_FILE_BYTES) { "Replay file missing or exceeds 64 MiB limit" }
        return decode(file.readBytes())
    }
    fun encode(session:DiagnosticReplaySession):ByteArray {
        require(session.schemaVersion==DIAGNOSTIC_REPLAY_SCHEMA_V1)
        require(session.sessionId.isNotBlank() && session.engineVersion.isNotBlank())
        require(session.frames.size<=MAX_REPLAY_FRAMES)
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(REPLAY_MAGIC);out.writeInt(session.schemaVersion);out.writeUTF(session.sessionId);out.writeUTF(session.engineVersion)
            writeConfiguration(out,session.configuration);writeGeometry(out,session.geometry);out.writeInt(session.frames.size)
            session.frames.forEach { frame ->
                require(frame.frameId>=0 && frame.sensorTimestampNs>=0)
                require(frame.observations.size<=MAX_REPLAY_OBSERVATIONS_PER_FRAME && frame.crossings.size<=MAX_REPLAY_CROSSINGS_PER_FRAME)
                out.writeLong(frame.frameId);out.writeLong(frame.sensorTimestampNs);out.writeInt(frame.observations.size)
                frame.observations.forEach { observation ->
                    require(observation.trajectory.size<=MAX_REPLAY_TRAJECTORY_POINTS)
                    out.writeLong(observation.trackId);writeZone(out,observation.bounds);writePoint(out,observation.reference)
                    out.writeUTF(observation.state.name);out.writeUTF(observation.origin.name)
                    out.writeBoolean(observation.confidence!=null);observation.confidence?.let(out::writeDouble)
                    writePoint(out,observation.previousReference);out.writeFloat(observation.velocityX);out.writeFloat(observation.velocityY)
                    out.writeInt(observation.stableSide);out.writeInt(observation.trajectory.size);observation.trajectory.forEach { writePoint(out,it) }
                }
                out.writeInt(frame.crossings.size)
                frame.crossings.forEach { crossing ->
                    out.writeLong(crossing.eventId);out.writeLong(crossing.timestampNs);out.writeLong(crossing.firstFrameTimestampNs);out.writeLong(crossing.secondFrameTimestampNs)
                    out.writeUTF(crossing.direction.name);writePoint(out,crossing.point);out.writeInt(crossing.trackIds.size);crossing.trackIds.forEach(out::writeLong)
                    out.writeUTF(crossing.classification.name);out.writeUTF(crossing.reason);out.writeInt(crossing.previousSide);out.writeInt(crossing.nextSide)
                }
            }
        }
        return bytes.toByteArray().also { require(it.size<=MAX_REPLAY_FILE_BYTES) { "Replay exceeds 64 MiB limit" } }
    }

    fun decode(bytes:ByteArray):DiagnosticReplaySession = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        require(input.readInt()==REPLAY_MAGIC) { "Invalid diagnostic replay magic" }
        val schema=input.readInt();require(schema==DIAGNOSTIC_REPLAY_SCHEMA_V1) { "Unsupported diagnostic replay schema $schema" }
        val sessionId=input.readUTF();val engine=input.readUTF();val config=readConfiguration(input);val geometry=readGeometry(input)
        val frameCount=boundedCount(input.readInt(),MAX_REPLAY_FRAMES,"frames")
        val frames=ArrayList<ReplayObservationFrame>(frameCount)
        repeat(frameCount) {
            val id=input.readLong();val timestamp=input.readLong();require(id>=0 && timestamp>=0)
            val observationCount=boundedCount(input.readInt(),MAX_REPLAY_OBSERVATIONS_PER_FRAME,"observations")
            val observations=ArrayList<ReplayObservation>(observationCount)
            repeat(observationCount) {
                val track=input.readLong();val box=readZone(input);val reference=readPoint(input)
                val state=TrackState.valueOf(input.readUTF());val origin=ObservationOrigin.valueOf(input.readUTF())
                val confidence=if(input.readBoolean()) input.readDouble().also { require(it in 0.0..1.0) } else null
                val previous=readPoint(input);val vx=input.readFloat();val vy=input.readFloat();val side=input.readInt();require(side in -1..1)
                val pathCount=boundedCount(input.readInt(),MAX_REPLAY_TRAJECTORY_POINTS,"trajectory")
                observations.add(ReplayObservation(track,box,reference,state,origin,confidence,previous,vx,vy,side,List(pathCount) { readPoint(input) }))
            }
            val crossingCount=boundedCount(input.readInt(),MAX_REPLAY_CROSSINGS_PER_FRAME,"crossings")
            val crossings=ArrayList<ReplayCrossing>(crossingCount)
            repeat(crossingCount) {
                val eventId=input.readLong();val crossingTimestamp=input.readLong();val first=input.readLong();val second=input.readLong()
                val direction=MotionDirection.valueOf(input.readUTF());val point=readPoint(input)
                val tracksCount=boundedCount(input.readInt(),128,"crossing tracks");val tracks=List(tracksCount) { input.readLong() }
                val classification=MotionClassification.valueOf(input.readUTF());val reason=input.readUTF();val previous=input.readInt();val next=input.readInt()
                crossings.add(ReplayCrossing(eventId,crossingTimestamp,first,second,direction,point,tracks,classification,reason,previous,next))
            }
            frames.add(ReplayObservationFrame(id,timestamp,observations,crossings))
        }
        require(input.available()==0) { "Unexpected trailing data in replay" }
        DiagnosticReplaySession(schema,sessionId,engine,config,geometry,frames)
    }

    private fun writeConfiguration(out:DataOutputStream,c:ReplayConfiguration) {
        writeZone(out,c.zone);writePoint(out,c.finishLine.a);writePoint(out,c.finishLine.b);out.writeInt(c.finishLine.validSide);out.writeUTF(c.crossingMode.name)
        out.writeInt(c.sensitivity);out.writeInt(c.minimumAreaPercent);out.writeInt(c.sampleStep);out.writeInt(c.cellSize);out.writeInt(c.confirmationFrames);out.writeInt(c.lowerReferencePercent);out.writeFloat(c.lineHysteresis)
    }
    private fun readConfiguration(input:DataInputStream):ReplayConfiguration {
        val zone=readZone(input);val a=readPoint(input);val b=readPoint(input);val side=input.readInt();val mode=CrossingMode.valueOf(input.readUTF())
        return ReplayConfiguration(zone,FinishLine(a,b,side),mode,input.readInt(),input.readInt(),input.readInt(),input.readInt(),input.readInt(),input.readInt(),input.readFloat())
    }
    private fun writeGeometry(out:DataOutputStream,g:ReplayGeometry) {
        out.writeInt(g.imageWidth);out.writeInt(g.imageHeight);out.writeInt(g.rotationDegrees);out.writeInt(g.previewWidth);out.writeInt(g.previewHeight)
        out.writeFloat(g.crop.left);out.writeFloat(g.crop.top);out.writeFloat(g.crop.right);out.writeFloat(g.crop.bottom)
        val t=g.previewToImage;out.writeBoolean(t!=null);if(t!=null) { out.writeFloat(t.scaleX);out.writeFloat(t.skewX);out.writeFloat(t.translateX);out.writeFloat(t.skewY);out.writeFloat(t.scaleY);out.writeFloat(t.translateY) }
    }
    private fun readGeometry(input:DataInputStream):ReplayGeometry {
        val w=input.readInt();val h=input.readInt();val rotation=input.readInt();val vw=input.readInt();val vh=input.readInt()
        val crop=NormalizedCrop(input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat())
        val affine=if(input.readBoolean()) AffineCoordinateTransform(input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat()) else null
        return ReplayGeometry(w,h,rotation,vw,vh,crop,affine)
    }
    private fun writePoint(out:DataOutputStream,p:NormalizedPoint) { out.writeFloat(p.x);out.writeFloat(p.y) }
    private fun readPoint(input:DataInputStream)=NormalizedPoint(input.readFloat(),input.readFloat())
    private fun writeZone(out:DataOutputStream,z:NormalizedZone) { out.writeFloat(z.left);out.writeFloat(z.top);out.writeFloat(z.right);out.writeFloat(z.bottom) }
    private fun readZone(input:DataInputStream)=NormalizedZone(input.readFloat(),input.readFloat(),input.readFloat(),input.readFloat())
    private fun boundedCount(count:Int,max:Int,label:String):Int { require(count in 0..max) { "Invalid $label count $count" };return count }
}
