package android.content

import android.app.NotificationManager
import dev.local.veil.platform.Fakes

class Intent(context: Context, target: Class<*>) {
    var action: String? = null
    private val extras = linkedMapOf<String, Any?>()
    fun setAction(value: String) = apply { action = value }
    fun putExtra(name: String, value: Any?) = apply { extras[name] = value }
    fun snapshot() = extras.toMap()
    fun hasExtra(key: String) = key in extras
    fun getStringExtra(key: String) = extras[key] as? String
    fun getBooleanExtra(key: String, fallback: Boolean) = extras[key] as? Boolean ?: fallback
    fun getIntExtra(key: String, fallback: Int) = extras[key] as? Int ?: fallback
    fun getLongExtra(key: String, fallback: Long) = extras[key] as? Long ?: fallback
    @Suppress("UNCHECKED_CAST")
    fun getStringArrayExtra(key: String) = extras[key] as? Array<String>
}

open class Context {
    companion object { const val NOTIFICATION_SERVICE = "notifications" }
    val applicationContext: Context get() = this
    val packageName = "synthetic.test"
    val packageManager = PackageManager()
    fun startService(intent: Intent): String { Fakes.send(intent, foreground = false); return "fake" }
    fun startForegroundService(intent: Intent): String { Fakes.send(intent, foreground = true); return "fake" }
    fun getSystemService(name: String): Any = NotificationManager()
    fun <T> getSystemService(type: Class<T>): T? = null
    fun getString(id: Int) = "simulated-$id"
}

class PackageManager {
    fun getPackagesForUid(uid: Int): Array<String>? = null
}
