package it.granvolpe.nativecameraspike

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Local, repeatable replay for private session exports. The exports remain outside Git. */
class AiExportReplayTest {
    @Test fun replayPrivateExportsWhenPathsAreProvided() {
        val paths=listOfNotNull(System.getenv("MISSION_REPLAY_21_JSON"),System.getenv("MISSION_REPLAY_22_JSON"))
        if(paths.isEmpty()) return
        paths.forEach { path ->
            val source=File(path)
            val reference21=replay(source,global=false,recover=false,tight=4.0f)
            val reference22=replay(source,global=false,recover=false,tight=1.8f)
            val legacy=replay(source,global=false,recover=false,tight=1.4f,tightEnabled=true)
            val geometric=replay(source,global=true,recover=false,tightEnabled=true)
            val recovered=replay(source,global=false,recover=true,tightEnabled=true)
            val hybrid=replay(source,global=true,recover=true,tightEnabled=true)
            println("AI_EXPORT_REPLAY file=${source.name} frames=${hybrid.frames} personDetections=${hybrid.personDetections} recordedEvents=${hybrid.recordedEvents} baseline21=${reference21.crossings} baseline22=${reference22.crossings} tight14=${legacy.crossings} global14=${geometric.crossings} history14=${recovered.crossings} globalHistory14=${hybrid.crossings}")
            println("AI_EXPORT_REPLAY_RECORDED file=${source.name} ${hybrid.recorded.joinToString()}")
            println("AI_EXPORT_REPLAY_BASELINE21 file=${source.name} ${reference21.replayed.joinToString()}")
            println("AI_EXPORT_REPLAY_BASELINE22 file=${source.name} ${reference22.replayed.joinToString()}")
            println("AI_EXPORT_REPLAY_TIGHT14 file=${source.name} ${legacy.replayed.joinToString()}")
            println("AI_EXPORT_REPLAY_GLOBAL file=${source.name} ${geometric.replayed.joinToString()}")
            println("AI_EXPORT_REPLAY_GLOBAL_HISTORY file=${source.name} ${hybrid.replayed.joinToString()}")
            assertTrue("source frame timestamps must be strictly increasing",hybrid.monotonic)
        }
    }

    private data class Result(val frames:Int,val personDetections:Int,val recordedEvents:Int,val crossings:Int,
                              val monotonic:Boolean,val recorded:List<String>,val replayed:List<String>)

    private fun replay(file:File,global:Boolean=true,recover:Boolean=true,tight:Float=1.4f,tightEnabled:Boolean=false):Result {
        val root=Json.read(file.readText()) as Map<*,*>
        val config=root["configuration"] as Map<*,*>
        val lineData=config["finishLineAB"] as Map<*,*>
        val a=(lineData["A"] as List<*>).map { (it as Number).toFloat() }
        val b=(lineData["B"] as List<*>).map { (it as Number).toFloat() }
        val line=FinishLine(NormalizedPoint(a[0],a[1]),NormalizedPoint(b[0],b[1]),(lineData["validSide"] as Number).toInt())
        val ai=root["ai"] as Map<*,*>
        val params=ai["trackingConfig"] as Map<*,*>
        fun f(name:String,default:Float)=((params[name] as? Number)?.toFloat() ?: default)
        fun l(name:String,default:Long)=((params[name] as? Number)?.toLong() ?: default)
        val refMode=runCatching { AiReferenceMode.valueOf(params["referenceMode"] as? String ?: "BOTTOM_CENTER") }.getOrDefault(AiReferenceMode.BOTTOM_CENTER)
        val tracking=AiTrackingConfig(
            createConfidence=f("createConfidence",.60f),maintainConfidence=f("maintainConfidence",.35f),candidateConfidence=f("candidateConfidence",.20f),
            minArea=f("minArea",.002f),maxArea=f("maxArea",.95f),minHeight=f("minHeight",.035f),maxAspectRatio=f("maxAspectRatio",5f),
            maxTrackAgeNs=l("retentionMs",700L)*1_000_000L,confirmationHits=3,hysteresis=f("hysteresis",(config["lineHysteresis"] as? Number)?.toFloat() ?: .018f),
            maxCrossingIntervalNs=l("maxCrossingIntervalMs",900L)*1_000_000L,referenceMode=refMode,
            referenceDimensionJumpRatio=maxOf(f("referenceDimensionJumpRatio",1.8f),tight),referenceJumpFloor=f("referenceJumpFloor",.14f),referenceDimensionJumpRatioTight=tight,
            tightReferenceOutlierGuardEnabled=tightEnabled)
        val core=AiPersonTrackingCore(tracking.copy(globalAssignmentEnabled=global,replayTentativeHistory=recover))
        val frames=ai["frames"] as List<*>
        val recorded=(root["events"] as List<*>).map { row -> row as Map<*,*>; "${row["sequence"]}:tr${(row["trackIds"] as List<*>).joinToString()}:${row["timestampNs"]}" }
        val replayed=ArrayList<String>()
        var previous=-1L;var monotonic=true;var count=0
        frames.forEach { rawFrame ->
            val frame=rawFrame as Map<*,*>;val timestamp=(frame["sourceTimestampNs"] as Number).toLong()
            if(timestamp<=previous) monotonic=false
            previous=timestamp
            val detections=(frame["detections"] as? List<*> ?: emptyList<Any?>()).mapNotNull { item ->
                val d=item as Map<*,*>;val box=d["box"] as? List<*> ?: return@mapNotNull null
                if((d["classCategoryId"] as? Number)?.toInt()!=AiPersonDetector.PERSON_COCO_CATEGORY_ID) return@mapNotNull null
                count++
                AiPersonDetection(NormalizedZone(box[0].number(),box[1].number(),box[2].number(),box[3].number()),d["confidence"].number(),AiPersonDetector.PERSON_COCO_CATEGORY_ID)
            }
            core.update(detections,timestamp,line).crossings.forEach { crossing -> replayed += "${crossing.eventId}:tr${crossing.trackId}:${crossing.timestampNs}:p${"%.3f".format(java.util.Locale.US,crossing.crossingPoint.x)},${"%.3f".format(java.util.Locale.US,crossing.crossingPoint.y)}:${crossing.uncertaintyReason ?: "certain"}" }
        }
        return Result(frames.size,count,recorded.size,replayed.size,monotonic,recorded,replayed)
    }

