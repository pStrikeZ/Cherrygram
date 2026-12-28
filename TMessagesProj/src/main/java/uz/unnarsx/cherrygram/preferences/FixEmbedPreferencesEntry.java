package uz.unnarsx.cherrygram.preferences;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;

import uz.unnarsx.cherrygram.core.configs.PStrikeZModConfig;
import uz.unnarsx.cherrygram.preferences.helpers.SettingsHelper;

public class FixEmbedPreferencesEntry extends BaseCGPreferencesEntry {

    private static final int ROW_ENABLE = 1;
    private static final int ROW_TWITTER_DOMAIN = 2;
    private static final int ROW_BLUESKY_ENABLE = 3;
    private static final int ROW_BLUESKY_DOMAIN = 4;
    private static final int ROW_TRANSLATE_LANG = 5;
    private static final int ROW_RESOLVE_TCO = 6;

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.PSZ_FixEmbedPlus);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asHeader(getString(R.string.PSZ_FixEmbedPlus)));
        items.add(SettingsHelper.asSwitchCG(
                ROW_ENABLE,
                getString(R.string.PSZ_TwitterFixupxIv),
                getString(R.string.PSZ_TwitterFixupxIvDesc)
        ).setChecked(PStrikeZModConfig.INSTANCE.getTwitterFixupxIv()));

        if (PStrikeZModConfig.INSTANCE.getTwitterFixupxIv()) {
            items.add(UItem.asButton(
                    ROW_TWITTER_DOMAIN,
                    getString(R.string.PSZ_FxEmbedTwitterDomain),
                    PStrikeZModConfig.getNormalizedTwitterDomain()
            ));
            items.add(SettingsHelper.asSwitchCG(
                    ROW_BLUESKY_ENABLE,
                    getString(R.string.PSZ_FxEmbedBlueskyIv)
            ).setChecked(PStrikeZModConfig.INSTANCE.getFxEmbedBlueskyIv()));
            if (PStrikeZModConfig.INSTANCE.getFxEmbedBlueskyIv()) {
                items.add(UItem.asButton(
                        ROW_BLUESKY_DOMAIN,
                        getString(R.string.PSZ_FxEmbedBlueskyDomain),
                        PStrikeZModConfig.getNormalizedBlueskyDomain()
                ));
            }
            String lang = PStrikeZModConfig.getNormalizedTranslateLang();
            items.add(UItem.asButton(
                    ROW_TRANSLATE_LANG,
                    getString(R.string.PSZ_FxEmbedTranslateLang),
                    lang.isEmpty() ? getString(R.string.PSZ_FxEmbedTranslateOff) : lang
            ));
            items.add(SettingsHelper.asSwitchCG(
                    ROW_RESOLVE_TCO,
                    getString(R.string.PSZ_FxEmbedResolveTco)
            ).setChecked(PStrikeZModConfig.INSTANCE.getFxEmbedResolveTco()));
        }
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ROW_ENABLE) {
            boolean next = !PStrikeZModConfig.INSTANCE.getTwitterFixupxIv();
            PStrikeZModConfig.INSTANCE.setTwitterFixupxIv(next);
            updateRows(true);
        } else if (item.id == ROW_TWITTER_DOMAIN) {
            showTextInputDialog(
                    getString(R.string.PSZ_FxEmbedTwitterDomain),
                    getString(R.string.PSZ_FxEmbedDomainPlaceholder),
                    PStrikeZModConfig.getNormalizedTwitterDomain(),
                    value -> {
                        PStrikeZModConfig.INSTANCE.setFxEmbedTwitterDomain(
                                PStrikeZModConfig.normalizeFxEmbedDomain(value, PStrikeZModConfig.DEFAULT_FXEMBED_TWITTER_DOMAIN)
                        );
                        updateRows(true);
                    }
            );
        } else if (item.id == ROW_BLUESKY_ENABLE) {
            boolean next = !PStrikeZModConfig.INSTANCE.getFxEmbedBlueskyIv();
            PStrikeZModConfig.INSTANCE.setFxEmbedBlueskyIv(next);
            updateRows(true);
        } else if (item.id == ROW_BLUESKY_DOMAIN) {
            showTextInputDialog(
                    getString(R.string.PSZ_FxEmbedBlueskyDomain),
                    getString(R.string.PSZ_FxEmbedDomainPlaceholder),
                    PStrikeZModConfig.getNormalizedBlueskyDomain(),
                    value -> {
                        PStrikeZModConfig.INSTANCE.setFxEmbedBlueskyDomain(
                                PStrikeZModConfig.normalizeFxEmbedDomain(value, PStrikeZModConfig.DEFAULT_FXEMBED_BLUESKY_DOMAIN)
                        );
                        updateRows(true);
                    }
            );
        } else if (item.id == ROW_TRANSLATE_LANG) {
            showTextInputDialog(
                    getString(R.string.PSZ_FxEmbedTranslateLang),
                    getString(R.string.PSZ_FxEmbedTranslatePlaceholder),
                    PStrikeZModConfig.getNormalizedTranslateLang(),
                    value -> {
                        PStrikeZModConfig.INSTANCE.setFxEmbedTranslateLang(
                                PStrikeZModConfig.normalizeTranslateLang(value)
                        );
                        updateRows(true);
                    }
            );
        } else if (item.id == ROW_RESOLVE_TCO) {
            boolean next = !PStrikeZModConfig.INSTANCE.getFxEmbedResolveTco();
            PStrikeZModConfig.INSTANCE.setFxEmbedResolveTco(next);
            SettingsHelper.updateCheckState(view, next);
        }
    }

    private interface OnValueSaved {
        void onSaved(String value);
    }

    private void showTextInputDialog(String title, String hint, String currentValue, OnValueSaved callback) {
        Context context = getParentActivity();
        if (context == null) return;

        FrameLayout container = new FrameLayout(context);
        EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(16);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHeaderHintColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader));
        editText.setSingleLine(true);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_URI);
        editText.setHint(hint);
        editText.setText(currentValue);
        editText.setSelection(editText.getText().length());
        editText.setLineColors(
                Theme.getColor(Theme.key_windowBackgroundWhiteInputField),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated),
                Theme.getColor(Theme.key_text_RedRegular)
        );
        container.addView(editText, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 44, 0, 24, 8, 24, 8));

        AlertDialog.Builder builder = new AlertDialog.Builder(context, getResourceProvider());
        builder.setTitle(title);
        builder.setView(container);
        builder.setPositiveButton(getString(R.string.OK), (dialog, which) -> callback.onSaved(editText.getText().toString()));
        builder.setNegativeButton(getString(R.string.Cancel), null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> AndroidUtilities.runOnUIThread(() -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 100));
        showDialog(dialog);
    }
}
