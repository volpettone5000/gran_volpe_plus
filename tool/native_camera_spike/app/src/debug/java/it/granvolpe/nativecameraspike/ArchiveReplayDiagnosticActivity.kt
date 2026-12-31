package it.granvolpe.nativecameraspike

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/** Debug-only archive import. The field/release package contains no import UI or code. */
class ArchiveReplayDiagnosticActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private var recording: File? = null
    private var running = false
    private val expectedSession = "d8e82e83-cbe5-48d9-ae85-fbe888519080"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
        }
        body.addView(TextView(this).apply {
            text = "DIAGNOSTICA · Replay umano 2.7"
            textSize = 22f
        }, LinearLayout.LayoutParams(-1, -2))
        body.addView(TextView(this).apply {
            text = "VERSIONE DIAGNOSTICA — NON USARE IN GARA"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xffb71c1c.toInt())
            setPadding(12, 12, 12, 12)
        }, LinearLayout.LayoutParams(-1, -2))
        body.addView(TextView(this).apply {
            text = "Importa l'archivio completo verificato, poi esegui SSD ed EfficientDet sugli stessi frame. Questo pacchetto diagnostico usa package separato e non modifica Camera Lab release."
            textSize = 16f
            setPadding(0, 20, 0, 20)
        }, LinearLayout.LayoutParams(-1, -2))
        body.addView(Button(this).apply {
            text = "SELEZIONA ARCHIVIO COLLAUDO"
            minHeight = 56
            setOnClickListener { selectArchive() }
        }, LinearLayout.LayoutParams(-1, 64))
        body.addView(Button(this).apply {
            text = "ESEGUI 4 VARIANTI · 1794 FRAME"
            minHeight = 56
            setOnClickListener { runReplay() }
        }, LinearLayout.LayoutParams(-1, 64))
        progress = ProgressBar(this).apply { visibility = android.view.View.GONE }
        body.addView(progress, LinearLayout.LayoutParams(-1, 48))
        status = TextView(this).apply { text = "Archivio non ancora importato."; textSize = 15f; setTextIsSelectable(true) }
        body.addView(status, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply { addView(body) }
        setContentView(scroll)
    }

    @Suppress("DEPRECATION")
    private fun selectArchive() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
        }
        startActivityForResult(intent, 7104)
    }

    @Deprecated("SAF callback for API 28")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7104 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        status.text = "Copia locale e verifica manifest/hash..."
        progress.visibility = android.view.View.VISIBLE
        worker.execute {
            val result = runCatching { importAndVerify(uri) }
            runOnUiThread {
                progress.visibility = android.view.View.GONE
                result.onSuccess {
                    recording = it
                    status.text = "Archivio completo e hash verificati. Sessione $expectedSession\n" +
                        "Replay locale: ${it.absolutePath}\n" +
                        "Premi ESEGUI: tutti i frame saranno passati a entrambi i detector."
                }.onFailure { error -> status.text = "Import fallito: ${error.message}" }
            }
        }
    }

    private fun importAndVerify(uri: Uri): File {
        val root = File(getExternalFilesDir(null) ?: filesDir, "mission-010.4.17").apply { mkdirs() }
        val archive = File(root, "dataset-human-120s.zip")
        contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(archive).use(input::copyTo) }
            ?: error("Impossibile leggere l'archivio selezionato")
        val replay = File(root, "recording").apply { mkdirs() }
        ZipFile(archive).use { zip ->
            val manifestEntry = zip.getEntry("export-manifest.json") ?: error("export-manifest.json assente")
            val manifest = JSONObject(zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() })
            require(manifest.optBoolean("complete", false)) { "Archivio dichiarato incompleto" }
            require(manifest.optString("sessionId") == expectedSession) { "SessionId archivio inatteso" }
            val listed = manifest.getJSONArray("entries")
            val seen = HashSet<String>()
            for (i in 0 until listed.length()) {
                val item = listed.getJSONObject(i)
                val name = item.getString("name")
                require(seen.add(name)) { "Entry duplicata: $name" }
                val entry = zip.getEntry(name) ?: error("Entry mancante: $name")
                var bytes = 0L
                val digest = MessageDigest.getInstance("SHA-256")
                zip.getInputStream(entry).buffered().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        digest.update(buffer, 0, count)
                    }
                }
                require(bytes == item.getLong("bytes")) { "Dimensione errata: $name" }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                require(actual.equals(item.getString("sha256"), true)) { "SHA-256 errato: $name" }
            }
            val session = JSONObject(zip.getInputStream(zip.getEntry("session.json")).bufferedReader().use { it.readText() })
            require(session.optString("sessionId") == expectedSession) { "SessionId session.json errato" }
            for (name in listOf("configuration.json", "frames_color_i420.bin")) {
                val entry = zip.getEntry("replay/$name") ?: error("replay/$name assente")
                val target = File(replay, name)
                zip.getInputStream(entry).use { input -> FileOutputStream(target).use(input::copyTo) }
            }
        }
        require(File(replay, "frames_color_i420.bin").length() > 150_000_000L) { "Replay I420 troppo corto" }
        return replay
    }

    private fun runReplay() {
        val source = recording ?: run {
            status.text = "Prima seleziona l'archivio completo."
            return
        }
        if (running) return
        running = true
        status.text = "Replay in corso sul Redmi. Non chiudere questa schermata.\n" +
            "Percorso output: ${File(source, "comparison").absolutePath}"
        progress.visibility = android.view.View.VISIBLE
        worker.execute {
            val result = runCatching { ReplayComparativeRunner(this).run(source) }
            runOnUiThread {
                progress.visibility = android.view.View.GONE
                running = false
                result.onSuccess {
                    status.text = "Confronto reale completato: ${it.frames} frame · ${it.elapsedMs / 1000}s\n" +
                        "Output: ${it.directory.absolutePath}\n" +
                        File(it.directory, "summary.csv").readText()
                }.onFailure { error -> status.text = "Replay fallito: ${error.message}" }
            }
        }
    }

    override fun onDestroy() {
        if (!running) worker.shutdown()
        super.onDestroy()
    }
}
