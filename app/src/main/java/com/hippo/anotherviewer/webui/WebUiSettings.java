/*
 * Copyright 2026 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.anotherviewer.webui;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.UUID;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Persists the WebUI server connection and sync state. Plays the same role as
 * {@link com.hippo.anotherviewer.smb.SmbSettings}. The bearer token is encrypted via
 * {@link WebUiCredentialStore}; everything else is plain preferences.
 */
public final class WebUiSettings {

    private static final String PREFS = "webui_settings";
    private static final String KEY_PROTOCOL = "protocol";
    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_LAST_SYNC_TIMESTAMP = "last_sync_timestamp";
    private static final String KEY_REMOTE_READ = "remote_read_enabled";

    /** 蜂窝（WWAN）下是否也尝试访问服务器；默认关（ADR-0007 D3）。 */
    private static final String KEY_CELLULAR_SYNC_ALLOWED = "cellular_sync_allowed";

    /** 配对网络指纹的按服务器（baseUrl）作用域后缀，见 {@link #pairedSubnet}。 */
    private static final String PAIRED_SUBNET_SUFFIX = ".paired_subnet";

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");

    private final Context appContext;
    private final SharedPreferences preferences;
    private final WebUiCredentialStore credentialStore;

    public WebUiSettings(Context context) {
        this.appContext = context.getApplicationContext();
        this.preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.credentialStore = new WebUiCredentialStore();
        // WP4-1 启动时序第一路：上限裁剪白名单的落盘通道在这里接线（另一路
        // 在 SiteDbWebUiSyncStore 构造器）。静态幂等守卫保证只注册一次；本
        // 调用不得创建 SiteDbWebUiSyncStore 实例，避免类初始化循环。
        SiteDbWebUiSyncStore.wireCapPrunedPersistence();
    }

    /**
     * Returns the saved connection, or {@code null} if the server has not been
     * configured (no host). A non-null config does not imply the token is valid.
     */
    @Nullable
    public WebUiConfig loadConfig() {
        String host = preferences.getString(KEY_HOST, "");
        if (TextUtils.isEmpty(host)) {
            return null;
        }
        String protocol = preferences.getString(KEY_PROTOCOL, WebUiConfig.PROTOCOL_HTTP);
        int port = preferences.getInt(KEY_PORT, WebUiConfig.DEFAULT_PORT);
        String username = preferences.getString(KEY_USERNAME, "");
        String token = credentialStore.load(preferences.getString(KEY_TOKEN, ""));
        return new WebUiConfig(protocol, host, port, username, token);
    }

    public boolean isConfigured() {
        return loadConfig() != null;
    }

    /**
     * Persists the connection. The supplied {@code token} is stored encrypted.
     * Call this after a successful login/connection test.
     *
     * <p>ADR-0007 D1：保存即重录「配对网络指纹」——换路由器/改子网本来就伴随
     * 修改服务器地址（用户口径），在这一刻记录当前 Wi-Fi 子网即可覆盖指纹
     * 失效场景，无需任何失效检测。不在 Wi-Fi 上时保留旧值（改为蜂窝/公网
     * 场景下旧指纹自然不匹配，由探测与慢节拍兜底）。
     */
    public void saveConfig(@NonNull WebUiConfig config) {
        SharedPreferences.Editor editor = preferences.edit()
                .putString(KEY_PROTOCOL, config.getProtocol())
                .putString(KEY_HOST, config.getHost())
                .putInt(KEY_PORT, config.getPort())
                .putString(KEY_USERNAME, config.getUsername())
                .putString(KEY_TOKEN, credentialStore.save(config.getToken()));
        String subnet = WebUiNetworkGate.currentWifiSubnet(appContext);
        if (subnet != null) {
            editor.putString(config.baseUrl() + PAIRED_SUBNET_SUFFIX, subnet);
        }
        editor.apply();
    }

    public void clearConfig() {
        WebUiConfig config = loadConfig();
        String deviceId = preferences.getString(KEY_DEVICE_ID, "");
        // The full clear wipes the connection and this file's per-server
        // scoped high-water marks. The engine's sync bookkeeping — snapshot /
        // pending key sets and the B9 push ledgers — lives in a separate prefs
        // file ({@link SiteDbWebUiSyncStore#PREFS}), so it is wiped separately
        // below by baseUrl prefix. Together both files reset, so a fresh
        // config starts from a clean full sync rather than a stale incremental
        // one.
        preferences.edit().clear().apply();
        if (!TextUtils.isEmpty(deviceId)) {
            // Keep a stable device identity across reconfiguration so the server
            // continues to recognise this device after it re-authenticates.
            preferences.edit().putString(KEY_DEVICE_ID, deviceId).apply();
        }
        if (config != null) {
            SiteDbWebUiSyncStore.clearServerState(appContext, config.baseUrl());
            revokeServerToken(config);
        }
    }

