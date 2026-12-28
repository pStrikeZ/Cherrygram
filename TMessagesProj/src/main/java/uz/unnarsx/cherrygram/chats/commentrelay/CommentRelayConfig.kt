package uz.unnarsx.cherrygram.chats.commentrelay

import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import java.io.File

data class CommentRelayConfig(
    val enabled: Boolean = false,
    val rightAlignRelayed: Boolean = true,
    val showAltNameInBubble: Boolean = true,
    val aggregateReplies: Boolean = false,
    val excludedUserIds: List<Long> = emptyList(),
    /** Key: "${viewerUid}_${chatId}", Value: target sender userId (can be viewerUid or another account's userId). */
    val chatAccount: Map<String, Long> = emptyMap(),
    val excludeGroups: List<Long> = emptyList()
) {
    fun getChatAccount(viewerUid: Long, chatId: Long): Long? {
        return chatAccount["${viewerUid}_${chatId}"]
    }

    fun withChatAccount(viewerUid: Long, chatId: Long, targetUid: Long): CommentRelayConfig {
        val next = LinkedHashMap(chatAccount)
        next["${viewerUid}_${chatId}"] = targetUid
        return copy(chatAccount = next)
    }

    companion object {
        private const val FILE_NAME = "comment_relay.json"

        private fun configFile(): File {
            return File(ApplicationLoader.getFilesDirFixed(), FILE_NAME)
        }

        fun load(): CommentRelayConfig {
            return try {
                val file = configFile()
                if (!file.exists()) return CommentRelayConfig()
                val content = file.readText(Charsets.UTF_8)
                if (content.isBlank()) return CommentRelayConfig()
                val obj = JSONObject(content)

                val excludedUsers = ArrayList<Long>()
                val euArr = obj.optJSONArray("excluded_user_ids")
                if (euArr != null) {
                    for (i in 0 until euArr.length()) {
                        val id = euArr.optLong(i, 0L)
                        if (id != 0L && !excludedUsers.contains(id)) excludedUsers.add(id)
                    }
                }

                val chatAccMap = LinkedHashMap<String, Long>()
                val caObj = obj.optJSONObject("chat_account")
                if (caObj != null) {
                    val keys = caObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val uid = caObj.optLong(k, 0L)
                        if (k.contains("_") && uid != 0L) {
                            chatAccMap[k] = uid
                        }
                    }
                } else {
                    // Migrate legacy chat_mode entries if present
                    val legacyMain = obj.optLong("main_user_id", 0L)
                    val legacyAlt = obj.optLong("alt_user_id", 0L)
                    val cmObj = obj.optJSONObject("chat_mode")
                    if (legacyMain != 0L && legacyAlt != 0L && cmObj != null) {
                        val keys = cmObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val chatId = k.toLongOrNull() ?: continue
                            val v = cmObj.opt(k)
                            val useAlt = when (v) {
                                is Boolean -> v
                                is String -> v == "alt"
                                else -> false
                            }
                            chatAccMap["${legacyMain}_${chatId}"] = if (useAlt) legacyAlt else legacyMain
                        }
                    }
                }

                val exclGroups = ArrayList<Long>()
                val eArr = obj.optJSONArray("exclude_groups")
                if (eArr != null) {
                    for (i in 0 until eArr.length()) {
                        val id = eArr.optLong(i, 0L)
                        if (id != 0L && !exclGroups.contains(id)) exclGroups.add(id)
                    }
                }

                CommentRelayConfig(
                    enabled = obj.optBoolean("enabled", false),
                    rightAlignRelayed = obj.optBoolean("right_align_relayed", true),
                    showAltNameInBubble = obj.optBoolean("show_alt_name", true),
                    aggregateReplies = obj.optBoolean("aggregate_replies", false),
                    excludedUserIds = excludedUsers,
                    chatAccount = chatAccMap,
                    excludeGroups = exclGroups
                )
            } catch (e: Throwable) {
                FileLog.e("CommentRelayConfig load failed", e)
                CommentRelayConfig()
            }
        }

        fun save(cfg: CommentRelayConfig) {
            try {
                val obj = JSONObject()
                obj.put("enabled", cfg.enabled)
                obj.put("right_align_relayed", cfg.rightAlignRelayed)
                obj.put("show_alt_name", cfg.showAltNameInBubble)
                obj.put("aggregate_replies", cfg.aggregateReplies)

                val euArr = JSONArray()
                for (id in cfg.excludedUserIds) euArr.put(id)
                obj.put("excluded_user_ids", euArr)

                val caObj = JSONObject()
                for ((k, v) in cfg.chatAccount) {
                    caObj.put(k, v)
                }
                obj.put("chat_account", caObj)

                val eArr = JSONArray()
                for (id in cfg.excludeGroups) eArr.put(id)
                obj.put("exclude_groups", eArr)

                val file = configFile()
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(obj.toString(2), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(obj.toString(2), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: Throwable) {
                FileLog.e("CommentRelayConfig save failed", e)
            }
        }
    }
}
