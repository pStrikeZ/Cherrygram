package uz.unnarsx.cherrygram.preferences;

import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.List;

import uz.unnarsx.cherrygram.chats.commentrelay.CommentRelayConfig;
import uz.unnarsx.cherrygram.chats.commentrelay.CommentRelayController;
import uz.unnarsx.cherrygram.preferences.helpers.SettingsHelper;

public class CommentRelayPreferencesEntry extends BaseCGPreferencesEntry {

    private static final int ROW_ENABLE = 1;
    private static final int ROW_RIGHT_ALIGN = 2;
    private static final int ROW_SHOW_ALT_NAME = 3;
    private static final int ROW_AGGREGATE_REPLIES = 6;
    private static final int ROW_EXCLUDED_ACCOUNTS = 4;
    private static final int ROW_VIEW_LOGS = 5;

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.PSZ_AccountRelayTitle);
    }

    private String formatExcludedSummary(CommentRelayConfig cfg) {
        int count = cfg.getExcludedUserIds().size();
        if (count == 0) {
            return getString(R.string.PSZ_AccountRelayExcludedNone);
        }
        return formatString(R.string.PSZ_AccountRelayExcludedCount, count);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        CommentRelayConfig cfg = CommentRelayController.getConfig();

        items.add(UItem.asHeader(getString(R.string.PSZ_AccountRelayTitle)));
        items.add(SettingsHelper.asSwitchCG(ROW_ENABLE, getString(R.string.PSZ_AccountRelayEnable))
                .setChecked(cfg.getEnabled()));
        items.add(SettingsHelper.asSwitchCG(ROW_RIGHT_ALIGN, getString(R.string.PSZ_AccountRelayRightAlign))
                .setChecked(cfg.getRightAlignRelayed()));
        if (cfg.getRightAlignRelayed()) {
            items.add(SettingsHelper.asSwitchCG(ROW_SHOW_ALT_NAME, getString(R.string.PSZ_AccountRelayShowAltName))
                    .setChecked(cfg.getShowAltNameInBubble()));
        }
        items.add(SettingsHelper.asSwitchCG(ROW_AGGREGATE_REPLIES, getString(R.string.PSZ_AccountRelayAggregateReplies))
                .setChecked(cfg.getAggregateReplies()));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(getString(R.string.PSZ_CommentRelayAccounts)));
        items.add(UItem.asButton(ROW_EXCLUDED_ACCOUNTS, getString(R.string.PSZ_AccountRelayExcludedAccounts), formatExcludedSummary(cfg)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(getString(R.string.PSZ_CommentRelayStatusLogs)));
        items.add(UItem.asButton(ROW_VIEW_LOGS, getString(R.string.PSZ_AccountRelayLogs)));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        CommentRelayConfig cfg = CommentRelayController.getConfig();
        if (item.id == ROW_ENABLE) {
            boolean next = !cfg.getEnabled();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    next, cfg.getRightAlignRelayed(), cfg.getShowAltNameInBubble(), cfg.getAggregateReplies(),
                    cfg.getExcludedUserIds(), cfg.getChatAccount(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_RIGHT_ALIGN) {
            boolean next = !cfg.getRightAlignRelayed();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), next, cfg.getShowAltNameInBubble(), cfg.getAggregateReplies(),
                    cfg.getExcludedUserIds(), cfg.getChatAccount(), cfg.getExcludeGroups()
            ));
            updateRows(true);
        } else if (item.id == ROW_SHOW_ALT_NAME) {
            boolean next = !cfg.getShowAltNameInBubble();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getRightAlignRelayed(), next, cfg.getAggregateReplies(),
                    cfg.getExcludedUserIds(), cfg.getChatAccount(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_AGGREGATE_REPLIES) {
            boolean next = !cfg.getAggregateReplies();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getRightAlignRelayed(), cfg.getShowAltNameInBubble(), next,
                    cfg.getExcludedUserIds(), cfg.getChatAccount(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_EXCLUDED_ACCOUNTS) {
            showExcludedAccountsDialog();
        } else if (item.id == ROW_VIEW_LOGS) {
            showLogsDialog();
        }
    }

    private void showExcludedAccountsDialog() {
        Context context = getParentActivity();
        if (context == null) return;

        CommentRelayConfig cfg = CommentRelayController.getConfig();
        List<Long> userIds = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<Boolean> checked = new ArrayList<>();

        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            UserConfig uc = UserConfig.getInstance(i);
            if (uc.isClientActivated() && uc.getCurrentUser() != null) {
                TLRPC.User u = uc.getCurrentUser();
                userIds.add(u.id);
                labels.add(UserObject.getUserName(u) + " (" + u.id + ")");
                checked.add(cfg.getExcludedUserIds().contains(u.id));
            }
        }
        if (userIds.isEmpty()) return;

        boolean[] selected = new boolean[labels.size()];
        android.widget.LinearLayout container = new android.widget.LinearLayout(context);
        container.setOrientation(android.widget.LinearLayout.VERTICAL);
        for (int i = 0; i < labels.size(); i++) {
            final int idx = i;
            selected[i] = checked.get(i);
            org.telegram.ui.Cells.CheckBoxCell cell = new org.telegram.ui.Cells.CheckBoxCell(context, 1, getResourceProvider());
            cell.setBackgroundDrawable(Theme.getSelectorDrawable(false));
            cell.setText(labels.get(i), "", selected[i], false);
            cell.setPadding(AndroidUtilities.dp(8), 0, AndroidUtilities.dp(8), 0);
            cell.setOnClickListener(v -> {
                selected[idx] = !selected[idx];
                cell.setChecked(selected[idx], true);
            });
            container.addView(cell);
        }
        ScrollView scrollView = new ScrollView(context);
        scrollView.addView(container);

        AlertDialog.Builder builder = new AlertDialog.Builder(context, getResourceProvider());
        builder.setTitle(getString(R.string.PSZ_AccountRelayExcludedAccounts));
        builder.setView(scrollView);
        builder.setPositiveButton(getString(R.string.OK), (dialog, which) -> {
            List<Long> nextExcluded = new ArrayList<>();
            for (int i = 0; i < userIds.size(); i++) {
                if (selected[i]) {
                    nextExcluded.add(userIds.get(i));
                }
            }
            CommentRelayConfig cur = CommentRelayController.getConfig();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cur.getEnabled(), cur.getRightAlignRelayed(), cur.getShowAltNameInBubble(), cur.getAggregateReplies(),
                    nextExcluded, cur.getChatAccount(), cur.getExcludeGroups()
            ));
            updateRows(true);
        });
        builder.setNegativeButton(getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void showLogsDialog() {
        Context context = getParentActivity();
        if (context == null) return;

        String logs = CommentRelayController.readRecentLogs(30);
        if (logs.isEmpty()) {
            logs = getString(R.string.PSZ_AccountRelayLogsEmpty);
        }

        ScrollView scrollView = new ScrollView(context);
        TextView tv = new TextView(context);
        tv.setText(logs);
        tv.setTextSize(12);
        tv.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        int pad = AndroidUtilities.dp(18);
        tv.setPadding(pad, pad / 2, pad, pad / 2);
        tv.setTextIsSelectable(true);
        scrollView.addView(tv);

        AlertDialog.Builder builder = new AlertDialog.Builder(context, getResourceProvider());
        builder.setTitle(getString(R.string.PSZ_AccountRelayLogs));
        builder.setView(scrollView);
        builder.setPositiveButton(getString(R.string.OK), null);
        showDialog(builder.create());
    }
}
