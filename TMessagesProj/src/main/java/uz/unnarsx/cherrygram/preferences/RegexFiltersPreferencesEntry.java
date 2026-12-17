package uz.unnarsx.cherrygram.preferences;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import uz.unnarsx.cherrygram.chats.regexfilters.RegexFilterConfig;
import uz.unnarsx.cherrygram.chats.regexfilters.RegexFilterController;
import uz.unnarsx.cherrygram.chats.regexfilters.RegexFilterRule;
import uz.unnarsx.cherrygram.preferences.helpers.SettingsHelper;

public class RegexFiltersPreferencesEntry extends BaseCGPreferencesEntry {

    private static final int ROW_ENABLE = 1;
    private static final int ROW_SKIP_CAN_DELETE = 2;
    private static final int ROW_HIDE_BLOCKED = 3;
    private static final int ROW_ADD_RULE = 4;
    private static final int ROW_RULE_BASE = 1000;

    private final long dialogId;
    private List<RegexFilterRule> currentRules = new ArrayList<>();

    public RegexFiltersPreferencesEntry() {
        this(0L);
    }

    public RegexFiltersPreferencesEntry(long dialogId) {
        this.dialogId = dialogId;
    }

    @Override
    protected CharSequence getTitle() {
        return dialogId == 0L
                ? getString(R.string.PSZ_RegexFilters)
                : getString(R.string.PSZ_RegexFiltersChatTitle);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        RegexFilterConfig cfg = RegexFilterController.getConfig();
        if (dialogId == 0L) {
            items.add(UItem.asHeader(getString(R.string.PSZ_RegexFilters)));
            items.add(SettingsHelper.asSwitchCG(ROW_ENABLE, getString(R.string.PSZ_RegexFiltersEnable))
                    .setChecked(cfg.getEnabled()));
            items.add(SettingsHelper.asSwitchCG(ROW_SKIP_CAN_DELETE, getString(R.string.PSZ_RegexFiltersSkipCanDelete))
                    .setChecked(cfg.getSkipSharedWhenCanDelete()));
            items.add(SettingsHelper.asSwitchCG(ROW_HIDE_BLOCKED, getString(R.string.PSZ_RegexFiltersHideBlocked))
                    .setChecked(cfg.getHideFromBlocked()));
            items.add(UItem.asShadow(getString(R.string.PSZ_RegexFiltersSkipCanDeleteDesc)));
        }

        items.add(UItem.asHeader(dialogId == 0L
                ? getString(R.string.PSZ_RegexFiltersGlobalRules)
                : getString(R.string.PSZ_RegexFiltersChatRules)));

        currentRules = RegexFilterController.getRulesForDialog(dialogId);
        if (currentRules.isEmpty()) {
            items.add(UItem.asButton(ROW_ADD_RULE, R.drawable.msg_add, getString(R.string.PSZ_RegexFiltersAddRule)));
            items.add(UItem.asShadow(getString(R.string.PSZ_RegexFiltersEmpty)));
        } else {
            for (int i = 0; i < currentRules.size(); i++) {
                RegexFilterRule rule = currentRules.get(i);
                items.add(SettingsHelper.asTextDetail(
                        ROW_RULE_BASE + i,
                        0,
                        rule.getPattern(),
                        buildRuleSubtitle(rule)
                ));
            }
            items.add(UItem.asButton(ROW_ADD_RULE, R.drawable.msg_add, getString(R.string.PSZ_RegexFiltersAddRule)));
            items.add(UItem.asShadow(null));
        }
    }

    private String buildRuleSubtitle(RegexFilterRule rule) {
        ArrayList<String> flags = new ArrayList<>();
        if (rule.getCaseInsensitive()) {
            flags.add(getString(R.string.PSZ_RegexFiltersFlagsCase));
        }
        if (rule.getReversed()) {
            flags.add(getString(R.string.PSZ_RegexFiltersFlagsReversed));
        }
        if (!rule.getEnabled()) {
            flags.add(getString(R.string.PSZ_RegexFiltersFlagsDisabled));
        }
        return flags.isEmpty() ? getString(R.string.PSZ_RegexFiltersRuleEnabled) : TextUtils.join(" · ", flags);
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        RegexFilterConfig cfg = RegexFilterController.getConfig();
        if (item.id == ROW_ENABLE) {
            boolean next = !cfg.getEnabled();
            RegexFilterController.setEnabled(next);
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_SKIP_CAN_DELETE) {
            boolean next = !cfg.getSkipSharedWhenCanDelete();
            RegexFilterController.setSkipSharedWhenCanDelete(next);
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_HIDE_BLOCKED) {
            boolean next = !cfg.getHideFromBlocked();
            RegexFilterController.setHideFromBlocked(next);
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_ADD_RULE) {
            showRuleDialog(null);
        } else if (item.id >= ROW_RULE_BASE) {
            int idx = item.id - ROW_RULE_BASE;
            if (idx >= 0 && idx < currentRules.size()) {
                showRuleDialog(currentRules.get(idx));
            }
        }
    }