    private fun Any?.number()=(this as Number).toFloat()

    /** Small dependency-free JSON reader so replay uses the JVM test task without Android JSON stubs. */
    private object Json {
        fun read(text:String):Any?=Parser(text).parse()
        private class Parser(private val s:String) {
            private var i=0
            fun parse():Any? { val value=value();space();require(i==s.length);return value }
            private fun value():Any? { space();require(i<s.length);return when(s[i]) {
                '{' -> obj(); '[' -> array(); '"' -> string(); 't' -> literal("true",true); 'f' -> literal("false",false); 'n' -> literal("null",null); else -> number()
            } }
            private fun obj():Map<String,Any?> { i++;space();val out=LinkedHashMap<String,Any?>();if(take('}'))return out;while(true){space();val k=string();space();expect(':');out[k]=value();space();if(take('}'))return out;expect(',')} }
            private fun array():List<Any?> { i++;space();val out=ArrayList<Any?>();if(take(']'))return out;while(true){out+=value();space();if(take(']'))return out;expect(',')} }
            private fun string():String { expect('"');val out=StringBuilder();while(i<s.length){val c=s[i++];if(c=='"')return out.toString();if(c!='\\'){out.append(c);continue};require(i<s.length);when(val e=s[i++]){ '"','\\','/'->out.append(e);'b'->out.append('\b');'f'->out.append('\u000c');'n'->out.append('\n');'r'->out.append('\r');'t'->out.append('\t');'u'->{require(i+4<=s.length);out.append(s.substring(i,i+4).toInt(16).toChar());i+=4};else->error("bad escape") } };error("unterminated string") }
            private fun number():Number { val start=i;if(s[i]=='-')i++;while(i<s.length&&s[i].isDigit())i++;var decimal=false;if(i<s.length&&s[i]=='.'){decimal=true;i++;while(i<s.length&&s[i].isDigit())i++};if(i<s.length&&s[i] in "eE"){decimal=true;i++;if(i<s.length&&s[i] in "+-")i++;while(i<s.length&&s[i].isDigit())i++};val token=s.substring(start,i);return if(decimal)token.toDouble() else token.toLong() }
            private fun literal(token:String,value:Any?):Any? { require(s.startsWith(token,i));i+=token.length;return value }
            private fun space(){while(i<s.length&&s[i].isWhitespace())i++}
            private fun take(c:Char):Boolean { if(i<s.length&&s[i]==c){i++;return true};return false }
            private fun expect(c:Char){space();require(i<s.length&&s[i]==c){"expected $c at $i"};i++}
        }
    }
}
