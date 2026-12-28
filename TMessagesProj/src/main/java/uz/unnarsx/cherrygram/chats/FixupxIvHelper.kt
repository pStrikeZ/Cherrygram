package uz.unnarsx.cherrygram.chats

import android.content.Context
import android.net.Uri
import android.widget.Toast
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController.formatString
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.Utilities
import org.telegram.messenger.browser.Browser
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import org.telegram.ui.ActionBar.AlertDialog
import uz.unnarsx.cherrygram.core.configs.PStrikeZModConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.regex.Pattern

object FixupxIvHelper {

    private const val TCO_MAX_HOPS = 5
    private const val TCO_TIMEOUT_MS = 10_000

    private val TWITTER_FAMILY_HOSTS = setOf(
        "x.com",
        "www.x.com",
        "mobile.x.com",
        "twitter.com",
        "www.twitter.com",
        "mobile.twitter.com",
        "fixupx.com",
        "www.fixupx.com",
        "i.fixupx.com",
        "fxtwitter.com",
        "www.fxtwitter.com",
        "i.fxtwitter.com",
        "vxtwitter.com",
        "www.vxtwitter.com"
    )

    private val BLUESKY_FAMILY_HOSTS = setOf(
        "bsky.app",
        "www.bsky.app",
        "fxbsky.app",
        "www.fxbsky.app",
        "i.fxbsky.app",
        "bskx.app",
        "www.bskx.app",
        "bsyy.app",
        "www.bsyy.app"
    )

    private val TWITTER_STATUS_RE = Pattern.compile(
        "^/[^/]+/status/\\d+(?:/(?:photo|video)/\\d+)?$",
        Pattern.CASE_INSENSITIVE
    )

    private val BLUESKY_POST_RE = Pattern.compile(
        "^/profile/[^/]+/post/[^/]+(?:/photo/\\d+)?$",
        Pattern.CASE_INSENSITIVE
    )

    private val META_REFRESH_RE = Pattern.compile(
        "url\\s*=\\s*['\"]?([^'\"\\s>]+)",
        Pattern.CASE_INSENSITIVE
    )

    private val JS_REPLACE_RE = Pattern.compile(
        "location\\.replace\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)",
        Pattern.CASE_INSENSITIVE
    )

    private val ANCHOR_HREF_RE = Pattern.compile(
        "<a\\s+[^>]*href\\s*=\\s*['\"](https?://[^'\"]+)['\"]",
        Pattern.CASE_INSENSITIVE
    )

    private fun isTwitterFamilyHost(host: String): Boolean {
        if (host in TWITTER_FAMILY_HOSTS) return true
        val configured = PStrikeZModConfig.getNormalizedTwitterDomain()
        return host == configured
    }

    private fun isBlueskyFamilyHost(host: String): Boolean {
        if (host in BLUESKY_FAMILY_HOSTS) return true
        val configured = PStrikeZModConfig.getNormalizedBlueskyDomain()
        return host == configured
    }

    private fun applyTranslateSuffix(path: String, pattern: Pattern, lang: String): String {
        if (lang.isEmpty()) return path
        val trimmed = if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path
        if (!pattern.matcher(trimmed).matches()) {
            return path
        }
        return "$trimmed/$lang"
    }

    private fun rebuildWithoutTrackingParams(uri: Uri, targetHost: String, newPath: String, stripTracking: Boolean): String {
        val builder = uri.buildUpon()
            .scheme("https")
            .encodedAuthority(targetHost)
            .encodedPath(newPath)
        if (stripTracking && !uri.encodedQuery.isNullOrEmpty()) {
            builder.clearQuery()
            for (name in uri.queryParameterNames) {
                if (name == "s" || name == "t") continue
                for (value in uri.getQueryParameters(name)) {
                    builder.appendQueryParameter(name, value)
                }
            }
        }
        return builder.build().toString()
    }

