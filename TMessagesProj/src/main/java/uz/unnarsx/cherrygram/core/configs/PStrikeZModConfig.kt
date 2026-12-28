package uz.unnarsx.cherrygram.core.configs

import android.app.Activity
import android.content.SharedPreferences
import org.telegram.messenger.ApplicationLoader
import uz.unnarsx.cherrygram.preferences.boolean
import uz.unnarsx.cherrygram.preferences.string
import java.util.Locale

object PStrikeZModConfig {

    const val DEFAULT_FXEMBED_TWITTER_DOMAIN = "i.fixupx.com"
    const val DEFAULT_FXEMBED_BLUESKY_DOMAIN = "i.fxbsky.app"

    private val sharedPreferences: SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences("pstrikez_mod_config", Activity.MODE_PRIVATE)

    var twitterFixupxIv by sharedPreferences.boolean("PSZ_TwitterFixupxIv", true)
    var fxEmbedTwitterDomain by sharedPreferences.string("PSZ_FxEmbedTwitterDomain", DEFAULT_FXEMBED_TWITTER_DOMAIN)
    var fxEmbedBlueskyIv by sharedPreferences.boolean("PSZ_FxEmbedBlueskyIv", true)
    var fxEmbedBlueskyDomain by sharedPreferences.string("PSZ_FxEmbedBlueskyDomain", DEFAULT_FXEMBED_BLUESKY_DOMAIN)
    var fxEmbedTranslateLang by sharedPreferences.string("PSZ_FxEmbedTranslateLang", "")
    var fxEmbedResolveTco by sharedPreferences.boolean("PSZ_FxEmbedResolveTco", true)

    var hideArchiveCounter by sharedPreferences.boolean("PSZ_HideArchiveCounter", false)
    var repeatMessage by sharedPreferences.boolean("PSZ_RepeatMessage", true)
    var repeatAsCopy by sharedPreferences.boolean("PSZ_RepeatAsCopy", true)
    var sendAsReplacesVoice by sharedPreferences.boolean("PSZ_SendAsReplacesVoice", false)

    @JvmStatic
    fun normalizeFxEmbedDomain(raw: String?, fallback: String): String {
        var cleaned = raw?.trim()?.lowercase(Locale.US) ?: ""
        if (cleaned.isEmpty()) return fallback
        if (cleaned.startsWith("https://")) {
            cleaned = cleaned.substring(8)
        } else if (cleaned.startsWith("http://")) {
            cleaned = cleaned.substring(7)
        }
        val slash = cleaned.indexOf('/')
        if (slash >= 0) {
            cleaned = cleaned.substring(0, slash)
        }
        while (cleaned.endsWith(".")) {
            cleaned = cleaned.dropLast(1)
        }
        return cleaned.ifEmpty { fallback }
    }

    @JvmStatic
    fun normalizeTranslateLang(raw: String?): String {
        val cleaned = raw?.trim()?.lowercase(Locale.US) ?: ""
        if (cleaned.length != 2 || cleaned[0] !in 'a'..'z' || cleaned[1] !in 'a'..'z') {
            return ""
        }
        return cleaned
    }

    @JvmStatic
    fun getNormalizedTwitterDomain(): String =
        normalizeFxEmbedDomain(fxEmbedTwitterDomain, DEFAULT_FXEMBED_TWITTER_DOMAIN)

    @JvmStatic
    fun getNormalizedBlueskyDomain(): String =
        normalizeFxEmbedDomain(fxEmbedBlueskyDomain, DEFAULT_FXEMBED_BLUESKY_DOMAIN)

    @JvmStatic
    fun getNormalizedTranslateLang(): String =
        normalizeTranslateLang(fxEmbedTranslateLang)
}
