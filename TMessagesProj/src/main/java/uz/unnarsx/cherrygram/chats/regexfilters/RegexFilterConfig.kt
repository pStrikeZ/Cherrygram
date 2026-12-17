package uz.unnarsx.cherrygram.chats.regexfilters

import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import java.io.File
import java.util.UUID

data class RegexFilterConfig(
    val enabled: Boolean = true,
    val enabledInChats: Boolean = true,
    val skipSharedWhenCanDelete: Boolean = true,
    val hideFromBlocked: Boolean = false,
    val rules: List<RegexFilterRule> = emptyList()
) {
    companion object {
        private const val FILE_NAME = "regex_filters.json"

        private fun configFile(): File {
            return File(ApplicationLoader.getFilesDirFixed(), FILE_NAME)
        }

        fun load(): RegexFilterConfig {
            return try {
                val file = configFile()
                if (!file.exists()) {
                    return RegexFilterConfig()
                }
                val content = file.readText(Charsets.UTF_8)
                if (content.isBlank()) {
                    return RegexFilterConfig()
                }
                val root = JSONObject(content)
                val rulesArr = root.optJSONArray("rules") ?: JSONArray()
                val rules = ArrayList<RegexFilterRule>(rulesArr.length())
                for (i in 0 until rulesArr.length()) {
                    val obj = rulesArr.optJSONObject(i) ?: continue
                    val pattern = obj.optString("pattern", "")
                    if (pattern.isEmpty()) continue
                    rules.add(
                        RegexFilterRule(
                            id = obj.optString("id", "").ifEmpty { UUID.randomUUID().toString() },
                            pattern = pattern,
                            caseInsensitive = obj.optBoolean("caseInsensitive", true),
                            reversed = obj.optBoolean("reversed", false),
                            enabled = obj.optBoolean("enabled", true),
                            dialogId = obj.optLong("dialogId", 0L)
                        )
                    )
                }
                RegexFilterConfig(
                    enabled = root.optBoolean("enabled", true),
                    enabledInChats = root.optBoolean("enabledInChats", true),
                    skipSharedWhenCanDelete = root.optBoolean("skipSharedWhenCanDelete", true),
                    hideFromBlocked = root.optBoolean("hideFromBlocked", false),
                    rules = rules
                )
            } catch (e: Throwable) {
                FileLog.e("RegexFilterConfig load failed", e)
                RegexFilterConfig()
            }
        }

        fun save(config: RegexFilterConfig) {
            try {
                val root = JSONObject()
                root.put("enabled", config.enabled)
                root.put("enabledInChats", config.enabledInChats)
                root.put("skipSharedWhenCanDelete", config.skipSharedWhenCanDelete)
                root.put("hideFromBlocked", config.hideFromBlocked)
                val rulesArr = JSONArray()
                for (r in config.rules) {
                    val obj = JSONObject()
                    obj.put("id", r.id)
                    obj.put("pattern", r.pattern)
                    obj.put("caseInsensitive", r.caseInsensitive)
                    obj.put("reversed", r.reversed)
                    obj.put("enabled", r.enabled)
                    obj.put("dialogId", r.dialogId)
                    rulesArr.put(obj)
                }
                root.put("rules", rulesArr)

                val file = configFile()
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(root.toString(2), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString(2), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: Throwable) {
                FileLog.e("RegexFilterConfig save failed", e)
            }
        }
    }
}
