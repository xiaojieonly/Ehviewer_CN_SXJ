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

package com.hippo.anotherviewer.ui.fragment;

import android.app.ProgressDialog;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.SwitchPreferenceCompat;

import com.hippo.anotherviewer.R;
import com.hippo.anotherviewer.webui.PreferenceSyncHelper;
import com.hippo.anotherviewer.webui.WebUiApiClient;
import com.hippo.anotherviewer.webui.WebUiAutoSyncScheduler;
import com.hippo.anotherviewer.webui.WebUiConfig;
import com.hippo.anotherviewer.webui.WebUiNetworkGate;
import com.hippo.anotherviewer.webui.WebUiSettings;
import com.hippo.anotherviewer.webui.WebUiSyncEngine;
import com.hippo.anotherviewer.webui.WebUiSyncModels;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Settings screen for connecting to the WebUI companion server and running
 * timestamp-incremental sync. Mirrors the SMB configure dialog flow in
 * {@link DownloadFragment}: a single "configure" preference opens a dialog,
 * connection work runs on a background executor and posts results to the main
 * thread via a {@link Handler}.
 */
public class WebUiSyncFragment extends PreferenceFragmentCompat {

    private static final String KEY_CONFIGURE = "webui_configure";
    private static final String KEY_STATUS = "webui_status";
    private static final String KEY_NETWORK_STATE = "webui_network_state";
    private static final String KEY_SYNC_NOW = "webui_sync_now";
    private static final String KEY_REMOTE_READ = "webui_remote_read";
    private static final String KEY_CONFLICT_STRATEGY = "webui_conflict_strategy";
    private static final String KEY_AUTO_SYNC_INTERVAL = "webui_auto_sync_interval";
    private static final String KEY_AUTO_UPLOAD = "webui_auto_upload";
    private static final String KEY_CELLULAR_SYNC = "webui_cellular_sync";
    private static final String KEY_PAIR = "webui_pair";
    private static final String KEY_UNPAIR = "webui_unpair";
    private static final String KEY_SYNC_PREFERENCES = "webui_sync_preferences";
    private static final String KEY_PULL_PREFERENCES = "webui_pull_preferences";

    // 下载自动上传开关的存储契约：与 WebUiSettings.PREFS / upload 泳道的
    // AutoUploadPrefs 严格一致（prefs 文件 "webui_settings"、布尔键
    // "webui_auto_upload"、默认 true）。两处均不在本文件所有权内，故镜像
    // 字面量并以注释锚定契约，改动需三处同步。
    private static final String AUTO_UPLOAD_PREFS = "webui_settings";
    private static final String AUTO_UPLOAD_KEY = "webui_auto_upload";

    private Preference mConfigure;
    private Preference mStatus;
    private Preference mNetworkState;
    private Preference mSyncNow;
    private Preference mSyncPreferences;
    private Preference mPullPreferences;
    private Preference mUnpair;

    private ExecutorService mExecutor;
    private Handler mMainHandler;
    private boolean mSyncInProgress;

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        setPreferencesFromResource(R.xml.webui_sync_settings, rootKey);
        mExecutor = Executors.newCachedThreadPool();
        mMainHandler = new Handler(Looper.getMainLooper());

        mConfigure = findPreference(KEY_CONFIGURE);
        mStatus = findPreference(KEY_STATUS);
        mNetworkState = findPreference(KEY_NETWORK_STATE);
        mSyncNow = findPreference(KEY_SYNC_NOW);
        mSyncPreferences = findPreference(KEY_SYNC_PREFERENCES);
        mPullPreferences = findPreference(KEY_PULL_PREFERENCES);
        mUnpair = findPreference(KEY_UNPAIR);

        if (mConfigure != null) {
            mConfigure.setOnPreferenceClickListener(p -> {
                showConfigureDialog();
                return true;
            });
        }
        if (mStatus != null) {
            mStatus.setOnPreferenceClickListener(p -> {
                refreshStatus();
                return true;
            });
        }
        if (mNetworkState != null) {
            // ADR-0007：点击 = 用户主动重试——豁免网络归属门控跑一轮（例如
            // 身处异网络但想手动碰一次运气），几秒后回读一次归属状态刷新文案。
            mNetworkState.setOnPreferenceClickListener(p -> {
                Context context = requireContext().getApplicationContext();
                WebUiAutoSyncScheduler.retryNow(context);
                updateNetworkStateSummary();
                Handler handler = mMainHandler;
                if (handler != null) {
                    handler.postDelayed(this::updateNetworkStateSummary, 5000);
                }
                return true;
            });
        }
        if (mSyncNow != null) {
            mSyncNow.setOnPreferenceClickListener(p -> {
                syncNow();
                return true;
            });
        }

        Preference pair = findPreference(KEY_PAIR);
        if (pair != null) {
            pair.setOnPreferenceClickListener(p -> {
                showPairDialog();
                return true;
            });
        }
        if (mSyncPreferences != null) {
            mSyncPreferences.setOnPreferenceClickListener(p -> {
                syncPreferences();
                return true;
            });
        }
        if (mPullPreferences != null) {
            mPullPreferences.setOnPreferenceClickListener(p -> {
                pullPreferences();
                return true;
            });
        }
        if (mUnpair != null) {
            mUnpair.setOnPreferenceClickListener(p -> {
                showUnpairDialog();
                return true;
            });
        }