    /**
     * Best-effort logout: revokes the token on the server so it cannot be
     * replayed against the device's stored credentials. Fire-and-forget on a
     * background thread; failures are ignored and the server tolerates an
     * already-invalidated token. The config (and thus token) is captured before
     * the prefs are cleared, so the request still carries the old token.
     */
    private static void revokeServerToken(@NonNull WebUiConfig config) {
        String token = config.getToken();
        if (TextUtils.isEmpty(token)) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                Request request = new Request.Builder()
                        .url(config.baseUrl() + "/api/v1/auth/logout")
                        .header("Authorization", "Bearer " + token)
                        .post(RequestBody.create("", JSON_MEDIA))
                        .build();
                try (Response response = new OkHttpClient().newCall(request).execute()) {
                    // Best effort; outcome intentionally ignored.
                }
            } catch (Exception ignored) {
                // Fire-and-forget: never surface logout failures.
            }
        }, "webui-logout");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Stable per-install device identifier in the contract's
     * {@code {platform}-{uuid}} format (see sync-conflict-rules.md §7).
     */
    @NonNull
    public String deviceId() {
        String id = preferences.getString(KEY_DEVICE_ID, "");
        if (TextUtils.isEmpty(id)) {
            id = "android-" + UUID.randomUUID();
            preferences.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        return id;
    }

    /**
     * High-water mark used as the {@code since} value for the next pull,
     * scoped per server ({@code serverKey}, i.e. {@link WebUiConfig#baseUrl()}).
     * A missing scoped entry — including data written under the legacy
     * unscoped key — reads back as 0 so the first sync against that server is
     * a full pull, never a stale incremental one.
     */
    public long lastSyncTimestamp(@NonNull String serverKey) {
        return preferences.getLong(scopedKey(serverKey), 0L);
    }

    public void setLastSyncTimestamp(@NonNull String serverKey, long timestamp) {
        preferences.edit().putLong(scopedKey(serverKey), timestamp).apply();
    }

    /**
     * Legacy unscoped high-water mark, kept for callers that predate
     * per-server scoping (the preferences pull). New code must use the
     * {@code serverKey} overloads.
     */
    public long lastSyncTimestamp() {
        return preferences.getLong(KEY_LAST_SYNC_TIMESTAMP, 0L);
    }

    public void setLastSyncTimestamp(long timestamp) {
        preferences.edit().putLong(KEY_LAST_SYNC_TIMESTAMP, timestamp).apply();
    }

    /**
     * Scoped preference key, composed like the engine's per-server key sets
     * (see {@code SiteDbWebUiSyncStore}): {@code serverKey + suffix}. The
     * legacy unscoped {@link #KEY_LAST_SYNC_TIMESTAMP} key stays untouched, so
     * old data is never mistaken for this server's high-water mark.
     */
    private static String scopedKey(@NonNull String serverKey) {
        return serverKey + "." + KEY_LAST_SYNC_TIMESTAMP;
    }

    /**
     * Whether GalleryActivity should read galleries from the WebUI server
     * instead of EH directly (roadmap 2.4). Off by default; pages still stream
     * through the local SpiderDen cache. Tier-2 (browsing proxied via server,
     * ADR-0003 D3) implies it regardless of the manual switch.
     */
    public boolean remoteReadEnabled() {
        return preferences.getBoolean(KEY_REMOTE_READ, false) || clientTier() >= 2;
    }

    public void setRemoteReadEnabled(boolean enabled) {
        preferences.edit().putBoolean(KEY_REMOTE_READ, enabled).apply();
    }

    // ----- Wave-2 sync policy (ADR-0003 / contract v2 §8) -----

    private static final String KEY_CONFLICT_STRATEGY = "conflict_strategy";
    private static final String KEY_CLIENT_TIER = "client_tier";
    private static final String KEY_AUTO_SYNC_INTERVAL_SEC = "auto_sync_interval_sec";

    public static final String STRATEGY_DEVICE_PRIORITY = "device_priority";
    public static final String STRATEGY_LWW = "lww";
    public static final String STRATEGY_WEB_PRIORITY = "web_priority";

    /**
     * Conflict strategy (D1); invalid stored values fall back to the default.
     * WP5-4：默认值从 {@code device_priority} 改为 {@code lww} —— v4 服务器
     * 自己在服务端完成冲突裁决，客户端默认不再做平台优先级仲裁。A/C 均保留
     * 可选（旧版兼容，设置 UI 仍提供条目；常量与字符串值不动，仅默认与回退
     * 目标变为 lww）。
     */
    @NonNull
    public String conflictStrategy() {
        String value = preferences.getString(KEY_CONFLICT_STRATEGY, STRATEGY_LWW);
        if (STRATEGY_DEVICE_PRIORITY.equals(value) || STRATEGY_LWW.equals(value)
                || STRATEGY_WEB_PRIORITY.equals(value)) {
            return value;
        }
        return STRATEGY_LWW;
    }

    public void setConflictStrategy(@NonNull String strategy) {
        String value = STRATEGY_LWW;
        if (STRATEGY_DEVICE_PRIORITY.equals(strategy) || STRATEGY_LWW.equals(strategy)
                || STRATEGY_WEB_PRIORITY.equals(strategy)) {
            value = strategy;
        }
        preferences.edit().putString(KEY_CONFLICT_STRATEGY, value).apply();
    }

    /** Client behavior tier (D3), 0..3; out-of-range stored values fall back to 1. */
    public int clientTier() {
        // 默认 Tier-2：已配对服务器时所有访问经服务器转接（图片/页面/同步），
        // 用户可在 设置→高级 勾选「优先本地访问」改回直连（tier=1，同步腿照常）
        int tier = preferences.getInt(KEY_CLIENT_TIER, 2);
        return tier >= 0 && tier <= 3 ? tier : 1;
    }

    public void setClientTier(int tier) {
        preferences.edit().putInt(KEY_CLIENT_TIER, Math.max(0, Math.min(3, tier))).apply();
    }

    /**
     * Auto-sync interval seconds (D4); 0 = network-change only; negative clamps
     * to the default. WP5-4：默认 900→10 —— v4 的同步周期变廉价（无脏快路径
     * 不发 push），短周期（约 10s）让跨设备收敛更快；0 仍是「仅网络变化触发」，
     * 负值回退到默认 10。
     */
    public int autoSyncIntervalSec() {
        int value = preferences.getInt(KEY_AUTO_SYNC_INTERVAL_SEC, 10);
        return value >= 0 ? value : 10;
    }

    public void setAutoSyncIntervalSec(int seconds) {
        preferences.edit().putInt(KEY_AUTO_SYNC_INTERVAL_SEC, Math.max(0, seconds)).apply();
    }

    // ----- ADR-0007 网络归属（子网指纹 + 蜂窝门控） -----

    /**
     * 蜂窝（WWAN）下是否也尝试访问服务器。默认 false：无 Wi-Fi 时自动同步
     * 完全静默（零流量）——服务器在局域网内时蜂窝必不可达；服务器有公网
     * 地址的用户可在设置页开启。
     */
    public boolean cellularSyncAllowed() {
        return preferences.getBoolean(KEY_CELLULAR_SYNC_ALLOWED, false);
    }

    public void setCellularSyncAllowed(boolean allowed) {
        preferences.edit().putBoolean(KEY_CELLULAR_SYNC_ALLOWED, allowed).apply();
    }

    /**
     * 配对网络指纹：保存服务器地址那一刻本机 Wi-Fi 的 IPv4 子网
     * （如 {@code <lan-subnet>/24}），按 baseUrl 作用域存储。{@code null} =
     * 未记录（老配置升级 / 配对发生在蜂窝下）——门控按「异网络」处理并
     * 在首次证实可达时自愈补录。写入点只有 {@link #saveConfig}（自动重录）
     * 与门控的补录，不存在其它改绑路径。
     */
    @Nullable
    public String pairedSubnet(@NonNull String serverKey) {
        return preferences.getString(serverKey + PAIRED_SUBNET_SUFFIX, null);
    }

    public void setPairedSubnet(@NonNull String serverKey, @Nullable String subnet) {
        if (subnet == null) {
            preferences.edit().remove(serverKey + PAIRED_SUBNET_SUFFIX).apply();
        } else {
            preferences.edit().putString(serverKey + PAIRED_SUBNET_SUFFIX, subnet).apply();
        }
    }
}
