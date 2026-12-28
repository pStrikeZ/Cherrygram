package uz.unnarsx.cherrygram.chats.commentrelay

import android.widget.Toast
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.messenger.UserObject
import org.telegram.messenger.Utilities
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.RequestDelegate
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object CommentRelayController {

    private const val LOG_FILE_NAME = "comment_relay.log"
    private const val MAX_LOG_BYTES = 2L * 1024L * 1024L
    private const val MAX_MEM_LOGS = 60

    data class OriginInfo(
        val origChannelId: Long = 0L,
        val origMsgId: Int = 0,
        val discUsername: String = "",
        val origUsername: String = ""
    )

    data class MergedSendAsEntry(
        val peer: TLRPC.Peer,
        val accountNum: Int,
        val accountUserId: Long,
        val isOtherAccount: Boolean,
        val premiumRequired: Boolean,
        val needsJoin: Boolean,
        val isAnonymousAdmin: Boolean
    )

    data class MergedSendAsResult(
        val sendAsPeers: TLRPC.TL_channels_sendAsPeers,
        val entries: List<MergedSendAsEntry>
    ) {
        fun findEntry(peerDialogId: Long): MergedSendAsEntry? {
            return entries.firstOrNull { DialogObject.getPeerDialogId(it.peer) == peerDialogId }
        }
    }

    @Volatile
    private var cachedConfig: CommentRelayConfig? = null
    private val configLock = Any()

    private val logLock = Any()
    private val memLogs = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val origins = ConcurrentHashMap<Long, OriginInfo>()
    /** (dialogId, msgId) -> senderUserId */
    private val relayedMsgSenders = ConcurrentHashMap<Pair<Long, Int>, Long>()
    /** (accountNum, chatId) -> inflight resolve callbacks */
    private val inflightResolve = ConcurrentHashMap<Pair<Int, Long>, MutableList<(Boolean, String?) -> Unit>>()
    /** (accountNum, chatId) -> cached sendAsPeers */
    private val altSendAsCache = ConcurrentHashMap<Pair<Int, Long>, TLRPC.TL_channels_sendAsPeers>()
    private val altSendAsLoading = ConcurrentHashMap.newKeySet<Pair<Int, Long>>()
    /** (dialogId, msgId) -> chosen reactions list for active relay */
    private val altReactions = ConcurrentHashMap<Pair<Long, Int>, List<TLRPC.Reaction>>()
    /** (accountNum, chatId) -> SQLite lookup already triggered */
    private val storageLookupTriggered = ConcurrentHashMap.newKeySet<Pair<Int, Long>>()

    // Multi-account Replies aggregation state
    private const val AGGREGATED_REPLY_ID_BASE = -2_000_000
    private const val REPLIES_FETCH_COOLDOWN_MS = 15_000L
    private const val REPLIES_FETCH_LIMIT = 50
    private val nextAggregatedReplyId = AtomicInteger(AGGREGATED_REPLY_ID_BASE)
    private val aggregatedRepliesLock = Any()
    /** targetAccount -> LinkedHashMap<(savedChannelId, savedMsgId), MessageObject> */
    private val aggregatedRepliesByAccount = HashMap<Int, LinkedHashMap<Pair<Long, Int>, MessageObject>>()
    /** (targetAccount, altAccount) -> last fetch timestamp ms */
    private val lastRepliesFetchMs = ConcurrentHashMap<Pair<Int, Int>, Long>()

    // ==================== Config & Logging ====================

    @JvmStatic
    fun getConfig(): CommentRelayConfig {
        val current = cachedConfig
        if (current != null) return current
        synchronized(configLock) {
            val again = cachedConfig
            if (again != null) return again
            val loaded = CommentRelayConfig.load()
            cachedConfig = loaded
            return loaded
        }
    }

    @JvmStatic
    fun updateConfig(transform: (CommentRelayConfig) -> CommentRelayConfig) {
        var wasAggregating = false
        var nowAggregating = false
        val updated = synchronized(configLock) {
            val prev = getConfig()
            wasAggregating = prev.enabled && prev.aggregateReplies
            val next = transform(prev)
            nowAggregating = next.enabled && next.aggregateReplies
            cachedConfig = next
            CommentRelayConfig.save(next)
            next
        }
        AndroidUtilities.runOnUIThread {
            NotificationCenter.getGlobalInstance().postNotificationName(
                NotificationCenter.pstrikezCommentRelayUpdated,
                updated
            )
            if (wasAggregating && !nowAggregating) {
                clearAggregatedRepliesForAllAccounts()
            } else if (!wasAggregating && nowAggregating) {
                syncAggregatedRepliesForAllAccounts()
            }
        }
    }

    @JvmStatic
    fun setConfig(cfg: CommentRelayConfig) {
        updateConfig { cfg }
    }

    @JvmStatic
    fun appendLog(event: String) {
        val line = "[${synchronized(timeFmt) { timeFmt.format(Date()) }}] $event"
        synchronized(logLock) {
            memLogs.addLast(line)
            while (memLogs.size > MAX_MEM_LOGS) {
                memLogs.removeFirst()
            }
            try {
                val file = File(ApplicationLoader.getFilesDirFixed(), LOG_FILE_NAME)
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    val backup = File(file.parentFile, "$LOG_FILE_NAME.1")
                    backup.delete()
                    file.renameTo(backup)
                }
                file.appendText(line + "\n", Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }
    }

    @JvmStatic
    fun readRecentLogs(limit: Int = 30): String {
        synchronized(logLock) {
            if (memLogs.isNotEmpty()) {
                return memLogs.toList().takeLast(limit).joinToString("\n")
            }
            return try {
                val file = File(ApplicationLoader.getFilesDirFixed(), LOG_FILE_NAME)
                if (!file.exists()) return ""
                file.readLines(Charsets.UTF_8).takeLast(limit).joinToString("\n")
            } catch (_: Throwable) {
                ""
            }
        }
    }

    private fun showToast(text: String) {
        AndroidUtilities.runOnUIThread {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
            }
        }
    }

    private fun formatError(code: String?): String {
        return when {
            code.isNullOrBlank() -> "UNKNOWN_ERROR"
            code.contains("CHAT_WRITE_FORBIDDEN") -> "CHAT_WRITE_FORBIDDEN"
            code.contains("USER_BANNED_IN_CHANNEL") -> "USER_BANNED_IN_CHANNEL"
            code.contains("CHANNEL_PRIVATE") -> "CHANNEL_PRIVATE"
            code.contains("CHAT_GUEST_SEND_FORBIDDEN") -> "CHAT_GUEST_SEND_FORBIDDEN"
            code.contains("INVITE_REQUEST_SENT") -> "INVITE_REQUEST_SENT"
            code.contains("SLOWMODE_WAIT") -> code
            else -> code
        }
    }

    // ==================== Multi-Account Discovery ====================

    @JvmStatic
    fun listActivatedAccounts(): List<Int> {
        val res = ArrayList<Int>()
        for (i in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (UserConfig.getInstance(i).isClientActivated) {
                res.add(i)
            }
        }
        return res
    }

    @JvmStatic
    fun findAccountNumByUserId(userId: Long): Int {
        if (userId == 0L) return -1
        for (i in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            val uc = UserConfig.getInstance(i)
            if (uc.isClientActivated && uc.clientUserId == userId) {
                return i
            }
        }
        return -1
    }

    @JvmStatic
    fun getAccountDisplayName(accountNum: Int): String {
        if (accountNum < 0) return ""
        val user = UserConfig.getInstance(accountNum).currentUser
        if (user != null) {
            val name = UserObject.getUserName(user)
            if (!name.isNullOrBlank()) return name
        }
        return "Account #${accountNum + 1}"
    }

    private fun isAccountEligible(accountNum: Int, cfg: CommentRelayConfig): Boolean {
        if (accountNum < 0) return false
        val uc = UserConfig.getInstance(accountNum)
        if (!uc.isClientActivated) return false
        val uid = uc.clientUserId
        return uid != 0L && !cfg.excludedUserIds.contains(uid)
    }

    private fun listEligibleOtherAccounts(viewerAccount: Int, cfg: CommentRelayConfig): List<Int> {
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        val result = ArrayList<Int>()
        for (i in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            val uc = UserConfig.getInstance(i)
            if (uc.isClientActivated && uc.clientUserId != 0L && uc.clientUserId != viewerUid) {
                if (!cfg.excludedUserIds.contains(uc.clientUserId)) {
                    result.add(i)
                }
            }
        }
        return result
    }

    @JvmStatic
    fun isActive(): Boolean {
        val cfg = getConfig()
        if (!cfg.enabled) return false
        var eligibleCount = 0
        for (i in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (isAccountEligible(i, cfg)) eligibleCount++
        }
        return eligibleCount >= 2
    }

    // ==================== Chat Eligibility & State ====================

    private fun isChatValid(chat: TLRPC.Chat?): Boolean {
        return chat != null && !chat.min && chat !is TLRPC.TL_channelForbidden
    }

    private fun isAccountInChat(accountNum: Int, chatId: Long): Boolean {
        val chat = MessagesController.getInstance(accountNum).getChat(chatId)
        if (!isChatValid(chat)) {
            triggerStorageChatLoad(accountNum, chatId)
            return false
        }
        return ChatObject.isInChat(chat)
    }

    private fun triggerStorageChatLoad(accountNum: Int, chatId: Long) {
        val key = Pair(accountNum, chatId)
        if (!storageLookupTriggered.add(key)) return
        // NEVER call getChatSync inside storageQueue (causes self-deadlock). Always use globalQueue.
        Utilities.globalQueue.postRunnable {
            try {
                val loaded = AccountInstance.getInstance(accountNum).messagesStorage.getChatSync(chatId)
                if (loaded != null) {
                    AndroidUtilities.runOnUIThread {
                        MessagesController.getInstance(accountNum).putChat(loaded, true)
                        NotificationCenter.getGlobalInstance().postNotificationName(
                            NotificationCenter.pstrikezCommentRelayUpdated
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun canAccountSendInChat(viewerAccount: Int, accountNum: Int, mainChat: TLRPC.Chat): Boolean {
        val accChat = MessagesController.getInstance(accountNum).getChat(mainChat.id)
        if (!isChatValid(accChat)) {
            triggerStorageChatLoad(accountNum, mainChat.id)
            return false
        }
        if (ChatObject.isChannelAndNotMegaGroup(mainChat)) {
            return ChatObject.canPost(accChat)
        }
        if (ChatObject.isNotInChat(accChat)) {
            if (accChat!!.kicked || accChat.deactivated || accChat is TLRPC.TL_channelForbidden || accChat is TLRPC.TL_chatForbidden) {
                return false
            }
            val linkedId = MessagesController.getInstance(viewerAccount).getChatFull(mainChat.id)?.linked_chat_id ?: 0L
            val isLinkedDiscussion = mainChat.has_link || linkedId != 0L
            if (!isLinkedDiscussion) {
                return false
            }
            if (accChat.join_to_send || accChat.join_request || mainChat.join_to_send || mainChat.join_request) {
                return false
            }
            return isJoinableByOtherAccount(viewerAccount, mainChat, accountNum) && ChatObject.canWriteToChat(accChat)
        }
        return ChatObject.canWriteToChat(accChat)
    }

    private fun viewerCanSend(viewerAccount: Int, chat: TLRPC.Chat): Boolean {
        if (ChatObject.isChannelAndNotMegaGroup(chat)) {
            return ChatObject.canPost(chat)
        }
        if (ChatObject.isNotInChat(chat)) {
            if (chat.kicked || chat.deactivated || chat is TLRPC.TL_channelForbidden || chat is TLRPC.TL_chatForbidden) {
                return false
            }
            val linkedId = MessagesController.getInstance(viewerAccount).getChatFull(chat.id)?.linked_chat_id ?: 0L
            val isLinkedDiscussion = chat.has_link || linkedId != 0L
            return isLinkedDiscussion && !(chat.join_to_send || chat.join_request)
        }
        return ChatObject.canWriteToChat(chat)
    }

    private fun getPublicUsername(chat: TLRPC.Chat?): String {
        if (chat == null) return ""
        if (!chat.username.isNullOrBlank()) return chat.username
        val usernames = chat.usernames
        if (usernames != null) {
            for (u in usernames) {
                if (u != null && u.active && !u.username.isNullOrBlank()) {
                    return u.username
                }
            }
        }
        return ""
    }

    @JvmStatic
    fun isSupportedChannel(viewerAccount: Int, chat: TLRPC.Chat?): Boolean {
        if (chat == null || chat is TLRPC.TL_channelForbidden) return false
        val cfg = getConfig()
        if (!cfg.enabled || !isAccountEligible(viewerAccount, cfg)) return false
        if (cfg.excludeGroups.contains(chat.id)) return false
        val others = listEligibleOtherAccounts(viewerAccount, cfg)
        if (others.isEmpty()) return false

        if (ChatObject.isMegagroup(chat)) {
            return true
        }
        // Broadcast channels: only signed channels where at least one eligible account can post
        if (ChatObject.isChannelAndNotMegaGroup(chat)) {
            if (!chat.signatures && !chat.signature_profiles) {
                return false
            }
            if (ChatObject.canPost(chat)) return true
            return others.any { canAccountSendInChat(viewerAccount, it, chat) }
        }
        return false
    }

    @JvmStatic
    fun recordDiscussionOrigin(viewerAccount: Int, chat: TLRPC.Chat?, threadMessageObject: MessageObject?) {
        if (chat == null || !ChatObject.isMegagroup(chat)) return
        val mc = MessagesController.getInstance(viewerAccount)
        val discUsername = getPublicUsername(chat)

        var origChannelId = 0L
        var origMsgId = 0
        val fwd = threadMessageObject?.messageOwner?.fwd_from
        if (fwd != null) {
            val savedPeer = fwd.saved_from_peer ?: fwd.from_id
            if (savedPeer is TLRPC.TL_peerChannel && savedPeer.channel_id != 0L) {
                origChannelId = savedPeer.channel_id
            }
            origMsgId = if (fwd.saved_from_msg_id != 0) fwd.saved_from_msg_id else fwd.channel_post
        }
        if (origChannelId == 0L) {
            val linkedId = mc.getChatFull(chat.id)?.linked_chat_id ?: 0L
            if (linkedId != 0L) origChannelId = linkedId
        }
        val origUsername = if (origChannelId != 0L) getPublicUsername(mc.getChat(origChannelId)) else ""
        val prev = origins[chat.id]
        origins[chat.id] = OriginInfo(
            origChannelId = if (origChannelId != 0L) origChannelId else (prev?.origChannelId ?: 0L),
            origMsgId = if (origMsgId != 0) origMsgId else (prev?.origMsgId ?: 0),
            discUsername = discUsername.ifEmpty { prev?.discUsername ?: "" },
            origUsername = origUsername.ifEmpty { prev?.origUsername ?: "" }
        )
    }

    private fun extractOrigin(viewerAccount: Int, chat: TLRPC.Chat, topicRootId: Long): OriginInfo {
        val prev = origins[chat.id]
        val mc = MessagesController.getInstance(viewerAccount)
        val discUsername = getPublicUsername(chat).ifEmpty { prev?.discUsername ?: "" }
        val linkedId = mc.getChatFull(chat.id)?.linked_chat_id ?: 0L
        val origChannelId = if (linkedId != 0L) linkedId else (prev?.origChannelId ?: 0L)
        val origUsername = if (origChannelId != 0L) {
            getPublicUsername(mc.getChat(origChannelId)).ifEmpty { prev?.origUsername ?: "" }
        } else {
            prev?.origUsername ?: ""
        }
        return OriginInfo(
            origChannelId = origChannelId,
            origMsgId = prev?.origMsgId ?: 0,
            discUsername = discUsername,
            origUsername = origUsername
        )
    }

    /**
     * Resolves the target relay account index (>= 0) if the current viewer should relay through
     * another account for this chat; returns -1 if the viewer should send natively.
     */
    @JvmStatic
    fun resolveTargetAccount(viewerAccount: Int, chat: TLRPC.Chat?, topicRootId: Long = 0L): Int {
        if (chat == null || !isSupportedChannel(viewerAccount, chat)) return -1
        val cfg = getConfig()
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        val selectedUid = cfg.getChatAccount(viewerUid, chat.id)

        if (selectedUid != null) {
            if (selectedUid == viewerUid) return -1
            val acc = findAccountNumByUserId(selectedUid)
            if (acc >= 0 && isAccountEligible(acc, cfg)) {
                return acc
            }
        }

        // No explicit selection: if viewer can send natively, do not auto-relay.
        if (viewerCanSend(viewerAccount, chat)) return -1

        // Viewer cannot send (e.g. join_to_send or not in chat): pick first eligible account already able to send.
        for (other in listEligibleOtherAccounts(viewerAccount, cfg)) {
            if (canAccountSendInChat(viewerAccount, other, chat)) {
                return other
            }
        }
        return -1
    }

    @JvmStatic
    fun isTargetChannel(viewerAccount: Int, chat: TLRPC.Chat?, topicRootId: Long): Boolean {
        return resolveTargetAccount(viewerAccount, chat, topicRootId) >= 0
    }

    @JvmStatic
    fun shouldBypassJoinToSend(viewerAccount: Int, chat: TLRPC.Chat?, topicRootId: Long): Boolean {
        if (chat == null || !isSupportedChannel(viewerAccount, chat)) return false
        val targetAcc = resolveTargetAccount(viewerAccount, chat, topicRootId)
        if (targetAcc < 0) return false
        return canAccountSendInChat(viewerAccount, targetAcc, chat)
    }

    private fun isJoinableByOtherAccount(viewerAccount: Int, chat: TLRPC.Chat, otherAccount: Int): Boolean {
        if (!ChatObject.isMegagroup(chat)) return false
        if (getPublicUsername(chat).isNotEmpty()) return true
        val mc = MessagesController.getInstance(viewerAccount)
        val linkedId = mc.getChatFull(chat.id)?.linked_chat_id ?: (origins[chat.id]?.origChannelId ?: 0L)
        if (linkedId != 0L) {
            val linkedChat = mc.getChat(linkedId)
            if (getPublicUsername(linkedChat).isNotEmpty()) return true
            val otherLinked = MessagesController.getInstance(otherAccount).getChat(linkedId)
            if (isChatValid(otherLinked) && ChatObject.isInChat(otherLinked)) return true
        }
        return false
    }

    @JvmStatic
    fun accountNeedsJoin(targetChat: TLRPC.Chat?, accountNum: Int): Boolean {
        if (targetChat == null || accountNum < 0) return false
        if (!ChatObject.isMegagroup(targetChat)) return false
        val accChat = MessagesController.getInstance(accountNum).getChat(targetChat.id)
        if (!isChatValid(accChat)) {
            triggerStorageChatLoad(accountNum, targetChat.id)
            return true
        }
        return ChatObject.isNotInChat(accChat)
    }

    @JvmStatic
    fun allAccountsNeedJoin(
        viewerAccount: Int,
        mainChat: TLRPC.Chat?,
        topicRootId: Long,
        onStateChanged: Runnable?
    ): Boolean {
        if (mainChat == null || !ChatObject.isMegagroup(mainChat)) return false
        if (!isSupportedChannel(viewerAccount, mainChat)) return false
        if (!(mainChat.join_to_send || mainChat.join_request) && ChatObject.isInChat(mainChat)) {
            return false
        }
        if (viewerCanSend(viewerAccount, mainChat)) return false

        val cfg = getConfig()
        val others = listEligibleOtherAccounts(viewerAccount, cfg)
        for (other in others) {
            val otherChat = MessagesController.getInstance(other).getChat(mainChat.id)
            if (isChatValid(otherChat)) {
                if (ChatObject.isInChat(otherChat) && ChatObject.canWriteToChat(otherChat)) {
                    return false
                }
            } else {
                // Kick off async resolution so UI refreshes once loaded
                val origin = extractOrigin(viewerAccount, mainChat, topicRootId)
                resolveAltChannel(other, mainChat.id, origin) { ok, _ ->
                    if (ok && onStateChanged != null) {
                        AndroidUtilities.runOnUIThread(onStateChanged)
                    }
                }
            }
        }
        return true
    }

    /**
     * Returns all accounts (including viewer if joinable + other eligible joinable accounts)
     * that can be picked to join this megagroup.
     */
    @JvmStatic
    fun listJoinableAccounts(viewerAccount: Int, chat: TLRPC.Chat?): List<Int> {
        if (chat == null || !ChatObject.isMegagroup(chat)) return emptyList()
        val cfg = getConfig()
        val res = ArrayList<Int>()
        if (isAccountEligible(viewerAccount, cfg) && ChatObject.isNotInChat(chat)) {
            res.add(viewerAccount)
        }
        for (other in listEligibleOtherAccounts(viewerAccount, cfg)) {
            if (accountNeedsJoin(chat, other) && isJoinableByOtherAccount(viewerAccount, chat, other)) {
                res.add(other)
            }
        }
        return res
    }

    // ==================== Anonymous Admin & Native Send-As ====================

    @JvmStatic
    fun isAccountAnonymousAdmin(chat: TLRPC.Chat?, accountNum: Int): Boolean {
        if (chat == null || accountNum < 0) return false
        val accChat = MessagesController.getInstance(accountNum).getChat(chat.id)
        if (!isChatValid(accChat)) return false
        return accChat!!.admin_rights != null && accChat.admin_rights.anonymous
    }

    @JvmStatic
    fun isActiveSenderAnonymous(viewerAccount: Int, chat: TLRPC.Chat?, topicRootId: Long): Boolean {
        if (chat == null || !ChatObject.isMegagroup(chat)) return false
        val targetAcc = resolveTargetAccount(viewerAccount, chat, topicRootId)
        val activeAcc = if (targetAcc >= 0) targetAcc else viewerAccount
        if (!isAccountAnonymousAdmin(chat, activeAcc)) return false
        val activeFull = MessagesController.getInstance(activeAcc).getChatFull(chat.id)
        val def = activeFull?.default_send_as
        return def == null || DialogObject.getPeerDialogId(def) == -chat.id
    }

    private fun supportsNativeSendAs(accountNum: Int, chatId: Long): Boolean {
        val mc = MessagesController.getInstance(accountNum)
        val chat = mc.getChat(chatId) ?: return false
        if (!ChatObject.isMegagroup(chat)) return false
        if (chat.admin_rights != null && chat.admin_rights.anonymous) return true
        val cached = altSendAsCache[Pair(accountNum, chatId)]
        if (cached != null) {
            return cached.peers.size > 1
        }
        return mc.getChatFull(chatId)?.default_send_as != null
    }

    private fun fetchAltSendAs(altAccount: Int, chatId: Long) {
        val key = Pair(altAccount, chatId)
        if (!altSendAsLoading.add(key)) return
        val altMc = MessagesController.getInstance(altAccount)
        val altChat = altMc.getChat(chatId)
        if (!isChatValid(altChat) || !ChatObject.isMegagroup(altChat)) {
            altSendAsLoading.remove(key)
            return
        }
        val cm = ConnectionsManager.getInstance(altAccount)
        cm.setAppPaused(false, false)
        val req = TLRPC.TL_channels_getSendAs()
        req.peer = altMc.getInputPeer(-chatId)
        cm.sendRequest(req) { response, _ ->
            altSendAsLoading.remove(key)
            if (response is TLRPC.TL_channels_sendAsPeers) {
                altSendAsCache[key] = response
                AndroidUtilities.runOnUIThread {
                    altMc.putUsers(response.users, false)
                    altMc.putChats(response.chats, false)
                    NotificationCenter.getGlobalInstance().postNotificationName(
                        NotificationCenter.pstrikezCommentRelayUpdated
                    )
                }
            }
        }
    }

    // ==================== Alt Channel Resolution & Join ====================

    private fun resolveAltChannel(
        altAccount: Int,
        chatId: Long,
        origin: OriginInfo,
        callback: (Boolean, String?) -> Unit
    ) {
        val altMc = MessagesController.getInstance(altAccount)
        val existing = altMc.getChat(chatId)
        if (isChatValid(existing) && existing!!.access_hash != 0L) {
            callback(true, null)
            return
        }

        val key = Pair(altAccount, chatId)
        synchronized(inflightResolve) {
            val list = inflightResolve[key]
            if (list != null) {
                list.add(callback)
                return
            }
            inflightResolve[key] = mutableListOf(callback)
        }

        fun finish(ok: Boolean, err: String?) {
            val cbs = synchronized(inflightResolve) { inflightResolve.remove(key) } ?: return
            AndroidUtilities.runOnUIThread {
                for (cb in cbs) cb(ok, err)
            }
        }

        val cm = ConnectionsManager.getInstance(altAccount)
        cm.setAppPaused(false, false)

        // Step 1: check SQLite on globalQueue (never storageQueue)
        Utilities.globalQueue.postRunnable {
            try {
                val fromDb = AccountInstance.getInstance(altAccount).messagesStorage.getChatSync(chatId)
                if (isChatValid(fromDb) && fromDb!!.access_hash != 0L) {
                    AndroidUtilities.runOnUIThread {
                        altMc.putChat(fromDb, true)
                    }
                    finish(true, null)
                    return@postRunnable
                }
            } catch (_: Throwable) {
            }

            // Step 2: resolve by discussion username
            fun tryResolveViaOrigChannel() {
                if (origin.origChannelId == 0L && origin.origUsername.isEmpty()) {
                    finish(false, "CHANNEL_PRIVATE")
                    return
                }
                fun fetchLinkedFromOrig(origChat: TLRPC.Chat) {
                    val fullReq = TLRPC.TL_channels_getFullChannel()
                    fullReq.channel = altMc.getInputChannel(origChat.id)
                    cm.sendRequest(fullReq) { resp, err ->
                        if (err != null || resp !is TLRPC.TL_messages_chatFull) {
                            finish(false, err?.text ?: "CHANNEL_PRIVATE")
                            return@sendRequest
                        }
                        AndroidUtilities.runOnUIThread {
                            altMc.putChats(resp.chats, false)
                            altMc.putUsers(resp.users, false)
                        }
                        val found = resp.chats.firstOrNull { it.id == chatId && it.access_hash != 0L }
                        if (found != null) {
                            finish(true, null)
                        } else {
                            finish(false, "CHANNEL_PRIVATE")
                        }
                    }
                }

                val existingOrig = if (origin.origChannelId != 0L) altMc.getChat(origin.origChannelId) else null
                if (isChatValid(existingOrig) && existingOrig!!.access_hash != 0L) {
                    fetchLinkedFromOrig(existingOrig)
                    return
                }
                if (origin.origUsername.isNotEmpty()) {
                    val r = TLRPC.TL_contacts_resolveUsername()
                    r.username = origin.origUsername
                    cm.sendRequest(r) { resp, err ->
                        if (err != null || resp !is TLRPC.TL_contacts_resolvedPeer) {
                            finish(false, err?.text ?: "CHANNEL_PRIVATE")
                            return@sendRequest
                        }
                        AndroidUtilities.runOnUIThread {
                            altMc.putChats(resp.chats, false)
                            altMc.putUsers(resp.users, false)
                        }
                        val resolvedOrig = resp.chats.firstOrNull { it.id == origin.origChannelId } ?: resp.chats.firstOrNull()
                        if (resolvedOrig != null) {
                            fetchLinkedFromOrig(resolvedOrig)
                        } else {
                            finish(false, "CHANNEL_PRIVATE")
                        }
                    }
                } else {
                    finish(false, "CHANNEL_PRIVATE")
                }
            }

            if (origin.discUsername.isNotEmpty()) {
                val r = TLRPC.TL_contacts_resolveUsername()
                r.username = origin.discUsername
                cm.sendRequest(r) { resp, err ->
                    if (err == null && resp is TLRPC.TL_contacts_resolvedPeer) {
                        AndroidUtilities.runOnUIThread {
                            altMc.putChats(resp.chats, false)
                            altMc.putUsers(resp.users, false)
                        }
                        val found = resp.chats.firstOrNull { it.id == chatId && it.access_hash != 0L }
                        if (found != null) {
                            finish(true, null)
                            return@sendRequest
                        }
                    }
                    tryResolveViaOrigChannel()
                }
            } else {
                tryResolveViaOrigChannel()
            }
        }
    }

    @JvmStatic
    fun joinAsAccount(
        viewerAccount: Int,
        mainChat: TLRPC.Chat,
        targetAccount: Int,
        topicRootId: Long,
        onSuccess: Runnable?,
        onError: ((String) -> Unit)?
    ) {
        val targetUid = UserConfig.getInstance(targetAccount).clientUserId
        val targetName = getAccountDisplayName(targetAccount)
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        val origin = extractOrigin(viewerAccount, mainChat, topicRootId)

        appendLog("join chat=${mainChat.id} as acc=$targetAccount uid=$targetUid")
        resolveAltChannel(targetAccount, mainChat.id, origin) { ok, err ->
            if (!ok) {
                val msg = formatError(err ?: "CHANNEL_PRIVATE")
                appendLog("join resolve failed: $msg")
                onError?.invoke(msg)
                return@resolveAltChannel
            }
            val mc = MessagesController.getInstance(targetAccount)
            val cm = ConnectionsManager.getInstance(targetAccount)
            cm.setAppPaused(false, false)
            val req = TLRPC.TL_channels_joinChannel()
            req.channel = mc.getInputChannel(mainChat.id)
            cm.sendRequest(req) { resp, error ->
                AndroidUtilities.runOnUIThread {
                    if (error != null) {
                        val code = formatError(error.text)
                        appendLog("joinChannel error=$code")
                        if (code == "INVITE_REQUEST_SENT") {
                            onError?.invoke("INVITE_REQUEST_SENT")
                        } else {
                            onError?.invoke(LocaleController.formatString(R.string.PSZ_AccountRelayToastJoinFailed, code))
                        }
                    } else {
                        if (resp is TLRPC.Updates) {
                            mc.processUpdates(resp, false)
                        }
                        val c = mc.getChat(mainChat.id)
                        if (c != null) {
                            c.left = false
                            c.min = false
                        }
                        updateConfig { it.withChatAccount(viewerUid, mainChat.id, targetUid) }
                        altSendAsCache.remove(Pair(targetAccount, mainChat.id))
                        fetchAltSendAs(targetAccount, mainChat.id)
                        appendLog("joinChannel success acc=$targetAccount ($targetName)")
                        onSuccess?.run()
                    }
                }
            }
        }
    }

    // ==================== Merged Send-As Picker ====================

    @JvmStatic
    fun shouldShowMergedSendAs(viewerAccount: Int, chat: TLRPC.Chat?): Boolean {
        return isSupportedChannel(viewerAccount, chat)
    }

    @JvmStatic
    fun buildMergedSendAsPeers(
        viewerAccount: Int,
        chat: TLRPC.Chat,
        nativePeers: TLRPC.TL_channels_sendAsPeers?
    ): MergedSendAsResult {
        val resultObj = TLRPC.TL_channels_sendAsPeers()
        val entries = ArrayList<MergedSendAsEntry>()
        val seenIds = HashSet<Long>()
        val cfg = getConfig()
        val mainMc = MessagesController.getInstance(viewerAccount)
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        val viewerUser = UserConfig.getInstance(viewerAccount).currentUser

        fun ensurePeerInMainCache(srcAccount: Int, peer: TLRPC.Peer) {
            if (srcAccount == viewerAccount) return
            val srcMc = MessagesController.getInstance(srcAccount)
            when (peer) {
                is TLRPC.TL_peerUser -> {
                    val u = UserConfig.getInstance(srcAccount).currentUser?.takeIf { it.id == peer.user_id }
                        ?: srcMc.getUser(peer.user_id)
                    if (u != null) {
                        if (mainMc.getUser(u.id) == null) mainMc.putUser(u, true)
                        resultObj.users.add(u)
                    }
                }
                is TLRPC.TL_peerChannel -> {
                    val c = srcMc.getChat(peer.channel_id)
                    if (c != null) {
                        if (mainMc.getChat(c.id) == null) mainMc.putChat(c, true)
                        resultObj.chats.add(c)
                    }
                }
                is TLRPC.TL_peerChat -> {
                    val c = srcMc.getChat(peer.chat_id)
                    if (c != null) {
                        if (mainMc.getChat(c.id) == null) mainMc.putChat(c, true)
                        resultObj.chats.add(c)
                    }
                }
            }
        }

        fun pushUnique(
            srcAccount: Int,
            peer: TLRPC.Peer,
            accountUserId: Long,
            isOther: Boolean,
            premiumRequired: Boolean,
            needsJoin: Boolean,
            isAnonAdmin: Boolean
        ) {
            val did = DialogObject.getPeerDialogId(peer)
            if (did == 0L || !seenIds.add(did)) return
            ensurePeerInMainCache(srcAccount, peer)
            val sap = TLRPC.TL_sendAsPeer()
            sap.peer = peer
            sap.premium_required = premiumRequired
            resultObj.peers.add(sap)
            entries.add(
                MergedSendAsEntry(
                    peer = peer,
                    accountNum = srcAccount,
                    accountUserId = accountUserId,
                    isOtherAccount = isOther,
                    premiumRequired = premiumRequired,
                    needsJoin = needsJoin,
                    isAnonymousAdmin = isAnonAdmin
                )
            )
        }

        // Copy native users & chats into resultObj
        if (nativePeers != null) {
            resultObj.users.addAll(nativePeers.users)
            resultObj.chats.addAll(nativePeers.chats)
        }

        // 1. Viewer account entry (preserve own avatar/name even if anonymous admin!)
        val viewerAnon = isAccountAnonymousAdmin(chat, viewerAccount)
        val viewerNeedsJoin = ChatObject.isMegagroup(chat) && ChatObject.isNotInChat(chat) && (chat.join_to_send || chat.join_request)
        if (viewerUid != 0L && (ChatObject.isMegagroup(chat) || ChatObject.canPost(chat))) {
            val selfPeer = TLRPC.TL_peerUser().apply { user_id = viewerUid }
            if (viewerUser != null) {
                if (mainMc.getUser(viewerUid) == null) mainMc.putUser(viewerUser, true)
                resultObj.users.add(viewerUser)
            }
            pushUnique(
                srcAccount = viewerAccount,
                peer = selfPeer,
                accountUserId = viewerUid,
                isOther = false,
                premiumRequired = false,
                needsJoin = viewerNeedsJoin,
                isAnonAdmin = viewerAnon
            )
        }

        // 2. Viewer's native non-group, non-self send-as channels (only when viewer can actually send / has joined)
        if (!viewerNeedsJoin && viewerCanSend(viewerAccount, chat) && nativePeers != null && ChatObject.isMegagroup(chat)) {
            for (sap in nativePeers.peers) {
                val p = sap?.peer ?: continue
                val did = DialogObject.getPeerDialogId(p)
                if (did == viewerUid || did == -chat.id) continue
                pushUnique(
                    srcAccount = viewerAccount,
                    peer = p,
                    accountUserId = viewerUid,
                    isOther = false,
                    premiumRequired = sap.premium_required,
                    needsJoin = false,
                    isAnonAdmin = false
                )
            }
        }

        // 3. Other eligible logged-in accounts
        for (otherAcc in listEligibleOtherAccounts(viewerAccount, cfg)) {
            val otherUc = UserConfig.getInstance(otherAcc)
            val otherUid = otherUc.clientUserId
            val otherUser = otherUc.currentUser
            val otherPremium = otherUser?.premium == true
            val canSend = canAccountSendInChat(viewerAccount, otherAcc, chat)

            if (canSend) {
                val otherAnon = isAccountAnonymousAdmin(chat, otherAcc)
                val otherPeer = TLRPC.TL_peerUser().apply { user_id = otherUid }
                pushUnique(
                    srcAccount = otherAcc,
                    peer = otherPeer,
                    accountUserId = otherUid,
                    isOther = true,
                    premiumRequired = false,
                    needsJoin = false,
                    isAnonAdmin = otherAnon
                )

                // Include other account's send-as channels (filtered by real server-side Premium)
                if (ChatObject.isMegagroup(chat)) {
                    val cached = altSendAsCache[Pair(otherAcc, chat.id)]
                    if (cached == null) {
                        fetchAltSendAs(otherAcc, chat.id)
                    } else {
                        for (sap in cached.peers) {
                            val p = sap?.peer ?: continue
                            val did = DialogObject.getPeerDialogId(p)
                            if (did == otherUid || did == -chat.id) continue
                            if (sap.premium_required && !otherPremium) continue
                            pushUnique(
                                srcAccount = otherAcc,
                                peer = p,
                                accountUserId = otherUid,
                                isOther = true,
                                premiumRequired = false,
                                needsJoin = false,
                                isAnonAdmin = false
                            )
                        }
                    }
                }
            } else if (ChatObject.isMegagroup(chat) && isJoinableByOtherAccount(viewerAccount, chat, otherAcc)) {
                // Hide non-joinable accounts in private groups; show joinable unjoined accounts with "Join group"
                val otherPeer = TLRPC.TL_peerUser().apply { user_id = otherUid }
                pushUnique(
                    srcAccount = otherAcc,
                    peer = otherPeer,
                    accountUserId = otherUid,
                    isOther = true,
                    premiumRequired = false,
                    needsJoin = true,
                    isAnonAdmin = false
                )
            }
        }

        return MergedSendAsResult(resultObj, entries)
    }

    @JvmStatic
    fun resolveSelectedSendAsPeer(
        viewerAccount: Int,
        chat: TLRPC.Chat,
        merged: MergedSendAsResult?,
        nativeDefault: TLRPC.Peer?
    ): TLRPC.Peer? {
        if (merged == null || merged.entries.isEmpty()) return nativeDefault
        val targetAcc = resolveTargetAccount(viewerAccount, chat, 0L)
        if (targetAcc >= 0) {
            val targetUid = UserConfig.getInstance(targetAcc).clientUserId
            val altFull = MessagesController.getInstance(targetAcc).getChatFull(chat.id)
            val altDef = altFull?.default_send_as
            if (altDef != null) {
                val defDid = DialogObject.getPeerDialogId(altDef)
                // If alt's default is -chat.id (anonymous admin), show alt's user peer in switcher
                if (defDid != -chat.id) {
                    val found = merged.entries.firstOrNull {
                        it.accountNum == targetAcc && DialogObject.getPeerDialogId(it.peer) == defDid
                    }
                    if (found != null) return found.peer
                }
            }
            val userEntry = merged.entries.firstOrNull {
                it.accountNum == targetAcc && DialogObject.getPeerDialogId(it.peer) == targetUid
            }
            if (userEntry != null) return userEntry.peer
        }

        // Viewer account selected
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        if (nativeDefault != null) {
            val defDid = DialogObject.getPeerDialogId(nativeDefault)
            if (defDid != -chat.id) {
                val found = merged.entries.firstOrNull {
                    !it.isOtherAccount && DialogObject.getPeerDialogId(it.peer) == defDid
                }
                if (found != null) return found.peer
            }
        }
        return merged.entries.firstOrNull {
            !it.isOtherAccount && DialogObject.getPeerDialogId(it.peer) == viewerUid
        }?.peer ?: merged.entries.first().peer
    }

    /**
     * Returns true if handled locally (caller should NOT send TL_messages_saveDefaultSendAs on viewerAccount).
     */
    @JvmStatic
    fun handleSendAsSelection(
        viewerAccount: Int,
        chat: TLRPC.Chat,
        entry: MergedSendAsEntry
    ): Boolean {
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        updateConfig { it.withChatAccount(viewerUid, chat.id, entry.accountUserId) }
        appendLog("sendAs switched chat=${chat.id} acc=${entry.accountNum} uid=${entry.accountUserId} other=${entry.isOtherAccount}")

        if (entry.isOtherAccount) {
            val altAcc = entry.accountNum
            if (supportsNativeSendAs(altAcc, chat.id)) {
                val altMc = MessagesController.getInstance(altAcc)
                val targetPeer = if (entry.isAnonymousAdmin && DialogObject.getPeerDialogId(entry.peer) == entry.accountUserId) {
                    TLRPC.TL_peerChannel().apply { channel_id = chat.id }
                } else {
                    entry.peer
                }
                val req = TLRPC.TL_messages_saveDefaultSendAs()
                req.peer = altMc.getInputPeer(-chat.id)
                req.send_as = altMc.getInputPeer(DialogObject.getPeerDialogId(targetPeer))
                ConnectionsManager.getInstance(altAcc).sendRequest(req) { _, _ -> }
                altMc.getChatFull(chat.id)?.let { it.default_send_as = targetPeer }
            }
            return true
        }

        // Viewer account: if anonymous admin user entry was picked, save -chat.id natively if supported
        if (entry.isAnonymousAdmin && DialogObject.getPeerDialogId(entry.peer) == viewerUid) {
            val mainMc = MessagesController.getInstance(viewerAccount)
            val groupPeer = TLRPC.TL_peerChannel().apply { channel_id = chat.id }
            val req = TLRPC.TL_messages_saveDefaultSendAs()
            req.peer = mainMc.getInputPeer(-chat.id)
            req.send_as = mainMc.getInputPeer(-chat.id)
            ConnectionsManager.getInstance(viewerAccount).sendRequest(req) { _, _ -> }
            mainMc.getChatFull(chat.id)?.let { it.default_send_as = groupPeer }
            return true
        }
        return false
    }

    // ==================== Outbound Relay Hooks ====================

    @JvmStatic
    fun tryRelaySendMessage(viewerAccount: Int, params: SendMessagesHelper.SendMessageParams?): Boolean {
        if (params == null) return false
        val dialogId = params.peer
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return false
        val topicRootId = (params.replyToTopMsg?.id ?: 0).toLong()
        val targetAcc = resolveTargetAccount(viewerAccount, mainChat, topicRootId)
        if (targetAcc < 0) return false

        val origin = extractOrigin(viewerAccount, mainChat, topicRootId)
        appendLog("relay send chat=$chatId via acc=$targetAcc")
        watchRelayedSendAndRefresh(viewerAccount, targetAcc, chatId)
        resolveAltChannel(targetAcc, chatId, origin) { ok, err ->
            if (!ok) {
                val code = formatError(err ?: "CHANNEL_PRIVATE")
                appendLog("relay send resolve failed: $code")
                showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastSendFailed, code))
                return@resolveAltChannel
            }
            try {
                sendPreparedOnAlt(viewerAccount, targetAcc, params)
            } catch (e: Throwable) {
                FileLog.e("AccountRelay sendMessage error", e)
                appendLog("sendMessage exception: ${e.javaClass.simpleName}")
                showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastSendFailed, e.javaClass.simpleName))
            }
        }
        return true
    }

    private fun watchRelayedSendAndRefresh(viewerAccount: Int, targetAcc: Int, chatId: Long) {
        val targetDialogId = -chatId
        val targetNc = NotificationCenter.getInstance(targetAcc)
        var done = false
        val observer = object : NotificationCenter.NotificationCenterDelegate {
            override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
                if (done || args.size < 4) return
                val newId = (args[1] as? Int) ?: return
                val dlgId = (args[3] as? Long) ?: return
                if (dlgId != targetDialogId || newId <= 0) return
                done = true
                targetNc.removeObserver(this, NotificationCenter.messageReceivedByServer)
                refreshViewerAfterRelay(viewerAccount, chatId, newId)
            }
        }
        AndroidUtilities.runOnUIThread {
            targetNc.addObserver(observer, NotificationCenter.messageReceivedByServer)
        }
        AndroidUtilities.runOnUIThread({
            if (!done) {
                done = true
                targetNc.removeObserver(observer, NotificationCenter.messageReceivedByServer)
                MessagesController.getInstance(viewerAccount).forcePollChannelDifference(chatId)
            }
        }, 15000L)
    }

    private fun refreshViewerAfterRelay(viewerAccount: Int, chatId: Long, newMsgId: Int) {
        val viewerMc = MessagesController.getInstance(viewerAccount)
        viewerMc.forcePollChannelDifference(chatId)
        val viewerChat = viewerMc.getChat(chatId)
        if (newMsgId > 0 && viewerChat != null && ChatObject.isNotInChat(viewerChat)) {
            val req = TLRPC.TL_channels_getMessages()
            req.channel = viewerMc.getInputChannel(chatId)
            req.id.add(newMsgId)
            ConnectionsManager.getInstance(viewerAccount).sendRequest(req) { response, error ->
                if (error != null || response !is TLRPC.messages_Messages) return@sendRequest
                AndroidUtilities.runOnUIThread {
                    viewerMc.putUsers(response.users, false)
                    viewerMc.putChats(response.chats, false)
                    val usersMap = androidx.collection.LongSparseArray<TLRPC.User>()
                    for (u in response.users) {
                        if (u != null) usersMap.put(u.id, u)
                    }
                    val chatsMap = androidx.collection.LongSparseArray<TLRPC.Chat>()
                    for (c in response.chats) {
                        if (c != null) chatsMap.put(c.id, c)
                    }
                    val objects = ArrayList<MessageObject>()
                    for (m in response.messages) {
                        if (m == null || m is TLRPC.TL_messageEmpty) continue
                        m.dialog_id = -chatId
                        objects.add(MessageObject(viewerAccount, m, usersMap, chatsMap, true, true))
                    }
                    if (objects.isNotEmpty()) {
                        NotificationCenter.getInstance(viewerAccount).postNotificationName(
                            NotificationCenter.didReceiveNewMessages,
                            -chatId,
                            objects,
                            false,
                            0
                        )
                    }
                }
            }
        }
    }

    private fun downloadAndRun(
        viewerAccount: Int,
        expectedFile: File,
        startDownload: () -> Unit,
        onReady: (File?) -> Unit
    ) {
        if (expectedFile.exists() && expectedFile.length() > 0) {
            onReady(expectedFile)
            return
        }
        val expectedName = expectedFile.name
        val nc = NotificationCenter.getInstance(viewerAccount)
        var finished = false
        val observer = object : NotificationCenter.NotificationCenterDelegate {
            override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
                if (finished) return
                val fileName = args.firstOrNull() as? String ?: return
                if (fileName == expectedName || expectedFile.exists() && expectedFile.length() > 0) {
                    finished = true
                    nc.removeObserver(this, NotificationCenter.fileLoaded)
                    nc.removeObserver(this, NotificationCenter.fileLoadFailed)
                    onReady(if (id == NotificationCenter.fileLoaded && expectedFile.exists() && expectedFile.length() > 0) expectedFile else null)
                }
            }
        }
        nc.addObserver(observer, NotificationCenter.fileLoaded)
        nc.addObserver(observer, NotificationCenter.fileLoadFailed)
        startDownload()
        AndroidUtilities.runOnUIThread({
            if (!finished) {
                finished = true
                nc.removeObserver(observer, NotificationCenter.fileLoaded)
                nc.removeObserver(observer, NotificationCenter.fileLoadFailed)
                onReady(if (expectedFile.exists() && expectedFile.length() > 0) expectedFile else null)
            }
        }, 25000L)
    }

    private fun sendPreparedOnAlt(
        viewerAccount: Int,
        altAccount: Int,
        params: SendMessagesHelper.SendMessageParams
    ) {
        val altInstance = AccountInstance.getInstance(altAccount)
        val doc = params.document
        val photo = params.photo

        // Case 1: Cloud sticker -> prefer short_name from viewer's MediaDataController so altAccount can resolve reliably
        if (params.path == null && doc != null && MessageObject.isStickerDocument(doc)) {
            val rawInputSet = MessageObject.getInputStickerSet(doc)
            if (rawInputSet != null) {
                var resolvedInputSet: TLRPC.InputStickerSet = rawInputSet
                if (rawInputSet.short_name.isNullOrBlank() && rawInputSet.id != 0L) {
                    val cachedSet = MediaDataController.getInstance(viewerAccount).getStickerSetById(rawInputSet.id)
                        ?: MediaDataController.getInstance(viewerAccount).getStickerSet(rawInputSet, true)
                    val shortName = cachedSet?.set?.short_name
                    if (!shortName.isNullOrBlank()) {
                        resolvedInputSet = TLRPC.TL_inputStickerSetShortName().apply {
                            short_name = shortName
                        }
                    }
                }
                val req = TLRPC.TL_messages_getStickerSet()
                req.stickerset = resolvedInputSet
                req.hash = 0
                ConnectionsManager.getInstance(altAccount).sendRequest(req) { response, _ ->
                    AndroidUtilities.runOnUIThread {
                        if (response is TLRPC.TL_messages_stickerSet) {
                            val freshDoc = response.documents.firstOrNull { it != null && it.id == doc.id }
                            if (freshDoc is TLRPC.TL_document) {
                                params.document = freshDoc
                            }
                        }
                        altInstance.sendMessagesHelper.sendMessage(params)
                    }
                }
                return
            }
        }

        // Case 2: Cloud GIF or document without local path -> auto-download if needed, copy & re-upload as altAccount
        if (params.path == null && doc != null) {
            val fileLoader = FileLoader.getInstance(viewerAccount)
            val cachedFile = fileLoader.getPathToAttach(doc, true)
            if (cachedFile != null) {
                downloadAndRun(
                    viewerAccount = viewerAccount,
                    expectedFile = cachedFile,
                    startDownload = {
                        fileLoader.loadFile(doc, null, FileLoader.PRIORITY_HIGH, 0)
                    },
                    onReady = { readyFile ->
                        if (readyFile == null) {
                            altInstance.sendMessagesHelper.sendMessage(params)
                            return@downloadAndRun
                        }
                        val ext = when {
                            MessageObject.isGifDocument(doc) -> ".mp4"
                            else -> {
                                val name = FileLoader.getDocumentFileName(doc)
                                val dot = name?.lastIndexOf('.') ?: -1
                                if (dot >= 0) name.substring(dot) else ".bin"
                            }
                        }
                        val tmpDir = File(ApplicationLoader.applicationContext.cacheDir, "comment_relay_tmp")
                        tmpDir.mkdirs()
                        val tmpFile = File(tmpDir, "relay_${System.currentTimeMillis()}_${doc.id}$ext")
                        try {
                            readyFile.copyTo(tmpFile, overwrite = true)
                            if (MessageObject.isGifDocument(doc)) {
                                val info = SendMessagesHelper.SendingMediaInfo()
                                info.path = tmpFile.absolutePath
                                info.isVideo = true
                                info.videoEditedInfo = org.telegram.messenger.VideoEditedInfo().apply {
                                    originalPath = tmpFile.absolutePath
                                    muted = true
                                }
                                info.caption = params.caption
                                info.entities = params.entities
                                val list = ArrayList<SendMessagesHelper.SendingMediaInfo>(1)
                                list.add(info)
                                SendMessagesHelper.prepareSendingMedia(
                                    altInstance, list, params.peer, params.replyToMsg, params.replyToTopMsg,
                                    params.replyToStoryItem, params.replyQuote, false, false, null,
                                    params.notify, params.scheduleDate, params.scheduleRepeatPeriod, 0, false,
                                    null, params.sendMessageChatArguments, 0L, params.invert_media, params.stars, 0L, null
                                )
                                appendLog("re-uploaded cloud GIF via acc=$altAccount")
                            } else {
                                SendMessagesHelper.prepareSendingDocument(
                                    altInstance, tmpFile.absolutePath, tmpFile.absolutePath, null,
                                    params.caption, doc.mime_type, params.peer, params.replyToMsg, params.replyToTopMsg,
                                    params.replyToStoryItem, params.replyQuote, null, params.notify, params.scheduleDate,
                                    null, params.sendMessageChatArguments, params.invert_media
                                )
                                appendLog("re-uploaded cloud document via acc=$altAccount")
                            }
                        } catch (e: Throwable) {
                            FileLog.e("AccountRelay cloud doc copy failed", e)
                            altInstance.sendMessagesHelper.sendMessage(params)
                        }
                    }
                )
                return
            }
        }

        // Case 3: Cloud photo without local path -> auto-download if needed, copy & re-upload as altAccount
        if (params.path == null && photo != null) {
            val bestSize = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize())
            val fileLoader = FileLoader.getInstance(viewerAccount)
            val cachedFile = if (bestSize != null) fileLoader.getPathToAttach(bestSize, true) else null
            if (bestSize != null && cachedFile != null) {
                downloadAndRun(
                    viewerAccount = viewerAccount,
                    expectedFile = cachedFile,
                    startDownload = {
                        fileLoader.loadFile(ImageLocation.getForPhoto(bestSize, photo), null, "jpg", FileLoader.PRIORITY_HIGH, 0)
                    },
                    onReady = { readyFile ->
                        if (readyFile == null) {
                            altInstance.sendMessagesHelper.sendMessage(params)
                            return@downloadAndRun
                        }
                        val tmpDir = File(ApplicationLoader.applicationContext.cacheDir, "comment_relay_tmp")
                        tmpDir.mkdirs()
                        val tmpFile = File(tmpDir, "relay_${System.currentTimeMillis()}_${photo.id}.jpg")
                        try {
                            readyFile.copyTo(tmpFile, overwrite = true)
                            val info = SendMessagesHelper.SendingMediaInfo()
                            info.path = tmpFile.absolutePath
                            info.isVideo = false
                            info.caption = params.caption
                            info.entities = params.entities
                            info.hasMediaSpoilers = params.hasMediaSpoilers
                            val list = ArrayList<SendMessagesHelper.SendingMediaInfo>(1)
                            list.add(info)
                            SendMessagesHelper.prepareSendingMedia(
                                altInstance, list, params.peer, params.replyToMsg, params.replyToTopMsg,
                                params.replyToStoryItem, params.replyQuote, false, false, null,
                                params.notify, params.scheduleDate, params.scheduleRepeatPeriod, 0, false,
                                null, params.sendMessageChatArguments, 0L, params.invert_media, params.stars, 0L, null
                            )
                            appendLog("re-uploaded cloud photo via acc=$altAccount")
                        } catch (e: Throwable) {
                            FileLog.e("AccountRelay cloud photo copy failed", e)
                            altInstance.sendMessagesHelper.sendMessage(params)
                        }
                    }
                )
                return
            }
        }

        // Default: direct delegation (local files, text, voice, round video, albums, polls, etc.)
        altInstance.sendMessagesHelper.sendMessage(params)
    }

    @JvmStatic
    fun tryRelayForwardMessages(
        viewerAccount: Int,
        messages: ArrayList<MessageObject>?,
        peer: Long,
        dropAuthor: Boolean,
        hideCaption: Boolean,
        notify: Boolean,
        replyToTopMsg: MessageObject?
    ): Boolean {
        if (messages == null || messages.isEmpty()) return false
        if (!DialogObject.isChatDialog(peer)) return false
        val chatId = -peer
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return false
        val topicRootId = (replyToTopMsg?.id ?: 0).toLong()
        val targetAcc = resolveTargetAccount(viewerAccount, mainChat, topicRootId)
        if (targetAcc < 0) return false

        val fromDialogId = messages[0].dialogId
        if (fromDialogId != peer) return false

        val origin = extractOrigin(viewerAccount, mainChat, topicRootId)
        appendLog("relay forward chat=$chatId count=${messages.size} dropAuthor=$dropAuthor via acc=$targetAcc")
        resolveAltChannel(targetAcc, chatId, origin) { ok, err ->
            if (!ok) {
                showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastSendFailed, formatError(err)))
                return@resolveAltChannel
            }
            val altMc = MessagesController.getInstance(targetAcc)
            val req = TLRPC.TL_messages_forwardMessages()
            req.from_peer = altMc.getInputPeer(fromDialogId)
            req.to_peer = altMc.getInputPeer(peer)
            req.drop_author = dropAuthor
            req.drop_media_captions = hideCaption
            req.silent = !notify
            if (replyToTopMsg != null && replyToTopMsg.id > 0) {
                req.flags = req.flags or 512
                req.top_msg_id = replyToTopMsg.id
            }
            for (m in messages) {
                req.id.add(m.id)
                req.random_id.add(Utilities.random.nextLong())
            }
            ConnectionsManager.getInstance(targetAcc).sendRequest(req) { resp, error ->
                AndroidUtilities.runOnUIThread {
                    if (error != null) {
                        appendLog("forwardMessages error=${error.text}")
                        showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastSendFailed, formatError(error.text)))
                    } else if (resp is TLRPC.Updates) {
                        altMc.processUpdates(resp, false)
                        MessagesController.getInstance(viewerAccount).forcePollChannelDifference(chatId)
                    }
                }
            }
        }
        return true
    }

    @JvmStatic
    fun tryRelayEditMessage(viewerAccount: Int, messageObject: MessageObject?): Boolean {
        if (messageObject == null) return false
        val dialogId = messageObject.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return false
        val senderAcc = resolveRelayedSenderAccount(viewerAccount, messageObject)
        if (senderAcc < 0) return false

        val origin = extractOrigin(viewerAccount, mainChat, 0L)
        appendLog("relay edit chat=$chatId msg=${messageObject.id} via acc=$senderAcc")
        resolveAltChannel(senderAcc, chatId, origin) { ok, err ->
            if (!ok) {
                showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastEditFailed, formatError(err)))
                return@resolveAltChannel
            }
            val req = TLRPC.TL_messages_editMessage()
            req.peer = MessagesController.getInstance(senderAcc).getInputPeer(dialogId)
            req.id = messageObject.id
            if (messageObject.messageOwner.message != null) {
                req.flags = req.flags or 2048
                req.message = messageObject.messageOwner.message
            }
            if (messageObject.messageOwner.entities != null && messageObject.messageOwner.entities.isNotEmpty()) {
                req.flags = req.flags or 8
                req.entities = messageObject.messageOwner.entities
            }
            if (messageObject.messageOwner.media is TLRPC.TL_messageMediaEmpty) {
                req.no_webpage = true
            }
            ConnectionsManager.getInstance(senderAcc).sendRequest(req) { resp, error ->
                AndroidUtilities.runOnUIThread {
                    if (error != null) {
                        appendLog("editMessage error=${error.text}")
                        showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastEditFailed, formatError(error.text)))
                    } else if (resp is TLRPC.Updates) {
                        MessagesController.getInstance(senderAcc).processUpdates(resp, false)
                        MessagesController.getInstance(viewerAccount).forcePollChannelDifference(chatId)
                    }
                }
            }
        }
        return true
    }

    @JvmStatic
    fun tryRelayDeleteMessages(viewerAccount: Int, dialogId: Long, msgIds: ArrayList<Int>?): ArrayList<Int>? {
        if (msgIds == null || msgIds.isEmpty()) return msgIds
        if (!DialogObject.isChatDialog(dialogId)) return msgIds
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return msgIds
        if (!isSupportedChannel(viewerAccount, mainChat)) return msgIds

        val byAccount = LinkedHashMap<Int, ArrayList<Int>>()
        val remaining = ArrayList<Int>()
        for (id in msgIds) {
            val senderUid = relayedMsgSenders[Pair(dialogId, id)]
            val senderAcc = if (senderUid != null) findAccountNumByUserId(senderUid) else -1
            if (senderAcc >= 0 && senderAcc != viewerAccount) {
                byAccount.getOrPut(senderAcc) { ArrayList() }.add(id)
            } else {
                remaining.add(id)
            }
        }
        if (byAccount.isEmpty()) return msgIds

        val origin = extractOrigin(viewerAccount, mainChat, 0L)
        for ((senderAcc, idsToDelete) in byAccount) {
            appendLog("relay delete chat=$chatId count=${idsToDelete.size} via acc=$senderAcc")
            resolveAltChannel(senderAcc, chatId, origin) { ok, err ->
                if (!ok) {
                    showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastDeleteFailed, formatError(err)))
                    return@resolveAltChannel
                }
                val req = TLRPC.TL_channels_deleteMessages()
                req.channel = MessagesController.getInstance(senderAcc).getInputChannel(chatId)
                req.id.addAll(idsToDelete)
                ConnectionsManager.getInstance(senderAcc).sendRequest(req) { _, error ->
                    if (error != null) {
                        appendLog("deleteMessages error=${error.text}")
                        showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastDeleteFailed, formatError(error.text)))
                    } else {
                        MessagesController.getInstance(viewerAccount).forcePollChannelDifference(chatId)
                    }
                }
            }
        }
        return remaining
    }

    @JvmStatic
    fun tryRelayReaction(
        viewerAccount: Int,
        messageObject: MessageObject?,
        req: TLRPC.TL_messages_sendReaction,
        callback: Runnable?
    ): Boolean {
        if (messageObject == null) return false
        val dialogId = messageObject.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return false
        val topicRootId = (messageObject.messageOwner?.reply_to?.reply_to_top_id ?: 0).toLong()
        val targetAcc = resolveTargetAccount(viewerAccount, mainChat, topicRootId)
        if (targetAcc < 0) return false

        val origin = extractOrigin(viewerAccount, mainChat, topicRootId)
        val reactionKey = Pair(dialogId, req.msg_id)
        val prevReactions = altReactions[reactionKey]
        altReactions[reactionKey] = ArrayList(req.reaction)

        applyAltReactions(viewerAccount, messageObject)
        if (messageObject.messageOwner?.reactions != null) {
            NotificationCenter.getInstance(viewerAccount).postNotificationName(
                NotificationCenter.didUpdateReactions,
                dialogId,
                req.msg_id,
                messageObject.messageOwner.reactions
            )
        }

        appendLog("relay reaction chat=$chatId msg=${req.msg_id} via acc=$targetAcc")
        resolveAltChannel(targetAcc, chatId, origin) { ok, err ->
            if (!ok) {
                if (prevReactions != null) altReactions[reactionKey] = prevReactions else altReactions.remove(reactionKey)
                showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastReactionFailed, formatError(err)))
                return@resolveAltChannel
            }
            val altReq = TLRPC.TL_messages_sendReaction()
            altReq.flags = req.flags
            altReq.big = req.big
            altReq.add_to_recent = req.add_to_recent
            altReq.peer = MessagesController.getInstance(targetAcc).getInputPeer(dialogId)
            altReq.msg_id = req.msg_id
            altReq.reaction.addAll(req.reaction)
            ConnectionsManager.getInstance(targetAcc).sendRequest(altReq) { resp, error ->
                AndroidUtilities.runOnUIThread {
                    if (error != null) {
                        if (prevReactions != null) altReactions[reactionKey] = prevReactions else altReactions.remove(reactionKey)
                        appendLog("sendReaction error=${error.text}")
                        showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastReactionFailed, formatError(error.text)))
                    } else if (resp is TLRPC.Updates) {
                        MessagesController.getInstance(targetAcc).processUpdates(resp, false)
                        MessagesController.getInstance(viewerAccount).forcePollChannelDifference(chatId)
                    }
                    callback?.run()
                }
            }
        }
        return true
    }

    @JvmStatic
    fun tryRelayBotCallback(
        viewerAccount: Int,
        messageObject: MessageObject?,
        req: TLRPC.TL_messages_getBotCallbackAnswer,
        delegate: RequestDelegate
    ): Boolean {
        if (messageObject == null) return false
        val dialogId = messageObject.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return false
        val topicRootId = (messageObject.messageOwner?.reply_to?.reply_to_top_id ?: 0).toLong()
        val targetAcc = resolveTargetAccount(viewerAccount, mainChat, topicRootId)
        if (targetAcc < 0) return false

        val origin = extractOrigin(viewerAccount, mainChat, topicRootId)
        appendLog("relay bot callback chat=$chatId msg=${req.msg_id} via acc=$targetAcc")
        resolveAltChannel(targetAcc, chatId, origin) { ok, err ->
            if (!ok) {
                val code = formatError(err ?: "CHANNEL_PRIVATE")
                showToast(LocaleController.formatString(R.string.PSZ_AccountRelayToastCallbackFailed, code))
                val tlErr = TLRPC.TL_error().apply {
                    this.code = 400
                    text = code
                }
                delegate.run(null, tlErr)
                return@resolveAltChannel
            }
            val altReq = TLRPC.TL_messages_getBotCallbackAnswer()
            altReq.flags = req.flags
            altReq.game = req.game
            altReq.peer = MessagesController.getInstance(targetAcc).getInputPeer(dialogId)
            altReq.msg_id = req.msg_id
            altReq.data = req.data
            altReq.password = req.password
            ConnectionsManager.getInstance(targetAcc).sendRequest(
                altReq,
                delegate,
                ConnectionsManager.RequestFlagFailOnServerErrors
            )
        }
        return true
    }

    @JvmStatic
    fun getReactionRelayAccount(viewerAccount: Int, msg: MessageObject?): Int {
        if (msg == null) return -1
        val dialogId = msg.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return -1
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(viewerAccount).getChat(chatId) ?: return -1
        val topicRootId = (msg.messageOwner?.reply_to?.reply_to_top_id ?: 0).toLong()
        return resolveTargetAccount(viewerAccount, mainChat, topicRootId)
    }

    @JvmStatic
    fun getReactionRelayPeer(viewerAccount: Int, msg: MessageObject?): TLRPC.Peer? {
        val targetAcc = getReactionRelayAccount(viewerAccount, msg)
        if (targetAcc < 0 || msg == null) return null
        val peer = if (supportsNativeSendAs(targetAcc, -msg.dialogId)) {
            MessagesController.getInstance(targetAcc).getSendAsSelectedPeer(msg.dialogId)
        } else {
            TLRPC.TL_peerUser().apply { user_id = UserConfig.getInstance(targetAcc).clientUserId }
        }
        val mainMc = MessagesController.getInstance(viewerAccount)
        when (peer) {
            is TLRPC.TL_peerUser -> {
                if (mainMc.getUser(peer.user_id) == null) {
                    val u = UserConfig.getInstance(targetAcc).currentUser
                        ?: MessagesController.getInstance(targetAcc).getUser(peer.user_id)
                    if (u != null) mainMc.putUser(u, true)
                }
            }
            is TLRPC.TL_peerChannel -> {
                if (mainMc.getChat(peer.channel_id) == null) {
                    MessagesController.getInstance(targetAcc).getChat(peer.channel_id)?.let { mainMc.putChat(it, true) }
                }
            }
            is TLRPC.TL_peerChat -> {
                if (mainMc.getChat(peer.chat_id) == null) {
                    MessagesController.getInstance(targetAcc).getChat(peer.chat_id)?.let { mainMc.putChat(it, true) }
                }
            }
        }
        return peer
    }

    private fun reactionsEqual(a: TLRPC.Reaction?, b: TLRPC.Reaction?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a is TLRPC.TL_reactionEmoji && b is TLRPC.TL_reactionEmoji) return a.emoticon == b.emoticon
        if (a is TLRPC.TL_reactionCustomEmoji && b is TLRPC.TL_reactionCustomEmoji) return a.document_id == b.document_id
        return false
    }

    @JvmStatic
    fun applyAltReactions(viewerAccount: Int, msg: MessageObject?) {
        if (msg == null || msg.messageOwner == null) return
        val chosenList = altReactions[Pair(msg.dialogId, msg.id)] ?: return
        val dialogId = msg.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return
        val chat = MessagesController.getInstance(viewerAccount).getChat(-dialogId) ?: return
        val topicRootId = (msg.messageOwner?.reply_to?.reply_to_top_id ?: 0).toLong()
        if (resolveTargetAccount(viewerAccount, chat, topicRootId) < 0) return

        var reactions = msg.messageOwner.reactions
        if (reactions == null) {
            if (chosenList.isEmpty()) return
            reactions = TLRPC.TL_messageReactions()
            msg.messageOwner.reactions = reactions
            msg.messageOwner.flags = msg.messageOwner.flags or 1048576
        }

        for (rc in reactions.results) {
            if (rc == null) continue
            val idx = chosenList.indexOfFirst { reactionsEqual(it, rc.reaction) }
            if (idx >= 0) {
                rc.chosen = true
                rc.chosen_order = idx
                rc.flags = rc.flags or 1
                if (rc.count <= 0) rc.count = 1
            } else {
                rc.chosen = false
                rc.flags = rc.flags and 1.inv()
            }
        }
        for (i in chosenList.indices) {
            val r = chosenList[i]
            val exists = reactions.results.any { it != null && reactionsEqual(it.reaction, r) }
            if (!exists) {
                val rc = TLRPC.TL_reactionCount()
                rc.reaction = r
                rc.count = 1
                rc.chosen = true
                rc.chosen_order = i
                rc.flags = 1
                reactions.results.add(rc)
            }
        }
    }

    @JvmStatic
    fun shouldSuppressTyping(viewerAccount: Int, dialogId: Long, topicRootId: Long): Boolean {
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chat = MessagesController.getInstance(viewerAccount).getChat(-dialogId) ?: return false
        return shouldBypassJoinToSend(viewerAccount, chat, topicRootId)
    }

    // ==================== Inbound, Rendering & Read Receipts ====================

    private fun resolveRelayedSenderAccount(viewerAccount: Int, msg: MessageObject?): Int {
        if (msg == null || msg.messageOwner == null) return -1
        val cfg = getConfig()
        if (!cfg.enabled) return -1
        val viewerUid = UserConfig.getInstance(viewerAccount).clientUserId
        val dialogId = msg.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return -1
        val chat = MessagesController.getInstance(viewerAccount).getChat(-dialogId) ?: return -1
        if (!isSupportedChannel(viewerAccount, chat)) return -1

        val trackedUid = relayedMsgSenders[Pair(dialogId, msg.id)]
        if (trackedUid != null && trackedUid != viewerUid) {
            val acc = findAccountNumByUserId(trackedUid)
            if (acc >= 0 && isAccountEligible(acc, cfg)) return acc
        }

        val fromId = msg.fromChatId
        if (fromId > 0L && fromId != viewerUid) {
            val acc = findAccountNumByUserId(fromId)
            if (acc >= 0 && isAccountEligible(acc, cfg)) {
                relayedMsgSenders[Pair(dialogId, msg.id)] = fromId
                return acc
            }
        }
        return -1
    }

    @JvmStatic
    fun isRelayedMessage(viewerAccount: Int, msg: MessageObject?): Boolean {
        return resolveRelayedSenderAccount(viewerAccount, msg) >= 0
    }

    @JvmStatic
    fun shouldRightAlign(viewerAccount: Int, msg: MessageObject?): Boolean {
        return getConfig().rightAlignRelayed && isRelayedMessage(viewerAccount, msg)
    }

    @JvmStatic
    fun shouldShowAltName(viewerAccount: Int, msg: MessageObject?): Boolean {
        val cfg = getConfig()
        return cfg.rightAlignRelayed && cfg.showAltNameInBubble && isRelayedMessage(viewerAccount, msg)
    }

    /**
     * Reflects actual sender account's outbox read status on relayed messages so ✓✓ ticks stay accurate.
     * Returns null if this is not a relayed message (caller falls back to default messageOwner.unread).
     */
    @JvmStatic
    fun isRelayedMessageUnread(viewerAccount: Int, msg: MessageObject?): Boolean? {
        if (msg == null || msg.messageOwner == null) return null
        val senderAcc = resolveRelayedSenderAccount(viewerAccount, msg)
        if (senderAcc < 0) return null
        val dialogId = msg.dialogId
        val outboxMax = MessagesController.getInstance(senderAcc).dialogs_read_outbox_max.get(dialogId)
        if (outboxMax != null && outboxMax > 0) {
            return msg.id > outboxMax
        }
        return null
    }

    /**
     * Called when an account receives TL_updateReadChannelOutbox / TL_updateReadHistoryOutbox
     * so other accounts viewing the same chat immediately refresh ✓✓ ticks on relayed messages.
     */
    @JvmStatic
    fun notifyAltOutboxRead(senderAccount: Int, dialogId: Long, maxId: Int) {
        val cfg = getConfig()
        if (!cfg.enabled || !DialogObject.isChatDialog(dialogId)) return
        val senderUid = UserConfig.getInstance(senderAccount).clientUserId
        if (senderUid == 0L || cfg.excludedUserIds.contains(senderUid)) return
        AndroidUtilities.runOnUIThread {
            val outbox = org.telegram.messenger.support.LongSparseIntArray(1)
            outbox.put(dialogId, maxId)
            for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                if (acc == senderAccount || !UserConfig.getInstance(acc).isClientActivated) continue
                NotificationCenter.getInstance(acc).postNotificationName(
                    NotificationCenter.messagesRead,
                    null,
                    outbox
                )
            }
        }
    }

    /**
     * Returns the account that should query TL_messages_getMessageReadParticipants ("Seen by"):
     * the actual sender account for relayed messages, or viewerAccount otherwise.
     */
    @JvmStatic
    fun getReadParticipantsAccount(viewerAccount: Int, msg: MessageObject?): Int {
        val senderAcc = resolveRelayedSenderAccount(viewerAccount, msg)
        return if (senderAcc >= 0) senderAcc else viewerAccount
    }

    // ==================== Multi-Account Replies Aggregation ====================

    @JvmStatic
    fun isAggregatedReplyMessage(msg: MessageObject?): Boolean {
        return msg != null && msg.id <= AGGREGATED_REPLY_ID_BASE
    }

    @JvmStatic
    fun getAggregatedReplies(targetAccount: Int): List<MessageObject> {
        val cfg = getConfig()
        if (!cfg.enabled || !cfg.aggregateReplies) {
            return emptyList()
        }
        synchronized(aggregatedRepliesLock) {
            val map = aggregatedRepliesByAccount[targetAccount] ?: return emptyList()
            return ArrayList(map.values)
        }
    }

    @JvmStatic
    fun onRepliesChatOpened(targetAccount: Int) {
        syncAggregatedReplies(targetAccount, force = false)
    }

    @JvmStatic
    fun clearAggregatedRepliesForAllAccounts() {
        synchronized(aggregatedRepliesLock) {
            aggregatedRepliesByAccount.clear()
        }
        lastRepliesFetchMs.clear()
        AndroidUtilities.runOnUIThread {
            NotificationCenter.getGlobalInstance().postNotificationName(
                NotificationCenter.pstrikezAggregatedRepliesUpdated
            )
        }
    }

    @JvmStatic
    fun syncAggregatedRepliesForAllAccounts() {
        for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (UserConfig.getInstance(acc).isClientActivated) {
                syncAggregatedReplies(acc, force = true)
            }
        }
    }

    private fun isChatJoined(chat: TLRPC.Chat?): Boolean {
        return chat != null && !chat.left && !chat.kicked
    }

    private fun resolveTargetDiscussionChannelId(
        targetAccount: Int,
        altAccount: Int,
        savedChannelId: Long,
        requestedFullOut: BooleanArray
    ): Long {
        if (savedChannelId <= 0L) return 0L
        val targetMc = MessagesController.getInstance(targetAccount)
        val altMc = MessagesController.getInstance(altAccount)

        val curChan = targetMc.getChat(savedChannelId)
        if (curChan != null) {
            if (isChatJoined(curChan)) {
                return savedChannelId
            }
            val curFull = targetMc.getChatFull(savedChannelId)
            if (curFull != null && curFull.linked_chat_id != 0L) {
                if (isChatJoined(targetMc.getChat(curFull.linked_chat_id))) {
                    return savedChannelId
                }
            }
        }

        val altChan = altMc.getChat(savedChannelId)
        val altFull = altMc.getChatFull(savedChannelId)
        if (altFull != null && altFull.linked_chat_id != 0L) {
            val curLinked = targetMc.getChat(altFull.linked_chat_id)
            if (isChatJoined(curLinked)) {
                if (curChan != null) {
                    return savedChannelId
                }
                val curLinkedFull = targetMc.getChatFull(altFull.linked_chat_id)
                if (curLinkedFull != null && curLinkedFull.linked_chat_id == savedChannelId) {
                    return savedChannelId
                }
                targetMc.loadFullChat(altFull.linked_chat_id, 0, true)
                requestedFullOut[0] = true
                return 0L
            }
        } else if (altFull == null && altChan != null) {
            altMc.loadFullChat(savedChannelId, 0, true)
            requestedFullOut[0] = true
        }

        val origin = origins[savedChannelId]
        if (origin != null && origin.origChannelId != 0L) {
            val origChan = targetMc.getChat(origin.origChannelId)
            if (isChatJoined(origChan)) {
                if (curChan != null) {
                    return savedChannelId
                }
                val origFull = targetMc.getChatFull(origin.origChannelId)
                if (origFull != null && origFull.linked_chat_id == savedChannelId) {
                    return savedChannelId
                }
                targetMc.loadFullChat(origin.origChannelId, 0, true)
                requestedFullOut[0] = true
                return 0L
            }
        }

        val allDialogs = ArrayList(targetMc.allDialogs)
        for (dialog in allDialogs) {
            if (!DialogObject.isChatDialog(dialog.id)) continue
            val ch = targetMc.getChat(-dialog.id) ?: continue
            if (ChatObject.isChannelAndNotMegaGroup(ch) && isChatJoined(ch)) {
                val full = targetMc.getChatFull(ch.id)
                if (full != null && full.linked_chat_id == savedChannelId) {
                    return savedChannelId
                }
            }
        }
        return 0L
    }

    private fun extractSenderName(altAccount: Int, fwd: TLRPC.MessageFwdHeader): String {
        val altMc = MessagesController.getInstance(altAccount)
        if (fwd.from_id != null) {
            val did = DialogObject.getPeerDialogId(fwd.from_id)
            if (did > 0) {
                val u = altMc.getUser(did)
                if (u != null) {
                    val name = UserObject.getUserName(u)
                    if (!name.isNullOrBlank()) return name
                }
            } else if (did < 0) {
                val c = altMc.getChat(-did)
                if (c != null && !c.title.isNullOrBlank()) return c.title
            }
        }
        if (!fwd.from_name.isNullOrBlank()) return fwd.from_name
        if (!fwd.saved_from_name.isNullOrBlank()) return fwd.saved_from_name
        return ""
    }

    private fun injectAggregatedReply(
        targetAccount: Int,
        altAccount: Int,
        savedChannelId: Long,
        savedMsgId: Int,
        date: Int,
        senderName: String,
        text: String?,
        entities: ArrayList<TLRPC.MessageEntity>?
    ): Boolean {
        if (savedChannelId <= 0L || savedMsgId <= 0) return false
        val dedupKey = Pair(savedChannelId, savedMsgId)
        synchronized(aggregatedRepliesLock) {
            val map = aggregatedRepliesByAccount.getOrPut(targetAccount) { LinkedHashMap() }
            if (map.containsKey(dedupKey)) return false

            val altUser = UserConfig.getInstance(altAccount).currentUser
            val altName = if (altUser != null) UserObject.getUserName(altUser) else "Account ${altAccount + 1}"
            val displayFrom = if (senderName.isBlank()) "[$altName]" else "$senderName [$altName]"
            val body = if (text.isNullOrEmpty()) "[Media]" else text

            val msg = TLRPC.TL_message()
            msg.id = nextAggregatedReplyId.decrementAndGet()
            msg.dialog_id = UserObject.REPLY_BOT
            msg.peer_id = TLRPC.TL_peerUser().apply { user_id = UserObject.REPLY_BOT }
            msg.from_id = TLRPC.TL_peerUser().apply { user_id = UserObject.REPLY_BOT }
            msg.date = date
            msg.message = body
            msg.flags = TLRPC.MESSAGE_FLAG_FWD or TLRPC.MESSAGE_FLAG_HAS_FROM_ID
            if (!entities.isNullOrEmpty()) {
                msg.entities = ArrayList(entities)
                msg.flags = msg.flags or TLRPC.MESSAGE_FLAG_HAS_ENTITIES
            }

            val fwd = TLRPC.TL_messageFwdHeader()
            fwd.from_name = displayFrom
            fwd.date = date
            fwd.saved_from_peer = TLRPC.TL_peerChannel().apply { channel_id = savedChannelId }
            fwd.saved_from_msg_id = savedMsgId
            fwd.saved_from_name = displayFrom
            fwd.saved_date = date
            // FLAG_5 (32) = from_name, FLAG_4 (16) = saved_from_peer + saved_from_msg_id,
            // FLAG_9 (512) = saved_from_name, FLAG_10 (1024) = saved_date
            fwd.flags = 32 or 16 or 512 or 1024
            msg.fwd_from = fwd

            val messageObject = MessageObject(targetAccount, msg, false, true)
            map[dedupKey] = messageObject
            return true
        }
    }

    @JvmStatic
    fun syncAggregatedReplies(targetAccount: Int, force: Boolean) {
        val cfg = getConfig()
        if (!cfg.enabled || !cfg.aggregateReplies) return
        if (!UserConfig.getInstance(targetAccount).isClientActivated) return

        val nowMs = System.currentTimeMillis()
        for (altAccount in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (altAccount == targetAccount || !UserConfig.getInstance(altAccount).isClientActivated) continue
            val pairKey = Pair(targetAccount, altAccount)
            if (!force) {
                val last = lastRepliesFetchMs[pairKey] ?: 0L
                if (nowMs - last < REPLIES_FETCH_COOLDOWN_MS) continue
            }
            lastRepliesFetchMs[pairKey] = nowMs

            val altMc = MessagesController.getInstance(altAccount)
            val inputPeer = altMc.getInputPeer(UserObject.REPLY_BOT)
            if (inputPeer == null || inputPeer is TLRPC.TL_inputPeerEmpty) continue

            val req = TLRPC.TL_messages_getHistory()
            req.peer = inputPeer
            req.limit = REPLIES_FETCH_LIMIT
            req.offset_id = 0
            req.offset_date = 0
            req.add_offset = 0
            req.max_id = 0
            req.min_id = 0
            req.hash = 0

            ConnectionsManager.getInstance(altAccount).sendRequest(req) { response, _ ->
                if (response !is TLRPC.messages_Messages) return@sendRequest
                AndroidUtilities.runOnUIThread {
                    val latestCfg = getConfig()
                    if (!latestCfg.enabled || !latestCfg.aggregateReplies) return@runOnUIThread
                    if (!UserConfig.getInstance(targetAccount).isClientActivated) return@runOnUIThread

                    altMc.putUsers(response.users, false)
                    altMc.putChats(response.chats, false)

                    val requestedFull = booleanArrayOf(false)
                    var anyInjected = false
                    val list = response.messages
                    for (i in list.size - 1 downTo 0) {
                        val raw = list[i]
                        if (raw !is TLRPC.TL_message) continue
                        val fwd = raw.fwd_from ?: continue
                        val savedPeer = fwd.saved_from_peer ?: continue
                        if (savedPeer !is TLRPC.TL_peerChannel || fwd.saved_from_msg_id <= 0) continue
                        val resolvedChanId = resolveTargetDiscussionChannelId(
                            targetAccount,
                            altAccount,
                            savedPeer.channel_id,
                            requestedFull
                        )
                        if (resolvedChanId <= 0L) continue
                        val senderName = extractSenderName(altAccount, fwd)
                        if (injectAggregatedReply(
                                targetAccount = targetAccount,
                                altAccount = altAccount,
                                savedChannelId = resolvedChanId,
                                savedMsgId = fwd.saved_from_msg_id,
                                date = raw.date,
                                senderName = senderName,
                                text = raw.message,
                                entities = raw.entities
                            )
                        ) {
                            anyInjected = true
                        }
                    }

                    if (anyInjected) {
                        NotificationCenter.getGlobalInstance().postNotificationName(
                            NotificationCenter.pstrikezAggregatedRepliesUpdated
                        )
                    }
                    if (requestedFull[0]) {
                        AndroidUtilities.runOnUIThread({
                            syncAggregatedReplies(targetAccount, force = true)
                        }, 1500L)
                    }
                }
            }
        }
    }

    @JvmStatic
    fun onRepliesMessagesReceived(altAccount: Int, messages: ArrayList<MessageObject>?) {
        if (messages.isNullOrEmpty()) return
        val cfg = getConfig()
        if (!cfg.enabled || !cfg.aggregateReplies) return

        var anyInjected = false
        for (targetAccount in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            if (targetAccount == altAccount || !UserConfig.getInstance(targetAccount).isClientActivated) continue
            val requestedFull = booleanArrayOf(false)
            for (msgObj in messages) {
                if (isAggregatedReplyMessage(msgObj)) continue
                val raw = msgObj.messageOwner ?: continue
                val fwd = raw.fwd_from ?: continue
                val savedPeer = fwd.saved_from_peer ?: continue
                if (savedPeer !is TLRPC.TL_peerChannel || fwd.saved_from_msg_id <= 0) continue
                val resolvedChanId = resolveTargetDiscussionChannelId(
                    targetAccount,
                    altAccount,
                    savedPeer.channel_id,
                    requestedFull
                )
                if (resolvedChanId <= 0L) continue
                val senderName = extractSenderName(altAccount, fwd)
                if (injectAggregatedReply(
                        targetAccount = targetAccount,
                        altAccount = altAccount,
                        savedChannelId = resolvedChanId,
                        savedMsgId = fwd.saved_from_msg_id,
                        date = raw.date,
                        senderName = senderName,
                        text = raw.message,
                        entities = raw.entities
                    )
                ) {
                    anyInjected = true
                }
            }
            if (requestedFull[0]) {
                val accCopy = targetAccount
                AndroidUtilities.runOnUIThread({
                    syncAggregatedReplies(accCopy, force = true)
                }, 1500L)
            }
        }
        if (anyInjected) {
            AndroidUtilities.runOnUIThread {
                NotificationCenter.getGlobalInstance().postNotificationName(
                    NotificationCenter.pstrikezAggregatedRepliesUpdated
                )
            }
        }
    }
}