        // Wave-2 advanced sync panel (ADR-0003 D1/D3/D4). Everything below —
        // including the roadmap §2.4 remote reading toggle — persists through
        // one WebUiSettings instance (custom prefs file, like the credential
        // store), so the preferences themselves stay non-persistent.
        WebUiSettings policySettings = new WebUiSettings(requireContext());

        // Remote reading toggle (roadmap §2.4). Tier-2 implies remote reading
        // (WebUiSettings.remoteReadEnabled), so while tier >= 2 the switch
        // shows the forced-on state and is disabled to avoid the impression
        // that unchecking it could take effect.
        SwitchPreferenceCompat remoteRead = findPreference(KEY_REMOTE_READ);
        if (remoteRead != null) {
            remoteRead.setPersistent(false);
            remoteRead.setOnPreferenceChangeListener((pref, newValue) -> {
                policySettings.setRemoteReadEnabled(Boolean.TRUE.equals(newValue));
                return true;
            });
            updateRemoteReadForTier(remoteRead, policySettings);
        }
        ListPreference strategy = findPreference(KEY_CONFLICT_STRATEGY);
        if (strategy != null) {
            // entries 重排 lww 在首：默认策略翻转为 lww（WebUiSettings 侧），
            // 列表把推荐项放第一位，兼容策略殿后。
            strategy.setEntries(new CharSequence[]{
                    getString(R.string.settings_webui_strategy_lww),
                    getString(R.string.settings_webui_strategy_device_priority),
                    getString(R.string.settings_webui_strategy_web_priority)});
            strategy.setEntryValues(new CharSequence[]{
                    WebUiSettings.STRATEGY_LWW,
                    WebUiSettings.STRATEGY_DEVICE_PRIORITY,
                    WebUiSettings.STRATEGY_WEB_PRIORITY});
            strategy.setValue(policySettings.conflictStrategy());
            strategy.setPersistent(false);
            strategy.setOnPreferenceChangeListener((pref, newValue) -> {
                policySettings.setConflictStrategy((String) newValue);
                strategy.setValue((String) newValue);
                updateStrategySummary(strategy);
                return true;
            });
            updateStrategySummary(strategy);
        }
        EditTextPreference interval = findPreference(KEY_AUTO_SYNC_INTERVAL);
        if (interval != null) {
            interval.setText(String.valueOf(policySettings.autoSyncIntervalSec()));
            interval.setPersistent(false);
            interval.setOnPreferenceChangeListener((pref, newValue) -> {
                try {
                    int seconds = Integer.parseInt(((String) newValue).trim());
                    if (seconds < 0) return false;
                    policySettings.setAutoSyncIntervalSec(seconds);
                    // Keep the stored text in step with the persisted value so
                    // the dialog never reopens on a stale number.
                    interval.setText(String.valueOf(seconds));
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            });
        }

        // 下载自动上传开关：本体 setPersistent(false)（androidx preference 的
        // 持久化与手工 prefs 双写会漂移），初始与变更直连 webui_settings prefs
        // 的布尔键，契约见 AUTO_UPLOAD_PREFS/AUTO_UPLOAD_KEY 常量注释。upload
        // 泳道的调度读取同一键，本页只负责展示与写入。
        SwitchPreferenceCompat autoUpload = findPreference(KEY_AUTO_UPLOAD);
        if (autoUpload != null) {
            autoUpload.setPersistent(false);
            android.content.SharedPreferences uploadPrefs =
                    requireContext().getSharedPreferences(AUTO_UPLOAD_PREFS, Context.MODE_PRIVATE);
            autoUpload.setChecked(uploadPrefs.getBoolean(AUTO_UPLOAD_KEY, true));
            autoUpload.setOnPreferenceChangeListener((pref, newValue) -> {
                uploadPrefs.edit()
                        .putBoolean(AUTO_UPLOAD_KEY, Boolean.TRUE.equals(newValue))
                        .apply();
                return true;
            });
        }

        // 蜂窝门控开关（ADR-0007 D3）：默认关——无 Wi-Fi 时同步完全静默（零
        // 流量）；直写 webui_settings 的 cellular_sync_allowed 布尔键。变更即
        // 唤醒调度器重评（静默态可能已停排周期腿）。
        SwitchPreferenceCompat cellularSync = findPreference(KEY_CELLULAR_SYNC);
        if (cellularSync != null) {
            cellularSync.setPersistent(false);
            cellularSync.setChecked(policySettings.cellularSyncAllowed());
            cellularSync.setOnPreferenceChangeListener((pref, newValue) -> {
                policySettings.setCellularSyncAllowed(Boolean.TRUE.equals(newValue));
                WebUiAutoSyncScheduler.notifySettingsChanged(requireContext().getApplicationContext());
                updateNetworkStateSummary();
                return true;
            });
        }

        updateConfigureSummary();
        updateLastSyncSummary();
        updateNetworkStateSummary();
    }

    @Override
    public void onResume() {
        super.onResume();
        // 回到页面时刷新网络归属状态行（离开期间网络环境可能已变）。
        updateNetworkStateSummary();
    }

    /**
     * 网络归属状态行（ADR-0007）：把门控状态映射成用户可读文案。UI 只呈现
     * 归属类别，不显示任何网络名称/地址细节（应用敏感，且 SSID 读取需要
     * 定位权限——本设计零新增权限）。
     */
    private void updateNetworkStateSummary() {
        if (mNetworkState == null || !isAdded()) return;
        mNetworkState.setSummary(getString(networkStateSummaryRes(
                WebUiNetworkGate.peekState(requireContext().getApplicationContext()))));
    }

