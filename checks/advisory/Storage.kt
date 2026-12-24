package android.content
import java.io.File
open class Context {
    lateinit var noBackupFilesDir:File
    private val prefs=Prefs()
    fun getSharedPreferences(name:String, mode:Int)=prefs
    companion object {
        const val MODE_PRIVATE=0
        private val keys=mutableMapOf<File,javax.crypto.SecretKey>()
        fun testKey(path:File,create:Boolean)=keys.getOrPut(path) {
            check(create)
            javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }
}

class Prefs {
    private val entries=mutableMapOf<String,String>()
    fun getInt(k:String,default:Int)=entries[k]?.toInt() ?: default
    fun getString(k:String,default:String?)=entries[k] ?: default
    fun edit()=this
    fun putString(k:String,v:String):Prefs { entries[k]=v;return this }
    fun remove(k:String):Prefs { entries.remove(k);return this }
    fun commit()=true
}
