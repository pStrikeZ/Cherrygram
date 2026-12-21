package uz.unnarsx.cherrygram.core.configs

import android.app.Activity
import android.content.SharedPreferences
import org.telegram.messenger.ApplicationLoader
import uz.unnarsx.cherrygram.preferences.boolean

object PStrikeZModConfig {

    private val sharedPreferences: SharedPreferences =
        ApplicationLoader.applicationContext.getSharedPreferences("pstrikez_mod_config", Activity.MODE_PRIVATE)

    var twitterFixupxIv by sharedPreferences.boolean("PSZ_TwitterFixupxIv", true)
    var hideArchiveCounter by sharedPreferences.boolean("PSZ_HideArchiveCounter", false)
    var repeatMessage by sharedPreferences.boolean("PSZ_RepeatMessage", true)
    var repeatAsCopy by sharedPreferences.boolean("PSZ_RepeatAsCopy", true)
}
