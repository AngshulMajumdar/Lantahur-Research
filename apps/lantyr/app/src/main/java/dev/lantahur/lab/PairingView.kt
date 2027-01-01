package dev.lantahur.lab

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*

/** The two actions are available immediately, even without a share target or camera. */
internal class PairingView(context: Context, private val request:(String?)->Unit):LinearLayout(context) {
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
    private val ink=context.getColor(R.color.lantyr_burgundy)
    private fun label(value:String,sp:Float)=TextView(context).apply {
        text=value; textSize=sp; setTextColor(ink);gravity=Gravity.CENTER
        setPadding(dp(6),dp(8),dp(6),dp(10));isSaveEnabled=false
    }
    private fun button(value:String,click:()->Unit)=Button(context).apply {
        text=value; isAllCaps=false; textSize=17f
        minHeight=dp(52);setTextColor(Color.WHITE)
        background=GradientDrawable().apply {setColor(ink);cornerRadius=dp(26).toFloat()}
        setOnClickListener {click()}
    }
    private val number=EditText(context).apply {
        hint="8-digit code"
        setSingleLine();textSize=22f;gravity=Gravity.CENTER;typeface=Typeface.MONOSPACE
        // A numeric KeyListener strips characters before validation, including paste errors.
        setRawInputType(InputType.TYPE_CLASS_NUMBER)
        imeOptions=EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setTextColor(ink);setHintTextColor(Color.rgb(109,82,95))
        setPadding(dp(6),dp(13),dp(6),dp(13));isSaveEnabled=false
        background=GradientDrawable().apply {
            setColor(Color.WHITE);cornerRadius=dp(14).toFloat();setStroke(dp(1),Color.rgb(165,131,147))
        }
    }
    private val create=button("Get a code"){submit(null)}
    private val join=button("Connect"){enter()}
    private val feedback=label("",15f).apply {accessibilityLiveRegion=ACCESSIBILITY_LIVE_REGION_POLITE}
    init {
        orientation=VERTICAL
        setPadding(dp(12),dp(8),dp(12),dp(14))
        addView(label("Pair with a contact",24f).apply {setTypeface(null,Typeface.BOLD)},-1,-2)
        addView(label("One person gets a code. The other types it or pastes the shared message here.",16f),-1,-2)
        addView(create,-1,-2)
        addView(label("or",16f),-1,-2)
        addView(number,-1,-2)
        addView(join,LayoutParams(-1,-2).apply {topMargin=dp(12)})
        addView(feedback,-1,-2)
        number.setOnEditorActionListener {_,id,_->if(id==EditorInfo.IME_ACTION_DONE){enter();true}else false}
    }
    private fun enter() {
        if(!join.isEnabled) return
        val code=runCatching {Pairing.normalize(number.text.toString())}.getOrNull()
        if(code==null) {errorMessage("Enter all eight digits.");return}
        submit(code)
    }
    private fun submit(code:String?) {
        if(!create.isEnabled) return
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken,0)
        create.isEnabled=false;join.isEnabled=false;number.isEnabled=false
        feedback.setTextColor(ink)
        feedback.text=if(code==null) "Getting your code…" else "Connecting…"
        request(code)
    }
    fun errorMessage(reason:String) {
        create.isEnabled=true;join.isEnabled=true;number.isEnabled=true
        feedback.setTextColor(Color.rgb(142,45,21));feedback.text=reason
    }
}
