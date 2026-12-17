package uz.unnarsx.cherrygram.chats.commentrelay

import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import java.io.File

data class CommentRelayConfig(
    val enabled: Boolean = false,
    val mainUserId: Long = 0L,
    val altUserId: Long = 0L,
    val autoComments: Boolean = true,
    val onlyJoinToSend: Boolean = true,
    val skipAdminGroups: Boolean = true,
    val onlyRightInComments: Boolean = true,
    val showAltNameInBubble: Boolean = true,
    val chatMode: Map<Long, Boolean> = emptyMap(),
    val groups: List<Long> = emptyList(),
    val excludeGroups: List<Long> = emptyList()
) {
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

                val chatModeMap = LinkedHashMap<Long, Boolean>()
                val cmObj = obj.optJSONObject("chat_mode")
                if (cmObj != null) {
                    val keys = cmObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val id = k.toLongOrNull() ?: continue
                        if (id != 0L) {
                            val v = cmObj.opt(k)
                            when (v) {
                                is Boolean -> chatModeMap[id] = v
                                is String -> {
                                    if (v == "alt") chatModeMap[id] = true
                                    else if (v == "main") chatModeMap[id] = false
                                }
                            }
                        }
                    }
                }

                val groups = ArrayList<Long>()
                val gArr = obj.optJSONArray("groups")
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val id = gArr.optLong(i, 0L)
                        if (id != 0L) groups.add(id)
                    }
                }

                val excl = ArrayList<Long>()
                val eArr = obj.optJSONArray("exclude_groups")
                if (eArr != null) {
                    for (i in 0 until eArr.length()) {
                        val id = eArr.optLong(i, 0L)
                        if (id != 0L) excl.add(id)
                    }
                }

                CommentRelayConfig(
                    enabled = obj.optBoolean("enabled", false),
                    mainUserId = obj.optLong("main_user_id", 0L),
                    altUserId = obj.optLong("alt_user_id", 0L),
                    autoComments = obj.optBoolean("auto_comments", true),
                    onlyJoinToSend = obj.optBoolean("only_join_to_send", true),
                    skipAdminGroups = obj.optBoolean("skip_admin_groups", true),
                    onlyRightInComments = obj.optBoolean("only_right_in_comments", true),
                    showAltNameInBubble = obj.optBoolean("show_alt_name", true),
                    chatMode = chatModeMap,
                    groups = groups,
                    excludeGroups = excl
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
                obj.put("main_user_id", cfg.mainUserId)
                obj.put("alt_user_id", cfg.altUserId)
                obj.put("auto_comments", cfg.autoComments)
                obj.put("only_join_to_send", cfg.onlyJoinToSend)
                obj.put("skip_admin_groups", cfg.skipAdminGroups)
                obj.put("only_right_in_comments", cfg.onlyRightInComments)
                obj.put("show_alt_name", cfg.showAltNameInBubble)

                val cmObj = JSONObject()
                for ((k, v) in cfg.chatMode) {
                    cmObj.put(k.toString(), if (v) "alt" else "main")
                }
                obj.put("chat_mode", cmObj)

                val gArr = JSONArray()
                for (id in cfg.groups) gArr.put(id)
                obj.put("groups", gArr)

                val eArr = JSONArray()
                for (id in cfg.excludeGroups) eArr.put(id)
                obj.put("exclude_groups", eArr)

                val file = configFile()
                file.parentFile?.mkdirs()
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
