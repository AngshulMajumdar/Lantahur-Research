package android.util
import java.io.*
class AtomicFile(val baseFile:File) {
    private val temp=File(baseFile.path+".tmp")
    fun openRead()=baseFile.inputStream()
    fun readFully()=baseFile.readBytes()
    fun startWrite()=temp.outputStream()
    fun finishWrite(s:FileOutputStream) { s.close(); check(temp.renameTo(baseFile)) }
    fun failWrite(s:FileOutputStream) { s.close(); temp.delete() }
}
