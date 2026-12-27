package android.os
import dev.local.veil.platform.Fakes
class ParcelFileDescriptor(val fd: Int) {
    fun close() { Fakes.closeTun(fd) }
}
object Build {
    object VERSION { var SDK_INT = 36 }
    object VERSION_CODES { const val Q = 29; const val O = 26; const val N = 24 }
}
object SystemClock {
    fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000L + Fakes.clockAdvance
}
