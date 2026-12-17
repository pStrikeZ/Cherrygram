package uz.unnarsx.cherrygram.chats.regexfilters

import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

object RegexFilterController {

    private data class PatternKey(val pattern: String, val caseInsensitive: Boolean)

    private val INVALID_PATTERN: Pattern = Pattern.compile("(?!)")
    private val patternCache = ConcurrentHashMap<PatternKey, Pattern>()
    private val blockedPeersRequested = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var cachedConfig: RegexFilterConfig? = null

    private val configLock = Any()

    @JvmStatic
    fun getConfig(): RegexFilterConfig {
        val current = cachedConfig
        if (current != null) return current
        synchronized(configLock) {
            val again = cachedConfig
            if (again != null) return again
            val loaded = RegexFilterConfig.load()
            cachedConfig = loaded
            return loaded
        }
    }

    private fun updateConfig(transform: (RegexFilterConfig) -> RegexFilterConfig) {
        val updated = synchronized(configLock) {
            val next = transform(getConfig())
            cachedConfig = next
            RegexFilterConfig.save(next)
            next
        }
        // Keep pattern cache clean if rule count changed significantly
        if (patternCache.size > 256) {
            patternCache.clear()
        }
        AndroidUtilities.runOnUIThread {
            NotificationCenter.getGlobalInstance().postNotificationName(
                NotificationCenter.pstrikezRegexFiltersUpdated,
                updated
            )
            for (i in 0 until org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) {
                if (org.telegram.messenger.UserConfig.getInstance(i).isClientActivated) {
                    NotificationCenter.getInstance(i).postNotificationName(NotificationCenter.dialogsNeedReload)
                }
            }
        }
    }

    @JvmStatic
    fun setEnabled(enabled: Boolean) {
        updateConfig { it.copy(enabled = enabled) }
    }

    @JvmStatic
    fun setEnabledInChats(enabledInChats: Boolean) {
        updateConfig { it.copy(enabledInChats = enabledInChats) }
    }

    @JvmStatic
    fun setSkipSharedWhenCanDelete(skip: Boolean) {
        updateConfig { it.copy(skipSharedWhenCanDelete = skip) }
    }

    @JvmStatic
    fun setHideFromBlocked(hide: Boolean) {
        updateConfig { it.copy(hideFromBlocked = hide) }
        if (hide) {
            AndroidUtilities.runOnUIThread {
                for (i in 0 until org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) {
                    if (org.telegram.messenger.UserConfig.getInstance(i).isClientActivated) {
                        val mc = MessagesController.getInstance(i)
                        if (mc.blockePeers.size() == 0 || !mc.blockedEndReached) {
                            mc.getBlockedPeers(false)
                        }
                    }
                }
            }
        }
    }

    @JvmStatic
    fun getRulesForDialog(dialogId: Long): List<RegexFilterRule> {
        return getConfig().rules.filter { it.dialogId == dialogId }
    }

    @JvmStatic
    fun addOrUpdateRule(rule: RegexFilterRule) {
        updateConfig { cfg ->
            val list = cfg.rules.toMutableList()
            val idx = list.indexOfFirst { it.id == rule.id }
            if (idx >= 0) {
                list[idx] = rule
            } else {
                list.add(rule)
            }
            cfg.copy(rules = list)
        }
    }

    @JvmStatic
    fun deleteRule(ruleId: String) {
        updateConfig { cfg ->
            cfg.copy(rules = cfg.rules.filterNot { it.id == ruleId })
        }
    }

    @JvmStatic
    fun validatePattern(pattern: String): String? {
        if (pattern.isEmpty()) return "Empty pattern"
        return try {
            Pattern.compile(pattern)
            null
        } catch (e: Throwable) {
            e.message ?: "Invalid regex"
        }
    }

    private fun compilePattern(pattern: String, caseInsensitive: Boolean): Pattern? {
        val key = PatternKey(pattern, caseInsensitive)
        val cached = patternCache[key]
        if (cached != null) {
            return if (cached === INVALID_PATTERN) null else cached
        }
        val compiled = try {
            val flags = if (caseInsensitive) {
                Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            } else {
                0
            }
            Pattern.compile(pattern, flags)
        } catch (_: Throwable) {
            INVALID_PATTERN
        }
        patternCache[key] = compiled
        return if (compiled === INVALID_PATTERN) null else compiled
    }

    @JvmStatic
    fun shouldFilter(currentAccount: Int, msg: MessageObject?): Boolean {
        if (msg == null) return false
        val owner = msg.messageOwner ?: return false
        if (owner.id == 0 || msg.type < 0) return false
        if (owner is TLRPC.TL_messageEmpty || owner is TLRPC.TL_messageService) return false

        val cfg = getConfig()
        if (!cfg.enabled || !cfg.enabledInChats) return false

        // Always allow our own outgoing messages
        if (msg.isOutOwner) return false

        // Check blocked sender
        if (cfg.hideFromBlocked) {
            val fromId = msg.fromChatId
            if (fromId != 0L) {
                val mc = MessagesController.getInstance(currentAccount)
                if (mc.blockePeers.size() == 0 && !mc.blockedEndReached && blockedPeersRequested.add(currentAccount)) {
                    AndroidUtilities.runOnUIThread {
                        mc.getBlockedPeers(false)
                    }
                }
                if (mc.blockePeers.indexOfKey(fromId) >= 0) {
                    return true
                }
            }
        }

        if (cfg.rules.isEmpty()) return false

        val dialogId = msg.dialogId
        val canDelete = if (DialogObject.isChatDialog(dialogId)) {
            val chat = MessagesController.getInstance(currentAccount).getChat(-dialogId)
            chat != null && ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
        } else {
            false
        }

        var textBuilt = false
        var combinedText = ""

        for (rule in cfg.rules) {
            if (!rule.enabled) continue
            val isGlobal = rule.dialogId == 0L
            if (!isGlobal && rule.dialogId != dialogId) continue
            if (isGlobal && cfg.skipSharedWhenCanDelete && canDelete) continue

            val compiled = compilePattern(rule.pattern, rule.caseInsensitive) ?: continue
            if (!textBuilt) {
                combinedText = buildSearchableText(msg)
                textBuilt = true
            }
            val matched = compiled.matcher(combinedText).find()
            if (rule.reversed != matched) {
                return true
            }
        }
        return false
    }

    private fun buildSearchableText(msg: MessageObject): String {
        val sb = StringBuilder()
        fun appendPart(part: CharSequence?) {
            if (!part.isNullOrEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(part)
            }
        }

        appendPart(msg.messageText)
        if (msg.caption != null && msg.caption != msg.messageText) {
            appendPart(msg.caption)
        }
        val owner = msg.messageOwner
        if (owner != null) {
            if (!owner.message.isNullOrEmpty() && sb.isEmpty()) {
                appendPart(owner.message)
            }
            owner.fwd_from?.let { fwd ->
                appendPart(fwd.from_name)
                appendPart(fwd.post_author)
            }
            val media = owner.media
            if (media is TLRPC.TL_messageMediaWebPage) {
                val wp = media.webpage
                if (wp != null) {
                    appendPart(wp.site_name)
                    appendPart(wp.title)
                    appendPart(wp.description)
                    appendPart(wp.url)
                }
            } else if (media is TLRPC.TL_messageMediaPoll) {
                appendPart(media.poll?.question?.text)
            }
        }
        return sb.toString()
    }
}