    /** 门控状态 → 文案资源（包私有供单测钉映射完备性）。 */
    static int networkStateSummaryRes(WebUiNetworkGate.State state) {
        switch (state) {
            case PAIRED_NETWORK:
                return R.string.settings_webui_network_paired;
            case OTHER_NETWORK_REACHABLE:
                return R.string.settings_webui_network_other_reachable;
            case OTHER_NETWORK:
                return R.string.settings_webui_network_other;
            case MOBILE_NETWORK:
                return R.string.settings_webui_network_mobile;
            case SERVER_UNREACHABLE:
                return R.string.settings_webui_network_unreachable;
            case SILENT_CELLULAR:
                return R.string.settings_webui_network_silent_cellular;
            case SILENT_OFFLINE:
                return R.string.settings_webui_network_offline;
            default:
                return R.string.settings_webui_network_unknown;
        }
    }

    /** D2 disclosure: the strategy is App-authoritative; WebUI edits get overwritten. */
    private void updateStrategySummary(ListPreference strategy) {
        int index = strategy.findIndexOfValue(strategy.getValue());
        CharSequence label = index >= 0 ? strategy.getEntries()[index] : "";
        strategy.setSummary(label + " — " + getString(R.string.settings_webui_strategy_d2_hint));
    }

    /**
     * Selected tier label plus the standing description, mirroring the
     * strategy row. Tier-3 carries the deferred-wave note (the ListPreference
     * dialog cannot grey out a single entry, so the label's "（押后）" marker,
     * this summary and a pick-time toast carry the disclosure instead).
     */

    /**
     * Tier-2 implies remote reading, so at tier >= 2 the switch reflects the
     * forced-on effective state and is disabled; below tier 2 it is editable
     * and shows the stored value.
     */
    private void updateRemoteReadForTier(SwitchPreferenceCompat remoteRead, WebUiSettings settings) {
        boolean forcedByTier = settings.clientTier() >= 2;
        remoteRead.setChecked(settings.remoteReadEnabled());
        remoteRead.setEnabled(!forcedByTier);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (mExecutor != null) {
            mExecutor.shutdownNow();
            mExecutor = null;
        }
    }

    private void updateConfigureSummary() {
        if (mConfigure == null) return;
        WebUiConfig config = new WebUiSettings(requireContext()).loadConfig();
        if (config == null) {
            mConfigure.setSummary(R.string.settings_webui_not_configured);
        } else {
            mConfigure.setSummary(getString(R.string.settings_webui_configured, config.displayAddress()));
        }
        // 解除配对入口与配置状态联动：置灰而非隐藏（可发现性更好），
        // 避免用户在未配置时点进一个必然空操作的流程。
        if (mUnpair != null) {
            mUnpair.setEnabled(unpairAvailable(config));
        }
    }

    /** 解除配对入口仅在已配置服务器时可用（包私有供单测）。 */
    static boolean unpairAvailable(@Nullable WebUiConfig config) {
        return config != null;
    }

