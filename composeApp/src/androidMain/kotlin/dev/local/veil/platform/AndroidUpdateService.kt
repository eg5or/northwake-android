package dev.local.veil.platform

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity

/** Source access only. No background release requests or APK installation prompts. */
class AndroidUpdateService(activity: ComponentActivity) : UpdateService {
    private val context = activity.applicationContext
    override val currentVersion: String = dev.local.veil.AppVersion.NAME

    override suspend fun latest(): Result<AppRelease?> = Result.success(null)
    override suspend fun download(release: AppRelease, onProgress: (Float) -> Unit): Result<String> =
        Result.failure(UnsupportedOperationException("In-app downloads are disabled"))
    override suspend fun install(path: String): Result<UpdateInstallResult> =
        Result.failure(UnsupportedOperationException("In-app installation is disabled"))

    override fun openSource() = openUrl("https://github.com/eg5or/northwake-android")

    override fun openUrl(url: String) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
