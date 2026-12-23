/**
 * This is the source code of Cherrygram for Android.
 *
 * We do not and cannot prevent the use of our code,
 * but be respectful and credit the original author.
 *
 * Copyright github.com/arsLan4k1390, 2022-2026.
 *
 * Licensed under the GNU GPL v. 3 or later, with the additional terms
 * in ADDITIONAL_TERMS.md at the root of the repository.
 */

package uz.unnarsx.cherrygram.core.updater;

import android.os.Build;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import uz.unnarsx.cherrygram.core.CherrygramLogger;
import uz.unnarsx.cherrygram.core.helpers.CGResourcesHelper;

public class UpdateHelper extends BaseRemoteHelper {

    private static final String GITHUB_LATEST_RELEASE_API = "https://api.github.com/repos/pStrikeZ/Cherrygram/releases/latest";

    public static final long updateCheckInterval = 3600000L; // 1 hour

    public static volatile long lastRemoteApkSize = 0L;
    public static volatile String lastReleaseHtmlUrl = "https://github.com/pStrikeZ/Cherrygram/releases/latest";

    public static UpdateHelper getInstance() {
        return InstanceHolder.instance;
    }

    @Override
    protected void onError(String text, Delegate delegate) {
        if (delegate != null) {
            delegate.onTLResponse(null, text);
        }
    }

    @Override
    protected String getTag() {
        return "updateRelease";
    }

    public static boolean isNew(String currentVersion, String newVersion) {
        if (TextUtils.isEmpty(currentVersion) || TextUtils.isEmpty(newVersion)) {
            return false;
        }
        String[] current = currentVersion.split("\\.");
        String[] latest = newVersion.split("\\.");
        return compareVersions(current, latest) < 0;
    }

    private static int compareVersions(String[] a, String[] b) {
        int length = Math.max(a.length, b.length);
        for (int i = 0; i < length; i++) {
            int v1 = i < a.length ? Utilities.parseInt(a[i]) : 0;
            int v2 = i < b.length ? Utilities.parseInt(b[i]) : 0;
            if (v1 != v2) {
                return Integer.compare(v1, v2);
            }
        }
        return 0;
    }

    private static String extractNumericVersion(String tag) {
        if (tag == null) return "";
        String cleaned = tag.trim();
        if (cleaned.startsWith("v") || cleaned.startsWith("V")) {
            cleaned = cleaned.substring(1);
        }
        int dash = cleaned.indexOf('-');
        return dash >= 0 ? cleaned.substring(0, dash) : cleaned;
    }

    private static String extractShortHash(String tag) {
        if (tag == null) return "";
        int dash = tag.lastIndexOf('-');
        if (dash >= 0 && dash + 1 < tag.length()) {
            String suffix = tag.substring(dash + 1).trim();
            if (suffix.matches("[0-9a-fA-F]{7,40}")) {
                return suffix.toLowerCase();
            }
        }
        return "";
    }

    private static JSONObject pickBestApkAsset(JSONArray assets) {
        if (assets == null || assets.length() == 0) return null;
        JSONObject universal = null;
        JSONObject firstApk = null;
        for (String abi : Build.SUPPORTED_ABIS) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name", "");
                if (!name.endsWith(".apk")) continue;
                if (firstApk == null) firstApk = asset;
                if (name.contains(abi)) {
                    return asset;
                }
                if (name.contains("universal")) {
                    universal = asset;
                }
            }
        }
        return universal != null ? universal : firstApk;
    }

    public void checkNewVersionAvailable(Delegate delegate) {
        checkNewVersionAvailable(delegate, false);
    }

    public void checkNewVersionAvailable(Delegate delegate, boolean updateAlways) {
        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(GITHUB_LATEST_RELEASE_API);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "Cherrygram-pStrikeZ-Mod");

                int code = conn.getResponseCode();
                if (code == 404) {
                    // No GitHub Releases published yet
                    if (delegate != null) delegate.onTLResponse(null, null);
                    return;
                }
                if (code != 200) {
                    onError("GitHub API HTTP " + code, delegate);
                    return;
                }

                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }

                JSONObject release = new JSONObject(sb.toString());
                if (release.optBoolean("draft", false)) {
                    if (delegate != null) delegate.onTLResponse(null, null);
                    return;
                }

                String tagName = release.optString("tag_name", "").trim();
                String htmlUrl = release.optString("html_url", "https://github.com/pStrikeZ/Cherrygram/releases/latest");
                String publishedAt = release.optString("published_at", "");
                String body = release.optString("body", "");
                JSONArray assets = release.optJSONArray("assets");
                JSONObject apkAsset = pickBestApkAsset(assets);

                String remoteNumVer = extractNumericVersion(tagName);
                String remoteHash = extractShortHash(tagName);
                String localNumVer = CGResourcesHelper.getCherryVersion();
                String localHash = BuildConfig.GIT_COMMIT_HASH != null ? BuildConfig.GIT_COMMIT_HASH.toLowerCase() : "";

                int cmp = compareVersions(localNumVer.split("\\."), remoteNumVer.split("\\."));
                boolean shouldUpdate = updateAlways
                        || cmp < 0
                        || (cmp == 0 && !remoteHash.isEmpty() && !localHash.startsWith(remoteHash));

                if (!shouldUpdate || apkAsset == null) {
                    if (delegate != null) delegate.onTLResponse(null, null);
                    return;
                }

                String apkUrl = apkAsset.optString("browser_download_url", htmlUrl);
                long apkSize = apkAsset.optLong("size", 0L);
                lastRemoteApkSize = apkSize;
                lastReleaseHtmlUrl = htmlUrl;

                TLRPC.TL_help_appUpdate update = new TLRPC.TL_help_appUpdate();
                update.version = tagName.startsWith("v") || tagName.startsWith("V") ? tagName.substring(1) : tagName;
                update.build_flavor = "Standalone";
                update.release_date = publishedAt.length() >= 10 ? publishedAt.substring(0, 10) : publishedAt;
                update.can_not_skip = false;
                update.url = apkUrl;
                update.flags |= 4;
                update.text = !TextUtils.isEmpty(body) ? body : ("New release " + tagName);
                update.entities = new java.util.ArrayList<>();

                if (delegate != null) {
                    delegate.onTLResponse(update, null);
                }
            } catch (Throwable e) {
                CherrygramLogger.e(e);
                onError(e.getMessage() != null ? e.getMessage() : "Update check failed", delegate);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    private static final class InstanceHolder {
        private static final UpdateHelper instance = new UpdateHelper();
    }

    public static class Update {
        public String build_flavor;
        public String release_date;
        public Boolean canNotSkip;
        public String version;
        public Integer versionCode;
        public Integer sticker;
        public Integer message;
        public Map<String, Integer> document;
        public String url;

        public Update(String build_flavor, String release_date, Boolean canNotSkip, String version, int versionCode, int sticker, int message, Map<String, Integer> document, String url) {
            this.build_flavor = build_flavor;
            this.release_date = release_date;
            this.canNotSkip = canNotSkip;
            this.version = version;
            this.versionCode = versionCode;
            this.sticker = sticker;
            this.message = message;
            this.document = document;
            this.url = url;
        }
    }
}