    /**
     * 解除配对：确认后后台执行 {@link WebUiSettings#clearConfig()}（内含按
     * baseUrl 清空同步状态分片、向服务器注销令牌的网络调用），完成后回主线程
     * 刷新两处 summary 并提示。runnable 内 {@code isAdded()} 防泄漏——后台
     * 执行期间 Fragment 可能已销毁。
     */
    private void showUnpairDialog() {
        final WebUiConfig config = new WebUiSettings(requireContext()).loadConfig();
        if (!unpairAvailable(config)) {
            return;
        }
        final Context appContext = requireContext().getApplicationContext();
        new AlertDialog.Builder(requireActivity())
                .setTitle(R.string.settings_webui_unpair)
                .setMessage(R.string.settings_webui_unpair_confirm)
                .setPositiveButton(R.string.settings_webui_unpair, (dialog, which) -> {
                    ExecutorService executor = mExecutor;
                    Handler handler = mMainHandler;
                    if (executor == null || handler == null) return;
                    executor.execute(() -> {
                        new WebUiSettings(appContext).clearConfig();
                        handler.post(() -> {
                            // 后台任务期间 Fragment 可能已 detach：先判 isAdded。
                            if (!isAdded()) return;
                            updateConfigureSummary();
                            updateLastSyncSummary();
                            Toast.makeText(requireActivity(),
                                    R.string.settings_webui_unpair_done, Toast.LENGTH_LONG).show();
                        });
                    });
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void updateLastSyncSummary() {
        if (mSyncNow == null) return;
        WebUiSettings settings = new WebUiSettings(requireContext());
        WebUiConfig config = settings.loadConfig();
        long last = config != null ? settings.lastSyncTimestamp(config.baseUrl()) : 0L;
        if (last <= 0) {
            mSyncNow.setSummary(R.string.settings_webui_sync_now_summary);
        } else {
            mSyncNow.setSummary(getString(R.string.settings_webui_last_sync,
                    java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(last))));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Configure dialog
    // ---------------------------------------------------------------------------------------------

    private void showConfigureDialog() {
        WebUiConfig existing = new WebUiSettings(requireContext()).loadConfig();

        LinearLayout layout = new LinearLayout(requireActivity());
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = getResources().getDimensionPixelSize(R.dimen.dialog_padding_top_material);
        layout.setPadding(padding, padding, padding, padding);

        Spinner protocol = new Spinner(requireActivity());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(requireActivity(),
                android.R.layout.simple_spinner_item, new String[]{"http", "https"});
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        protocol.setAdapter(adapter);
        if (existing != null && WebUiConfig.PROTOCOL_HTTPS.equals(existing.getProtocol())) {
            protocol.setSelection(1);
        }
        layout.addView(protocol);

        EditText host = addField(layout, R.string.settings_webui_host,
                existing != null ? existing.getHost() : "");
        EditText port = addField(layout, R.string.settings_webui_port,
                existing != null ? String.valueOf(existing.getPort()) : String.valueOf(WebUiConfig.DEFAULT_PORT));
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        String savedUsername = existing != null ? existing.getUsername() : "";
        // The server stamps a "default" principal when auth is off; never
        // prefill it, it only sends the login flow down a dead end.
        if ("default".equals(savedUsername)) {
            savedUsername = "";
        }
        EditText username = addField(layout, R.string.settings_webui_username, savedUsername);
        EditText password = addField(layout, R.string.settings_webui_password, "");
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        AlertDialog dialog = new AlertDialog.Builder(requireActivity())
                .setTitle(R.string.settings_webui_configure)
                .setView(layout)
                .setPositiveButton(R.string.settings_webui_connect, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String hostValue = host.getText().toString().trim();
            String portValue = port.getText().toString().trim();
            int portNumber;
            try {
                portNumber = portValue.isEmpty() ? WebUiConfig.DEFAULT_PORT : Integer.parseInt(portValue);
            } catch (NumberFormatException e) {
                Toast.makeText(requireActivity(), R.string.settings_webui_invalid_config, Toast.LENGTH_SHORT).show();
                return;
            }
            String validation = WebUiConfig.validate(hostValue, portNumber);
            if (validation != null) {
                Toast.makeText(requireActivity(), validation, Toast.LENGTH_SHORT).show();
                return;
            }
            String protocolValue = protocol.getSelectedItemPosition() == 1 ? "https" : "http";
            String userValue = username.getText().toString().trim();
            String passValue = password.getText().toString();
            new ConnectTask(this, dialog, protocolValue, hostValue, portNumber, userValue, passValue).execute();
        }));
        dialog.show();
    }

    private EditText addField(ViewGroup parent, int hintRes, String value) {
        EditText editText = new EditText(requireActivity());
        editText.setHint(hintRes);
        editText.setText(value);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = getResources().getDimensionPixelSize(R.dimen.dialog_padding_top_material);
        editText.setLayoutParams(params);
        parent.addView(editText);
        return editText;
    }

    // ---------------------------------------------------------------------------------------------
    // Pairing dialog
    // ---------------------------------------------------------------------------------------------

    /** Pairs this device via a server-generated pairing code (no password needed). */
    private void showPairDialog() {
        WebUiConfig existing = new WebUiSettings(requireContext()).loadConfig();
        if (existing != null) {
            showPairDialog(existing.getProtocol(), existing.getHost(), existing.getPort());
        } else {
            showPairDialog(WebUiConfig.PROTOCOL_HTTP, "", WebUiConfig.DEFAULT_PORT);
        }
    }

    /**
     * Prefilled pairing dialog; the auto-pair fallback (ConnectTask) uses it
     * so the address the user just typed carries over without re-entry.
     */
    private void showPairDialog(String presetProtocol, String presetHost, int presetPort) {
        LinearLayout layout = new LinearLayout(requireActivity());
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = getResources().getDimensionPixelSize(R.dimen.dialog_padding_top_material);
        layout.setPadding(padding, padding, padding, padding);

        Spinner protocol = new Spinner(requireActivity());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(requireActivity(),
                android.R.layout.simple_spinner_item, new String[]{"http", "https"});
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        protocol.setAdapter(adapter);
        if (WebUiConfig.PROTOCOL_HTTPS.equals(presetProtocol)) {
            protocol.setSelection(1);
        }
        layout.addView(protocol);

        EditText host = addField(layout, R.string.settings_webui_host, presetHost);
        EditText port = addField(layout, R.string.settings_webui_port, String.valueOf(presetPort));
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText code = addField(layout, R.string.settings_webui_pair_code, "");
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        AlertDialog dialog = new AlertDialog.Builder(requireActivity())
                .setTitle(R.string.settings_webui_pair)
                .setView(layout)
                .setPositiveButton(R.string.settings_webui_pair_confirm, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String hostValue = host.getText().toString().trim();
            String portValue = port.getText().toString().trim();
            String codeValue = code.getText().toString().trim();
            if (codeValue.length() < 4) {
                Toast.makeText(requireActivity(), R.string.settings_webui_invalid_config, Toast.LENGTH_SHORT).show();
                return;
            }
            int portNumber;
            try {
                portNumber = portValue.isEmpty() ? WebUiConfig.DEFAULT_PORT : Integer.parseInt(portValue);
            } catch (NumberFormatException e) {
                Toast.makeText(requireActivity(), R.string.settings_webui_invalid_config, Toast.LENGTH_SHORT).show();
                return;
            }
            String validation = WebUiConfig.validate(hostValue, portNumber);
            if (validation != null) {
                Toast.makeText(requireActivity(), validation, Toast.LENGTH_SHORT).show();
                return;
            }
            String protocolValue = protocol.getSelectedItemPosition() == 1 ? "https" : "http";
            new PairTask(this, dialog, protocolValue, hostValue, portNumber, codeValue.toUpperCase()).execute();
        }));
        dialog.show();
    }

