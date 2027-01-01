package dev.lantahur.lab

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], application=PilotApp::class)
class ChatsTest {
    private fun labels(v:View):List<TextView> = when(v) {
        is TextView->listOf(v)
        is ViewGroup->(0 until v.childCount).flatMap { labels(v.getChildAt(it)) }
        else->emptyList()
    }
    @Test fun launcherAndLockedNavigation() {
        val app=RuntimeEnvironment.getApplication() as PilotApp
        check(app.packageManager.getPackageInfo(app.packageName,android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions!!.contains("android.permission.HIDE_OVERLAY_WINDOWS"))
        shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        app.getSharedPreferences("notifications",0).edit().putBoolean("asked",true).commit()
        app.getSharedPreferences("local-engine-v1",0).edit().putBoolean("paused",true).commit()
        val list=Robolectric.buildActivity(ChatsActivity::class.java).setup()
        val screen=list.get()
        fun visible()=labels(screen.window.decorView).map{it.text.toString()}
        assertTrue("Start your first chat" in visible())
        val b=app.contacts.add("Bee")
        app.contacts.add("Cee")
        list.pause().resume()
        assertTrue(visible().containsAll(listOf("Bee","Cee")))
        val bee=labels(screen.window.decorView).first {it.text.toString()=="Bee"}
        val row=(bee.parent as View).parent as View
        assertTrue(row.performClick())
        val intent=shadowOf(screen).nextStartedActivity
        assertEquals(b.id.toString(),intent.getStringExtra("contact"))
        list.pause().stop()
        val chat=Robolectric.buildActivity(ChatActivity::class.java,intent).setup()
        val body=labels(chat.get().window.decorView).map {it.text.toString()}
        assertTrue("Bee" in body)
        assertFalse("Cee" in body || "PRIVATE CHAT" in body)
        assertTrue("Set up chat" in body)
        chat.pause().stop().destroy()
        val invalid=Intent(app,ChatActivity::class.java).putExtra("contact",ContactId.fresh().toString())
        val missing=Robolectric.buildActivity(ChatActivity::class.java,invalid).create()
        assertTrue(missing.get().isFinishing)
        missing.destroy()
        list.destroy()
    }

    @Test fun numericFormDoesNotLaunchAnotherApp() {
        val app=RuntimeEnvironment.getApplication() as PilotApp
        val requests=mutableListOf<String?>()
        val form=PairingView(app){requests+=it}
        val buttons=labels(form)
        val create=buttons.single {it.text.toString()=="Get a code"}
        val join=buttons.single {it.text.toString()=="Connect"}
        val edit=buttons.filterIsInstance<android.widget.EditText>().single()
        assertTrue(buttons.none {it.text.contains("link",true) || it.text.contains("QR")})
        create.performClick()
        create.performClick()
        assertEquals(listOf<String?>(null),requests)
        form.errorMessage("Could not reach the relay")
        assertTrue(create.isEnabled && join.isEnabled)
        edit.setText("1234")
        join.performClick()
        assertEquals(1,requests.size)
        assertTrue(buttons.any {it.text.toString()=="Enter all eight digits."})
        edit.setText("00123456")
        join.performClick()
        assertEquals("00123456",requests.last())
        assertEquals("0012 3456",Pairing.format("00123456"))
        assertEquals("00123456",Pairing.normalize("0012 3456"))
        assertTrue(runCatching{Pairing.normalize("1234x567")}.isFailure)
        assertTrue(runCatching{Pairing.normalize("123456789")}.isFailure)
        assertNull(shadowOf(app).nextStartedActivity)
    }
    private fun submitPaste(raw:String):List<String?> {
        val requests=mutableListOf<String?>()
        val widgets=labels(PairingView(RuntimeEnvironment.getApplication()){requests+=it})
        val edit=widgets.filterIsInstance<android.widget.EditText>().single()
        edit.text.replace(0,edit.length(),raw)
        edit.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
        widgets.single {it.text.toString()=="Connect"}.performClick()
        return requests
    }
    @Test fun pasteWholeShare() {
        assertEquals(listOf("00123456"),submitPaste("Lantahur pairing code: 0012 3456"))
    }
    @Test fun lantyrSharesAndLegacyInvitations() {
        val formatted=Pairing.format("00123456")
        assertEquals("Lantyr pairing code:",Pairing.SHARE_PREFIX)
        assertEquals("Lantyr group code:",Pairing.GROUP_PREFIX)
        assertEquals(listOf("00123456"),submitPaste(Pairing.SHARE_PREFIX+" "+formatted))
        assertEquals("00123456",Pairing.normalize(Pairing.GROUP_PREFIX+" "+formatted))
        assertTrue(submitPaste("Lantyr pairing code: Lantahur group code: 0012 3456").isEmpty())
    }
    @Test fun acceptLocalDigits() {
        for (raw in listOf("০০১২ ৩৪৫৬","००१२-३४५६"," 0012\u00a03456 ")) assertEquals(listOf("00123456"),submitPaste(raw))
    }
    @Test fun doNotSilentlyConvertBadInput() {
        for (raw in listOf("","1234567","123456789","1234z5678","00123456    9","0012 3456 or 0987 6543","tel:12345678"))
            assertTrue("Invalid entry accepted: $raw",submitPaste(raw).isEmpty())
    }
    @Test fun staleKeyboardDoneDuringCreate() {
        val requests=mutableListOf<String?>()
        val widgets=labels(PairingView(RuntimeEnvironment.getApplication()){requests+=it})
        val create=widgets.single {it.text.toString()=="Get a code"}
        create.performClick()
        widgets.filterIsInstance<android.widget.EditText>().single().onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
        create.performClick()
        assertEquals(1,requests.size)
        assertFalse(create.isEnabled)
    }
    @Test fun avoidInvisibleOrEquivalentNewAliases() {
        val contacts=ContactBook(RuntimeEnvironment.getApplication())
        contacts.add("Café")
        assertTrue(runCatching {contacts.add("Cafe\u0301")}.isFailure)
        assertTrue(runCatching {contacts.add("\u200B\u200D")}.isFailure)
        assertTrue(runCatching {contacts.add("\uD83D")}.isFailure)
        for (raw in listOf("বন্ধু","दोस्त","👩‍💻")) contacts.add(raw)
        assertEquals(4,contacts.all().size)
    }
    private fun chatFixture(): org.robolectric.android.controller.ActivityController<ChatActivity> {
        val app=RuntimeEnvironment.getApplication() as PilotApp
        shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        app.getSharedPreferences("local-engine-v1",0).edit().putBoolean("paused",true).commit()
        val id=app.contacts.add("One").id
        assertTrue(ThreadStore(app,id).acceptsDeviceLock(null))
        return Robolectric.buildActivity(ChatActivity::class.java,Intent(app,ChatActivity::class.java)
            .putExtra("contact",id.toString())).setup()
    }
    // Set synthetic post-authentication state inside the test process only.
    // This tests teardown and drawing. No biometric or Keystore is emulated.
    @Test fun foregroundSessionEndsOnFocusLossOrPause() {
        val controller=chatFixture()
        val screen=controller.get()
        val flag=android.view.WindowManager.LayoutParams.FLAG_SECURE
        assertTrue((screen.window.attributes.flags and flag)!=0)
        val field=ChatActivity::class.java.getDeclaredField("session").apply{isAccessible=true}
        val draw=ChatActivity::class.java.getDeclaredMethod("render").apply{isAccessible=true}
        fun visible()=labels(screen.window.decorView).joinToString(" "){it.text.toString()}
        for (loss in listOf(false,true)) {
            val entries=MutableList(7){ThreadStore.Entry(false,"fixture-private-turn",1L)}
            val secret=ByteArray(32){42}
            val state=ByteArray(24){9}
            val simulated=ThreadStore.Session(ThreadStore.Header(java.util.UUID.randomUUID(),true,ByteArray(60)),secret,entries)
            simulated.peer=state
            field.set(screen,simulated);draw.invoke(screen)
            assertTrue("fixture-private-turn" in visible())
            if(loss) screen.onWindowFocusChanged(false) else controller.pause().stop().restart().start().resume()
            assertNull(field.get(screen))
            assertTrue(entries.isEmpty() && secret.all{it==0.toByte()} && state.all{it==0.toByte()})
            assertFalse("fixture-private-turn" in visible() || "PRIVATE CHAT" in visible())
        }
        controller.pause().stop().destroy()
    }
    @Test fun pendingSystemPromptSurvivesPauseButIsCancelledOnDestruction() {
        val controller=chatFixture()
        val screen=controller.get()
        val auth=ChatActivity::class.java.getDeclaredField("authenticating").apply{isAccessible=true}
        val signal=android.os.CancellationSignal()
        auth.setBoolean(screen,true)
        ChatActivity::class.java.getDeclaredField("cancellation").apply{isAccessible=true}.set(screen,signal)
        controller.pause()
        assertTrue(auth.getBoolean(screen) && !signal.isCanceled)
        controller.stop().destroy()
        assertFalse(auth.getBoolean(screen))
        assertTrue(signal.isCanceled)
    }
    @Test fun expiredCodeAndNetworkErrorLeaveRetryUsable() {
        val requests=mutableListOf<String?>()
        val form=PairingView(RuntimeEnvironment.getApplication()){requests+=it}
        val widgets=labels(form)
        val edit=widgets.filterIsInstance<android.widget.EditText>().single()
        for(i in 1..3) {
            edit.setText("0000000$i")
            edit.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            assertFalse(edit.isEnabled)
            form.errorMessage(if(i==1) "Expired" else "Offline")
            assertTrue(edit.isEnabled)
        }
        assertEquals(listOf("00000001","00000002","00000003"),requests)
    }
    @Test fun groupEntrySetupAndLock() {
        val app=RuntimeEnvironment.getApplication() as PilotApp
        shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        app.getSharedPreferences("notifications",0).edit().putBoolean("asked",true).commit()
        app.getSharedPreferences("local-engine-v1",0).edit().putBoolean("paused",true).commit()
        val directory=Robolectric.buildActivity(ChatsActivity::class.java).setup()
        val menu=labels(directory.get().window.decorView)
        assertTrue(menu.any{it.text.toString()=="Create or join group"})
        val contact=app.contacts.add("Club",true)
        assertTrue(ContactBook(app).all().single{it.id==contact.id}.group)
        directory.pause().resume()
        val group=labels(directory.get().window.decorView).single{it.text.toString()=="Group · Club"}
        ((group.parent as View).parent as View).performClick()
        val intent=shadowOf(directory.get()).nextStartedActivity
        assertTrue(intent.getBooleanExtra("setup",false))
        intent.removeExtra("setup")
        directory.pause().stop().destroy()
        val ctl=Robolectric.buildActivity(ChatActivity::class.java,intent).setup()
        val screen=ctl.get()
        val link=app.newClient(screen,contact.id)
        assertTrue(link is RoomClient)
        val session=ThreadStore.Session(ThreadStore.Header(contact.id.uuid,true,ByteArray(60)),ByteArray(32),
            MutableList(6){ThreadStore.Entry(false,"seed",1L)})
        for((k,v) in mapOf("session" to session,"channel" to link))
            ChatActivity::class.java.getDeclaredField(k).apply{isAccessible=true}.set(screen,v)
        ChatActivity::class.java.getDeclaredMethod("render").apply{isAccessible=true}.invoke(screen)
        fun shown()=labels(screen.window.decorView).map{it.text.toString()}
        assertTrue(shown().containsAll(listOf("Create group","Join group")))
        assertFalse("Get a code" in shown())
        ctl.pause().resume()
        assertFalse("Join group" in shown())
        ctl.pause().stop().destroy()
        assertEquals("00123456",Pairing.normalize("Lantahur group code: 0012 3456"))
    }
    @Test fun distinctGroupRolesAndNoPrivateNamesInModelInput() {
        val app=RuntimeEnvironment.getApplication() as PilotApp
        val id=ContactId.fresh()
        val dialogue=CoverDialogue(app,id)
        val turns=dialogue.seed.map{ThreadStore.Entry(false,it,0L)}+
            listOf("Owner · SampleAlice","Member 2 · SampleBee","Member 3 · SampleCee").map{
                ThreadStore.Entry(false,"original-canary",1L,author=it)
            }
        dialogue.sync(turns)
        val prefs=app.getSharedPreferences(id.scoped("dialogue-v1"),0)
        val plans=prefs.getString("temporal-plan-v1",null)!!.lines().map(Temporal::decode)
        // Kotlin internal methods carry the variant name. Resolve the variant under test.
        val variant=if(System.getProperty("release.fixture")=="true") "release" else "debug"
        val method=CoverDialogue::class.java.getDeclaredMethod("payload\$Lantahur_app_$variant",List::class.java,List::class.java)
        val prompt=method.invoke(dialogue,plans,listOf("Any biscuits?","Bring tea")).toString()
        assertTrue("G1" in prompt && "G2" in prompt && "G3" in prompt)
        assertFalse("Sample" in prompt || "original-canary" in prompt)
    }
}
