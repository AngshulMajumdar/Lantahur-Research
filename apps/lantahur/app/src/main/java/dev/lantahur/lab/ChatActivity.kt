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
    private lateinit var contact: Contact
    private val store by lazy { ThreadStore(this,contact.id) }
    private var initialized = false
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
        fun newClient(host: ChatActivity, id: ContactId): Client
        fun composerFor(id:ContactId):Composer
    }
    private val composer get()=pilot?.composerFor(contact.id)?.takeIf { it.available }
    private var publicDraft:EditText?=null
    private fun syncComposer(link:Channel?, s:ThreadStore.Session) {
        (link as? Client)?.bindComposer(s.entries.size-6)
    }
    interface Client : Channel {
        fun encryptReply(text: String, target: String?): ByteArray
        fun encryptMedia(parts:List<MediaPart>):ByteArray
        fun decryptMessage(packet: ByteArray): Received
        fun bindComposer(count:Int)
        val needsInvite: Boolean
        val ready: Boolean
        val full: Boolean
        val code: String
        val status: String
        val pairingDigits:String
        val discovering:Boolean
        fun joinCode(setup:String,display:String)
        fun join(invite: String)
        fun verify()
        fun start()
        val repairing:Boolean get()=false
        fun beginRepair() { error("Only for direct chats") }
        fun cancelRepair() { error("Only for direct chats") }
        fun resetSetup()
        fun localCheck(): String
    }
    private val pilot get() = application as? Provider
    private var channel: Channel? = null
    fun ownsClient(c: Client) = channel === c && session != null && canOpen()
    fun refreshClient(c: Client, redraw: Boolean) {
        if (!ownsClient(c)) return
        if (redraw) { render(); resetTimer() } else subtitle.text = c.status
    }
    fun clientNotice(message: String) = notice(message)
    fun cancelClient(c: Client) {
        if(!ownsClient(c)) return
        c.release()
        channel=checkNotNull(pilot).newClient(this,contact.id)
        render()
    }
    fun stopClient(c: Client) {
        if (channel === c) {
            lock()
            notice("Chat paused. Check the connection or pairing.")
        }
    }
    private var connecting=false
    private fun connect(c:Client,digits:String?,form:PairingView) {
        if(connecting || !ownsClient(c) || !c.needsInvite) return
        connecting=true
        val attempt=epoch
        resetTimer()
        bg.execute {
            val response=runCatching {Pairing.connect(digits)}
            ui.post {
                if(attempt!=epoch || !ownsClient(c) || !c.needsInvite) return@post
                connecting=false
                try {
                    val result=response.getOrThrow()
                    c.joinCode(result.setup,result.display)
                } catch(e:Exception) {
                    form.errorMessage(when(e) {
                        is Pairing.Failure -> e.reason
                        is java.io.IOException -> "Could not reach the relay. Check your connection and try again."
                        else -> "Could not start pairing. Try again."
                    })
                }
            }
        }
    }
    private var roomDraft=""
    private var showMembers=false
    private var confirming=""
    private fun roomSetup(client:RoomClient) {
        messages.removeAllViews()
        messages.addView(text("Set up group",23f))
        if(client.working){messages.addView(text("Connecting…",16f));return}
        val name=field("Your name in this group",false).apply{setSingleLine()}
        messages.addView(name,-1,-2)
        messages.addView(text("Starting a group? Create it, then get a separate code for each person.",15f))
        fun submit(number:String?) {
            if(!ownsClient(client) || client.working)return
            try {client.setup(name.text.toString(),number)}
            catch(_:Exception){notice("Enter your name (up to 32 characters) and check the code.")}
        }
        messages.addView(action("Create group"){submit(null)},-1,-2)
        messages.addView(text("Already invited? Enter the eight digits or paste the shared message.",15f))
        val digits=EditText(this).apply{
            hint="Group code";isSaveEnabled=false;setSingleLine()
            setRawInputType(InputType.TYPE_CLASS_NUMBER)
            setTextColor(Color.parseColor(ink))
        }
        messages.addView(digits,-1,-2)
        messages.addView(action("Join group"){submit(digits.text.toString())},-1,-2)
        if(client.error.isNotEmpty())messages.addView(text(client.error,16f,"#922916"))
    }
    private fun roomPanel(c:RoomClient,s:ThreadStore.Session) {
        val roster=c.members ?: return
        if(c.inactive){messages.addView(text("You are no longer in this group.",16f));return}
        val panel=column()
        fun command(op:String,data:ByteArray=byteArrayOf()) {
            if(ownsClient(c) && !c.working && !c.inactive){confirming="";c.request(op,data)}
        }
        if(roster.owner) {
            panel.addView(action("Get a new invitation code"){command("invite")},-1,-2)
            panel.addView(text("One code per person, valid for five minutes. A new code replaces the previous one.",14f))
            if(c.invite.isNotBlank()){
                panel.addView(text(c.invite,30f).apply{gravity=Gravity.CENTER})
                panel.addView(action("Share group code"){
                    if(ownsClient(c)) {
                        val send=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"Lantahur group code: "+c.invite)
                        runCatching {startActivity(Intent.createChooser(send,"Share group code"))}
                    }
                },-1,-2)
            }
        }
        if(c.working)panel.addView(text("Updating…",15f))
        if(c.error.isNotBlank())panel.addView(text(c.error,15f,"#922916"))
        for(member in roster.active) {
            val mine=member.id==roster.me
            val who=roster.label(member.id)
            val name=s.entries.lastOrNull{it.author.startsWith("$who · ")}?.author ?: who
            val row=LinearLayout(this).apply {gravity=Gravity.CENTER_VERTICAL}
            row.addView(text(if(mine)"$who (you)" else name,16f),fill())
            if(roster.owner!=mine) {
                val op=if(mine)"leave" else "remove"
                row.addView(action(if(confirming==member.id)"Confirm" else if(mine)"Leave" else "Remove"){
                    if(confirming==member.id)command(op,if(mine)byteArrayOf() else member.id.toByteArray())
                    else {confirming=member.id;render()}
                })
            }
            panel.addView(row,-1,-2)
        }
        messages.addView(panel,-1,-2)
    }
    private fun setup(c:Client) {
        if(c is RoomClient){roomSetup(c);return}
        messages.removeAllViews()
        if(c.repairing) {
            messages.addView(text("Re-pair with "+contact.alias,19f))
            bottom.addView(action("Cancel re-pairing") {
                if(ownsClient(c) && c.repairing) {
                    connecting=false
                    ++epoch
                    c.cancelRepair()
                }
            },-1,-2)
        }
        fun center(s:String,sp:Float)=text(s,sp).apply {
            gravity=Gravity.CENTER
            setPadding(dp(8),dp(12),dp(8),dp(12))
        }
        when {
            c.needsInvite -> {
                lateinit var form:PairingView
                form=PairingView(this) { connect(c,it,form) }
                messages.addView(form,-1,-2)
            }
            c.discovering && c.pairingDigits.isNotEmpty() -> {
                messages.addView(center("Your pairing code",23f),-1,-2)
                val code=Pairing.format(c.pairingDigits)
                messages.addView(center(code,35f).apply {
                    setTypeface(Typeface.MONOSPACE,Typeface.BOLD)
                    background=box("#FFFFFF",18)
                },-1,-2)
                messages.addView(center("Read this number to the other person. They enter it in Lantahur and tap Connect.",17f),-1,-2)
                messages.addView(center("Use once within 5 minutes. Only share with the person you want to pair with.",14f),-1,-2)
                messages.addView(action("Share code") {
                    if(ownsClient(c) && c.discovering) {
                        val intent=Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT,Pairing.SHARE_PREFIX+" "+code)
                        try {startActivity(Intent.createChooser(intent,"Share pairing code"))}
                        catch(_:Exception){notice("Read the number to the other person.")}
                    }
                },-1,-2)
                bottom.addView(action("Start over"){if(ownsClient(c)) c.resetSetup()},-1,-2)
            }
            c.code.isNotEmpty() -> {
                // Preserve pending legacy pairings, which required independent verification.
                messages.addView(center("This request was started in an earlier version. Compare the code with your contact or start over.",16f),-1,-2)
                messages.addView(center(c.code,17f),-1,-2)
                bottom.addView(action("Codes match"){if(ownsClient(c)) c.verify()},-1,-2)
                bottom.addView(action("Start over"){if(ownsClient(c)) c.resetSetup()},-1,-2)
            }
            else -> {
                messages.addView(center(if(c.discovering) "Waiting for the other phone" else "Finishing pairing…",22f),-1,-2)
                messages.addView(center("Keep both chats open. Your conversation will open automatically.",16f),-1,-2)
                bottom.addView(action("Start over"){if(ownsClient(c) && !c.ready) c.resetSetup()},-1,-2)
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
        check(channel == null)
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
        if (!canOpen() || s.entries.size >= Temporal.LIMIT+6 || packet.size !in 2..65536) return false
        val packetId=ReplyFrame.id(packet)
        // Older duplicate delivery, including a retry after intervening frames.
        if(peer is Client && (packetId in s.discarded || s.entries.any { !it.mine && it.packetId==packetId }))
            return checkpointChannel(peer)
        val (body, target, unverified, part, author) = try {
            if (peer is Client) peer.decryptMessage(packet) else Received(peer.decrypt(packet),null,false)
        } catch (_: Exception) { return false }
        if(part!=null) {
            try {
                val media=MediaFiles(noBackupFilesDir,contact.id)
                media.save(part,s.key)
                if(part.index+1<part.info.count) return checkpointChannel(peer)
                media.load(part.info,s.key).fill(0)
                return persist(s,false,part.info.label,0,packetId,false,part.info.header(),author)
            } finally {part.bytes.fill(0)}
        }
        if (body.isBlank() || body.length > 1000) { lock(); return false }
        val ref = if (target == null) 0 else s.entries.drop(6).indexOfFirst { it.packetId == target } + 1
        return persist(s, false, body, ref, packetId, unverified,author=author)
    }

    private var session: ThreadStore.Session? = null
    private var cancellation: CancellationSignal? = null
    @Volatile private var epoch = 0L
    private var active = false
    private var authenticating = false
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
        val chosen = runCatching {
            val id = ContactId.parse(requireNotNull(intent.getStringExtra("contact")))
            (application as PilotApp).contacts.all().single { it.id == id }
        }.getOrNull()
        if (state != null) { intent.removeExtra("setup");intent.removeExtra("delete-chat") }
        if (chosen == null) { finish(); return }
        contact = chosen
        dialogue = CoverDialogue(this,contact.id)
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
        val label = contact.alias
        bar.addView(action("‹") { finish() }.apply { contentDescription = "Back to chats"; textSize = 28f })
        val avatar = text(label.take(Character.charCount(label.codePointAt(0))), 22f, "#164A42").apply {
            gravity = Gravity.CENTER
            background = box("#F5D19A", 24)
            setTypeface(null, Typeface.BOLD)
        }
        icon = avatar
        bar.addView(avatar, dp(44), dp(44))
        val title = column().apply { setPadding(dp(12), 0, 0, 0) }
        peerTitle = text(label, 19f, "#FFFFFF").apply {
            setTypeface(null, Typeface.BOLD)
            maxLines=1
            ellipsize=android.text.TextUtils.TruncateAt.END
        }
        title.addView(peerTitle)
        subtitle = text("", 13f, "#C8EAE2")
        title.addView(subtitle)
        title.setOnLongClickListener { unlock(); true }
        bar.addView(title, fill())
        menu = action("Settings") {
            if (session != null || authenticating) lock()
            else startActivity(Intent(this, MainActivity::class.java))
        }
        more=action("⋮") {
            val opened=session ?: return@action
            if(removal.visibility==View.VISIBLE)closeRemoval() else choices(opened)
        }.apply { contentDescription="Chat options";textSize=24f }
        bar.addView(more)
        bar.addView(menu)
        root.addView(bar, -1, -2)
        removal=column().apply {
            setPadding(dp(16),dp(12),dp(16),dp(12))
            setBackgroundColor(Color.WHITE)
            visibility=View.GONE
        }
        root.addView(removal,-1,-2)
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
        initialized = true
        render()
    }

    // Confirmation stays in the secured window. A dialog would steal focus and relock it.
    private lateinit var more:TextView
    private lateinit var removal:LinearLayout
    private fun closeRemoval() {
        removal.removeAllViews()
        removal.visibility=View.GONE
    }
    private fun choices(s:ThreadStore.Session) {
        if(s!==session || !canOpen())return
        closeRemoval()
        removal.visibility=View.VISIBLE
        val direct=channel as? Client
        if(!contact.group && direct?.ready==true)removal.addView(action("Re-pair") {
            if(!ownsClient(direct) || !direct.ready)return@action
            closeRemoval()
            removal.visibility=View.VISIBLE
            removal.addView(text("Re-pair with "+contact.alias+"?",17f,ink))
            removal.addView(text("Keep saved history here. The other phone starts fresh. Share a new code only with this contact. When connected, the old connection and its queued messages are discarded.",14f,ink))
            val row=LinearLayout(this)
            row.addView(action("Cancel"){closeRemoval()},fill())
            row.addView(action("Continue") {
                if(session===s && ownsClient(direct) && direct.ready && removal.visibility==View.VISIBLE) {
                    closeRemoval()
                    if(fileBusy || filePicker){ notice("Finish the file transfer first");return@action }
                    clearFile()
                    replyTo=0
                    ++epoch
                    try { direct.beginRepair() } catch(_:Exception) {lock();notice("Could not start re-pairing")}
                }
            },fill())
            removal.addView(row,-1,-2)
        },-1,-2)
        removal.addView(action("Clear history") { confirmRemoval(s,0,false) },-1,-2)
        removal.addView(action("Delete chat") { confirmRemoval(s,0,true) },-1,-2)
        removal.addView(action("Cancel") { closeRemoval() },-1,-2)
    }
    private fun confirmRemoval(s:ThreadStore.Session,position:Int,hide:Boolean) {
        if(s!==session || !canOpen())return
        val selected=if(position==0)null else s.entries.getOrNull(position+5) ?: return
        val size=s.entries.size
        closeRemoval()
        removal.visibility=View.VISIBLE
        val question=when {
            position>0 -> "Delete message #$position and its preview?"
            hide -> "Delete this chat and its history? It will leave your chat list. New messages can bring it back."
            else -> "Clear all saved messages, previews and attachments? This chat will stay on your list."
        }
        removal.addView(text(question,17f,ink).apply { setTypeface(null,Typeface.BOLD) })
        removal.addView(text("Only on this phone. Other people’s copies and exported files stay. This cannot be undone.",14f,ink))
        val row=LinearLayout(this)
        row.addView(action("Cancel") { closeRemoval() },fill())
        row.addView(action(if(position==0 && !hide)"Clear history" else "Delete for me") {
            if(s!==session || !canOpen() || removal.visibility!=View.VISIBLE) return@action
            closeRemoval()
            if(fileBusy || filePicker) { notice("Finish the file transfer first");return@action }
            if((selected==null && size!=s.entries.size) ||
               (selected!=null && s.entries.getOrNull(position+5)!==selected)) {
                notice("Messages changed. Select again.");return@action
            }
            val draft=input?.text?.toString().orEmpty()
            try {
                val box=pilot?.composerFor(contact.id) as? PublicOutbox
                store.erase(s,position,hide,dialogue,box,MediaFiles(noBackupFilesDir,contact.id))
                Delivery.clear(this,contact.id)
                replyTo=0
                clearFile()
                ++epoch
                if(hide) { lock();finish();return@action }
                render()
                if(draft.isNotEmpty()) input?.setText(draft)
                generate()
                resetTimer()
                notice(if(position==0)"History cleared" else "Message deleted")
            } catch(_:Exception) {
                lock()
                notice("Deletion interrupted. Unlock to check your history.")
            }
        }.apply { background=box("#A32036",24) },fill())
        removal.addView(row,-1,-2)
        resetTimer()
    }
    private fun render() {
        val current = session
        val keepDraft=if(current!=null && channel is RoomClient)input?.text?.toString() else null
        val draftText=if(current==null && !authenticating) publicDraft?.text?.toString() else null
        messages.removeAllViews()
        more.visibility=if(current==null || (channel as? Client)?.repairing==true)View.GONE else View.VISIBLE
        menu.text = if (current == null) "Settings" else "Lock"
        val client = channel as? Client
        subtitle.text = when {
            client != null && current != null -> client.status
            pilot != null -> "Lantahur"
            channel != null && current != null -> "Private · encrypted"
            channel != null -> "Lantahur"
            current == null -> "Offline"
            else -> "Private · saved on this phone"
        }
        messages.addView(text(if (current == null) "TODAY" else if (pilot != null) "PRIVATE CHAT" else "LOCAL HISTORY", 11f, "#58736B").apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.09f
            setPadding(0, dp(4), 0, dp(14))
        }, -1, -2)
        if (current == null) {
            val ids = runCatching { (application as? PilotApp)?.mailbox(contact.id)?.waiting().orEmpty() }.getOrDefault(emptyList())
            val covers = dialogue.bubbles(composer?.lines().orEmpty()).drop(dialogue.seed.size) + dialogue.pendingLines(ids).map { false to it }
            if(ids.isNotEmpty()) subtitle.text="${ids.size} new"
            if (covers.isEmpty()) {
                messages.addView(text(when {
                    ids.isNotEmpty() -> "${ids.size} new"
                    dialogue.pending() -> if(dialogue.hasModel()) "Loading messages…" else ModelJob.describe(this)
                    else -> "No messages yet"
                },16f).apply {
                    gravity=Gravity.CENTER
                    setOnLongClickListener { unlock(); true }
                })
                if (composer == null) {
                    messages.addView(action("Set up chat") { unlock() })
                }
            }
            for ((mine,line) in covers) bubble(mine,line,"")
        } else {
            if(client is RoomClient && client.ready && (showMembers || client.inactive || client.members?.others.isNullOrEmpty()))
                roomPanel(client,current)
            val fmt = SimpleDateFormat("d MMM · HH:mm", Locale.getDefault())
            current.entries.forEachIndexed { i, entry ->
                if (pilot != null && i < 6) return@forEachIndexed
                val id = i - 5
                val marker = if (id <= 0) "" else "#$id   "
                val ref = if (entry.replyTo == 0) "" else "↪ #${entry.replyTo}   "
                val canQuote = channel == null || (channel is Client && entry.packetId.isNotEmpty())
                val file=entry.media.takeIf {it.isNotEmpty()}?.let(MediaInfo::parse)
                bubble(entry.mine,file?.let { "${it.label} · ${it.name}" } ?: entry.text,(if(entry.author.isEmpty())"" else entry.author+"   ")+marker+ref+fmt.format(Date(entry.time)),if (canQuote) id else 0,entry.unverified,id)
                if(file!=null) messages.addView(action("Save a copy · ${(file.size+1023)/1024} KB") { exportFile(file) })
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
            bottom.addView(text(if (pilot != null) "Lantahur" else if (channel == null) "Local chat  ·  No messages leave this phone" else "Paired devices", 13f, "#56756D").apply {
                gravity = Gravity.CENTER
                minHeight = dp(40)
            }, -1, -2)
        } else if (client != null && !client.ready) {
            setup(client)
        } else {
            if(client is RoomClient) {
                if(client.inactive)return
                if(!client.members?.others.isNullOrEmpty()){
                    bottom.addView(action(if(showMembers)"Back to messages" else "Group members · ${client.members!!.active.size}"){
                        if(!showMembers)roomDraft=input?.text?.toString().orEmpty()
                        showMembers=!showMembers;confirming="";render()
                    },-1,-2)
                    if(showMembers){scroll.scrollTo(0,0);return}
                } else {scroll.scrollTo(0,0);return}
            }
            if(client!=null && (chosenSource!=null || chosenDestination!=null)) {
                val choices=LinearLayout(this)
                choices.addView(action("Cancel") {clearFile();render()},fill())
                choices.addView(action(if(chosenSource!=null) "Send attachment" else "Save outside app") {
                    completeFile(current,client)
                },fill())
                bottom.addView(choices,-1,-2)
            }
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            replyButton = text("Reply to #$replyTo    ×", 14f,teal).apply {
                minHeight = dp(40)
                gravity = Gravity.CENTER_VERTICAL
                visibility = if (replyTo==0) View.GONE else View.VISIBLE
                setOnClickListener { selectReply(0) }
            }
            bottom.addView(replyButton,-1,-2)
            val draft = field(if (channel == null) "Write a local message" else "Message", false)
            if(!keepDraft.isNullOrEmpty())draft.setText(keepDraft)
            else if(roomDraft.isNotEmpty()){draft.setText(roomDraft);roomDraft=""}
            input = draft
            if(client!=null) row.addView(action("+") { pickFile() }.apply { contentDescription="Attach photo, document or short video" })
            row.addView(draft, fill())
            row.addView(action(if (channel == null) "Save" else "Send") { append(draft) })
            bottom.addView(row, -1, -2)
        }
        if(client!=null && current!=null && !client.ready) scroll.scrollTo(0,0)
        else scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(mine: Boolean, value: String, stamp: String, id: Int = 0, unverified:Boolean=false,position:Int=0) {
        val body = column().apply {
            background = box(if (mine) "#CDEDE1" else "#FFFFFF", 17)
            setPadding(dp(14), dp(10), dp(14), dp(7))
            if (id > 0) setOnClickListener { selectReply(id) }
            val opened=session
            val item=opened?.entries?.getOrNull(position+5)
            setOnLongClickListener {
                if(opened==null && session==null) unlock()
                else if(opened!=null && position>0 && opened.entries.getOrNull(position+5)===item)
                    confirmRemoval(opened,position,false)
                true
            }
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
        if (h==null || h.biometric) {
            try {
                val device=store.acceptsDeviceLock(h)
                val methods=if(device) strong or BiometricManager.Authenticators.DEVICE_CREDENTIAL else strong
                if(requireNotNull(getSystemService(BiometricManager::class.java)).canAuthenticate(methods)!=BiometricManager.BIOMETRIC_SUCCESS) {
                    lock()
                    notice(if(device) "Set up a screen lock in Android settings first." else "This older chat needs its original biometric.")
                    return
                }
                val crypto = BiometricPrompt.CryptoObject(store.prepare(h))
                val signal = CancellationSignal()
                cancellation = signal
                BiometricPrompt.Builder(this)
                    .setTitle(if (h == null) "Set up chat" else "Unlock chat")
                    .setSubtitle("Lantahur")
                    .setAllowedAuthenticators(methods)
                    .apply { if(!device) setNegativeButton("Cancel", mainExecutor) { _, _ -> if (id == epoch) lock() } }
                    .build().authenticate(crypto, signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationError(code: Int, msg: CharSequence) {
                            if (id == epoch) lock()
                        }
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            if (id != epoch || !authenticating || signal.isCanceled) return
                            val cipher=result.cryptoObject?.cipher
                            if(cipher==null || cipher!==crypto.cipher){fail(id);return}
                            fun finishPrompt(remaining:Int) {
                                if(id!=epoch || !authenticating || signal.isCanceled) return
                                if(!canOpen() || !hasWindowFocus()) {
                                    if(remaining>0) ui.postDelayed({finishPrompt(remaining-1)},75) else lock()
                                    return
                                }
                                cancellation=null
                                perform(id,h==null){store.biometric(h,cipher)}
                            }
                            finishPrompt(20)
                        }
                    })
            } catch (_: Exception) { fail(id) }
        } else passwordForm(h, id)
    }

    private fun passwordForm(h: ThreadStore.Header?, id: Long) {
        clearInputs()
        bottom.addView(text(if (h == null) "Create a chat passphrase · 10+ characters\nThis phone only. No recovery." else "Chat passphrase", 14f))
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
                    pilot?.let { channel = it.newClient(this,contact.id) }
                    val link = channel
                    if (initial) {
                        opened.peer = link?.checkpoint()
                        store.save(opened, true)
                    } else if (link != null) {
                        link.resumeFrom(requireNotNull(opened.peer))
                    }
                    if(dialogue.cleaning())store.finishErase(opened,dialogue,
                        pilot?.composerFor(contact.id) as? PublicOutbox,MediaFiles(noBackupFilesDir,contact.id))
                    if(link is Client && link.repairing)syncComposer(link,opened)
                    if(link is Client && link.ready) {
                        val extra=composer?.missing(opened.entries.drop(6).map { it.packetId }).orEmpty()
                        for (line in extra) opened.entries.add(ThreadStore.Entry(
                            true,line.text,line.time,0,line.id,true))
                        if(extra.isNotEmpty()) store.save(opened,false)
                        syncComposer(link,opened)
                    }
                    Delivery.clear(this,contact.id)
                    session = opened
                    authenticating = false
                    runCatching { dialogue.sync(opened.entries) }
                    generate()
                    render()
                    visualContext(opened)
                    resetTimer()
                    (link as? Client)?.start()
                    if(intent.getBooleanExtra("delete-chat",false)) {
                        intent.removeExtra("delete-chat")
                        confirmRemoval(opened,0,true)
                    }
                } catch (_: Exception) { channel?.release(); channel=null; opened.close(); fail(id) }
            }
        }
    }

    private var chosenSource:android.net.Uri?=null
    private var chosenDestination:android.net.Uri?=null
    private var exportId:UUID?=null
    private var filePicker=false
    private var fileBusy=false
    private fun pickFile() {
        if(!canOpen() || session==null || filePicker || fileBusy) return
        notice("Photos, documents and short videos up to 1.5 MiB. Unlock again to confirm.")
        filePicker=true
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type="*/*"
                putExtra(Intent.EXTRA_MIME_TYPES,MediaInfo.formats.toTypedArray())
            },81)
        } catch (_:Exception) {filePicker=false;notice("No file picker available")}
    }
    private fun exportFile(info:MediaInfo) {
        if(!canOpen() || session==null || filePicker || fileBusy) return
        filePicker=true
        exportId=info.uuid
        notice("The saved copy will be outside Lantahur. Unlock again to confirm.")
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type=info.mime
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE,info.name)
            },82)
        } catch(_:Exception) {filePicker=false;exportId=null;notice("No file picker available")}
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode !in 81..82 || !filePicker) return
        filePicker=false
        val uri=data?.data
        if(resultCode!=RESULT_OK || uri==null || uri.scheme!="content") {exportId=null;return}
        if(requestCode==81) chosenSource=uri else chosenDestination=uri
        intent.putExtra("setup",true)
    }
    private fun clearFile() {
        chosenSource=null
        chosenDestination=null
        if(!filePicker) exportId=null
    }
    private fun completeFile(s:ThreadStore.Session,c:Client) {
        if(session!==s || !canOpen() || fileBusy || c.full) return
        val destination=chosenDestination
        val source=chosenSource
        val target=exportId
        clearFile()
        if(destination!=null) {
            val info=s.entries.asSequence().filter {it.media.isNotBlank()}
                .map { MediaInfo.parse(it.media) }.firstOrNull { it.uuid==target } ?: return
            try {
                val bytes=MediaFiles(noBackupFilesDir,contact.id).load(info,s.key)
                fileBusy=true
                bg.execute {
                    val result=runCatching {
                        try { checkNotNull(contentResolver.openOutputStream(destination,"wt")).use {it.write(bytes)} }
                        finally {bytes.fill(0)}
                    }
                    ui.post { fileBusy=false; if(active) notice(if(result.isSuccess) "Saved outside Lantahur" else "Save failed") }
                }
            } catch(_:Exception) {notice("Could not verify the file")}
            render()
        } else if(source!=null) {
            if(s.entries.size>=Temporal.LIMIT+6 || c.status!="Paired · encrypted") {
                notice("Wait for queued messages before attaching a file")
                render()
                return
            }
            val generation=epoch
            fileBusy=true
            render()
            bg.execute {
                val result=runCatching {
                    val mime=requireNotNull(contentResolver.getType(source))
                    require(mime in MediaInfo.formats)
                    val name=contentResolver.query(source,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                        if(it.moveToFirst()) it.getString(0) else null
                    } ?: "attachment"
                    val out=java.io.ByteArrayOutputStream()
                    checkNotNull(contentResolver.openInputStream(source)).use {
                        val buf=ByteArray(16384)
                        while(true) {
                            val n=it.read(buf)
                            if(n<0) break
                            require(n>0 && out.size()+n<=MediaInfo.MAX)
                            out.write(buf,0,n)
                        }
                        buf.fill(0)
                    }
                    val data=out.toByteArray()
                    val meta=MediaInfo(UUID.randomUUID(),name,mime,data.size,ReplyFrame.id(data))
                    try {meta.parts(data)} finally {data.fill(0)}
                }
                ui.post {
                    fileBusy=false
                    val parts=result.getOrNull()
                    if(parts==null) {
                        if(active) notice("Choose a supported file under 1.5 MiB")
                        return@post
                    }
                    try {
                        if(generation!=epoch || session!==s || !ownsClient(c)) return@post
                        val meta=parts.first().info
                        val files=MediaFiles(noBackupFilesDir,contact.id)
                        parts.forEach {files.save(it,s.key)}
                        val packet=c.encryptMedia(parts)
                        if(persist(s,true,meta.label,0,ReplyFrame.id(packet),false,meta.header())) c.queue(packet)
                    } catch(_:Exception) { lock();notice("Attachment could not be queued") }
                    finally {parts.forEach {it.bytes.fill(0)}}
                }
            }
        }
    }

    private fun append(field: EditText) {
        val s = session ?: return
        if (!canOpen() || field !== input || field.text.isBlank()) return
        if (s.entries.size >= Temporal.LIMIT+6) { notice("Chat storage limit reached"); return }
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
        if(peer is RoomClient)field.text.clear()
        if (!persist(s, true, body, ref, packet?.let(ReplyFrame::id).orEmpty())) return
        if (peer != null && packet != null) {
            try { peer.queue(packet) } catch (_: Exception) { notice("Saved locally. Delivery failed.") }
        }
    }

    private fun persist(s: ThreadStore.Session, mine: Boolean, body: String, ref: Int, packetId: String, unverified:Boolean=false,media:String="",author:String=""): Boolean {
        val draft = if (!mine) input?.text?.toString() else null
        s.entries.add(ThreadStore.Entry(mine, body, System.currentTimeMillis(),ref,packetId,unverified,media,author))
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
        dialogue.reveal()
        if (mine) replyTo = 0
        runCatching { dialogue.sync(s.entries) }
        generate()
        if(media.isNotEmpty()) visualContext(s)
        render()
        if (mine) resetTimer() else if (!draft.isNullOrEmpty()) input?.setText(draft)
        return true
    }

    private var inspecting=false
    private val inspected=mutableSetOf<String>()
    private fun visualContext(s:ThreadStore.Session) {
        if(inspecting || !active || session!==s || !dialogue.hasModel()) return
        val idx=s.entries.indices.reversed().take(20).firstOrNull { i ->
            val entry=s.entries[i]
            entry.media.isNotEmpty() && entry.media !in inspected && entry.text=="Photo"
        } ?: return
        val header=s.entries[idx].media
        val info=MediaInfo.parse(header)
        inspected.add(header)
        val generation=epoch
        val source=dialogue
        val bytes=runCatching {MediaFiles(noBackupFilesDir,contact.id).load(info,s.key)}.getOrNull() ?: return
        inspecting=true
        inference.execute {
            val cue=try {runCatching { source.inspectImage(bytes) {generation==epoch} }.getOrNull()}
                finally {bytes.fill(0)}
            ui.post {
                inspecting=false
                if(generation==epoch && session===s && active && cue!=null) source.recordCue(idx-5,cue)
                else if(generation!=epoch) inspected.remove(header)
                session?.let {visualContext(it)}
            }
        }
    }

    private fun fail(id: Long) {
        if (id == epoch) { lock(); notice("Could not open private history") }
    }

    private fun lock() {
        if (!initialized) return
        closeRemoval()
        intent.removeExtra("delete-chat")
        if(!filePicker && !intent.getBooleanExtra("setup",false)) clearFile()
        showMembers=false;confirming="";roomDraft=""
        connecting = false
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
        (application as? PilotApp)?.let { Delivery.prepare(it,contact.id) }
    }

    private fun resetTimer() {
        ui.removeCallbacks(expiry)
        ui.postDelayed(expiry, if((channel as? Client)?.ready==false) 300000 else 60000)
    }
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (session != null || input != null) resetTimer()
    }
    private val modelCheck = object:Runnable {
        override fun run() {
            if (!active) return
            if(session==null && !authenticating && dialogue.pending() && dialogue.preview()==null) render()
            if (dialogue.hasModel()) generate() else ui.postDelayed(this,5000L)
        }
    }
    override fun onResume() {
        super.onResume()
        if (!initialized) return
        active = true
        if (pilot != null && !dialogue.hasModel()) {
            ModelJob.schedule(this)
            ui.removeCallbacks(modelCheck)
            ui.postDelayed(modelCheck,5000L)
        }
        Delivery.watch(this) { id ->
            if (active && session==null && !authenticating && id==contact.id) render()
        }
        composer?.pump()
        val latest = CoverDialogue(this,contact.id)
        if (latest.language != dialogue.language) {
            ++epoch
            dialogue = latest
        }
        if(session==null && !authenticating) render()
        generate()
    }
    override fun onPause() {
        Delivery.leave(this)
        ui.removeCallbacks(modelCheck)
        active=false
        // Android may pause the Activity to show its PIN or pattern screen.
        // Never carry an open session or a private input field across a pause.
        if(session!=null || !authenticating || cancellation==null || isFinishing) lock()
        super.onPause()
    }
    override fun onWindowFocusChanged(focus: Boolean) {
        super.onWindowFocusChanged(focus)
        if (focus && initialized && active && intent.getBooleanExtra("setup",false)) {
            intent.removeExtra("setup")
            unlock()
        }
        if (!focus && (session != null || input != null)) lock()
    }
    override fun onDestroy() { active = false; lock(); bg.shutdown(); inference.shutdown(); super.onDestroy() }
}