    private void showRuleDialog(RegexFilterRule existing) {
        Context context = getParentActivity();
        if (context == null) return;

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(dp(20), dp(8), dp(20), 0);

        EditTextBoldCursor editText = new EditTextBoldCursor(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        editText.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        editText.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        editText.setHint(getString(R.string.PSZ_RegexFiltersPatternHint));
        editText.setBackground(Theme.createEditTextDrawable(context, true));
        editText.setSingleLine(false);
        editText.setMaxLines(4);
        if (existing != null) {
            editText.setText(existing.getPattern());
            editText.setSelection(existing.getPattern().length());
        }
        container.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 4));

        TextView errorView = new TextView(context);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        errorView.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        errorView.setVisibility(View.GONE);
        container.addView(errorView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 6));

        final boolean[] caseInsensitive = new boolean[]{existing == null || existing.getCaseInsensitive()};
        final boolean[] reversed = new boolean[]{existing != null && existing.getReversed()};
        final boolean[] enabled = new boolean[]{existing == null || existing.getEnabled()};

        CheckBoxCell caseCell = new CheckBoxCell(context, 1, getResourceProvider());
        caseCell.setText(getString(R.string.PSZ_RegexFiltersCaseInsensitive), "", caseInsensitive[0], false);
        caseCell.setOnClickListener(v -> {
            caseInsensitive[0] = !caseInsensitive[0];
            caseCell.setChecked(caseInsensitive[0], true);
        });
        container.addView(caseCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        CheckBoxCell reversedCell = new CheckBoxCell(context, 1, getResourceProvider());
        reversedCell.setText(getString(R.string.PSZ_RegexFiltersReversed), "", reversed[0], false);
        reversedCell.setOnClickListener(v -> {
            reversed[0] = !reversed[0];
            reversedCell.setChecked(reversed[0], true);
        });
        container.addView(reversedCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        CheckBoxCell enabledCell = new CheckBoxCell(context, 1, getResourceProvider());
        enabledCell.setText(getString(R.string.PSZ_RegexFiltersRuleEnabled), "", enabled[0], false);
        enabledCell.setOnClickListener(v -> {
            enabled[0] = !enabled[0];
            enabledCell.setChecked(enabled[0], true);
        });
        container.addView(enabledCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));

        AlertDialog.Builder builder = new AlertDialog.Builder(context, getResourceProvider());
        builder.setTitle(existing == null
                ? getString(R.string.PSZ_RegexFiltersAddRule)
                : getString(R.string.PSZ_RegexFiltersEditRule));
        builder.setView(container);
        builder.setPositiveButton(getString(R.string.Save), (dialog, which) -> {
            String pattern = editText.getText().toString();
            if (RegexFilterController.validatePattern(pattern) != null) {
                return;
            }
            RegexFilterRule rule = new RegexFilterRule(
                    existing != null ? existing.getId() : UUID.randomUUID().toString(),
                    pattern,
                    caseInsensitive[0],
                    reversed[0],
                    enabled[0],
                    dialogId
            );
            RegexFilterController.addOrUpdateRule(rule);
            updateRows(true);
        });
        builder.setNegativeButton(getString(R.string.Cancel), null);
        if (existing != null) {
            builder.setNeutralButton(getString(R.string.PSZ_RegexFiltersDeleteRule), (dialog, which) -> {
                RegexFilterController.deleteRule(existing.getId());
                updateRows(true);
            });
        }

        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            View positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (existing != null) {
                View neutralBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                if (neutralBtn instanceof TextView) {
                    ((TextView) neutralBtn).setTextColor(Theme.getColor(Theme.key_text_RedRegular));
                }
            }
            Runnable validate = () -> {
                String p = editText.getText().toString();
                String err = RegexFilterController.validatePattern(p);
                boolean valid = err == null;
                if (positiveBtn != null) {
                    positiveBtn.setEnabled(valid);
                    positiveBtn.setAlpha(valid ? 1f : 0.45f);
                }
                if (p.isEmpty() || valid) {
                    errorView.setVisibility(View.GONE);
                } else {
                    errorView.setText(getString(R.string.PSZ_RegexFiltersInvalidRegex) + ": " + err);
                    errorView.setVisibility(View.VISIBLE);
                }
            };
            validate.run();
            editText.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {}

                @Override
                public void afterTextChanged(Editable s) {
                    validate.run();
                }
            });
        });
        showDialog(dialog);
    }
}
