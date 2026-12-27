package android.os
import dev.local.veil.platform.Fakes
class ParcelFileDescriptor(val fd: Int) {
    fun close() { Fakes.closeTun(fd) }
}
object Build {
    object VERSION { const val SDK_INT = 36 }
    object VERSION_CODES { const val Q = 29; const val O = 26; const val N = 24 }
}