    // ---------------------------------------------------------------------------------------------
    // Status / sync actions
    // ---------------------------------------------------------------------------------------------

    private void refreshStatus() {
        WebUiConfig config = new WebUiSettings(requireContext()).loadConfig();
        if (config == null || TextUtils.isEmpty(config.getToken())) {
            Toast.makeText(requireActivity(), R.string.settings_webui_not_configured, Toast.LENGTH_SHORT).show();
            return;
        }
        if (mStatus != null) mStatus.setSummary(R.string.settings_webui_status_checking);
        new StatusTask(this).execute(config);
    }

    private void syncNow() {
        WebUiSettings settings = new WebUiSettings(requireContext());
        WebUiConfig config = settings.loadConfig();
        if (config == null || TextUtils.isEmpty(config.getToken())) {
            Toast.makeText(requireActivity(), R.string.settings_webui_not_configured, Toast.LENGTH_SHORT).show();
            return;
        }
        if (mSyncInProgress) {
            Toast.makeText(requireActivity(), R.string.settings_webui_syncing, Toast.LENGTH_SHORT).show();
            return;
        }
        mSyncInProgress = true;
        if (mSyncNow != null) mSyncNow.setEnabled(false);
        new SyncTask(this).execute(config, settings.deviceId(), settings.lastSyncTimestamp(config.baseUrl()));
    }

    private void syncPreferences() {
        WebUiSettings settings = new WebUiSettings(requireContext());
        WebUiConfig config = settings.loadConfig();
        if (config == null || TextUtils.isEmpty(config.getToken())) {
            Toast.makeText(requireActivity(), R.string.settings_webui_not_configured, Toast.LENGTH_SHORT).show();
            return;
        }
        new PreferencePushTask(this).execute(config, settings.deviceId());
    }

    private void pullPreferences() {
        WebUiSettings settings = new WebUiSettings(requireContext());
        WebUiConfig config = settings.loadConfig();
        if (config == null || TextUtils.isEmpty(config.getToken())) {
            Toast.makeText(requireActivity(), R.string.settings_webui_not_configured, Toast.LENGTH_SHORT).show();
            return;
        }
        new PreferencePullTask(this).execute(config, settings.deviceId());
    }

    // ---------------------------------------------------------------------------------------------
    // Background tasks
    // ---------------------------------------------------------------------------------------------

    /**
     * Outcome classes for the ConnectTask anonymous status probe. The probe
     * fails both when the server answers 401/403 ("auth required") and when
     * nothing answered at all ("unreachable"); the failure toast tells them
     * apart instead of blaming the network for wrong credentials.
     */
    static final int PROBE_OTHER = 0;
    static final int PROBE_AUTH_REQUIRED = 1;
    static final int PROBE_UNREACHABLE = 2;

    /**
     * Classifies an anonymous-probe failure. {@link WebUiApiClient} surfaces
     * HTTP-level rejections as {@code IOException("HTTP <code> <message>")},
     * so a 401/403 prefix means the server is alive and demands auth; any
     * other {@code IOException} is a transport failure (connect refused,
     * unknown host, timeout). Non-IO throwables stay unclassified and keep
     * the generic connect-failed toast.
     */
    static int classifyProbeFailure(Throwable error) {
        if (!(error instanceof java.io.IOException)) return PROBE_OTHER;
        String message = error.getMessage();
        if (message != null && (message.startsWith("HTTP 401") || message.startsWith("HTTP 403"))) {
            return PROBE_AUTH_REQUIRED;
        }
        return PROBE_UNREACHABLE;
    }

    /**
     * Appends the extra sync counters (bookmarks / quick searches / download
     * labels / EH session) to the completion toast text as {@code name×n}
     * items; zero counts are omitted so quiet datasets add no noise.
     */
    static String appendExtraSyncCounts(String base, WebUiSyncEngine.Result result) {
        StringBuilder message = new StringBuilder(base);
        appendSyncCount(message, "bookmarks", result.pushedBookmarks + result.pulledBookmarks);
        appendSyncCount(message, "quickSearches",
                result.pushedQuickSearches + result.pulledQuickSearches);
        appendSyncCount(message, "downloadLabels",
                result.pushedDownloadLabels + result.pulledDownloadLabels);
        appendSyncCount(message, "ehSession",
                result.pushedEhSessions + result.pulledEhSessions);
        return message.toString();
    }

    private static void appendSyncCount(StringBuilder message, String label, int total) {
        if (total > 0) {
            message.append('、').append(label).append('×').append(total);
        }
    }

    /**
     * Connects and persists the configuration. Skips login entirely when the
     * server permits anonymous access (auth-off), auto-pairing via
     * register-device; otherwise logs in and verifies sync access. When
     * auto-pairing is rejected (contract: 400/409) the connection is treated
     * as failed and the user is redirected to the pairing-code dialog.
     */
    private static final class ConnectTask {
        private final WeakReference<WebUiSyncFragment> fragmentRef;
        private final AlertDialog dialog;
        private final String protocol;
        private final String host;
        private final int port;
        private final String username;
        private final String password;
        private ProgressDialog progress;

        ConnectTask(WebUiSyncFragment fragment, AlertDialog dialog, String protocol, String host,
                int port, String username, String password) {
            this.fragmentRef = new WeakReference<>(fragment);
            this.dialog = dialog;
            this.protocol = protocol;
            this.host = host;
            this.port = port;
            this.username = username;
            this.password = password;
        }

