package uz.unnarsx.cherrygram.preferences;

import static org.telegram.messenger.LocaleController.getString;

import android.view.View;

import org.telegram.messenger.R;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.SettingsActivity;

import java.util.ArrayList;

import uz.unnarsx.cherrygram.core.configs.PStrikeZModConfig;
import uz.unnarsx.cherrygram.preferences.helpers.SettingsHelper;

public class PStrikeZModPreferencesEntry extends BaseCGPreferencesEntry {

    private static final int ROW_REGEX_FILTERS = 1;
    private static final int ROW_COMMENT_RELAY = 2;
    private static final int ROW_TWITTER_FIXUPX_IV = 3;
    private static final int ROW_REPEAT_MESSAGE = 4;
    private static final int ROW_REPEAT_AS_COPY = 5;
    private static final int ROW_SEND_AS_REPLACES_VOICE = 6;

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.PSZ_ModTitle);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader(getString(R.string.PSZ_ModSectionHeader)));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ROW_REGEX_FILTERS,
                IconBackgroundColors.ORANGE.top, IconBackgroundColors.ORANGE.bottom,
                R.drawable.msg_block,
                getString(R.string.PSZ_RegexFilters),
                getString(R.string.PSZ_RegexFiltersDesc),
                true
        ));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ROW_COMMENT_RELAY,
                IconBackgroundColors.BLUE_DEEP.top, IconBackgroundColors.BLUE_DEEP.bottom,
                R.drawable.msg_discuss,
                getString(R.string.PSZ_AccountRelayTitle),
                getString(R.string.PSZ_AccountRelaySubtitle),
                true
        ));
        items.add(SettingsActivity.SettingCell.Factory.of(
                ROW_TWITTER_FIXUPX_IV,
                IconBackgroundColors.CYAN.top, IconBackgroundColors.CYAN.bottom,
                R.drawable.msg_link,
                getString(R.string.PSZ_FixEmbedPlus),
                getString(R.string.PSZ_TwitterFixupxIvDesc),
                true
        ));
        items.add(UItem.asShadow(null));

        items.add(SettingsHelper.asSwitchCG(
                ROW_REPEAT_MESSAGE,
                getString(R.string.PSZ_RepeatMessageSetting)
        ).setChecked(PStrikeZModConfig.INSTANCE.getRepeatMessage()));
        if (PStrikeZModConfig.INSTANCE.getRepeatMessage()) {
            items.add(SettingsHelper.asSwitchCG(
                    ROW_REPEAT_AS_COPY,
                    getString(R.string.PSZ_RepeatAsCopy),
                    getString(R.string.PSZ_RepeatAsCopyDesc)
            ).setChecked(PStrikeZModConfig.INSTANCE.getRepeatAsCopy()));
        }
        items.add(SettingsHelper.asSwitchCG(
                ROW_SEND_AS_REPLACES_VOICE,
                getString(R.string.PSZ_SendAsReplacesVoice),
                getString(R.string.PSZ_SendAsReplacesVoiceDesc)
        ).setChecked(PStrikeZModConfig.INSTANCE.getSendAsReplacesVoice()));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ROW_REGEX_FILTERS) {
            presentFragment(new RegexFiltersPreferencesEntry(0L));
        } else if (item.id == ROW_COMMENT_RELAY) {
            presentFragment(new CommentRelayPreferencesEntry());
        } else if (item.id == ROW_TWITTER_FIXUPX_IV) {
            presentFragment(new FixEmbedPreferencesEntry());
        } else if (item.id == ROW_REPEAT_MESSAGE) {
            boolean next = !PStrikeZModConfig.INSTANCE.getRepeatMessage();
            PStrikeZModConfig.INSTANCE.setRepeatMessage(next);
            updateRows(true);
        } else if (item.id == ROW_REPEAT_AS_COPY) {
            boolean next = !PStrikeZModConfig.INSTANCE.getRepeatAsCopy();
            PStrikeZModConfig.INSTANCE.setRepeatAsCopy(next);
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_SEND_AS_REPLACES_VOICE) {
            boolean next = !PStrikeZModConfig.INSTANCE.getSendAsReplacesVoice();
            PStrikeZModConfig.INSTANCE.setSendAsReplacesVoice(next);
            SettingsHelper.updateCheckState(view, next);
        }
    }
}
