package dev.lantahur.lab

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

class ChatActivity : Activity() {
    private val bg = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val store by lazy { ThreadStore(this) }
    private lateinit var dialogue: CoverDialogue
    private val teal = "#135D56"
    private val ink = "#173731"
    /** Optional in-process encrypted transport. No intent, exported service or plaintext broadcast. */
    interface Channel {
        fun checkpoint(): ByteArray
        fun resumeFrom(state: ByteArray)
        fun release()
        fun encrypt(text: String): ByteArray
        fun queue(packet: ByteArray)
        fun decrypt(packet: ByteArray): String
    }
    interface Composer {
        val available:Boolean
        fun send(text:String)
        fun pump()
        fun lines():List<PublicLine>
        fun missing(ids:List<String>):List<PublicLine>
    }
    interface Provider {
        fun newClient(host: ChatActivity): Client
        val composer:Composer
    }
    private val composer get()=pilot?.composer?.takeIf { it.available }
    private var publicDraft:EditText?=null
    private fun syncComposer(link:Channel?, s:ThreadStore.Session) {
        (link as? Client)?.bindComposer(s.entries.size-6)
    }
    interface Client : Channel {
        fun encryptReply(text: String, target: String?): ByteArray
        fun decryptMessage(packet: ByteArray): Received
        fun bindComposer(count:Int)
        val needsInvite: Boolean
        val ready: Boolean
        val full: Boolean
        val code: String
        val status: String
        fun join(invite: String)
        fun verify()
        fun start()
        fun resetSetup()
        fun localCheck(): String
    }
    private val pilot get() = application as? Provider
    private var channel: Channel? = null
    fun ownsClient(c: Client) = channel === c && session != null && canOpen()
    fun refreshClient(c: Client, redraw: Boolean) {
        if (!ownsClient(c)) return
        if (redraw) render() else subtitle.text = c.status
    }
    fun clientNotice(message: String) = notice(message)
    fun cancelClient(c: Client) { if (channel === c) lock() }
    fun stopClient(c: Client) {
        if (channel === c) {
            lock()
            notice("Chat paused. Check the connection or pairing.")
        }
    }
    private fun setup(c: Client) {
        if (c.needsInvite) {
            bottom.addView(text("Use your own test invitation. Each device needs a different code.", 14f))
            val invite = field("HTTPS invitation", true).apply {
                filters = arrayOf(InputFilter.LengthFilter(340))
                isLongClickable = true
            }
            input = invite
            bottom.addView(invite, -1, -2)
            bottom.addView(action("Join") {
                if (!ownsClient(c)) return@action
                try { c.join(invite.text.toString()) }
                catch (_: Exception) { invite.text.clear(); notice("Invalid invitation") }
            })
            val result = text("Two temporary peers on this phone. No internet or invitation needed.", 14f)
            result.gravity = Gravity.CENTER
            result.setPadding(dp(4),dp(8),dp(4),dp(8))
            val run = action("Test on this phone") {
                if (!ownsClient(c) || !c.needsInvite) return@action
                val button = bottom.getChildAt(bottom.childCount - 1)
                button.isEnabled = false
                result.text = "Checking local encryption…"
                bg.execute {
                    val report = runCatching { c.localCheck() }.getOrDefault("Local check failed")
                    ui.post {
                        if (ownsClient(c) && c.needsInvite && result.isAttachedToWindow) {
                            button.isEnabled = true
                            result.text = report
                        }
                    }
                }
            }
            bottom.addView(result, -1, -2)
            bottom.addView(run, -1, -2)
        } else if (c.code.isNotEmpty()) {
            bottom.addView(text("Compare every group with the other person over a trusted call. Stop if any differ.", 14f))
            bottom.addView(text(c.code, 17f).apply {
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, dp(12))
            })
            val buttons = LinearLayout(this)
            buttons.addView(action("Mismatch") { if (ownsClient(c)) c.resetSetup() }, fill())
            buttons.addView(action("Codes match") {
                if (ownsClient(c)) try { c.verify() } catch (_: Exception) { stopClient(c) }
            }, fill())
            bottom.addView(buttons, -1, -2)
        } else {
            bottom.addView(text("Keep both test chats open to finish pairing.", 14f))
            if (c.status == "Waiting for peer") {
                bottom.addView(action("Cancel pairing") { if (ownsClient(c)) c.resetSetup() })
            }
        }
    }

    private lateinit var peerTitle: TextView
    private lateinit var icon: TextView
    private var replyTo = 0
    private var replyButton: TextView? = null
    private fun selectReply(id: Int) {
        if (session == null || !canOpen()) return
        replyTo = if (id == replyTo) 0 else id
        replyButton?.apply {
            text = "Reply to #$replyTo    ×"
            visibility = if (replyTo == 0) View.GONE else View.VISIBLE
        }
    }

    fun connectPeer(name: String, link: Channel) {
        check(Looper.myLooper() == Looper.getMainLooper() && session == null &&
              !authenticating && channel == null && name.isNotBlank())
        getSharedPreferences("dialogue-v1", MODE_PRIVATE).edit().putString("label", name).apply()
        peerTitle.text = name
        icon.text = name.take(1)
        channel = link
        render()
    }

    // Persist a confirmed outbox change only while this channel is still active.
    fun checkpointChannel(link: Channel): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val s = session ?: return false
        if (!canOpen() || link !== channel) return false
        return try {
            s.peer = link.checkpoint()
            store.save(s, false)
            syncComposer(link,s)
            true
        } catch (_: Exception) {
            lock()
            false
        }
    }

    // The transport owns pending ciphertext. A locked screen must never consume a ratchet key.
    fun acceptPacket(packet: ByteArray): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val s = session ?: return false
        val peer = channel ?: return false
        if (!canOpen() || s.entries.size >= 200 || packet.size !in 2..65536) return false
        val packetId=ReplyFrame.id(packet)
        // Older duplicate delivery, including a retry after intervening frames.
        if(peer is Client && s.entries.any { !it.mine && it.packetId==packetId })
            return checkpointChannel(peer)
        val (body, target, unverified) = try {
            if (peer is Client) peer.decryptMessage(packet) else Received(peer.decrypt(packet),null,false)
        } catch (_: Exception) { return false }
        if (body.isBlank() || body.length > 1000) { lock(); return false }
        val ref = if (target == null) 0 else s.entries.drop(6).indexOfFirst { it.packetId == target } + 1
        return persist(s, false, body, ref, packetId, unverified)
    }

    private var session: ThreadStore.Session? = null
    private var cancellation: CancellationSignal? = null
    private var epoch = 0L
    private var active = false
    private var authenticating = false
    private var generating = false
    private val inference = Executors.newSingleThreadExecutor()
    private lateinit var root: LinearLayout
    private lateinit var messages: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var bottom: LinearLayout
    private lateinit var subtitle: TextView
    private lateinit var menu: TextView
    private var input: EditText? = null
    private var confirm: EditText? = null
    private val expiry = Runnable { lock() }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun box(color: String, r: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(r).toFloat()
    }
    private fun text(s: String, sp: Float = 16f, color: String = ink) = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(Color.parseColor(color))
        isSaveEnabled = false
        setTextIsSelectable(false)
    }
    private fun action(s: String, onClick: () -> Unit) = text(s, 15f, "#FFFFFF").apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(14), 0, dp(14), 0)
        background = box(teal, 24)
        isFocusable = true
        setTypeface(null, Typeface.BOLD)
        setOnClickListener { onClick() }
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun fill() = LinearLayout.LayoutParams(0, -2, 1f)
    private fun notice(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        dialogue = CoverDialogue(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        window.setDecorFitsSystemWindows(false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        root = column().apply {
            setBackgroundColor(Color.parseColor(teal))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            isSaveFromParentEnabled = false
            setOnApplyWindowInsetsListener { view, insets ->
                val p = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                view.setPadding(p.left, p.top, p.right, p.bottom)
                insets
            }
        }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(6), dp(9))
        }
        val contact = getSharedPreferences("dialogue-v1", MODE_PRIVATE).getString("label", null) ?: if (pilot == null) "Riya" else "Test contact"
        val avatar = text(contact.take(1), 22f, "#164A42").apply {
            gravity = Gravity.CENTER
            background = box("#F5D19A", 24)
            setTypeface(null, Typeface.BOLD)
        }
        icon = avatar
        bar.addView(avatar, dp(44), dp(44))
        val title = column().apply { setPadding(dp(12), 0, 0, 0) }
        peerTitle = text(contact, 19f, "#FFFFFF").apply { setTypeface(null, Typeface.BOLD) }
        title.addView(peerTitle)
        subtitle = text("", 13f, "#C8EAE2")
        title.addView(subtitle)
        title.setOnLongClickListener { unlock(); true }
        bar.addView(title, fill())
        menu = action("Lab") {
            if (session != null || authenticating) lock()
            else startActivity(Intent(this, MainActivity::class.java))
        }
        bar.addView(menu)
        root.addView(bar, -1, -2)
        messages = column().apply { setPadding(dp(14), dp(16), dp(14), dp(14)) }
        scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F1F3EF"))
            isSaveEnabled = false
            addView(messages)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        bottom = column().apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        root.addView(bottom, -1, -2)
        setContentView(root)
        render()
    }

    private fun render() {
        val current = session
        val draftText=if(current==null && !authenticating) publicDraft?.text?.toString() else null
        messages.removeAllViews()
        menu.text = if (current == null) "Lab" else "Lock"
        val client = channel as? Client
        subtitle.text = when {
            client != null && current != null -> client.status
            pilot != null -> "Test conversation"
            channel != null && current != null -> "Private · encrypted test"
            channel != null -> "Test conversation"
            current == null -> "Offline demo"
            else -> "Private · saved on this phone"
        }
        messages.addView(text(if (current == null) "TODAY" else if (pilot != null) "TEST CHAT" else "LOCAL HISTORY", 11f, "#58736B").apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.09f
            setPadding(0, dp(4), 0, dp(14))
        }, -1, -2)
        if (current == null) {
            dialogue.bubbles(composer?.lines().orEmpty()).forEachIndexed { i, (mine, line) ->
                bubble(mine, line, if (i < 6) "10:0§{i+1}" else "")
            }
        } else {
            val fmt = SimpleDateFormat("d MMM · HH:mm", Locale.getDefault())
            current.entries.forEachIndexed { i, entry ->
                if (pilot != null && i < 6) return@forEachIndexed
                val id = i - 5
                val marker = if (id <= 0) "" else "#$id   "
                val ref = if (entry.replyTo == 0) "" else "↪ #§{entry.replyTo}   "
                val canQuote = channel == null || (channel is Client && entry.packetId.isNotEmpty())
                bubble(entry.mine,entry.text,marker+ref+fmt.format(Date(entry.time)),if (canQuote) id else 0,entry.unverified)
            }
        }
        clearInputs()
        if (current == null && composer!=null) {
            val draft=field("Message",false)
            publicDraft=draft
            draft.setText(draftText.orEmpty())
            draft.setSelection(draft.length())
            val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
            row.addView(draft,fill())
            row.addView(action("Send") {
                if (session!=null || authenticating || !canOpen() || draft!==publicDraft || draft.text.isBlank()) return@action
                try {
                    checkNotNull(composer).send(draft.text.toString())
                    draft.text.clear()
                    render()
                } catch (_:Exception) { notice("Could not queue message") }
            })
            bottom.addView(row,-1,-2)
            if(composer?.lines()?.any { it.pending!=null }==true) {
                val status=text("Queued",12f,teal)
                bottom.addView(status)
                val poll=object:Runnable {
                    override fun run() {
                        if (draft!==publicDraft || !active || session!=null) return
                        if(composer?.lines()?.any { it.pending!=null }==true) ui.postDelayed(this,1200)
                        else status.visibility=View.GONE
                    }
                }
                ui.postDelayed(poll,1200)
            }
        } else if (current == null) {
            bottom.addView(text(if (pilot != null) "Lantahur  ·  Synthetic tests only" else if (channel == null) "Local demo  ·  No messages leave this phone" else "Paired test devices", 13f, "#56756D").apply {
                gravity = Gravity.CENTER
                minHeight = dp(40)
            }, -1, -2)
        } else if (client != null && !client.ready) {
            setup(client)
        } else {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            replyButton = text("Reply to #$replyTo    ×", 14f,teal).apply {
                minHeight = dp(40)
                gravity = Gravity.CENTER_VERTICAL
                visibility = if (replyTo==0) View.GONE else View.VISIBLE
                setOnClickListener { selectReply(0) }
            }
            bottom.addView(replyButton,-1,-2)
            val draft = field(if (channel == null) "Write a local message" else "Message", false)
            input = draft
            row.addView(draft, fill())
            row.addView(action(if (channel == null) "Save" else "Send") { append(draft) })
            bottom.addView(row, -1, -2)
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(mine: Boolean, value: String, stamp: String, id: Int = 0, unverified:Boolean=false) {
        val body = column().apply {
            background = box(if (mine) "#CDEDE1" else "#FFFFFF", 17)
            setPadding(dp(14), dp(10), dp(14), dp(7))
            if (id > 0) setOnClickListener { selectReply(id) }
            setOnLongClickListener { if (session == null) unlock() else lock(); true }
            isSaveEnabled = false
        }
        val label = text(value, 17f).apply {
            maxWidth = (resources.displayMetrics.widthPixels * .71f).toInt()
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        if(unverified) body.addView(text(WARNING,14f,"#90360C").apply {
            setTypeface(null,Typeface.BOLD)
            setPadding(0,0,0,dp(4))
        })
        body.addView(label)
        if (stamp.isNotEmpty()) body.addView(text(stamp, 11f, "#526C65").apply {
            gravity = Gravity.END
            setPadding(0, dp(3), 0, 0)
        }, -1, -2)
        messages.addView(body, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            bottomMargin = dp(9)
        })
    }

    private fun field(h: String, password: Boolean) = EditText(this).apply {
        isSaveEnabled = false
        isLongClickable = false
        setTextColor(Color.parseColor(ink))
        setHintTextColor(Color.parseColor("#607770"))
        hint = h
        textSize = 16f
        setSingleLine(password)
        maxLines = if (password) 1 else 4
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        filters = arrayOf(InputFilter.LengthFilter(if (password) 128 else 1000))
        background = box("#F0F5F3", 16)
        minHeight = dp(48)
        setPadding(dp(12), dp(9), dp(12), dp(9))
    }

    private fun clearInputs() {
        publicDraft?.text?.clear()
        publicDraft=null
        input?.text?.clear()
        confirm?.text?.clear()
        replyButton = null
        input = null
        confirm = null
        bottom.removeAllViews()
    }

    private fun canOpen() = active && !isFinishing && !isDestroyed &&
        !requireNotNull(getSystemService(KeyguardManager::class.java)).isDeviceLocked

    private fun unlock() {
        if (!canOpen() || session != null || authenticating) return
        val h = try { store.header() } catch (_: Exception) { notice("History unavailable"); return }
        val id = ++epoch
        authenticating = true
        if(publicDraft!=null) clearInputs()
        menu.text = "Cancel"
        val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG
        val available = requireNotNull(getSystemService(BiometricManager::class.java)).canAuthenticate(strong) == BiometricManager.BIOMETRIC_SUCCESS
        if (h?.biometric ?: available) {
            if (!available) { fail(id); return }
            try {
                val crypto = BiometricPrompt.CryptoObject(store.prepare(h))
                val signal = CancellationSignal()
                cancellation = signal
                BiometricPrompt.Builder(this)
                    .setTitle(if (h == null) "Create private history" else "Open private history")
                    .setSubtitle(if (h == null) "This installation only. No recovery." else "Lantahur")
                    .setAllowedAuthenticators(strong)
                    .setNegativeButton("Cancel", mainExecutor) { _, _ -> if (id == epoch) lock() }
                    .build().authenticate(crypto, signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationError(code: Int, msg: CharSequence) {
                            if (id == epoch) lock()
                        }
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (id != epoch || !canOpen() || !authenticating) return
                            cancellation = null
                            val cipher = result.cryptoObject?.cipher
                            if (cipher == null || cipher !== crypto.cipher) { fail(id); return }
                            perform(id, h == null) { store.biometric(h, cipher) }
                        }
                    })
            } catch (_: Exception) { fail(id) }
        } else passwordForm(h, id)
    }

    private fun passwordForm(h: ThreadStore.Header?, id: Long) {
        clearInputs()
        bottom.addView(text(if (h == null) "Create an app passphrase · 10+ characters\nThis phone only. No recovery." else "App passphrase", 14f))
        val password = field("Passphrase", true)
        input = password
        bottom.addView(password, -1, -2)
        if (h == null) {
            confirm = field("Repeat passphrase", true)
            bottom.addView(confirm, -1, -2)
        }
        val submit = action(if (h == null) "Create" else "Unlock") {
            if (id != epoch || !canOpen()) return@action
            val pw = CharArray(password.length()) { password.text[it] }
            if (pw.isEmpty() || (h == null && (pw.size < 10 || pw.size != confirm!!.length() ||
                    pw.indices.any { pw[it] != confirm!!.text[it] }))) {
                pw.fill(' '); notice("Check the passphrase and confirmation"); return@action
            }
            clearInputs()
            bottom.addView(text("Checking…", 14f))
            perform(id, h == null) {
                try { store.password(h, pw) } finally { pw.fill(' ') }
            }
        }
        bottom.addView(submit, -1, -2)
        password.requestFocus()
        resetTimer()
    }

    private fun perform(id: Long, initial: Boolean, operation: () -> ThreadStore.Session) {
        bg.execute {
            val opened = runCatching(operation).getOrNull()
            ui.post {
                if (id != epoch || !canOpen() || !authenticating) { opened?.close(); return@post }
                if (opened == null) { fail(id); return@post }
                try {
                    pilot?.let { channel = it.newClient(this) }
                    val link = channel
                    if (initial) {
                        opened.peer = link?.checkpoint()
                        store.save(opened, true)
                    } else if (link != null) {
                        link.resumeFrom(requireNotNull(opened.peer))
                    }
                    if(link is Client && link.ready) {
                        val extra=composer?.missing(opened.entries.drop(6).map { it.packetId }).orEmpty()
                        for (line in extra) opened.entries.add(ThreadStore.Entry(
                            true,line.text,line.time,0,line.id,true))
                        if(extra.isNotEmpty()) store.save(opened,false)
                        syncComposer(link,opened)
                    }
                    session = opened
                    authenticating = false
                    runCatching { dialogue.sync(opened.entries) }
                    render()
                    resetTimer()
                    (link as? Client)?.start()
                } catch (_: Exception) { opened.close(); fail(id) }
            }
        }
    }

    private fun append(field: EditText) {
        val s = session ?: return
        if (!canOpen() || field !== input || field.text.isBlank()) return
        if (s.entries.size >= 200) { notice("Lab limit reached"); return }
        val body = field.text.toString()
        val peer = channel
        if (peer is Client && (!peer.ready || peer.full)) { notice("Wait for queued messages to send"); return }
        val ref = replyTo
        val target = if (ref > 0) s.entries[ref + 5].packetId else null
        val packet = try {
            if (peer is Client) peer.encryptReply(body,target) else peer?.encrypt(body)
        } catch (_: Exception) {
            lock(); notice("Unable to encrypt"); return
        }
        if (!persist(s, true, body, ref, packet?.let(ReplyFrame::id).orEmpty())) return
        if (peer != null && packet != null) {
            try { peer.queue(packet) } catch (_: Exception) { notice("Saved locally. Delivery failed.") }
        }
    }

    private fun persist(s: ThreadStore.Session, mine: Boolean, body: String, ref: Int, packetId: String, unverified:Boolean=false): Boolean {
        val draft = if (!mine) input?.text?.toString() else null
        s.entries.add(ThreadStore.Entry(mine, body, System.currentTimeMillis(),ref,packetId,unverified))
        try {
            channel?.let { s.peer = it.checkpoint() }
            store.save(s, false)
        } catch (_: Exception) {
            s.entries.removeAt(s.entries.lastIndex)
            if (channel != null) lock() // discard any uncommitted ratchet advancement
            notice("Could not save"); return false
        }
        try { syncComposer(channel,s) } catch (_:Exception) {
            lock()
            notice("Message saved. Check local storage.")
            return false
        }
        if (mine) replyTo = 0
        runCatching { dialogue.sync(s.entries) }
        render()
        if (mine) resetTimer() else if (!draft.isNullOrEmpty()) input?.setText(draft)
        return true
    }

    private fun fail(id: Long) {
        if (id == epoch) { lock(); notice("Could not open private history") }
    }

    private fun lock() {
        publicDraft?.text?.clear()
        replyTo = 0
        ++epoch
        ui.removeCallbacks(expiry)
        cancellation?.cancel()
        cancellation = null
        authenticating = false
        channel?.release()
        if (channel is Client) channel = null
        session?.close()
        session = null
        requireNotNull(getSystemService(InputMethodManager::class.java)).hideSoftInputFromWindow(root.windowToken, 0)
        render()
        if (active) generate()
    }

    private fun generate() {
        if (generating || !active || session != null || authenticating || !dialogue.pending() || !dialogue.hasModel()) return
        val id = epoch
        val source = dialogue
        generating = true
        inference.execute {
            val line = runCatching { source.generate() }.getOrNull()
            ui.post {
                generating = false
                if (id == epoch && canOpen() && !authenticating && session == null &&
                    source === dialogue && line != null && dialogue.commit(line)) {
                    render()
                    generate()
                } else if (id != epoch) generate()
            }
        }
    }

    private fun resetTimer() {
        ui.removeCallbacks(expiry)
        ui.postDelayed(expiry, 60000)
    }
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (session != null || input != null) resetTimer()
    }
    private val modelCheck = object:Runnable {
        override fun run() {
            if (!active) return
            if (dialogue.hasModel()) generate() else ui.postDelayed(this,5000L)
        }
    }
    override fun onResume() {
        super.onResume()
        active = true
        if (pilot != null && !dialogue.hasModel()) {
            ModelJob.schedule(this)
            ui.removeCallbacks(modelCheck)
            ui.postDelayed(modelCheck,5000L)
        }
        composer?.pump()
        val latest = CoverDialogue(this)
        if (latest.language != dialogue.language) {
            ++epoch
            dialogue = latest
            render()
        }
        generate()
    }
    override fun onPause() { ui.removeCallbacks(modelCheck); active = false; lock(); super.onPause() }
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (!focus && (session != null || input != null)) lock()
    }
    override fun onDestroy() { active = false; lock(); bg.shutdown(); inference.shutdown(); super.onDestroy() }
}