        void execute() {
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || fragment.getActivity() == null) return;
            ExecutorService executor = fragment.mExecutor;
            Handler handler = fragment.mMainHandler;
            if (executor == null || handler == null) return;

            progress = ProgressDialog.show(fragment.requireActivity(), null,
                    fragment.getString(R.string.settings_webui_testing), true, false);

            executor.execute(() -> {
                String pairUsername = null;
                String token = null;
                Throwable error = null;
                boolean pairFallback = false;
                boolean loginNeeded = true;
                Throwable probeError = null;
                try {
                    // Anonymous reachability probe: when the server runs with
                    // auth off it permits every /api/v1/** call, so a
                    // tokenless status() both proves the server is reachable
                    // and that no login is required. When auth is on the same
                    // call is rejected with 401 and we fall through to login.
                    WebUiApiClient.status(new WebUiConfig(protocol, host, port, "", ""));
                    loginNeeded = false;
                } catch (Throwable e) {
                    // Unreachable anonymously: the server requires auth, or the
                    // network failed. Try the login flow either way; the
                    // failure toast names which of the two it was.
                    probeError = e;
                }
                final int probeFailure = classifyProbeFailure(probeError);
                if (!loginNeeded) {
                    // Auth-off server: auto-pair without a code. setupKey 恒为
                    // null：App 没有 setup-key 输入入口；配置了 security.setup_key
                    // 的服务器会以 409 拒绝，走下面的失败回退（配对码对话框）。
                    try {
                        WebUiSettings settings = new WebUiSettings(fragment.getContext());
                        WebUiSyncModels.PairCompleteResponse paired = WebUiApiClient.registerDevice(
                                new WebUiConfig(protocol, host, port, "", ""),
                                settings.deviceId(), android.os.Build.MODEL, "android", null);
                        if (paired.success && !TextUtils.isEmpty(paired.token)) {
                            pairUsername = paired.username;
                            token = paired.token;
                        } else {
                            // 服务器拒绝自动配对（400 自动配对关闭 / 409 需要
                            // setup-key）：抛出并进入下面的回退。
                            throw new java.io.IOException(TextUtils.isEmpty(paired.message)
                                    ? "Auto-pairing failed" : paired.message);
                        }
                    } catch (Throwable e) {
                        // 自动配对失败（网络不可达，或服务器 400/409/404 拒绝）：
                        // 不再静默保存无 token 的匿名配置——按契约（openapi.yaml
                        // register-device）回退到配对码流程，由 onPostExecute 提示
                        // 并直接拉起配对码对话框。网络不可达与服务器拒绝统一走该回退。
                        error = e;
                        pairFallback = true;
                    }
                }
                if (loginNeeded) {
                    try {
                        WebUiConfig probe = new WebUiConfig(protocol, host, port, username, "");
                        WebUiSyncModels.AuthResponse auth = WebUiApiClient.login(probe, username, password);
                        if (!auth.success || TextUtils.isEmpty(auth.token)) {
                            throw new java.io.IOException(TextUtils.isEmpty(auth.message)
                                    ? "Login failed" : auth.message);
                        }
                        token = auth.token;
                        // Verify the token actually grants sync access.
                        WebUiApiClient.status(new WebUiConfig(protocol, host, port, username, token));
                    } catch (Throwable e) {
                        error = e;
                    }
                }
                final String savedPairUsername = pairUsername;
                final String savedToken = token;
                final Throwable finalError = error;
                final boolean fallback = pairFallback;
                handler.post(() -> onPostExecute(savedPairUsername, savedToken, finalError, fallback, probeFailure));
            });
        }

