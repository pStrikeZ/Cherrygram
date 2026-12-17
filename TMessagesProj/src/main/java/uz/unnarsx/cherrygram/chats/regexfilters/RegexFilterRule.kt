package uz.unnarsx.cherrygram.chats.regexfilters

import java.util.UUID

data class RegexFilterRule(
    val id: String = UUID.randomUUID().toString(),
    val pattern: String,
    val caseInsensitive: Boolean = true,
    val reversed: Boolean = false,
    val enabled: Boolean = true,
    val dialogId: Long = 0L
)
