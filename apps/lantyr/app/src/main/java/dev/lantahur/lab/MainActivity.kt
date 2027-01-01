package dev.lantahur.lab

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var verifyButton:Button
    private lateinit var language:Spinner
    private lateinit var runButton:Button
    private lateinit var status:TextView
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
            setTextColor(context.getColor(R.color.lantyr_burgundy))
            setPadding(0, 22, 0, 24)
            column.addView(this)
        }
        val client = CloudPreview(this)
        label("AI previews",28f)
        label("GPT-OSS 120B on Groq",18f)
        label("One generated line is shared per encrypted message. The first request sets its language. Lantyr stores an encrypted copy of that line for the other participants. Earlier AI lines can sync when you unlock.",15f)
        label("With previews enabled, Groq receives fictional lines, anonymous speaker roles, reply cues and your language through Lantyr’s service. Real chat text and attachments are excluded. Network providers can still see connection metadata.",16f)
        label("You can send and receive messages without AI. Saved previews stay available offline.",15f)
        status=label(client.status(),16f)
        runButton=Button(this).apply {
            fun refresh(){
                text=if(client.enabled()) "Disable AI previews" else "Enable AI previews"
                status.text=client.status()
            }
            refresh()
            setOnClickListener {
                if(client.enabled()) client.disable() else client.enable()
                refresh()
            }
            column.addView(this)
        }
        val policyStatus=label("This phone checks generated previews before display. The check can miss risks or delay a preview.",15f)
        column.addView(Button(this).apply {
            text="Run offline guardrail check"
            setOnClickListener {
                policyStatus.text=if(runCatching { PreviewGuard.selfCheck() }.getOrDefault(false))
                    "5 sample checks passed on this phone. Cloud access was not tested."
                    else "Check failed. Keep AI previews disabled."
            }
        })
        label("Preview language",15f)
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
        label("Lantyr cannot open moved files or check whether you finished. Other copies may remain.", 14f)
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
    private fun busy(value:Boolean) {
        verifyButton.isEnabled=!value
        runButton.isEnabled=!value
    }
    override fun onDestroy(){ worker.shutdown(); super.onDestroy() }
}
