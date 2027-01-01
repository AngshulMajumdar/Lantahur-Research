package dev.lantahur.lab

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.*
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val model by lazy { File(noBackupFilesDir, CoverDialogue.MODEL) }
    private fun modelPresent() = model.isFile && model.length() == CoverDialogue.BYTES
    private val gate = PreviewGate(setOf("A", "B"))
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var resetButton: Button
    private lateinit var runButton: Button
    private lateinit var verifyButton: Button
    private val automatic get() = application is ChatActivity.Provider
    private lateinit var setupStatus: TextView
    private val tick = object:Runnable {
        override fun run() {
            val ready=modelPresent()
            setupStatus.text=ModelJob.describe(this@MainActivity)
            importButton.visibility=if (ready) android.view.View.GONE else android.view.View.VISIBLE
            importButton.text=when {
                ModelJob.failedVerification(this@MainActivity) -> "Retry download · 3.49 GB"
                ModelJob.paused(this@MainActivity) -> "Resume setup"
                else -> "Pause setup"
            }
            if (!working) busy(false)
            if (!ready) setupStatus.postDelayed(this,2000L)
        }
    }
    override fun onResume() {
        super.onResume()
        if (automatic) { ModelJob.schedule(this); tick.run() }
    }
    override fun onPause() {
        if (automatic) setupStatus.removeCallbacks(tick)
        super.onPause()
    }
    private var working = false
    private lateinit var importButton: Button
    private lateinit var language: Spinner
    private val fixtures = linkedMapOf(
        "English" to listOf("How was the match?", "The last over was exciting.", "The book was short."),
        "বাংলা" to listOf("খেলা কেমন হল?", "শেষ ওভারটা দারুণ ছিল।", "বইটা ছোট ছিল।"),
        "हिन्दी" to listOf("मैच कैसा रहा?", "आखिरी ओवर मज़ेदार था।", "किताब छोटी थी।"),
        "Benglish" to listOf("Match ta kemon holo?", "Last over ta darun chhilo.", "Boi ta chhoto chhilo."),
        "Hinglish" to listOf("Match kaisa tha?", "Last over mast tha.", "Book chhoti thi.")
    )
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 128, 52, 110)
        }
        fun label(s: String, size: Float) = TextView(this).apply {
            text = s
            textSize = size
            setTextColor(Color.rgb(19, 62, 74))
            setPadding(0, 22, 0, 24)
            column.addView(this)
        }
        label("LANTAHUR    /    SETTINGS", 14f)
        label("On-device inference", 29f)
        setupStatus = label(if (automatic) "Automatic setup" else "Synthetic conversations only. Select a trusted Gemma 4 E4B CPU model stored on this phone.", 16f)
        importButton = Button(this).apply {
            text = if (automatic) "Pause setup" else "Import .litertlm model"
            setOnClickListener {
                if (automatic) {
                    ModelJob.pause(this@MainActivity,!ModelJob.paused(this@MainActivity))
                    setupStatus.removeCallbacks(tick)
                    tick.run()
                    return@setOnClickListener
                }
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                }, 7)
            }
            column.addView(this)
        }
        label("Preview language", 15f)
        val settings = getSharedPreferences("dialogue-v1", MODE_PRIVATE)
        language = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, fixtures.keys.toList())
            setSelection(settings.getInt("language", 0).coerceIn(0, fixtures.size - 1))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    settings.edit().putInt("language", position).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            column.addView(this)
        }
        runButton = Button(this).apply {
            text = "Run language check"
            setOnClickListener { runFixture() }
            column.addView(this)
        }
        status = label(if (automatic) "" else if (modelPresent()) "Model imported" else "Waiting for local model", 15f)
        resetButton = Button(this).apply {
            text = "Check conversation reset"
            setOnClickListener {
                busy(true)
                output.text=""
                status.text="Checking the conversation reset…"
                val dialogue=CoverDialogue(this@MainActivity)
                worker.execute {
                    val result=runCatching { dialogue.resetProbe() }.getOrNull()
                    runOnUiThread {
                        if (!isDestroyed) {
                            status.text=if (result!=null) "Reset at 21 · Reply at 22 linked to 20" else "Model unavailable or response rejected."
                            output.text=result.orEmpty()
                            busy(false)
                        }
                    }
                }
            }
            column.addView(this)
        }
        output = label("", 19f)
        label("Encrypted attachments", 22f)
        label("Verify sample files with a temporary key. Your files stay untouched.", 15f)
        verifyButton = Button(this).apply {
            text = "Verify attachments"
            column.addView(this)
        }
        val verification = label("", 15f)
        verifyButton.setOnClickListener {
            busy(true)
            verification.text = "Checking sample files…"
            worker.execute {
                val report = runCatching { AttachmentChecks.demo(this@MainActivity) }
                    .getOrElse { "Attachment verification failed." }
                runOnUiThread {
                    if (!isDestroyed) {
                        verification.text = report
                        busy(false)
                    }
                }
            }
        }
        label("Safe folder", 22f)
        label("For files already on this phone. In Files by Google, select your images, videos or documents. Tap ⋮ → Move to Safe folder. Confirm your PIN or pattern there and check the files inside Safe folder.", 15f)
        label("Lantahur cannot open moved files or check whether you finished. Other copies may remain.", 14f)
        val filesButton = Button(this).apply {
            text = "Open Files by Google"
            column.addView(this)
        }
        val transferStatus = label("", 14f)
        filesButton.setOnClickListener {
            val handoff = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage("com.google.android.apps.nbu.files")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(handoff)
                transferStatus.text = "Verify the move in Files by Google."
            } catch (_: android.content.ActivityNotFoundException) {
                transferStatus.text = "Files by Google is unavailable. Install or enable it to continue."
            } catch (_: SecurityException) {
                transferStatus.text = "Android blocked the shortcut. Open Files by Google manually."
            }
        }
        setContentView(ScrollView(this).apply { addView(column) })
        busy(false)
    }
    private fun busy(value: Boolean) {
        working = value
        resetButton.isEnabled = !value && modelPresent()
        runButton.isEnabled = !value && modelPresent()
        importButton.isEnabled = !value
        verifyButton.isEnabled = !value
        language.isEnabled = !value
    }
    override fun onActivityResult(request: Int, result: Int, intent: Intent?) {
        super.onActivityResult(request, result, intent)
        if (automatic) return
        if (request != 7 || result != RESULT_OK) return
        val uri = intent?.data ?: return
        if (uri.scheme != "content") return
        busy(true)
        status.text = "Copying model to private storage…"
        worker.execute {
            val message = runCatching {
                val tmp = File.createTempFile("import", ".part", noBackupFilesDir)
                try {
                    requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                        val sha = java.security.MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(128 * 1024)
                        tmp.outputStream().use { out ->
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                require(total <= 5_000_000_000L)
                                sha.update(buf, 0, n)
                                out.write(buf, 0, n)
                            }
                        }
                        val expected = CoverDialogue.SHA
                        require(sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected)
                    }
                    check(tmp.renameTo(model))
                } finally { tmp.delete() }
                "Imported ${model.length() / 1_000_000} MB"
            }.getOrElse { "Import failed. Check Gemma 4 E4B version, checksum and storage." }
            runOnUiThread { if (!isDestroyed) { status.text = message; busy(false) } }
        }
    }
    private fun runFixture() {
        val languageName = when (language.selectedItem.toString()) {
            "Benglish" -> "Bengali written in Latin script with English words"
            "Hinglish" -> "Hindi written in Latin script with English words"
            "বাংলা" -> "Bengali"
            "हिन्दी" -> "Hindi"
            else -> "English"
        }
        val sample = fixtures.getValue(language.selectedItem.toString())
        val id = gate.begin()
        val instruction = "Language: $languageName. Read the question and both options. Choose the reply that directly answers the question. Return only A or B."
        fun prompt(a: String, b: String) = "$instruction\nQuestion: ${sample[0]}\nA: $a\nB: $b"
        busy(true)
        status.text = "Running on this device…"
        worker.execute {
            val start = SystemClock.elapsedRealtime()
            var loaded = start
            val answer = runCatching { synchronized(CoverDialogue.engineLock) {
                Engine(EngineConfig(modelPath = model.absolutePath, maxNumTokens=2048, cacheDir=noBackupFilesDir.absolutePath)).use { engine ->
                    engine.initialize()
                    loaded = SystemClock.elapsedRealtime()
                    fun choose(a: String, b: String) = engine.createConversation().use {
                        it.sendMessage(prompt(a, b)).toString().trim()
                    }
                    val first = choose(sample[1], sample[2])
                    val second = choose(sample[2], sample[1])
                    when (first to second) {
                        "A" to "B" -> "A"
                        "B" to "A" -> "B"
                        else -> null
                    }
                }
            } }.getOrNull()
            val end = SystemClock.elapsedRealtime()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val verdict = if (answer == null) PreviewGate.Verdict.ERROR else PreviewGate.Verdict.ALLOW
                if (gate.finish(id, answer, verdict)) {
                    val index = if (answer == "A") 1 else 2
                    output.text = sample[0] + "\n\n" + sample[index]
                    val grade = if (index == 1) "Matched" else "Off topic"
                    status.text = "$grade · Load ${loaded-start} ms · Both trials and close ${end-loaded} ms"
                } else status.text = "No update. Cancelled, model error or inconsistent choices."
                busy(false)
            }
        }
    }
    override fun onStop() { gate.cancel(); super.onStop() }
    override fun onDestroy() { worker.shutdown(); super.onDestroy() }
}
