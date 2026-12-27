package dev.local.veil.platform

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AndroidSubscriptionFetcher(context: Context) : SubscriptionFetcher {

    private val prefs = context.getSharedPreferences("veil", Context.MODE_PRIVATE)

    override val deviceId: String
        get() {
            val stored = prefs.getString(KEY_HWID, null)?.takeIf { it.isNotBlank() } ?: return regenerateDeviceId()
            val upper = stored.uppercase()
            if (upper != stored) prefs.edit().putString(KEY_HWID, upper).apply()
            return upper
        }

    override fun regenerateDeviceId(): String {
        val minted = dev.local.veil.core.DeviceIds.mint()
        prefs.edit().putString(KEY_HWID, minted).apply()
        return minted
    }

    override fun setDeviceId(raw: String): String? {
        val value = dev.local.veil.core.DeviceIds.normalizedManual(raw) ?: return null
        prefs.edit().putString(KEY_HWID, value).apply()
        return value
    }

    override var userAgent: String
        get() = dev.local.veil.core.effectiveUserAgent(prefs.getString(KEY_UA, null))
        set(value) {

            val custom = value.trim().takeUnless { it.isEmpty() || it in dev.local.veil.core.LEGACY_DEFAULT_USER_AGENTS }
            prefs.edit().apply { if (custom == null) remove(KEY_UA) else putString(KEY_UA, custom) }.apply()
        }

    override suspend fun fetch(
        url: String,
        userAgent: String?,
        hwid: String?,
        allowRedirect: suspend (String, String) -> Boolean,
    ): Result<SubscriptionFetch> = withContext(Dispatchers.IO) {
        suspend fun load(agent: String) = SubscriptionHttp.fetch(
            url, agent, hwid, "Android", Build.MODEL ?: "Android", Build.VERSION.RELEASE ?: "", allowRedirect,
        )

        val explicit = userAgent?.trim()?.takeIf { it.isNotEmpty() }
        val stored = prefs.getString(KEY_UA, null)?.trim()?.takeUnless {
            it.isEmpty() || it in dev.local.veil.core.LEGACY_DEFAULT_USER_AGENTS
        }
        val override = explicit ?: stored
        if (override != null || !subscriptionOrigin(url).orEmpty().startsWith("https://")) {
            load(override ?: dev.local.veil.AppVersion.USER_AGENT)
        } else {
            dev.local.veil.core.SubscriptionPayload.fetchWithHappFallback(
                bodyOf = { it.body },
                preferred = { load(dev.local.veil.core.SubscriptionPayload.HAPP_USER_AGENT) },
                fallback = { load(dev.local.veil.AppVersion.USER_AGENT) },
            )
        }
    }

    private companion object {
        const val KEY_HWID = "hwid"
        const val KEY_UA = "user_agent"
    }
}