    @JvmStatic
    fun rewriteUrl(url: String?): String? {
        if (!PStrikeZModConfig.twitterFixupxIv || url.isNullOrBlank()) {
            return null
        }
        val uri = try {
            Uri.parse(url.trim())
        } catch (_: Throwable) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") {
            return null
        }
        val host = uri.host?.lowercase(Locale.US) ?: return null
        val path = uri.encodedPath
        if (path.isNullOrEmpty() || path == "/") {
            return null
        }
        val lang = PStrikeZModConfig.getNormalizedTranslateLang()

        if (isTwitterFamilyHost(host)) {
            val targetHost = PStrikeZModConfig.getNormalizedTwitterDomain()
            val newPath = applyTranslateSuffix(path, TWITTER_STATUS_RE, lang)
            return rebuildWithoutTrackingParams(uri, targetHost, newPath, stripTracking = true)
        }

        if (PStrikeZModConfig.fxEmbedBlueskyIv && isBlueskyFamilyHost(host)) {
            val targetHost = PStrikeZModConfig.getNormalizedBlueskyDomain()
            val newPath = applyTranslateSuffix(path, BLUESKY_POST_RE, lang)
            return rebuildWithoutTrackingParams(uri, targetHost, newPath, stripTracking = false)
        }

        return null
    }

    @JvmStatic
    fun isTcoShortUrl(url: String?): Boolean {
        if (!PStrikeZModConfig.twitterFixupxIv || !PStrikeZModConfig.fxEmbedResolveTco || url.isNullOrBlank()) {
            return false
        }
        val uri = try {
            Uri.parse(url.trim())
        } catch (_: Throwable) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") {
            return false
        }
        val host = uri.host?.lowercase(Locale.US) ?: return false
        val path = uri.encodedPath ?: return false
        return (host == "t.co" || host == "www.t.co") && path.length > 1
    }

    @JvmStatic
    fun shouldOpenWithFxEmbedIv(url: String?): Boolean {
        return rewriteUrl(url) != null || isTcoShortUrl(url)
    }

    @JvmStatic
    fun tryOpenFxEmbedIv(
        context: Context?,
        currentAccount: Int,
        originalUrl: String?,
        inCaseLoading: Browser.Progress?,
        onOpenOriginalExternal: Runnable
    ): Boolean {
        if (originalUrl.isNullOrBlank()) return false
        val rewritten = rewriteUrl(originalUrl)
        if (rewritten != null) {
            openInInstantView(
                context,
                currentAccount,
                originalUrl,
                rewritten,
                inCaseLoading,
                onOpenOriginalExternal
            )
            return true
        }
        if (isTcoShortUrl(originalUrl)) {
            resolveTcoAndOpen(
                context,
                currentAccount,
                originalUrl,
                inCaseLoading,
                onOpenOriginalExternal
            )
            return true
        }
        return false
    }

    private fun extractHtmlRedirectTarget(html: String): String? {
        val m1 = META_REFRESH_RE.matcher(html)
        if (m1.find()) {
            val target = m1.group(1)?.trim()
            if (!target.isNullOrEmpty()) return target
        }
        val m2 = JS_REPLACE_RE.matcher(html)
        if (m2.find()) {
            val target = m2.group(1)?.trim()?.replace("\\/", "/")
            if (!target.isNullOrEmpty()) return target
        }
        val m3 = ANCHOR_HREF_RE.matcher(html)
        if (m3.find()) {
            val target = m3.group(1)?.trim()
            if (!target.isNullOrEmpty()) return target
        }
        return null
    }

    private fun resolveSingleHop(urlStr: String, useGet: Boolean): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = TCO_TIMEOUT_MS
                readTimeout = TCO_TIMEOUT_MS
                requestMethod = if (useGet) "GET" else "HEAD"
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
            }
            conn.connect()
            val location = conn.getHeaderField("Location")?.trim()
            if (!location.isNullOrEmpty()) {
                return URI(urlStr).resolve(location).toString()
            }
            if (useGet) {
                val stream = try {
                    conn.inputStream
                } catch (_: Throwable) {
                    conn.errorStream
                }
                if (stream != null) {
                    val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        val buf = CharArray(8192)
                        val n = reader.read(buf)
                        if (n > 0) String(buf, 0, n) else ""
                    }
                    val extracted = extractHtmlRedirectTarget(body)
                    if (!extracted.isNullOrEmpty()) {
                        return URI(urlStr).resolve(extracted).toString()
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun resolveTcoAndOpen(
        context: Context?,
        currentAccount: Int,
        originalUrl: String,
        inCaseLoading: Browser.Progress?,
        onOpenOriginalExternal: Runnable
    ) {
        if (context == null) {
            onOpenOriginalExternal.run()
            return
        }

        val cancelled = booleanArrayOf(false)
        val finished = booleanArrayOf(false)
        val progressDialog = arrayOfNulls<AlertDialog>(1)

        try {
            Toast.makeText(
                context,
                getString(R.string.PSZ_FxEmbedResolvingTco),
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {
        }

        if (inCaseLoading != null) {
            inCaseLoading.init()
            inCaseLoading.onCancel { cancelled[0] = true }
        } else {
            AndroidUtilities.runOnUIThread({
                if (finished[0] || cancelled[0]) return@runOnUIThread
                try {
                    val dlg = AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER)
                    dlg.setOnCancelListener { cancelled[0] = true }
                    dlg.show()
                    progressDialog[0] = dlg
                } catch (_: Throwable) {
                }
            }, 350L)
        }

        fun dismissProgress() {
            finished[0] = true
            if (inCaseLoading != null) {
                inCaseLoading.end()
            } else {
                try {
                    progressDialog[0]?.dismiss()
                } catch (_: Throwable) {
                }
                progressDialog[0] = null
            }
        }

        Utilities.globalQueue.postRunnable {
            var current = originalUrl
            var resolved: String? = null
            for (hop in 0 until TCO_MAX_HOPS) {
                if (cancelled[0]) return@postRunnable
                var next = resolveSingleHop(current, useGet = false)
                if (next == null) {
                    if (cancelled[0]) return@postRunnable
                    next = resolveSingleHop(current, useGet = true)
                }
                if (next.isNullOrBlank()) {
                    resolved = null
                    break
                }
                val parsed = try {
                    Uri.parse(next)
                } catch (_: Throwable) {
                    null
                }
                val scheme = parsed?.scheme?.lowercase(Locale.US)
                val host = parsed?.host?.lowercase(Locale.US)
                if ((scheme != "http" && scheme != "https") || host.isNullOrEmpty()) {
                    resolved = null
                    break
                }
                if (host == "t.co" || host == "www.t.co") {
                    current = next
                    continue
                }
                resolved = next
                break
            }

            AndroidUtilities.runOnUIThread {
                if (cancelled[0]) return@runOnUIThread
                dismissProgress()
                if (resolved == null) {
                    showFailDialog(
                        context = context,
                        originalUrl = originalUrl,
                        onRetry = {
                            resolveTcoAndOpen(context, currentAccount, originalUrl, null, onOpenOriginalExternal)
                        },
                        onOpenOriginal = onOpenOriginalExternal
                    )
                    return@runOnUIThread
                }
                val rewritten = rewriteUrl(resolved)
                if (rewritten != null) {
                    val resolvedFinal = resolved
                    openInInstantView(
                        context,
                        currentAccount,
                        resolvedFinal,
                        rewritten,
                        null,
                        Runnable {
                            Browser.openUrl(context, Uri.parse(resolvedFinal), true, false)
                        }
                    )
                } else {
                    Browser.openUrl(context, Uri.parse(resolved), true, false)
                }
            }
        }
    }

    private fun showFailDialog(
        context: Context,
        originalUrl: String,
        onRetry: Runnable,
        onOpenOriginal: Runnable
    ) {
        try {
            val builder = AlertDialog.Builder(context)
            builder.setTitle(getString(R.string.PSZ_FxEmbedIvFailTitle))
            builder.setMessage(formatString(R.string.PSZ_FxEmbedIvFailText, originalUrl))
            builder.setPositiveButton(getString(R.string.PSZ_FxEmbedIvRetry)) { _, _ ->
                onRetry.run()
            }
            builder.setNeutralButton(getString(R.string.PSZ_FxEmbedIvOpenOrigin)) { _, _ ->
                onOpenOriginal.run()
            }
            builder.setNegativeButton(getString(R.string.Cancel), null)
            builder.show()
        } catch (_: Throwable) {
            onOpenOriginal.run()
        }
    }

    @JvmStatic
    fun openInInstantView(
        context: Context?,
        currentAccount: Int,
        originalUrl: String,
        rewrittenUrl: String,
        inCaseLoading: Browser.Progress?,
        onFallback: Runnable
    ) {
        if (context == null) {
            onFallback.run()
            return
        }

        val cancelled = booleanArrayOf(false)
        val finished = booleanArrayOf(false)
        val currentReqId = intArrayOf(0)
        val progressDialog = arrayOfNulls<AlertDialog>(1)

        if (inCaseLoading != null) {
            inCaseLoading.init()
            inCaseLoading.onCancel {
                cancelled[0] = true
                if (currentReqId[0] != 0) {
                    ConnectionsManager.getInstance(currentAccount).cancelRequest(currentReqId[0], true)
                }
            }
        } else {
            AndroidUtilities.runOnUIThread({
                if (finished[0] || cancelled[0]) return@runOnUIThread
                try {
                    val dlg = AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER)
                    dlg.setOnCancelListener {
                        cancelled[0] = true
                        if (currentReqId[0] != 0) {
                            ConnectionsManager.getInstance(currentAccount).cancelRequest(currentReqId[0], true)
                        }
                    }
                    dlg.show()
                    progressDialog[0] = dlg
                } catch (_: Throwable) {
                }
            }, 350L)
        }

        fun dismissProgress() {
            finished[0] = true
            if (inCaseLoading != null) {
                inCaseLoading.end()
            } else {
                try {
                    progressDialog[0]?.dismiss()
                } catch (_: Throwable) {
                }
                progressDialog[0] = null
            }
        }

        fun sendAttempt(attempt: Int) {
            if (cancelled[0] || finished[0]) return

            val req = TLRPC.TL_messages_getWebPage()
            req.url = rewrittenUrl
            req.hash = 0

            currentReqId[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req) { response, _ ->
                AndroidUtilities.runOnUIThread {
                    if (cancelled[0] || finished[0]) return@runOnUIThread
                    currentReqId[0] = 0

                    var webPage: TLRPC.WebPage? = null
                    if (response is TLRPC.TL_messages_webPage) {
                        val mc = MessagesController.getInstance(currentAccount)
                        mc.putUsers(response.users, false)
                        mc.putChats(response.chats, false)
                        webPage = response.webpage
                    }

                    if (webPage is TLRPC.TL_webPage && webPage.cached_page != null) {
                        dismissProgress()
                        NotificationCenter.getInstance(currentAccount).postNotificationName(
                            NotificationCenter.openArticle,
                            webPage,
                            rewrittenUrl
                        )
                        return@runOnUIThread
                    }

                    val shouldRetry = attempt < 2 && (
                        webPage == null ||
                        webPage is TLRPC.TL_webPagePending ||
                        webPage is TLRPC.TL_webPageEmpty ||
                        (webPage is TLRPC.TL_webPage && webPage.cached_page == null)
                    )

                    if (shouldRetry) {
                        if (attempt == 0) {
                            try {
                                Toast.makeText(
                                    context,
                                    getString(R.string.PSZ_FixupxLoadingIv),
                                    Toast.LENGTH_SHORT
                                ).show()
                            } catch (_: Throwable) {
                            }
                            val previewReq = TL_account.getWebPagePreview()
                            previewReq.message = rewrittenUrl
                            ConnectionsManager.getInstance(currentAccount).sendRequest(previewReq) { _, _ -> }
                        }
                        AndroidUtilities.runOnUIThread({
                            sendAttempt(attempt + 1)
                        }, 1200L)
                        return@runOnUIThread
                    }

                    dismissProgress()
                    showFailDialog(
                        context = context,
                        originalUrl = originalUrl,
                        onRetry = {
                            openInInstantView(context, currentAccount, originalUrl, rewrittenUrl, null, onFallback)
                        },
                        onOpenOriginal = onFallback
                    )
                }
            }
        }

        sendAttempt(0)
    }
}
