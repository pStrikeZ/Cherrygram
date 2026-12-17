package uz.unnarsx.cherrygram.preferences;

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
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;

import java.util.ArrayList;
import java.util.List;

import uz.unnarsx.cherrygram.chats.commentrelay.CommentRelayConfig;
import uz.unnarsx.cherrygram.chats.commentrelay.CommentRelayController;
import uz.unnarsx.cherrygram.preferences.helpers.SettingsHelper;

public class CommentRelayPreferencesEntry extends BaseCGPreferencesEntry {

    private static final int ROW_MAIN_ACCOUNT = 1;
    private static final int ROW_ALT_ACCOUNT = 2;
    private static final int ROW_ENABLE = 3;
    private static final int ROW_AUTO_COMMENTS = 4;
    private static final int ROW_ONLY_JOIN_TO_SEND = 5;
    private static final int ROW_SKIP_ADMIN_GROUPS = 6;
    private static final int ROW_ONLY_RIGHT_IN_COMMENTS = 7;
    private static final int ROW_SHOW_ALT_NAME = 8;
    private static final int ROW_VIEW_LOGS = 9;

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.PSZ_CommentRelay);
    }

    private String formatAccountName(long userId) {
        if (userId == 0L) {
            return getString(R.string.PSZ_CommentRelayNotSet);
        }
        int acc = CommentRelayController.findAccountNumByUserId(userId);
        if (acc >= 0) {
            TLRPC.User u = UserConfig.getInstance(acc).getCurrentUser();
            if (u != null) {
                return UserObject.getUserName(u) + " (" + userId + ")";
            }
        }
        return String.valueOf(userId);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        CommentRelayConfig cfg = CommentRelayController.getConfig();

        items.add(UItem.asHeader(getString(R.string.PSZ_CommentRelayAccounts)));
        items.add(UItem.asButton(ROW_MAIN_ACCOUNT, getString(R.string.PSZ_CommentRelayMainAccount), formatAccountName(cfg.getMainUserId())));
        items.add(UItem.asButton(ROW_ALT_ACCOUNT, getString(R.string.PSZ_CommentRelayAltAccount), formatAccountName(cfg.getAltUserId())));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(getString(R.string.PSZ_CommentRelayOptions)));
        items.add(SettingsHelper.asSwitchCG(ROW_ENABLE, getString(R.string.PSZ_CommentRelayEnable))
                .setChecked(cfg.getEnabled()));
        items.add(SettingsHelper.asSwitchCG(ROW_AUTO_COMMENTS, getString(R.string.PSZ_CommentRelayAutoComments))
                .setChecked(cfg.getAutoComments()));
        items.add(SettingsHelper.asSwitchCG(ROW_ONLY_JOIN_TO_SEND, getString(R.string.PSZ_CommentRelayOnlyJoinToSend))
                .setChecked(cfg.getOnlyJoinToSend()));
        items.add(SettingsHelper.asSwitchCG(ROW_SKIP_ADMIN_GROUPS, getString(R.string.PSZ_CommentRelaySkipAdminGroups))
                .setChecked(cfg.getSkipAdminGroups()));
        items.add(SettingsHelper.asSwitchCG(ROW_ONLY_RIGHT_IN_COMMENTS, getString(R.string.PSZ_CommentRelayOnlyRightInComments))
                .setChecked(cfg.getOnlyRightInComments()));
        items.add(SettingsHelper.asSwitchCG(ROW_SHOW_ALT_NAME, getString(R.string.PSZ_CommentRelayShowAltName))
                .setChecked(cfg.getShowAltNameInBubble()));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(getString(R.string.PSZ_CommentRelayStatusLogs)));
        items.add(UItem.asButton(ROW_VIEW_LOGS, getString(R.string.PSZ_CommentRelayViewLogs)));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        CommentRelayConfig cfg = CommentRelayController.getConfig();
        if (item.id == ROW_MAIN_ACCOUNT) {
            showAccountPicker(true);
        } else if (item.id == ROW_ALT_ACCOUNT) {
            showAccountPicker(false);
        } else if (item.id == ROW_ENABLE) {
            boolean next = !cfg.getEnabled();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    next, cfg.getMainUserId(), cfg.getAltUserId(), cfg.getAutoComments(),
                    cfg.getOnlyJoinToSend(), cfg.getSkipAdminGroups(), cfg.getOnlyRightInComments(),
                    cfg.getShowAltNameInBubble(), cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_AUTO_COMMENTS) {
            boolean next = !cfg.getAutoComments();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getMainUserId(), cfg.getAltUserId(), next,
                    cfg.getOnlyJoinToSend(), cfg.getSkipAdminGroups(), cfg.getOnlyRightInComments(),
                    cfg.getShowAltNameInBubble(), cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_ONLY_JOIN_TO_SEND) {
            boolean next = !cfg.getOnlyJoinToSend();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getMainUserId(), cfg.getAltUserId(), cfg.getAutoComments(),
                    next, cfg.getSkipAdminGroups(), cfg.getOnlyRightInComments(),
                    cfg.getShowAltNameInBubble(), cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_SKIP_ADMIN_GROUPS) {
            boolean next = !cfg.getSkipAdminGroups();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getMainUserId(), cfg.getAltUserId(), cfg.getAutoComments(),
                    cfg.getOnlyJoinToSend(), next, cfg.getOnlyRightInComments(),
                    cfg.getShowAltNameInBubble(), cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_ONLY_RIGHT_IN_COMMENTS) {
            boolean next = !cfg.getOnlyRightInComments();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getMainUserId(), cfg.getAltUserId(), cfg.getAutoComments(),
                    cfg.getOnlyJoinToSend(), cfg.getSkipAdminGroups(), next,
                    cfg.getShowAltNameInBubble(), cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_SHOW_ALT_NAME) {
            boolean next = !cfg.getShowAltNameInBubble();
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), cfg.getMainUserId(), cfg.getAltUserId(), cfg.getAutoComments(),
                    cfg.getOnlyJoinToSend(), cfg.getSkipAdminGroups(), cfg.getOnlyRightInComments(),
                    next, cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            SettingsHelper.updateCheckState(view, next);
        } else if (item.id == ROW_VIEW_LOGS) {
            showLogsDialog();
        }
    }

    private void showAccountPicker(boolean isMain) {
        Context context = getParentActivity();
        if (context == null) return;

        List<Long> userIds = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < UserConfig.MAX_ACCOUNT_COUNT; i++) {
            UserConfig uc = UserConfig.getInstance(i);
            if (uc.isClientActivated() && uc.getCurrentUser() != null) {
                TLRPC.User u = uc.getCurrentUser();
                userIds.add(u.id);
                labels.add(UserObject.getUserName(u) + " (" + u.id + ")");
            }
        }
        if (userIds.isEmpty()) return;

        AlertDialog.Builder builder = new AlertDialog.Builder(context, getResourceProvider());
        builder.setTitle(isMain
                ? getString(R.string.PSZ_CommentRelayMainAccount)
                : getString(R.string.PSZ_CommentRelayAltAccount));
        builder.setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> {
            long chosenId = userIds.get(which);
            CommentRelayConfig cfg = CommentRelayController.getConfig();
            long nextMain = isMain ? chosenId : cfg.getMainUserId();
            long nextAlt = isMain ? cfg.getAltUserId() : chosenId;
            if (nextMain != 0L && nextMain == nextAlt) {
                BulletinFactory.of(this).createErrorBulletin(getString(R.string.PSZ_CommentRelaySameAccountError)).show();
                return;
            }
            CommentRelayController.setConfig(new CommentRelayConfig(
                    cfg.getEnabled(), nextMain, nextAlt, cfg.getAutoComments(),
                    cfg.getOnlyJoinToSend(), cfg.getSkipAdminGroups(), cfg.getOnlyRightInComments(),
                    cfg.getShowAltNameInBubble(), cfg.getChatMode(), cfg.getGroups(), cfg.getExcludeGroups()
            ));
            updateRows(true);
        });
        showDialog(builder.create());
    }

    private void showLogsDialog() {
        Context context = getParentActivity();
        if (context == null) return;

        String logs = CommentRelayController.readRecentLogs(30);
        if (logs.isEmpty()) {
            logs = getString(R.string.PSZ_CommentRelayNoLogs);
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
        builder.setTitle(getString(R.string.PSZ_CommentRelayViewLogs));
        builder.setView(scrollView);
        builder.setPositiveButton(getString(R.string.OK), null);
        showDialog(builder.create());
    }
}
