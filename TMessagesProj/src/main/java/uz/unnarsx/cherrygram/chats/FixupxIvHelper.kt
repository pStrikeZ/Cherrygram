package uz.unnarsx.cherrygram.chats

import android.content.Context
import android.net.Uri
import android.widget.Toast
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController.getString
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.browser.Browser
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import org.telegram.ui.ActionBar.AlertDialog
import uz.unnarsx.cherrygram.core.configs.PStrikeZModConfig
import java.util.Locale

object FixupxIvHelper {

    private val REWRITE_HOSTS = setOf(
        "x.com",
        "www.x.com",
        "mobile.x.com",
        "twitter.com",
        "www.twitter.com",
        "mobile.twitter.com",
        "fixupx.com",
        "www.fixupx.com",
        "fxtwitter.com",
        "www.fxtwitter.com",
        "vxtwitter.com",
        "www.vxtwitter.com"
    )

    private val ALREADY_IV_HOSTS = setOf(
        "i.fixupx.com",
        "i.fxtwitter.com"
    )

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
        if (host in ALREADY_IV_HOSTS) {
            return uri.toString()
        }
        if (host !in REWRITE_HOSTS) {
            return null
        }
        val path = uri.encodedPath
        if (path.isNullOrEmpty() || path == "/") {
            return null
        }
        return uri.buildUpon()
            .scheme("https")
            .encodedAuthority("i.fixupx.com")
            .build()
            .toString()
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
                    onFallback.run()
                }
            }
        }

        sendAttempt(0)
    }
}
