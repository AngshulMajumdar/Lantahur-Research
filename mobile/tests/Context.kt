package android.content
import android.app.job.JobScheduler
import android.net.ConnectivityManager
import java.nio.file.Files
class ComponentName(c:Context, klass:Class<*>)
class Preferences {
    private val values = java.util.concurrent.ConcurrentHashMap<String,Any>()
    fun getBoolean(k:String, d:Boolean)=values[k] as? Boolean ?: d
    fun getString(k:String, d:String)=values[k] as? String ?: d
    fun edit()=this
    fun putString(k:String,v:String)=apply{values[k]=v}
    fun putBoolean(k:String,v:Boolean)=apply{values[k]=v}
    fun remove(k:String)=apply{values.remove(k)}
    fun apply(){}
}
open class Context {
    companion object { const val MODE_PRIVATE=0 }
    val scheduler=JobScheduler()
    val manager=ConnectivityManager()
    val noBackupFilesDir=Files.createTempDirectory("mobile-setup").toFile()
    private val store=Preferences()
    val applicationContext=dev.lantahur.lab.ChatActivity.Provider() as Any
    fun getSharedPreferences(name:String, mode:Int)=store
    fun <T> getSystemService(cls:Class<T>):T? = cls.cast(if(cls==JobScheduler::class.java) scheduler else manager)
}
