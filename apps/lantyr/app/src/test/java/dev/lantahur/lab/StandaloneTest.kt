package dev.lantahur.lab

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.pm.ApplicationInfo
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], application=PilotApp::class)
class StandaloneTest {
    private val app get()=RuntimeEnvironment.getApplication() as PilotApp
    private fun labels(v:View):List<String> = when(v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap{labels(v.getChildAt(it))}
        else -> emptyList()
    }
    @Test fun newPackageStartsWithoutAnyPreviousInstallation() {
        assertEquals("dev.lantahur.cloud.pilot",app.packageName)
        if(System.getProperty("release.fixture")=="true") {
            assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)
            assertEquals("Lantyr", app.packageManager.getApplicationLabel(app.applicationInfo))
            assertEquals("Release", app.packageManager.getPackageInfo(app.packageName,0).versionName)
            assertNotNull(java.lang.invoke.MethodHandles.lookup().findVirtual(CoverDialogue::class.java,
                "request\$Lantahur_app_release",java.lang.invoke.MethodType.methodType(Pair::class.java)))
        }
        assertTrue(app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP == 0)
        assertTrue(app.contacts.all().isEmpty())
        assertTrue(CloudPreview(app).enabled())

        assertNull(ThreadStore(app).header())
        assertFalse(CoverDialogue(app).pending())
        assertNull(CoverDialogue(app).preview())
        shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        val screen=Robolectric.buildActivity(ChatsActivity::class.java).setup()
        val items=labels(screen.get().window.decorView)
        assertTrue("Start your first chat" in items)
        assertTrue("Lantyr" in items)
        assertFalse(items.any { it.contains("Lantahur") })
        assertEquals(0xFF721D40.toInt(),app.getColor(R.color.lantyr_burgundy))
        assertTrue("Create or join group" in items)
        assertTrue(items.any { "Add contact" in it })
        val jobs=app.getSystemService(JobScheduler::class.java)!!.allPendingJobs
        assertFalse(jobs.any{it.service.className.endsWith("ModelJob")})
        screen.pause().stop().destroy()
    }

    @Test fun newContactsAndGroupsHaveNoLegacyState() {
        assertTrue(app.contacts.all().isEmpty())
        val dm=app.contacts.add("Friend")
        val group=app.contacts.add("Club",true)
        assertNotEquals(dm.id,group.id)
        for(item in listOf(dm,group)) {
            assertNotEquals(ContactId.legacy,item.id)
            assertNull(ThreadStore(app,item.id).header())
            assertFalse(app.composerFor(item.id).available)
            assertTrue(app.mailbox(item.id).waiting().isEmpty())
            assertNull(CoverDialogue(app,item.id).listPreview(emptyList()))
        }
        assertEquals(listOf(dm,group),ContactBook(app).all())
    }

    @Test fun codeOnlyEvenWithAnOldPendingRegistration() {
        val info=app.packageManager.getPackageInfo(app.packageName,android.content.pm.PackageManager.GET_PERMISSIONS)
        val denied=setOf("READ_CONTACTS","WRITE_CONTACTS","READ_PHONE_STATE","READ_PHONE_NUMBERS","READ_SMS","SEND_SMS","RECEIVE_SMS","READ_CALL_LOG","CAMERA")
        assertTrue(info.requestedPermissions.orEmpty().none { it.substringAfterLast('.') in denied })
        val a=app.contacts.add("My friend")
        val b=app.contacts.add("My group",true)
        val prefs=app.getSharedPreferences("registration",0)
        prefs.edit().putBoolean("outgoing",true).putBoolean("active",true).commit()
        shadowOf(app).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        repeat(2) {
            val screen=Robolectric.buildActivity(ChatsActivity::class.java).setup()
            val items=labels(screen.get().window.decorView)
            assertTrue(items.any { "Add contact" in it })
            assertTrue("Create or join group" in items)
            assertTrue("My friend" in items && "Group · My group" in items)
            assertFalse(items.any { "verify my number" in it.lowercase() || "check verification" in it.lowercase() })
            assertEquals(listOf(a,b),ContactBook(app).all())
            screen.pause().stop().destroy()
        }
    }

    @Test fun freshInstallNeedsNoActionAndSettingsRemainLocal(){
        val prefs=app.getSharedPreferences("preview-access-v2",0)
        val setup=Robolectric.buildActivity(MainActivity::class.java).setup()
        val items=labels(setup.get().window.decorView)
        assertTrue("Disable AI previews" in items && "AI previews enabled" in items)
        assertFalse(items.any { it.contains("Device ID") || it.contains("approval") || it=="Check access" })
        assertNull(prefs.getString("device",null))
        setup.pause().stop().destroy()
    }

    @Test fun oldDeniedDeviceAutomaticallyRecovers(){
        val prefs=app.getSharedPreferences("preview-access-v2",0)
        val id=CloudPreview(app).id()
        prefs.edit().putBoolean("on",false).putBoolean("denied",true)
            .putLong("wait",System.currentTimeMillis()+600000L).commit()
        val screen=Robolectric.buildActivity(MainActivity::class.java).setup()
        val items=labels(screen.get().window.decorView)
        assertTrue("Disable AI previews" in items && "AI previews enabled" in items)
        assertFalse(items.any { it.contains("Device ID") || it.contains("approval") || it=="Check access" })
        assertFalse(prefs.contains("denied"))
        assertTrue(CloudPreview(app).available())
        assertEquals(id,CloudPreview(app).id())
        screen.pause().stop().destroy()
    }

    @Test fun explicitOptOutPersistsAndCanBeChangedOffline(){
        val prefs=app.getSharedPreferences("preview-access-v2",0)
        prefs.edit().putBoolean("on",false).remove("denied").commit()
        assertFalse(CloudPreview(app).enabled())
        val screen=Robolectric.buildActivity(MainActivity::class.java).setup()
        fun button(v:View):TextView?=when(v){
            is TextView -> v.takeIf {it.text.toString().endsWith("able AI previews")}
            is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull {button(v.getChildAt(it))}
            else -> null
        }
        val toggle=button(screen.get().window.decorView)!!
        assertEquals("Enable AI previews",toggle.text.toString())
        toggle.performClick()
        assertTrue(CloudPreview(app).enabled())
        toggle.performClick()
        screen.pause().stop().destroy()
        assertFalse(CloudPreview(app).available())
        assertNull(prefs.getString("device",null))
    }
}
