package dev.lantahur.lab

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*

/** A directory of local aliases. It never opens a private thread or owns a Signal session. */
class ChatsActivity : Activity() {
    private val app get() = application as PilotApp
    private val burgundy by lazy { getColor(R.color.lantyr_burgundy) }
    private val slate = Color.rgb(104,76,91)
    private val blush = Color.rgb(247,223,233)
    private lateinit var listing: LinearLayout
    private lateinit var previewNote: TextView
    private var active = false
    private var dialog: AlertDialog? = null

    private fun dp(n:Int) = (n*resources.displayMetrics.density).toInt()
    private fun vertical()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun text(s:String,sp:Float,color:Int=burgundy,bold:Boolean=false) = TextView(this).apply {
        text=s
        textSize=sp
        setTextColor(color)
        if (bold) setTypeface(null,Typeface.BOLD)
        isSaveEnabled=false
    }
    private fun pill(color:Int)=GradientDrawable().apply {
        setColor(color)
        cornerRadius=dp(30).toFloat()
    }
    private fun expand()=LinearLayout.LayoutParams(0,-2,1f)
    private fun button(s:String,action:()->Unit)=text(s,16f,Color.WHITE,true).apply {
        gravity=Gravity.CENTER
        minHeight=dp(50)
        background=pill(burgundy)
        setPadding(dp(18),0,dp(18),0)
        isFocusable=true
        setOnClickListener { if(active) action() }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        if(android.os.Build.VERSION.SDK_INT>=33) setRecentsScreenshotEnabled(false)
        val root=vertical().apply {
            setBackgroundColor(getColor(R.color.lantyr_surface))
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture=View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            setOnApplyWindowInsetsListener { v,insets ->
                val edge=insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                v.setPadding(edge.left,edge.top,edge.right,edge.bottom)
                insets
            }
        }
        window.setDecorFitsSystemWindows(false)
        val header=LinearLayout(this).apply {
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(16),dp(12),dp(16),dp(12))
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) },dp(48),dp(48))
            addView(text(getString(R.string.app_name),21f,burgundy,true).apply { setPadding(dp(10),0,0,0) },expand())
            addView(button("Settings") { startActivity(Intent(this@ChatsActivity,MainActivity::class.java)) })
        }
        root.addView(header,-1,-2)
        root.addView(text("Chats",30f,burgundy,true).apply { setPadding(dp(20),dp(14),dp(20),dp(10)) })
        previewNote=text("",14f,slate).apply {
            setPadding(dp(20),dp(6),dp(20),dp(12))
            setOnClickListener { startActivity(Intent(this@ChatsActivity,MainActivity::class.java)) }
        }
        root.addView(previewNote,-1,-2)
        listing=vertical()
        root.addView(ScrollView(this).apply { addView(listing); isSaveEnabled=false },
            LinearLayout.LayoutParams(-1,0,1f))
        root.addView(button("Create or join group") { addContact(true) },
            LinearLayout.LayoutParams(-1,dp(52)).apply { setMargins(dp(20),dp(8),dp(20),0) })
        root.addView(button("+   Add contact") { addContact() },
            LinearLayout.LayoutParams(-1,dp(54)).apply { setMargins(dp(20),dp(12),dp(20),dp(18)) })
        setContentView(root)
        val prefs=getSharedPreferences("notifications",MODE_PRIVATE)
        if(android.os.Build.VERSION.SDK_INT>=33 && !prefs.getBoolean("asked",false)) {
            prefs.edit().putBoolean("asked",true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),71)
        }
    }
    private fun open(item:Contact,setup:Boolean=false,delete:Boolean=false) {
        if(!active) return
        active=false
        startActivity(Intent(this,ChatActivity::class.java)
            .putExtra("contact",item.id.toString()).putExtra("setup",setup).putExtra("delete-chat",delete))
    }
    private fun addContact(group:Boolean=false) {
        if (dialog!=null) return
        val name=EditText(this).apply {
            hint=if(group)"Group name on this phone" else "Nickname"
            isSingleLine=true
            filters=arrayOf(InputFilter.LengthFilter(48))
            isSaveEnabled=false
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val form=AlertDialog.Builder(this).setTitle(if(group)"Create or join group" else "Add contact")
            .setMessage(if(group)"Choose a local name. Each member can use their own name for this group." else "Choose a unique nickname. It will appear on this phone’s chat list even when locked.")
            .setView(name).setNegativeButton("Cancel",null).setPositiveButton("Continue",null).create()
        dialog=form
        form.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        form.setOnDismissListener { dialog=null }
        form.setOnShowListener {
            form.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (active) {
                    try {
                        val item=app.contacts.add(name.text.toString(),group)
                        form.dismiss()
                        open(item,true)
                    } catch (_:IllegalArgumentException) { name.error="Choose another nickname" }
                    catch (_:Exception) { name.error="Unable to save this contact" }
                }
            }
        }
        form.show()
    }
    private var showSaved=false
    private fun showChats() {
        val cloud=CloudPreview(this)
        previewNote.text=when {
            !cloud.enabled() -> "AI previews off · Settings"
            !cloud.available() -> cloud.status()
            else -> "AI previews on · Groq uses fictional context · Settings"
        }
        listing.removeAllViews()
        val items=try { app.contacts.all() } catch (_:Exception) {
            listing.addView(text("Chat list unavailable. Your saved chats have not been changed.",16f))
            return
        }
        if (items.isEmpty()) {
            listing.addView(text("Start your first chat",21f,burgundy,true).apply {
                gravity=Gravity.CENTER; setPadding(0,dp(60),0,dp(10))
            })
            listing.addView(text("Add a contact on each phone. One person gets a code and the other enters it.",17f,slate).apply {
                gravity=Gravity.CENTER; setPadding(dp(36),0,dp(36),0)
            })
            return
        }
        val saved=mutableListOf<Contact>()
        for (item in items.asReversed()) {
            val alias=item.alias
            val dialogue=CoverDialogue(this,item.id)
            val outbox=app.composerFor(item.id)
            outbox.pump()
            val waiting=runCatching {app.mailbox(item.id).waiting()}.getOrDefault(emptyList())
            if(dialogue.hidden() && !dialogue.cleaning()) {
                if(waiting.isEmpty() && outbox.lines().isEmpty()) {saved.add(item);continue}
                dialogue.reveal()
            }
            val pending=dialogue.pendingLines(waiting).lastOrNull()
            val fallback=when {
                waiting.isNotEmpty() -> "New messages"
                dialogue.pending() -> dialogue.pendingStatus()
                outbox.available -> "No messages yet"
                else -> "Continue setup"
            }
            val label=pending ?: dialogue.listPreview(outbox.lines()) ?: fallback
            val line=text(if(waiting.isEmpty()) label else "●  ${waiting.size}    $label",15f,slate).apply {
                maxLines=1; ellipsize=TextUtils.TruncateAt.END
            }
            val row=LinearLayout(this).apply {
                gravity=Gravity.CENTER_VERTICAL
                setPadding(dp(18),dp(14),dp(18),dp(14))
                isFocusable=true
                setOnClickListener { open(item,!outbox.available) }
                setOnLongClickListener { open(item,true,true);true }
                addView(text(alias.take(Character.charCount(alias.codePointAt(0))).uppercase(),19f,burgundy,true).apply {
                    background=pill(blush); gravity=Gravity.CENTER
                },dp(48),dp(48))
                addView(vertical().apply {
                    setPadding(dp(14),0,dp(10),0)
                    addView(text(if(item.group)"Group · $alias" else alias,18f,burgundy,true).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END })
                    addView(line)
                },expand())
                addView(text("›",25f,slate))
            }
            listing.addView(row,-1,-2)
            listing.addView(View(this).apply { setBackgroundColor(blush) },-1,dp(1))
            Delivery.prepare(app,item.id)
        }
        if(saved.isNotEmpty()) {
            listing.addView(button(if(showSaved)"Close saved contacts" else "Saved contacts and groups") {
                showSaved=!showSaved;showChats()
            },-1,-2)
            if(showSaved)for(c in saved)listing.addView(text(c.alias,18f,burgundy,true).apply {
                setPadding(dp(20),dp(14),dp(20),dp(14))
                setOnClickListener { open(c) }
            },-1,-2)
        }
    }
    override fun onResume() {
        super.onResume()
        active=true
        showChats()
        Delivery.watch(this) { if(active) showChats() }
    }
    override fun onPause() {
        active=false
        showSaved=false
        Delivery.leave(this)
        dialog?.dismiss()
        super.onPause()
    }
}
