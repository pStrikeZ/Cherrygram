package uz.unnarsx.cherrygram.chats.commentrelay

import android.widget.Toast
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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
        val isAlt: Boolean,
        val premiumRequired: Boolean
    )

    data class MergedSendAsResult(
        val sendAsPeers: TLRPC.TL_channels_sendAsPeers,
        val altPeerIds: Set<Long>,
        val entries: List<MergedSendAsEntry>
    )

    @Volatile
    private var cachedConfig: CommentRelayConfig? = null
    private val configLock = Any()

    private val logLock = Any()
    private val memLogs = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val knownDiscChats = ConcurrentHashMap.newKeySet<Long>()
    private val origins = ConcurrentHashMap<Long, OriginInfo>()
    private val relayedMsgs = ConcurrentHashMap.newKeySet<Pair<Long, Int>>()
    private val inflightResolve = ConcurrentHashMap<Long, MutableList<(Boolean, String?) -> Unit>>()
    private val altSendAsCache = ConcurrentHashMap<Long, TLRPC.TL_channels_sendAsPeers>()
    private val altSendAsLoading = ConcurrentHashMap.newKeySet<Long>()
    private val altReactions = ConcurrentHashMap<Pair<Long, Int>, List<TLRPC.Reaction>>()

    private fun fetchAltSendAs(altAccount: Int, chatId: Long) {
        if (!altSendAsLoading.add(chatId)) return
        val altMc = MessagesController.getInstance(altAccount)
        val altChat = altMc.getChat(chatId)
        if (!isAltChatValid(altChat)) {
            altSendAsLoading.remove(chatId)
            return
        }
        val cm = ConnectionsManager.getInstance(altAccount)
        cm.setAppPaused(false, false)
        val req = TLRPC.TL_channels_getSendAs()
        req.peer = altMc.getInputPeer(-chatId)
        cm.sendRequest(req) { response, _ ->
            altSendAsLoading.remove(chatId)
            if (response is TLRPC.TL_channels_sendAsPeers) {
                altSendAsCache[chatId] = response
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
        val updated = synchronized(configLock) {
            val next = transform(getConfig())
            cachedConfig = next
            CommentRelayConfig.save(next)
            next
        }
        AndroidUtilities.runOnUIThread {
            NotificationCenter.getGlobalInstance().postNotificationName(
                NotificationCenter.pstrikezCommentRelayUpdated,
                updated
            )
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
    fun isActive(): Boolean {
        val cfg = getConfig()
        return cfg.enabled && cfg.mainUserId != 0L && cfg.altUserId != 0L && cfg.mainUserId != cfg.altUserId
    }

    @JvmStatic
    fun isMainAccount(accountNum: Int): Boolean {
        val cfg = getConfig()
        if (!cfg.enabled || cfg.mainUserId == 0L || cfg.altUserId == 0L || cfg.mainUserId == cfg.altUserId) {
            return false
        }
        return UserConfig.getInstance(accountNum).clientUserId == cfg.mainUserId
    }

    /**
     * Real server-side premium check on the alt account (never uses hookable isPremium()).
     */
    @JvmStatic
    fun hasRealPremium(accountNum: Int): Boolean {
        if (accountNum < 0 || accountNum >= UserConfig.MAX_ACCOUNT_COUNT) return false
        val user = UserConfig.getInstance(accountNum).currentUser ?: return false
        return user.premium
    }

    private fun publicUsername(chat: TLRPC.Chat?): String {
        if (chat == null) return ""
        if (!chat.username.isNullOrEmpty()) return chat.username
        val usernames = chat.usernames
        if (usernames != null) {
            for (u in usernames) {
                if (u != null && u.active && !u.username.isNullOrEmpty()) {
                    return u.username
                }
            }
        }
        return ""
    }

    private fun mainCanSend(chat: TLRPC.Chat): Boolean {
        if (ChatObject.isInChat(chat)) {
            return ChatObject.canWriteToChat(chat)
        }
        return !chat.join_to_send && ChatObject.canWriteToChat(chat)
    }

    @JvmStatic
    fun isCommentDiscussion(accountNum: Int, chat: TLRPC.Chat?, topicRootId: Long): Boolean {
        if (chat == null || !ChatObject.isMegagroup(chat)) return false
        val cfg = getConfig()
        val id = chat.id
        if (cfg.excludeGroups.contains(id)) return false
        if (cfg.groups.contains(id)) return true
        if (knownDiscChats.contains(id)) return true

        val mc = MessagesController.getInstance(accountNum)
        val chatFull = mc.getChatFull(id)
        val isLinked = chat.has_link || (chatFull != null && chatFull.linked_chat_id != 0L)
        if (isLinked) {
            knownDiscChats.add(id)
            return true
        }
        if (topicRootId > 0L) {
            // Check if topicRootId represents a comment thread (linked channel post)
            knownDiscChats.add(id)
            return true
        }
        return false
    }

    @JvmStatic
    fun recordDiscussionOrigin(accountNum: Int, mainChat: TLRPC.Chat?, threadMessage: MessageObject?) {
        if (mainChat == null || !ChatObject.isMegagroup(mainChat)) return
        val mc = MessagesController.getInstance(accountNum)
        val chatFull = mc.getChatFull(mainChat.id)
        var origChannelId = chatFull?.linked_chat_id ?: 0L
        var origMsgId = 0
        var origUsername = ""
        val discUsername = publicUsername(mainChat)

        if (origChannelId != 0L) {
            val linked = mc.getChat(origChannelId)
            origUsername = publicUsername(linked)
        }
        val fwd = threadMessage?.messageOwner?.fwd_from
        if (fwd != null) {
            if (fwd.saved_from_peer is TLRPC.TL_peerChannel) {
                val chId = fwd.saved_from_peer.channel_id
                if (origChannelId == 0L) origChannelId = chId
                if (origUsername.isEmpty()) {
                    origUsername = publicUsername(mc.getChat(chId))
                }
                knownDiscChats.add(mainChat.id)
            }
            if (fwd.saved_from_msg_id > 0) {
                origMsgId = fwd.saved_from_msg_id
            }
        }
        if (origChannelId != 0L || discUsername.isNotEmpty() || origUsername.isNotEmpty()) {
            val prev = origins[mainChat.id]
            origins[mainChat.id] = OriginInfo(
                origChannelId = if (origChannelId != 0L) origChannelId else (prev?.origChannelId ?: 0L),
                origMsgId = if (origMsgId > 0) origMsgId else (prev?.origMsgId ?: 0),
                discUsername = discUsername.ifEmpty { prev?.discUsername ?: "" },
                origUsername = origUsername.ifEmpty { prev?.origUsername ?: "" }
            )
        }
    }

    private fun extractOrigin(accountNum: Int, mainChat: TLRPC.Chat, topicRootId: Long): OriginInfo {
        recordDiscussionOrigin(accountNum, mainChat, null)
        val cached = origins[mainChat.id]
        val discUsername = publicUsername(mainChat).ifEmpty { cached?.discUsername ?: "" }
        val mc = MessagesController.getInstance(accountNum)
        val linkedId = mc.getChatFull(mainChat.id)?.linked_chat_id ?: 0L
        val origChannelId = if (linkedId != 0L) linkedId else (cached?.origChannelId ?: 0L)
        val origUsername = (if (origChannelId != 0L) publicUsername(mc.getChat(origChannelId)) else "")
            .ifEmpty { cached?.origUsername ?: "" }
        val origMsgId = cached?.origMsgId ?: if (topicRootId > 0) topicRootId.toInt() else 0
        return OriginInfo(origChannelId, origMsgId, discUsername, origUsername)
    }

    @JvmStatic
    fun isTargetChannel(accountNum: Int, chat: TLRPC.Chat?, topicRootId: Long): Boolean {
        if (chat == null || !ChatObject.isMegagroup(chat)) return false
        val cfg = getConfig()
        if (!cfg.enabled || cfg.mainUserId == 0L || cfg.altUserId == 0L || cfg.mainUserId == cfg.altUserId) {
            return false
        }
        if (UserConfig.getInstance(accountNum).clientUserId != cfg.mainUserId) {
            return false
        }
        if (!isCommentDiscussion(accountNum, chat, topicRootId)) {
            return false
        }
        if (!mainCanSend(chat)) {
            return true
        }
        val modeOverride = cfg.chatMode[chat.id]
        if (modeOverride != null) {
            return modeOverride
        }
        if (cfg.skipAdminGroups) {
            if (isAdminOrCreator(chat)) return false
            val mc = MessagesController.getInstance(accountNum)
            val linkedId = mc.getChatFull(chat.id)?.linked_chat_id ?: 0L
            if (linkedId != 0L && isAdminOrCreator(mc.getChat(linkedId))) {
                return false
            }
            val origId = origins[chat.id]?.origChannelId ?: 0L
            if (origId != 0L && isAdminOrCreator(mc.getChat(origId))) {
                return false
            }
        }
        if (cfg.groups.contains(chat.id)) {
            return true
        }
        return cfg.autoComments && !cfg.onlyJoinToSend
    }

    private fun isAdminOrCreator(chat: TLRPC.Chat?): Boolean {
        if (chat == null) return false
        return chat.creator || chat.admin_rights != null
    }

    @JvmStatic
    fun shouldBypassJoinToSend(accountNum: Int, chat: TLRPC.Chat?, topicRootId: Long): Boolean {
        return isTargetChannel(accountNum, chat, topicRootId)
    }

    private fun isAltChatValid(chat: TLRPC.Chat?): Boolean {
        if (chat == null) return false
        if (chat is TLRPC.TL_channelForbidden) return false
        return chat.access_hash != 0L
    }

    @JvmStatic
    fun resolveAltChannelForUi(
        mainAccount: Int,
        mainChat: TLRPC.Chat?,
        topicRootId: Long,
        onResolved: Runnable?
    ): TLRPC.Chat? {
        if (mainChat == null || !isMainAccount(mainAccount)) return null
        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        if (altAccount < 0) return null
        if (!isCommentDiscussion(mainAccount, mainChat, topicRootId)) return null

        val altChat = MessagesController.getInstance(altAccount).getChat(mainChat.id)
        if (isAltChatValid(altChat)) {
            return altChat
        }
        if (onResolved != null) {
            val origin = extractOrigin(mainAccount, mainChat, topicRootId)
            val altHasOrig = origin.origChannelId != 0L && isAltChatValid(
                MessagesController.getInstance(altAccount).getChat(origin.origChannelId)
            )
            if (origin.discUsername.isNotEmpty() || origin.origUsername.isNotEmpty() || altHasOrig) {
                resolveAltChannel(altAccount, mainChat.id, origin) { ok, _ ->
                    if (ok) {
                        AndroidUtilities.runOnUIThread(onResolved)
                    }
                }
            }
        }
        return null
    }

    @JvmStatic
    fun altNeedsJoinGroup(
        mainAccount: Int,
        mainChat: TLRPC.Chat?,
        topicRootId: Long,
        onStateChanged: Runnable?
    ): Boolean {
        return altNeedsJoinGroup(mainAccount, mainChat, topicRootId, true, onStateChanged)
    }

    @JvmStatic
    fun altNeedsJoinGroup(
        mainAccount: Int,
        mainChat: TLRPC.Chat?,
        topicRootId: Long,
        isThreadChat: Boolean,
        onStateChanged: Runnable?
    ): Boolean {
        if (mainChat == null) return false
        val mainNeedsJoin = ChatObject.isNotInChat(mainChat) && (!isThreadChat || mainChat.join_to_send)
        if (!mainNeedsJoin && mainCanSend(mainChat)) {
            return false
        }
        if (!shouldBypassJoinToSend(mainAccount, mainChat, topicRootId)) {
            return false
        }
        val altChat = resolveAltChannelForUi(mainAccount, mainChat, topicRootId, onStateChanged)
        if (altChat == null || altChat.min) {
            return true
        }
        val requiresJoin = !isThreadChat || mainChat.join_to_send || mainChat.join_request || altChat.join_to_send || !ChatObject.canWriteToChat(altChat)
        return !ChatObject.isInChat(altChat) && requiresJoin
    }

    @JvmStatic
    fun joinAltChannel(
        mainAccount: Int,
        mainChat: TLRPC.Chat?,
        topicRootId: Long,
        onDone: Runnable?,
        onError: ((String) -> Unit)?
    ) {
        if (mainChat == null) return
        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        if (altAccount < 0) {
            val msg = "Alt account not logged in"
            appendLog("joinAltChannel failed: alt account missing")
            onError?.invoke(msg)
            return
        }

        fun doJoin(altChat: TLRPC.Chat) {
            if (ChatObject.isInChat(altChat)) {
                AndroidUtilities.runOnUIThread {
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.pstrikezCommentRelayUpdated)
                    onDone?.run()
                }
                return
            }
            val req = TLRPC.TL_channels_joinChannel()
            req.channel = MessagesController.getInstance(altAccount).getInputChannel(altChat.id)
            appendLog("joinAltChannel: requesting join for chat=${altChat.id}")
            ConnectionsManager.getInstance(altAccount).sendRequest(req) { response, error ->
                AndroidUtilities.runOnUIThread {
                    if (error != null) {
                        appendLog("joinAltChannel error=${error.text}")
                        if ("INVITE_REQUEST_SENT" == error.text) {
                            onError?.invoke("INVITE_REQUEST_SENT")
                        } else {
                            onError?.invoke(formatError(error.text))
                        }
                        return@runOnUIThread
                    }
                    if (response is TLRPC.Updates) {
                        MessagesController.getInstance(altAccount).processUpdates(response, false)
                    }
                    val updated = MessagesController.getInstance(altAccount).getChat(altChat.id)
                    if (updated != null) {
                        updated.left = false
                    }
                    appendLog("joinAltChannel success chat=${altChat.id}")
                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.pstrikezCommentRelayUpdated)
                    onDone?.run()
                }
            }
        }

        val existing = MessagesController.getInstance(altAccount).getChat(mainChat.id)
        if (isAltChatValid(existing)) {
            doJoin(existing!!)
            return
        }
        val origin = extractOrigin(mainAccount, mainChat, topicRootId)
        resolveAltChannel(altAccount, mainChat.id, origin) { ok, err ->
            if (!ok) {
                onError?.invoke(formatError(err ?: "RESOLVE_FAILED"))
                return@resolveAltChannel
            }
            val resolved = MessagesController.getInstance(altAccount).getChat(mainChat.id)
            if (!isAltChatValid(resolved)) {
                onError?.invoke(formatError("CHANNEL_PRIVATE"))
                return@resolveAltChannel
            }
            doJoin(resolved!!)
        }
    }

    @JvmStatic
    fun resolveAltChannel(
        altAccount: Int,
        discChatId: Long,
        origin: OriginInfo,
        callback: (Boolean, String?) -> Unit
    ) {
        val altMc = MessagesController.getInstance(altAccount)
        val cached = altMc.getChat(discChatId)
        if (isAltChatValid(cached)) {
            callback(true, null)
            return
        }

        val callbacks = inflightResolve.computeIfAbsent(discChatId) { ArrayList() }
        synchronized(callbacks) {
            val alreadyRunning = callbacks.isNotEmpty()
            callbacks.add(callback)
            if (alreadyRunning) return
        }

        fun finish(ok: Boolean, err: String?) {
            val list = inflightResolve.remove(discChatId) ?: return
            val snapshot = synchronized(list) { ArrayList(list) }
            AndroidUtilities.runOnUIThread {
                for (cb in snapshot) {
                    cb(ok, err)
                }
            }
        }

        val cm = ConnectionsManager.getInstance(altAccount)
        cm.setAppPaused(false, false)

        fun resolveViaNetwork() {
            fun tryViaOrigChannel(origChat: TLRPC.Chat) {
                if (origin.origMsgId <= 0) {
                    val fullReq = TLRPC.TL_channels_getFullChannel()
                    fullReq.channel = altMc.getInputChannel(origChat.id)
                    cm.sendRequest(fullReq) { resp, err ->
                        if (resp is TLRPC.TL_messages_chatFull) {
                            altMc.putChats(resp.chats, false)
                            altMc.putUsers(resp.users, false)
                            if (isAltChatValid(altMc.getChat(discChatId))) {
                                appendLog("resolveAltChannel ok via getFullChannel chat=$discChatId")
                                finish(true, null)
                                return@sendRequest
                            }
                        }
                        appendLog("resolveAltChannel fail via getFullChannel err=${err?.text}")
                        finish(false, err?.text ?: "CHANNEL_PRIVATE")
                    }
                    return
                }
                val req = TLRPC.TL_messages_getDiscussionMessage()
                req.peer = altMc.getInputPeer(-origChat.id)
                req.msg_id = origin.origMsgId
                cm.sendRequest(req) { resp, err ->
                    if (resp is TLRPC.TL_messages_discussionMessage) {
                        altMc.putChats(resp.chats, false)
                        altMc.putUsers(resp.users, false)
                        if (isAltChatValid(altMc.getChat(discChatId))) {
                            appendLog("resolveAltChannel ok via getDiscussionMessage chat=$discChatId")
                            finish(true, null)
                            return@sendRequest
                        }
                    }
                    appendLog("resolveAltChannel fail via getDiscussionMessage err=${err?.text}")
                    finish(false, err?.text ?: "MSG_ID_INVALID")
                }
            }

            fun tryViaOrigUsername() {
                if (origin.origChannelId != 0L) {
                    val cachedOrig = altMc.getChat(origin.origChannelId)
                    if (isAltChatValid(cachedOrig)) {
                        tryViaOrigChannel(cachedOrig!!)
                        return
                    }
                }
                if (origin.origUsername.isEmpty()) {
                    appendLog("resolveAltChannel fail: no public username for chat=$discChatId")
                    finish(false, "CHANNEL_PRIVATE")
                    return
                }
                val req = TLRPC.TL_contacts_resolveUsername()
                req.username = origin.origUsername
                cm.sendRequest(req) { resp, err ->
                    if (resp is TLRPC.TL_contacts_resolvedPeer) {
                        altMc.putChats(resp.chats, false)
                        altMc.putUsers(resp.users, false)
                        val resolvedOrig = resp.chats.firstOrNull { it != null && (origin.origChannelId == 0L || it.id == origin.origChannelId) }
                        if (resolvedOrig != null && isAltChatValid(resolvedOrig)) {
                            tryViaOrigChannel(resolvedOrig)
                            return@sendRequest
                        }
                    }
                    appendLog("resolveAltChannel fail via origUsername err=${err?.text}")
                    finish(false, err?.text ?: "USERNAME_NOT_OCCUPIED")
                }
            }

            if (origin.discUsername.isNotEmpty()) {
                val req = TLRPC.TL_contacts_resolveUsername()
                req.username = origin.discUsername
                cm.sendRequest(req) { resp, _ ->
                    if (resp is TLRPC.TL_contacts_resolvedPeer) {
                        altMc.putChats(resp.chats, false)
                        altMc.putUsers(resp.users, false)
                        if (isAltChatValid(altMc.getChat(discChatId))) {
                            appendLog("resolveAltChannel ok via discUsername chat=$discChatId")
                            finish(true, null)
                            return@sendRequest
                        }
                    }
                    tryViaOrigUsername()
                }
            } else {
                tryViaOrigUsername()
            }
        }

        // First check altAccount's local SQLite storage on globalQueue (NEVER on storageQueue, since getChatSync posts to storageQueue and awaits!)
        org.telegram.messenger.Utilities.globalQueue.postRunnable {
            val dbChat = try {
                org.telegram.messenger.MessagesStorage.getInstance(altAccount).getChatSync(discChatId)
            } catch (_: Throwable) {
                null
            }
            if (isAltChatValid(dbChat)) {
                altMc.putChat(dbChat, true)
                appendLog("resolveAltChannel ok via alt SQLite chat=$discChatId")
                finish(true, null)
            } else {
                resolveViaNetwork()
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

    @JvmStatic
    fun formatError(code: String): String {
        if (code.startsWith("SLOWMODE_WAIT_")) {
            val secs = code.removePrefix("SLOWMODE_WAIT_")
            return "Slowmode active, wait ${secs}s ($code)"
        }
        if (code.startsWith("FLOOD_WAIT_")) {
            val secs = code.removePrefix("FLOOD_WAIT_")
            return "Alt rate limited, wait ${secs}s ($code)"
        }
        return when (code) {
            "USER_BANNED_IN_CHANNEL", "banned" -> "Alt account is banned in this group ($code)"
            "CHAT_GUEST_SEND_FORBIDDEN", "join_to_send" -> "Join group as alt account required ($code)"
            "INVITE_REQUEST_SENT", "join_request" -> "Group requires admin approval to join ($code)"
            "CHANNEL_PRIVATE" -> "Private channel: join with alt account first ($code)"
            else -> "Comment Relay error: $code"
        }
    }

    // ==================== Outbound Hooks ====================

    @JvmStatic
    fun tryRelaySendMessage(mainAccount: Int, params: SendMessagesHelper.SendMessageParams): Boolean {
        val peer = params.peer
        if (!DialogObject.isChatDialog(peer)) return false
        val chatId = -peer
        val mainMc = MessagesController.getInstance(mainAccount)
        val mainChat = mainMc.getChat(chatId) ?: return false
        val topicRootId = (params.replyToTopMsg?.id ?: params.replyToMsg?.id ?: 0).toLong()

        if (!isTargetChannel(mainAccount, mainChat, topicRootId)) {
            return false
        }

        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        if (altAccount < 0) {
            appendLog("sendMessage failed: alt account not logged in")
            showToast("Comment Relay: Alt account not logged in")
            return true
        }

        val origin = extractOrigin(mainAccount, mainChat, topicRootId)
        if (params.replyToTopMsg != null) {
            recordDiscussionOrigin(mainAccount, mainChat, params.replyToTopMsg)
        }

        appendLog("relay send chat=$chatId topic=$topicRootId")
        resolveAltChannel(altAccount, chatId, origin) { ok, err ->
            if (!ok) {
                showToast(formatError(err ?: "CHANNEL_PRIVATE"))
                return@resolveAltChannel
            }
            val altChat = MessagesController.getInstance(altAccount).getChat(chatId)
            if (altChat == null || !isAltChatValid(altChat)) {
                showToast(formatError("CHANNEL_PRIVATE"))
                return@resolveAltChannel
            }
            if (!ChatObject.isInChat(altChat) && altChat.join_to_send) {
                showToast(formatError("CHAT_GUEST_SEND_FORBIDDEN"))
                return@resolveAltChannel
            }
            try {
                sendPreparedOnAlt(mainAccount, altAccount, params)
            } catch (e: Throwable) {
                FileLog.e("CommentRelay sendMessage error", e)
                appendLog("sendMessage exception: ${e.javaClass.simpleName}")
                showToast("Comment Relay send failed")
            }
        }
        return true
    }

    private fun sendPreparedOnAlt(
        mainAccount: Int,
        altAccount: Int,
        params: SendMessagesHelper.SendMessageParams
    ) {
        val altInstance = AccountInstance.getInstance(altAccount)
        val doc = params.document
        val photo = params.photo

        // Case 1: Cloud sticker -> resolve fresh altAccount file_reference via getStickerSet
        if (params.path == null && doc != null && MessageObject.isStickerDocument(doc)) {
            val inputSet = MessageObject.getInputStickerSet(doc)
            if (inputSet != null) {
                val req = TLRPC.TL_messages_getStickerSet()
                req.stickerset = inputSet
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

        // Case 2: Cloud GIF or document without local path -> copy main's cached file and upload fresh as altAccount
        if (params.path == null && doc != null) {
            val cachedFile = org.telegram.messenger.FileLoader.getInstance(mainAccount).getPathToAttach(doc, true)
            if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0) {
                val ext = when {
                    MessageObject.isGifDocument(doc) -> ".mp4"
                    else -> {
                        val name = org.telegram.messenger.FileLoader.getDocumentFileName(doc)
                        val dot = name?.lastIndexOf('.') ?: -1
                        if (dot >= 0) name.substring(dot) else ".bin"
                    }
                }
                val tmpDir = File(ApplicationLoader.applicationContext.cacheDir, "comment_relay_tmp")
                tmpDir.mkdirs()
                val tmpFile = File(tmpDir, "relay_${System.currentTimeMillis()}_${doc.id}$ext")
                try {
                    cachedFile.copyTo(tmpFile, overwrite = true)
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
                            altInstance,
                            list,
                            params.peer,
                            params.replyToMsg,
                            params.replyToTopMsg,
                            params.replyToStoryItem,
                            params.replyQuote,
                            false,
                            false,
                            null,
                            params.notify,
                            params.scheduleDate,
                            params.scheduleRepeatPeriod,
                            0,
                            false,
                            null,
                            params.sendMessageChatArguments,
                            0L,
                            params.invert_media,
                            params.stars,
                            0L,
                            null
                        )
                        appendLog("relay re-uploaded cloud GIF via alt")
                        return
                    } else {
                        SendMessagesHelper.prepareSendingDocument(
                            altInstance,
                            tmpFile.absolutePath,
                            tmpFile.absolutePath,
                            null,
                            params.caption,
                            doc.mime_type,
                            params.peer,
                            params.replyToMsg,
                            params.replyToTopMsg,
                            params.replyToStoryItem,
                            params.replyQuote,
                            null,
                            params.notify,
                            params.scheduleDate,
                            null,
                            params.sendMessageChatArguments,
                            params.invert_media
                        )
                        appendLog("relay re-uploaded cloud document via alt")
                        return
                    }
                } catch (e: Throwable) {
                    FileLog.e("CommentRelay cloud doc copy failed", e)
                }
            }
        }

        // Case 3: Cloud photo without local path -> copy main's cached photo and upload fresh as altAccount
        if (params.path == null && photo != null) {
            val bestSize = org.telegram.messenger.FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.getPhotoSize())
            val cachedFile = if (bestSize != null) org.telegram.messenger.FileLoader.getInstance(mainAccount).getPathToAttach(bestSize, true) else null
            if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0) {
                val tmpDir = File(ApplicationLoader.applicationContext.cacheDir, "comment_relay_tmp")
                tmpDir.mkdirs()
                val tmpFile = File(tmpDir, "relay_${System.currentTimeMillis()}_${photo.id}.jpg")
                try {
                    cachedFile.copyTo(tmpFile, overwrite = true)
                    val info = SendMessagesHelper.SendingMediaInfo()
                    info.path = tmpFile.absolutePath
                    info.isVideo = false
                    info.caption = params.caption
                    info.entities = params.entities
                    info.hasMediaSpoilers = params.hasMediaSpoilers
                    val list = ArrayList<SendMessagesHelper.SendingMediaInfo>(1)
                    list.add(info)
                    SendMessagesHelper.prepareSendingMedia(
                        altInstance,
                        list,
                        params.peer,
                        params.replyToMsg,
                        params.replyToTopMsg,
                        params.replyToStoryItem,
                        params.replyQuote,
                        false,
                        false,
                        null,
                        params.notify,
                        params.scheduleDate,
                        params.scheduleRepeatPeriod,
                        0,
                        false,
                        null,
                        params.sendMessageChatArguments,
                        0L,
                        params.invert_media,
                        params.stars,
                        0L,
                        null
                    )
                    appendLog("relay re-uploaded cloud photo via alt")
                    return
                } catch (e: Throwable) {
                    FileLog.e("CommentRelay cloud photo copy failed", e)
                }
            }
        }

        // Default: direct delegation (local files, text, voice, round video, albums, polls, etc.)
        altInstance.sendMessagesHelper.sendMessage(params)
    }

    @JvmStatic
    fun tryRelayEditMessage(mainAccount: Int, messageObject: MessageObject?): Boolean {
        if (messageObject == null) return false
        val dialogId = messageObject.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(mainAccount).getChat(chatId) ?: return false
        if (!isRelayedMessage(mainAccount, messageObject)) return false

        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        if (altAccount < 0) {
            showToast("Comment Relay: Alt account not logged in")
            return true
        }

        val origin = extractOrigin(mainAccount, mainChat, 0L)
        appendLog("relay edit chat=$chatId msg=${messageObject.id}")
        resolveAltChannel(altAccount, chatId, origin) { ok, err ->
            if (!ok) {
                showToast(formatError(err ?: "CHANNEL_PRIVATE"))
                return@resolveAltChannel
            }
            val req = TLRPC.TL_messages_editMessage()
            req.peer = MessagesController.getInstance(altAccount).getInputPeer(dialogId)
            req.id = messageObject.id
            if (messageObject.messageOwner.message != null) {
                req.flags = req.flags or 2048
                req.message = messageObject.messageOwner.message
            }
            if (messageObject.messageOwner.entities != null && messageObject.messageOwner.entities.isNotEmpty()) {
                req.flags = req.flags or 8
                req.entities = messageObject.messageOwner.entities
            }
            ConnectionsManager.getInstance(altAccount).sendRequest(req) { resp, error ->
                if (error != null) {
                    appendLog("editMessage error=${error.text}")
                    showToast(formatError(error.text))
                } else if (resp is TLRPC.Updates) {
                    MessagesController.getInstance(altAccount).processUpdates(resp, false)
                }
            }
        }
        return true
    }

    /**
     * Splits out alt-relayed message IDs and deletes them via altAccount.
     * Returns null if nothing was intercepted, or the remaining IDs for mainAccount to delete.
     */
    @JvmStatic
    fun tryRelayDeleteMessages(
        mainAccount: Int,
        dialogId: Long,
        messages: ArrayList<Int>?
    ): ArrayList<Int>? {
        if (messages == null || messages.isEmpty() || !DialogObject.isChatDialog(dialogId)) return null
        if (!isMainAccount(mainAccount)) return null
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(mainAccount).getChat(chatId) ?: return null
        if (!isCommentDiscussion(mainAccount, mainChat, 0L)) return null

        val altIds = ArrayList<Int>()
        val remaining = ArrayList<Int>()
        for (mid in messages) {
            if (mid > 0 && relayedMsgs.contains(Pair(dialogId, mid))) {
                altIds.add(mid)
            } else {
                remaining.add(mid)
            }
        }
        if (altIds.isEmpty()) return null

        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        if (altAccount < 0) {
            showToast("Comment Relay: Alt account not logged in")
            return remaining
        }

        val origin = extractOrigin(mainAccount, mainChat, 0L)
        appendLog("relay delete chat=$chatId count=${altIds.size}")
        resolveAltChannel(altAccount, chatId, origin) { ok, err ->
            if (!ok) {
                showToast(formatError(err ?: "CHANNEL_PRIVATE"))
                return@resolveAltChannel
            }
            val req = TLRPC.TL_channels_deleteMessages()
            req.channel = MessagesController.getInstance(altAccount).getInputChannel(chatId)
            req.id.addAll(altIds)
            ConnectionsManager.getInstance(altAccount).sendRequest(req) { _, error ->
                if (error != null) {
                    appendLog("deleteMessages error=${error.text}")
                    showToast(formatError(error.text))
                }
            }
        }
        return remaining
    }

    @JvmStatic
    fun tryRelayReaction(
        mainAccount: Int,
        messageObject: MessageObject?,
        req: TLRPC.TL_messages_sendReaction,
        callback: Runnable?
    ): Boolean {
        if (messageObject == null) return false
        val dialogId = messageObject.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(mainAccount).getChat(chatId) ?: return false
        val topicRootId = (messageObject.messageOwner?.reply_to?.reply_to_top_id ?: 0).toLong()
        if (!isTargetChannel(mainAccount, mainChat, topicRootId)) return false

        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        if (altAccount < 0) {
            showToast("Comment Relay: Alt account not logged in")
            return true
        }

        val origin = extractOrigin(mainAccount, mainChat, topicRootId)
        val reactionKey = Pair(dialogId, req.msg_id)
        val prevReactions = altReactions[reactionKey]
        val chosenSnapshot = ArrayList<TLRPC.Reaction>(req.reaction)
        altReactions[reactionKey] = chosenSnapshot

        // Optimistically highlight chosen reaction in main UI right away
        applyAltReactions(mainAccount, messageObject)
        if (messageObject.messageOwner?.reactions != null) {
            NotificationCenter.getInstance(mainAccount).postNotificationName(
                NotificationCenter.didUpdateReactions,
                dialogId,
                req.msg_id,
                messageObject.messageOwner.reactions
            )
        }

        appendLog("relay reaction chat=$chatId msg=${req.msg_id}")
        resolveAltChannel(altAccount, chatId, origin) { ok, err ->
            if (!ok) {
                if (prevReactions != null) altReactions[reactionKey] = prevReactions else altReactions.remove(reactionKey)
                showToast(formatError(err ?: "CHANNEL_PRIVATE"))
                return@resolveAltChannel
            }
            val altReq = TLRPC.TL_messages_sendReaction()
            altReq.flags = req.flags
            altReq.big = req.big
            altReq.add_to_recent = req.add_to_recent
            altReq.peer = MessagesController.getInstance(altAccount).getInputPeer(dialogId)
            altReq.msg_id = req.msg_id
            altReq.reaction.addAll(req.reaction)
            ConnectionsManager.getInstance(altAccount).sendRequest(altReq) { resp, error ->
                AndroidUtilities.runOnUIThread {
                    if (error != null) {
                        if (prevReactions != null) altReactions[reactionKey] = prevReactions else altReactions.remove(reactionKey)
                        appendLog("sendReaction error=${error.text}")
                        showToast(formatError(error.text))
                    } else if (resp is TLRPC.Updates) {
                        MessagesController.getInstance(altAccount).processUpdates(resp, false)
                    }
                    callback?.run()
                }
            }
        }
        return true
    }

    @JvmStatic
    fun getReactionRelayAccount(mainAccount: Int, msg: MessageObject?): Int {
        if (msg == null) return -1
        val dialogId = msg.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return -1
        val chatId = -dialogId
        val mainChat = MessagesController.getInstance(mainAccount).getChat(chatId) ?: return -1
        val topicRootId = (msg.messageOwner?.reply_to?.reply_to_top_id ?: 0).toLong()
        if (!isTargetChannel(mainAccount, mainChat, topicRootId)) return -1
        return findAccountNumByUserId(getConfig().altUserId)
    }

    @JvmStatic
    fun getReactionRelayPeer(mainAccount: Int, msg: MessageObject?): TLRPC.Peer? {
        val altAccount = getReactionRelayAccount(mainAccount, msg)
        if (altAccount < 0 || msg == null) return null
        val peer = MessagesController.getInstance(altAccount).getSendAsSelectedPeer(msg.dialogId)
        if (peer is TLRPC.TL_peerUser) {
            val mainMc = MessagesController.getInstance(mainAccount)
            if (mainMc.getUser(peer.user_id) == null) {
                val altUser = UserConfig.getInstance(altAccount).currentUser
                    ?: MessagesController.getInstance(altAccount).getUser(peer.user_id)
                if (altUser != null) {
                    mainMc.putUser(altUser, true)
                }
            }
        } else if (peer is TLRPC.TL_peerChannel || peer is TLRPC.TL_peerChat) {
            val peerChatId = if (peer is TLRPC.TL_peerChannel) peer.channel_id else peer.chat_id
            val mainMc = MessagesController.getInstance(mainAccount)
            if (mainMc.getChat(peerChatId) == null) {
                val altChat = MessagesController.getInstance(altAccount).getChat(peerChatId)
                if (altChat != null) {
                    mainMc.putChat(altChat, true)
                }
            }
        }
        return peer
    }

    private fun reactionsEqual(a: TLRPC.Reaction?, b: TLRPC.Reaction?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a is TLRPC.TL_reactionEmoji && b is TLRPC.TL_reactionEmoji) {
            return a.emoticon == b.emoticon
        }
        if (a is TLRPC.TL_reactionCustomEmoji && b is TLRPC.TL_reactionCustomEmoji) {
            return a.document_id == b.document_id
        }
        return false
    }

    /**
     * Re-applies alt account's chosen reaction highlights onto main account's MessageObject
     * so server updates don't clear the highlighted state in relayed comment threads.
     */
    @JvmStatic
    fun applyAltReactions(mainAccount: Int, msg: MessageObject?) {
        if (msg == null || msg.messageOwner == null) return
        if (!isMainAccount(mainAccount)) return
        val chosenList = altReactions[Pair(msg.dialogId, msg.id)] ?: return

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
    fun shouldSuppressTyping(mainAccount: Int, dialogId: Long, topicRootId: Long): Boolean {
        if (!DialogObject.isChatDialog(dialogId)) return false
        val chat = MessagesController.getInstance(mainAccount).getChat(-dialogId) ?: return false
        return shouldBypassJoinToSend(mainAccount, chat, topicRootId)
    }

    // ==================== Inbound & Bubble Rendering ====================

    @JvmStatic
    fun checkAndTrackRelayedMessage(accountNum: Int, msg: MessageObject?): Boolean {
        if (msg == null || msg.messageOwner == null) return false
        val cfg = getConfig()
        if (!cfg.enabled || cfg.mainUserId == 0L || cfg.altUserId == 0L || cfg.mainUserId == cfg.altUserId) {
            return false
        }
        if (UserConfig.getInstance(accountNum).clientUserId != cfg.mainUserId) return false
        val dialogId = msg.dialogId
        if (!DialogObject.isChatDialog(dialogId)) return false
        val fromId = msg.fromChatId
        if (fromId != cfg.altUserId) return false
        val chat = MessagesController.getInstance(accountNum).getChat(-dialogId)
        if (!isCommentDiscussion(accountNum, chat, 0L)) return false

        relayedMsgs.add(Pair(dialogId, msg.id))
        return true
    }

    @JvmStatic
    fun isRelayedMessage(accountNum: Int, msg: MessageObject?): Boolean {
        if (msg == null || msg.messageOwner == null) return false
        if (!isMainAccount(accountNum)) return false
        if (relayedMsgs.contains(Pair(msg.dialogId, msg.id))) return true
        return checkAndTrackRelayedMessage(accountNum, msg)
    }

    @JvmStatic
    fun shouldRightAlign(accountNum: Int, msg: MessageObject?, isCommentsContext: Boolean): Boolean {
        if (!isRelayedMessage(accountNum, msg)) return false
        return isCommentsContext || !getConfig().onlyRightInComments
    }

    @JvmStatic
    fun shouldShowAltName(accountNum: Int, msg: MessageObject?): Boolean {
        return isRelayedMessage(accountNum, msg) && getConfig().showAltNameInBubble
    }

    // ==================== Merged Send-As Picker ====================

    @JvmStatic
    fun shouldShowMergedSendAs(accountNum: Int, chat: TLRPC.Chat?): Boolean {
        if (chat == null || !isMainAccount(accountNum)) return false
        val cfg = getConfig()
        if (findAccountNumByUserId(cfg.altUserId) < 0) return false
        return isCommentDiscussion(accountNum, chat, 0L)
    }

    @JvmStatic
    fun buildMergedSendAsPeers(
        mainAccount: Int,
        chat: TLRPC.Chat,
        nativePeers: TLRPC.TL_channels_sendAsPeers?
    ): MergedSendAsResult {
        val resultObj = TLRPC.TL_channels_sendAsPeers()
        val entries = ArrayList<MergedSendAsEntry>()
        val altPeerIds = HashSet<Long>()
        val seenPeerIds = HashSet<Long>()

        val mainMc = MessagesController.getInstance(mainAccount)
        val mainUser = UserConfig.getInstance(mainAccount).currentUser
        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        val altMc = if (altAccount >= 0) MessagesController.getInstance(altAccount) else null
        val altUser = if (altAccount >= 0) UserConfig.getInstance(altAccount).currentUser else null

        fun peerToDialogId(p: TLRPC.Peer): Long = DialogObject.getPeerDialogId(p)

        fun pushUnique(peer: TLRPC.Peer, isAlt: Boolean, premiumRequired: Boolean) {
            val pid = peerToDialogId(peer)
            if (pid == 0L || !seenPeerIds.add(pid)) return
            val sap = TLRPC.TL_sendAsPeer()
            sap.peer = peer
            sap.premium_required = premiumRequired
            resultObj.peers.add(sap)
            entries.add(MergedSendAsEntry(peer, isAlt, premiumRequired))
            if (isAlt) {
                altPeerIds.add(pid)
            }
        }

        // Copy native users/chats first
        if (nativePeers != null) {
            resultObj.users.addAll(nativePeers.users)
            resultObj.chats.addAll(nativePeers.chats)
        }
        if (mainUser != null) {
            resultObj.users.add(mainUser)
        }
        resultObj.chats.add(chat)

        // 1. Main account send-as identities first
        if (mainCanSend(chat)) {
            val mainAnon = chat.admin_rights != null && chat.admin_rights.anonymous
            val beforeMain = entries.size
            if (nativePeers != null) {
                for (sap in nativePeers.peers) {
                    val p = sap.peer ?: continue
                    val pid = peerToDialogId(p)
                    if (mainAnon && mainUser != null && pid == mainUser.id) {
                        continue
                    }
                    pushUnique(p, isAlt = false, premiumRequired = sap.premium_required)
                }
            }
            if (entries.size == beforeMain) {
                val fallbackPeer: TLRPC.Peer = if (mainAnon) {
                    TLRPC.TL_peerChannel().apply { channel_id = chat.id }
                } else {
                    TLRPC.TL_peerUser().apply { user_id = cfg.mainUserId }
                }
                pushUnique(fallbackPeer, isAlt = false, premiumRequired = false)
            }
        }

        // 2. Alt account send-as identities (deduplicated by peerId, real premium check)
        if (altAccount >= 0 && altMc != null && altUser != null) {
            resultObj.users.add(altUser)
            // Also register altUser in mainMc so avatar/name rendering works seamlessly
            mainMc.putUser(altUser, true)

            val altChat = altMc.getChat(chat.id)
            if (!isAltChatValid(altChat)) {
                val origin = extractOrigin(mainAccount, chat, 0L)
                resolveAltChannel(altAccount, chat.id, origin) { ok, _ ->
                    if (ok) {
                        NotificationCenter.getGlobalInstance().postNotificationName(
                            NotificationCenter.pstrikezCommentRelayUpdated
                        )
                        fetchAltSendAs(altAccount, chat.id)
                    }
                }
            } else if (!altSendAsCache.containsKey(chat.id)) {
                fetchAltSendAs(altAccount, chat.id)
            }

            val altNative = altSendAsCache[chat.id] ?: altMc.getSendAsPeers(-chat.id)
            val altAnon = (altChat != null && altChat.admin_rights != null && altChat.admin_rights.anonymous) ||
                (altNative != null && altNative.peers.any { it.peer is TLRPC.TL_peerChannel && it.peer.channel_id == chat.id })
            val altHasRealPremium = hasRealPremium(altAccount)

            if (altNative != null) {
                resultObj.users.addAll(altNative.users)
                resultObj.chats.addAll(altNative.chats)
                for (u in altNative.users) mainMc.putUser(u, true)
                for (c in altNative.chats) mainMc.putChat(c, true)

                for (sap in altNative.peers) {
                    val p = sap.peer ?: continue
                    val pid = peerToDialogId(p)
                    if (altAnon && pid == altUser.id) continue
                    if (sap.premium_required && !altHasRealPremium) continue
                    pushUnique(p, isAlt = true, premiumRequired = false)
                }
            } else if (altChat != null && !altAnon) {
                val altSelfPeer = TLRPC.TL_peerUser().apply { user_id = altUser.id }
                pushUnique(altSelfPeer, isAlt = true, premiumRequired = false)
            }
        }

        return MergedSendAsResult(resultObj, altPeerIds, entries)
    }

    @JvmStatic
    fun resolveSelectedSendAsPeer(
        mainAccount: Int,
        chat: TLRPC.Chat,
        merged: MergedSendAsResult,
        nativeDefault: TLRPC.Peer?
    ): TLRPC.Peer? {
        val entries = merged.entries
        if (entries.isEmpty()) return nativeDefault

        val cfg = getConfig()
        val altAccount = findAccountNumByUserId(cfg.altUserId)
        val useAlt = isTargetChannel(mainAccount, chat, 0L)

        val preferredId: Long = if (useAlt && altAccount >= 0) {
            val altDefault = MessagesController.getInstance(altAccount).getChatFull(chat.id)?.default_send_as
            if (altDefault != null) DialogObject.getPeerDialogId(altDefault) else cfg.altUserId
        } else {
            if (nativeDefault != null) DialogObject.getPeerDialogId(nativeDefault) else cfg.mainUserId
        }

        // Exact match in merged list
        for (e in entries) {
            if (DialogObject.getPeerDialogId(e.peer) == preferredId && e.isAlt == useAlt) {
                return e.peer
            }
        }
        // Any match by peerId
        for (e in entries) {
            if (DialogObject.getPeerDialogId(e.peer) == preferredId) {
                return e.peer
            }
        }
        // Any entry matching desired side (alt vs main)
        for (e in entries) {
            if (e.isAlt == useAlt) {
                return e.peer
            }
        }
        return entries.first().peer
    }

    /**
     * Persists chatMode[chat.id] and calls saveDefaultSendAs on the appropriate account.
     * Returns true if alt peer was chosen (caller should NOT send alt peer to main account).
     */
    @JvmStatic
    fun handleSendAsSelection(
        mainAccount: Int,
        chat: TLRPC.Chat,
        chosenPeer: TLRPC.Peer,
        isAltPeer: Boolean
    ): Boolean {
        val nextMode = LinkedHashMap(getConfig().chatMode)
        nextMode[chat.id] = isAltPeer
        updateConfig { it.copy(chatMode = nextMode) }
        appendLog("sendAs switched chat=${chat.id} mode=${if (isAltPeer) "alt" else "main"}")

        if (isAltPeer) {
            val altAccount = findAccountNumByUserId(getConfig().altUserId)
            if (altAccount >= 0) {
                val altMc = MessagesController.getInstance(altAccount)
                val origin = extractOrigin(mainAccount, chat, 0L)
                resolveAltChannel(altAccount, chat.id, origin) { ok, _ ->
                    if (!ok) return@resolveAltChannel
                    val req = TLRPC.TL_messages_saveDefaultSendAs()
                    req.peer = altMc.getInputPeer(-chat.id)
                    req.send_as = altMc.getInputPeer(DialogObject.getPeerDialogId(chosenPeer))
                    ConnectionsManager.getInstance(altAccount).sendRequest(req) { _, _ -> }
                    val altFull = altMc.getChatFull(chat.id)
                    if (altFull != null) {
                        altFull.default_send_as = chosenPeer
                    }
                }
            }
            return true
        }
        return false
    }
}