        private void onPostExecute(String pairUsername, String token, Throwable error,
                boolean pairFallback, int probeFailure) {
            if (progress != null) {
                try { progress.dismiss(); } catch (Exception ignored) {}
            }
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || !fragment.isAdded()) return;
            if (error == null) {
                WebUiConfig config = new WebUiConfig(protocol, host, port,
                        pairUsername != null ? pairUsername : username, token);
                new WebUiSettings(fragment.requireContext()).saveConfig(config);
                // 保存即重录网络指纹（ADR-0007 D1）→ 唤醒调度器按新归属重评
                // （可能刚从静默停排态恢复）。
                WebUiAutoSyncScheduler.notifySettingsChanged(fragment.requireContext().getApplicationContext());
                dialog.dismiss();
                fragment.updateConfigureSummary();
                Toast.makeText(fragment.requireActivity(), R.string.settings_webui_connected, Toast.LENGTH_LONG).show();
                // Auto-paired devices pick up server preferences right away,
                // matching the code-pairing flow.
                if (pairUsername != null) {
                    fragment.pullPreferences();
                }
            } else if (pairFallback) {
                // 契约回退（openapi.yaml register-device）：自动配对被拒
                // （400/409/404）或网络不可达时不再落匿名配置——关掉配置对话框，
                // 提示失败并直接拉起配对码对话框（/pair/complete），让用户立即
                // 用服务器生成的配对码完成配对；地址沿用刚输入的配置。
                if (dialog != null) {
                    try { dialog.dismiss(); } catch (Exception ignored) {}
                }
                Toast.makeText(fragment.requireActivity(),
                        fragment.getString(R.string.settings_webui_pair_failed, messageOf(error)),
                        Toast.LENGTH_LONG).show();
                fragment.showPairDialog(protocol, host, port);
            } else if (probeFailure == PROBE_AUTH_REQUIRED) {
                // The probe drew an HTTP 401/403 answer: the server is alive
                // and locked down, so credentials/pairing are the fix.
                Toast.makeText(fragment.requireActivity(),
                        R.string.settings_webui_connect_failed_auth,
                        Toast.LENGTH_LONG).show();
            } else if (probeFailure == PROBE_UNREACHABLE) {
                // The probe died below HTTP (refused / unknown host / timeout):
                // the address or network is the problem, not the account.
                Toast.makeText(fragment.requireActivity(),
                        R.string.settings_webui_connect_failed_unreachable,
                        Toast.LENGTH_LONG).show();
            } else {
                // Login-specific hint: on an auth-off server the login endpoint
                // rejects every account, so point the user at pairing instead.
                Toast.makeText(fragment.requireActivity(),
                        fragment.getString(R.string.settings_webui_connect_failed,
                                messageOf(error) + "；如服务器未开启认证，请改用『配对』或检查账号"),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Exchanges a pairing code for a device token, persists the connection, then pulls preferences. */
    private static final class PairTask {
        private final WeakReference<WebUiSyncFragment> fragmentRef;
        private final AlertDialog dialog;
        private final String protocol;
        private final String host;
        private final int port;
        private final String code;
        private ProgressDialog progress;

        PairTask(WebUiSyncFragment fragment, AlertDialog dialog, String protocol, String host,
                int port, String code) {
            this.fragmentRef = new WeakReference<>(fragment);
            this.dialog = dialog;
            this.protocol = protocol;
            this.host = host;
            this.port = port;
            this.code = code;
        }

        void execute() {
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || fragment.getActivity() == null) return;
            ExecutorService executor = fragment.mExecutor;
            Handler handler = fragment.mMainHandler;
            if (executor == null || handler == null) return;

            progress = ProgressDialog.show(fragment.requireActivity(), null,
                    fragment.getString(R.string.settings_webui_pairing), true, false);

            executor.execute(() -> {
                String username = null;
                String token = null;
                Throwable error = null;
                try {
                    WebUiConfig probe = new WebUiConfig(protocol, host, port, "", "");
                    WebUiSettings settings = new WebUiSettings(fragment.getContext());
                    WebUiSyncModels.PairCompleteResponse auth =
                            WebUiApiClient.pairComplete(probe, code, settings.deviceId(),
                                    android.os.Build.MODEL, "android");
                    if (!auth.success || TextUtils.isEmpty(auth.token)) {
                        throw new java.io.IOException(TextUtils.isEmpty(auth.message)
                                ? "Pairing failed" : auth.message);
                    }
                    username = auth.username;
                    token = auth.token;
                } catch (Throwable e) {
                    error = e;
                }
                final String savedUsername = username;
                final String savedToken = token;
                final Throwable finalError = error;
                handler.post(() -> onPostExecute(savedUsername, savedToken, finalError));
            });
        }

        private void onPostExecute(String username, String token, Throwable error) {
            if (progress != null) {
                try { progress.dismiss(); } catch (Exception ignored) {}
            }
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || !fragment.isAdded()) return;
            if (error == null) {
                WebUiConfig config = new WebUiConfig(protocol, host, port, username, token);
                new WebUiSettings(fragment.requireContext()).saveConfig(config);
                // 保存即重录网络指纹（ADR-0007 D1）→ 唤醒调度器按新归属重评。
                WebUiAutoSyncScheduler.notifySettingsChanged(fragment.requireContext().getApplicationContext());
                dialog.dismiss();
                fragment.updateConfigureSummary();
                Toast.makeText(fragment.requireActivity(), R.string.settings_webui_pair_done, Toast.LENGTH_LONG).show();
                // Pull server preferences onto the device right after pairing.
                fragment.pullPreferences();
            } else {
                Toast.makeText(fragment.requireActivity(),
                        fragment.getString(R.string.settings_webui_pair_failed, messageOf(error)),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private static final class StatusTask {
        private final WeakReference<WebUiSyncFragment> fragmentRef;

        StatusTask(WebUiSyncFragment fragment) {
            this.fragmentRef = new WeakReference<>(fragment);
        }

        void execute(WebUiConfig config) {
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null) return;
            ExecutorService executor = fragment.mExecutor;
            Handler handler = fragment.mMainHandler;
            if (executor == null || handler == null) return;
            executor.execute(() -> {
                String summary;
                try {
                    WebUiSyncModels.StatusResponse status = WebUiApiClient.status(config);
                    long fav = status.entityCounts != null ? status.entityCounts.favorites : 0;
                    long hist = status.entityCounts != null ? status.entityCounts.history : 0;
                    int devices = status.connectedDevices != null ? status.connectedDevices.size() : 0;
                    summary = "OK · " + devices + " devices · fav " + fav + " · hist " + hist;
                } catch (Throwable e) {
                    summary = messageOf(e);
                }
                final String text = summary;
                handler.post(() -> {
                    WebUiSyncFragment f = fragmentRef.get();
                    if (f != null && f.isAdded() && f.mStatus != null) {
                        f.mStatus.setSummary(text);
                    }
                });
            });
        }
    }

    private static final class SyncTask {
        private final WeakReference<WebUiSyncFragment> fragmentRef;
        private ProgressDialog progress;

        SyncTask(WebUiSyncFragment fragment) {
            this.fragmentRef = new WeakReference<>(fragment);
        }

        void execute(WebUiConfig config, String deviceId, long since) {
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || fragment.getActivity() == null) return;
            ExecutorService executor = fragment.mExecutor;
            Handler handler = fragment.mMainHandler;
            if (executor == null || handler == null) return;

            progress = ProgressDialog.show(fragment.requireActivity(), null,
                    fragment.getString(R.string.settings_webui_syncing), true, false);

            executor.execute(() -> {
                WebUiSyncEngine.Result result = null;
                Throwable error = null;
                try {
                    result = WebUiSyncEngine.sync(config, deviceId, since);
                } catch (Throwable e) {
                    error = e;
                }
                final WebUiSyncEngine.Result finalResult = result;
                final Throwable finalError = error;
                handler.post(() -> onPostExecute(finalResult, finalError, config));
            });
        }

        private void onPostExecute(WebUiSyncEngine.Result result, Throwable error, WebUiConfig config) {
            if (progress != null) {
                try { progress.dismiss(); } catch (Exception ignored) {}
            }
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null) return;
            fragment.mSyncInProgress = false;
            if (fragment.mSyncNow != null) fragment.mSyncNow.setEnabled(true);
            if (!fragment.isAdded()) return;
            if (error == null && result != null) {
                new WebUiSettings(fragment.requireContext())
                        .setLastSyncTimestamp(config.baseUrl(), result.serverTimestamp);
                fragment.updateLastSyncSummary();
                // skipped（引擎字段）：本轮被一个并发周期代表、水位已由对方安全
                // 回填。静默处理：不弹同步完成统计，也不安排立即重试（并发周期
                // 还在跑，立刻重试只会撞车）；水位照常持久化、按钮照常恢复。
                if (result.skipped) {
                    return;
                }
                Toast.makeText(fragment.requireActivity(),
                        appendExtraSyncCounts(fragment.getString(R.string.settings_webui_sync_done,
                                result.pushedFavorites, result.pulledFavorites,
                                result.pushedDownloads, result.pulledDownloads,
                                result.pushedFilters, result.pulledFilters), result),
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(fragment.requireActivity(),
                        fragment.getString(R.string.settings_webui_sync_failed, messageOf(error)),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Uploads local preferences to the server via {@link PreferenceSyncHelper}. */
    private static final class PreferencePushTask {
        private final WeakReference<WebUiSyncFragment> fragmentRef;
        private ProgressDialog progress;

        PreferencePushTask(WebUiSyncFragment fragment) {
            this.fragmentRef = new WeakReference<>(fragment);
        }

        void execute(WebUiConfig config, String deviceId) {
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || fragment.getActivity() == null) return;
            ExecutorService executor = fragment.mExecutor;
            Handler handler = fragment.mMainHandler;
            if (executor == null || handler == null) return;
            Context context = fragment.getContext();
            if (context == null) return;

            progress = ProgressDialog.show(fragment.requireActivity(), null,
                    fragment.getString(R.string.settings_webui_preferences_syncing), true, false);

            executor.execute(() -> {
                Throwable error = null;
                try {
                    PreferenceSyncHelper.pushToServer(config, context, deviceId);
                } catch (Throwable e) {
                    error = e;
                }
                final Throwable finalError = error;
                handler.post(() -> onPostExecute(finalError));
            });
        }

        private void onPostExecute(Throwable error) {
            if (progress != null) {
                try { progress.dismiss(); } catch (Exception ignored) {}
            }
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || !fragment.isAdded()) return;
            if (error == null) {
                Toast.makeText(fragment.requireActivity(), R.string.settings_webui_preferences_pushed, Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(fragment.requireActivity(),
                        fragment.getString(R.string.settings_webui_preferences_failed, messageOf(error)),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    /** Downloads server preferences and applies them locally via {@link PreferenceSyncHelper}. */
    private static final class PreferencePullTask {
        private final WeakReference<WebUiSyncFragment> fragmentRef;
        private ProgressDialog progress;

        PreferencePullTask(WebUiSyncFragment fragment) {
            this.fragmentRef = new WeakReference<>(fragment);
        }

        void execute(WebUiConfig config, String deviceId) {
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || fragment.getActivity() == null) return;
            ExecutorService executor = fragment.mExecutor;
            Handler handler = fragment.mMainHandler;
            if (executor == null || handler == null) return;
            Context context = fragment.getContext();
            if (context == null) return;

            progress = ProgressDialog.show(fragment.requireActivity(), null,
                    fragment.getString(R.string.settings_webui_preferences_syncing), true, false);

            executor.execute(() -> {
                Throwable error = null;
                try {
                    PreferenceSyncHelper.pullFromServer(config, context, deviceId);
                } catch (Throwable e) {
                    error = e;
                }
                final Throwable finalError = error;
                handler.post(() -> onPostExecute(finalError));
            });
        }

        private void onPostExecute(Throwable error) {
            if (progress != null) {
                try { progress.dismiss(); } catch (Exception ignored) {}
            }
            WebUiSyncFragment fragment = fragmentRef.get();
            if (fragment == null || !fragment.isAdded()) return;
            if (error == null) {
                Toast.makeText(fragment.requireActivity(), R.string.settings_webui_preferences_pulled, Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(fragment.requireActivity(),
                        fragment.getString(R.string.settings_webui_preferences_failed, messageOf(error)),
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private static String messageOf(Throwable e) {
        if (e == null) return "Unknown error";
        String m = e.getMessage();
        return TextUtils.isEmpty(m) ? e.getClass().getSimpleName() : m;
    }
}
