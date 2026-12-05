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
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Network-attribution gate for server sync (ADR-0007). Decides whether the
 * auto-sync scheduler may touch the network right now and how fast it should
 * retry, based on 「本机当前网络的归属」rather than blind 10s attempts:
 *
 * <ul>
 * <li><b>子网指纹</b>：配对/保存地址时记录本机 Wi-Fi 的 IPv4 子网（{@link
 *     WebUiSettings#pairedSubnet}，保存即重录）；当前 Wi-Fi 子网与其相等 =
 *     同网络 → 正常节拍直接尝试。</li>
 * <li><b>异网络</b>：非同子网时不盲目快试——发起一次 3s 短探测；可达（公网
 *     IP、同 LAN 异子网）→ 正常节拍，不可达 → 慢节拍重试（UI 呈现「不在配对
 *     网络」）。探测口径：任何 HTTP 响应（含 401）= 服务器活着。</li>
 * <li><b>蜂窝门控</b>：无 Wi-Fi 时默认完全静默（零流量）；设置开关放开后按
 *     异网络规则尝试（服务器有公网地址时可用）。</li>
 * <li><b>失败降频</b>：连续失败 ≥ {@link #FAILURE_DEMOTE_THRESHOLD} 轮降为
 *     {@code max(基础节拍, 30s)}；成功或网络归属变化即复位。无退避算法——
 *     「同网络服务器重启」场景仍要在秒级回来。</li>
 * <li><b>网络绑定</b>：指纹匹配时把服务器流量 socket 级钉在 Wi-Fi 网络
 *     （{@link WebUiNetworkBinding}），不受系统默认网络翻转影响。</li>
 * </ul>
 *
 * <p>零新增权限：只用 {@code ACCESS_NETWORK_STATE}，不读 SSID/BSSID（那需要
 * 定位权限；且双频/mesh/同名网络下 SSID 并非稳定标识）。
 *
 * <p>策略本体是纯函数 {@link #decide}（单测钉矩阵）；运行时部分（观察、
 * 探测、绑定）全部 fail-open：观察不可用时一律放行，保持 ADR-0007 前行为。
 */
public final class WebUiNetworkGate implements WebUiAutoSyncScheduler.Gate {

    /** UI 呈现用的归属状态（文案映射在 Fragment 层，本层不带资源依赖）。 */
    public enum State {
        /** 未配置服务器，或观察不可用（fail-open）。 */
        UNKNOWN,
        /** 当前 Wi-Fi 子网 == 配对网络指纹：正常节拍。 */
        PAIRED_NETWORK,
        /** 异网络、尚未证实可达：慢节拍 + 探测。 */
        OTHER_NETWORK,
        /** 异网络但探测/实周期证实可达（公网 IP 等）：正常节拍。 */
        OTHER_NETWORK_REACHABLE,
        /** 无 Wi-Fi 且蜂窝开关开启：尝试中。 */
        MOBILE_NETWORK,
        /** 连续失败达阈值：降频重试（服务器无响应，或认证问题按中性文案呈现）。 */
        SERVER_UNREACHABLE,
        /** 无 Wi-Fi 且蜂窝开关关闭：完全静默。 */
        SILENT_CELLULAR,
        /** 无任何网络：完全静默。 */
        SILENT_OFFLINE
    }

    /** 连续失败降频阈值（ADR-0007 D2）。 */
    static final int FAILURE_DEMOTE_THRESHOLD = 3;
    /** 降频后的节拍下限：慢节拍不低于 30s（但尊重用户更大的基础节拍）。 */
    static final int SLOW_INTERVAL_SEC = 30;
    /** 探测最小间隔：网络抖动时防止探测风暴。 */
    static final long PROBE_MIN_INTERVAL_MS = 15_000L;
    /** 短探测超时（连接/读取/写入）：异网络判定要快，不能拖满常规客户端的 120s。 */
    static final int PROBE_TIMEOUT_SEC = 3;

    // ---- 纯策略（可测） ----

    /** {@link #decide} 的输入快照。 */
    static final class Inputs {
        boolean observationsValid = true;
        boolean hasWifi;
        boolean subnetMatch;
        boolean cellularAllowed;
        boolean hasAnyNetwork;
        boolean reachableElsewhere;
        int consecutiveFailures;
    }

    /** {@link #decide} 的输出。 */
    static final class Decision {
        final boolean attempt;
        final boolean slow;
        final State state;

        Decision(boolean attempt, boolean slow, State state) {
            this.attempt = attempt;
            this.slow = slow;
            this.state = state;
        }
    }

    /**
     * 归属策略：{attempt=是否允许发起网络周期，slow=是否降频}。规则见类注释；
     * 纯函数，不碰 Android API，单测直接钉全矩阵。
     */
    @NonNull
    static Decision decide(@NonNull Inputs in) {
        // fail-open：观察不可用时不改变既有行为（照常尝试）。
        if (!in.observationsValid) {
            return new Decision(true, false, State.UNKNOWN);
        }
        boolean demoted = in.consecutiveFailures >= FAILURE_DEMOTE_THRESHOLD;
        if (!in.hasWifi) {
            if (!in.cellularAllowed) {
                // 蜂窝门控（用户口径：默认不访问；公网服务器由开关放开）。
                return new Decision(false, false,
                        in.hasAnyNetwork ? State.SILENT_CELLULAR : State.SILENT_OFFLINE);
            }
            return new Decision(true, !in.reachableElsewhere || demoted,
                    demoted ? State.SERVER_UNREACHABLE : State.MOBILE_NETWORK);
        }
        if (in.subnetMatch) {
            return new Decision(true, demoted,
                    demoted ? State.SERVER_UNREACHABLE : State.PAIRED_NETWORK);
        }
        if (demoted) {
            return new Decision(true, true, State.SERVER_UNREACHABLE);
        }
        if (in.reachableElsewhere) {
            return new Decision(true, false, State.OTHER_NETWORK_REACHABLE);
        }
        return new Decision(true, true, State.OTHER_NETWORK);
    }

    // ---- 运行时 ----

    private final Context appContext;
    private final WebUiSettings settings;
    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "webui-net-probe");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean probeInFlight = new AtomicBoolean();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    /** 异网络/蜂窝路径上「已证实可达」（探测成功或实周期成功）；网络归属迁移即复位。 */
    private volatile boolean reachableElsewhere;
    private volatile long lastProbeAtMs = Long.MIN_VALUE;
    private volatile boolean running;
    private volatile Runnable listener;
    private volatile ConnectivityManager.NetworkCallback wifiCallback;
    private volatile ConnectivityManager.NetworkCallback defaultCallback;

    // 观察快照（refreshObservations 更新；adjustedIntervalSec/决定读缓存）。
    private volatile boolean observationsValid = true;
    private volatile boolean hasWifi;
    private volatile String wifiSubnet;
    private volatile Network wifiNetwork;
    private volatile boolean hasAnyNetwork;

    public WebUiNetworkGate(@NonNull Context context) {
        appContext = context.getApplicationContext();
        settings = new WebUiSettings(appContext);
    }

    /**
     * 观察变化回调（「网络环境有实质变化，值得立即重评」）。可能在任意线程被
     * 调用（binder 线程 / 探测线程），实现方自行切主线程。
     */
    public void setListener(@Nullable Runnable listener) {
        this.listener = listener;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        registerCallbacks();
        refreshObservations(true);
        notifyListener();
    }

    public synchronized void stop() {
        running = false;
        ConnectivityManager cm = connectivityManager();
        if (cm != null) {
            if (wifiCallback != null) {
                try { cm.unregisterNetworkCallback(wifiCallback); } catch (Exception ignored) {}
            }
            if (defaultCallback != null) {
                try { cm.unregisterNetworkCallback(defaultCallback); } catch (Exception ignored) {}
            }
        }
        wifiCallback = null;
        defaultCallback = null;
    }

    // ---- WebUiAutoSyncScheduler.Gate ----

    @Override
    public boolean shouldAttempt(@NonNull String serverKey, boolean force) {
        // force = 用户主动重试（设置页状态行点击）：门控不挡显式意图。
        if (force) {
            return true;
        }
        refreshObservations(true);
        Decision decision = decision(serverKey);
        updateBinding(serverKey);
        if (running && (decision.state == State.OTHER_NETWORK || decision.state == State.MOBILE_NETWORK)) {
            maybeProbe(serverKey);
        }
        return decision.attempt;
    }

    @Override
    public int adjustedIntervalSec(@NonNull String serverKey, int baseSec) {
        // 「仅网络变化触发」（0）语义不动：用户显式选择不排周期腿。
        if (baseSec <= 0) {
            return baseSec;
        }
        Decision decision = decision(serverKey);
        if (!decision.attempt) {
            // 静默：停排周期腿（零唤醒）；网络事件 / 设置变更会 poke 重启。
            return -1;
        }
        return decision.slow ? Math.max(baseSec, SLOW_INTERVAL_SEC) : baseSec;
    }

    @Override
    public void onCycleResult(@NonNull String serverKey, boolean success) {
        if (success) {
            consecutiveFailures.set(0);
            if (!subnetMatch(serverKey)) {
                // 异网络实周期成功 = 可达（公网 IP 场景）——下次决定不再降频。
                reachableElsewhere = true;
            }
            maybeAdoptFingerprint(serverKey);
        } else {
            // 中性计数：认证类失败与网络失败同样累计（降频是调度优化不是正确性
            // 机制，文案层面也不断言故障原因）。
            consecutiveFailures.incrementAndGet();
        }
    }

    // ---- UI 接缝 ----

    /** 当前归属状态（含一次同步观察刷新；用户查看/状态行渲染用）。 */
    @NonNull
    public State state() {
        refreshObservations(false);
        WebUiConfig config = settings.loadConfig();
        if (config == null) {
            return State.UNKNOWN;
        }
        return decision(config.baseUrl()).state;
    }

    /** 非启动实例的一次性状态查询（Fragment 状态行）。 */
    @NonNull
    public static State peekState(@NonNull Context context) {
        return new WebUiNetworkGate(context).state();
    }

    /**
     * 当前 Wi-Fi 网络的 IPv4 子网（如 {@code <lan-subnet>/24}），非 Wi-Fi /
     * 无 IPv4 / 权限或驱动异常一律 {@code null}。{@link WebUiSettings#saveConfig}
     * 的指纹重录入口。
     */
    @Nullable
    static String currentWifiSubnet(@NonNull Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return null;
            }
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return ipv4Subnet(cm.getLinkProperties(network));
                }
            }
        } catch (Throwable ignored) {
            // 视为「不在可识别 Wi-Fi 上」：调用方走「保留旧指纹」分支。
        }
        return null;
    }

    // ---- 观察 ----

    private void registerCallbacks() {
        ConnectivityManager cm = connectivityManager();
        if (cm == null) {
            return;
        }
        // Wi-Fi 网络的加入/离开/链路属性变化（DHCP 拿地址、迁移到别的子网）。
        // 不订阅 capabilities：信标抖动引发的校验翻转不构成归属变化，避免
        // poke 风暴——降频态由慢节拍自然重试（ADR-0007 决策备注）。
        ConnectivityManager.NetworkCallback wifi = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                onNetworkEvent();
            }

            @Override
            public void onLost(@NonNull Network network) {
                onNetworkEvent();
            }

            @Override
            public void onLinkPropertiesChanged(@NonNull Network network, @NonNull LinkProperties linkProperties) {
                onNetworkEvent();
            }
        };
        try {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            cm.registerNetworkCallback(request, wifi);
            wifiCallback = wifi;
        } catch (Exception ignored) {
            // Best effort：注册失败退化为「仅 shouldAttempt 的同步查询」。
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ConnectivityManager.NetworkCallback def = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    onNetworkEvent();
                }

                @Override
                public void onLost(@NonNull Network network) {
                    onNetworkEvent();
                }
            };
            try {
                cm.registerDefaultNetworkCallback(def);
                defaultCallback = def;
            } catch (Exception ignored) {
                // Best effort（部分 OEM 在晚注册时抛异常）。
            }
        }
    }

    private void onNetworkEvent() {
        if (!running) {
            return;
        }
        // 签名（hasWifi|subnet|anyNetwork）无实质变化的事件不打扰调度。
        if (!refreshObservations(true)) {
            return;
        }
        notifyListener();
    }

    /**
     * 同步查询网络快照。{@code detectMigration} 时网络归属变化（Wi-Fi 出现/
     * 消失/换子网）会复位「可达证言」与失败计数——两者只对旧归属成立。
     *
     * @return 是否有实质变化；同时维护 {@link #observationsValid}（查询失败
     *         时为 false，策略 fail-open 放行）。
     */
    private boolean refreshObservations(boolean detectMigration) {
        ConnectivityManager cm = connectivityManager();
        if (cm == null) {
            observationsValid = false;
            return false;
        }
        boolean hasWifiNow;
        String subnetNow = null;
        Network networkNow = null;
        boolean anyNow;
        try {
            hasWifiNow = false;
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                hasWifiNow = true;
                networkNow = network;
                subnetNow = ipv4Subnet(cm.getLinkProperties(network));
                break;
            }
            anyNow = cm.getActiveNetwork() != null;
        } catch (Throwable ignored) {
            observationsValid = false;
            return false;
        }
        observationsValid = true;

        boolean wifiChanged = hasWifiNow != hasWifi;
        boolean subnetChanged = !Objects.equals(subnetNow, wifiSubnet);
        boolean anyChanged = anyNow != hasAnyNetwork;

        hasWifi = hasWifiNow;
        wifiSubnet = subnetNow;
        wifiNetwork = networkNow;
        hasAnyNetwork = anyNow;

        if (detectMigration && (wifiChanged || subnetChanged)) {
            reachableElsewhere = false;
            consecutiveFailures.set(0);
        }
        return wifiChanged || subnetChanged || anyChanged;
    }

    // ---- 策略输入 / 绑定 ----

    private Decision decision(@NonNull String serverKey) {
        Inputs in = new Inputs();
        in.observationsValid = observationsValid;
        in.hasWifi = hasWifi;
        in.subnetMatch = subnetMatch(serverKey);
        in.cellularAllowed = settings.cellularSyncAllowed();
        in.hasAnyNetwork = hasAnyNetwork;
        in.reachableElsewhere = reachableElsewhere;
        in.consecutiveFailures = consecutiveFailures.get();
        return decide(in);
    }

    private boolean subnetMatch(@NonNull String serverKey) {
        String fingerprint = settings.pairedSubnet(serverKey);
        return wifiSubnet != null && fingerprint != null && fingerprint.equals(wifiSubnet);
    }

    private void updateBinding(@NonNull String serverKey) {
        // 指纹匹配 → socket 钉在 Wi-Fi 网络（默认网络可能在信标劣化时切走）；
        // 其余情形交还默认路由（公网服务器经默认网络访问）。
        WebUiNetworkBinding.setBoundNetwork(subnetMatch(serverKey) ? wifiNetwork : null);
    }

    /**
     * 指纹为空（老配置升级、或配对发生在蜂窝下）时的自愈补录：首次证实可达
     * 即绑定当前 Wi-Fi 子网。已有指纹一律不改绑——换网络必须走「保存地址」
     * 或显式重试路径（ADR-0007 D1 不静默改绑）。
     */
    private void maybeAdoptFingerprint(@NonNull String serverKey) {
        if (settings.pairedSubnet(serverKey) != null) {
            return;
        }
        if (!hasWifi || wifiSubnet == null) {
            return;
        }
        settings.setPairedSubnet(serverKey, wifiSubnet);
    }

    // ---- 短探测 ----

    /**
     * 异网络/蜂窝且未证实可达时的单次短探测（3s 超时、匿名、任何 HTTP 响应
     * = 可达）。结果只做「提升」用：成功 → reachableElsewhere，失败不做任何
     * 状态翻转（由慢节拍与实周期结果兜底）。
     */
    private void maybeProbe(@NonNull String serverKey) {
        if (reachableElsewhere) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastProbeAtMs < PROBE_MIN_INTERVAL_MS) {
            return;
        }
        WebUiConfig config = settings.loadConfig();
        if (config == null) {
            return;
        }
        if (!probeInFlight.compareAndSet(false, true)) {
            return;
        }
        lastProbeAtMs = now;
        probeExecutor.execute(() -> {
            boolean reachable;
            try {
                reachable = probe(config);
            } finally {
                probeInFlight.set(false);
            }
            if (reachable) {
                reachableElsewhere = true;
                maybeAdoptFingerprint(serverKey);
            }
            // 探测结论改变归属判定 → 重评（可达则立即转正常节拍并补一轮同步）。
            notifyListener();
        });
    }

    private static boolean probe(@NonNull WebUiConfig config) {
        // 匿名探测：401/403 也是「服务器活着」的证据，因此不带 token、任何
        // HTTP 响应都算可达（captive portal 的误判由实周期失败降频兜底）。
        Request request = new Request.Builder()
                .url(config.baseUrl() + "/api/v1/sync/status")
                .get()
                .build();
        try (Response ignored = probeClient().newCall(request).execute()) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static volatile OkHttpClient sProbeClient;

    private static OkHttpClient probeClient() {
        OkHttpClient client = sProbeClient;
        if (client == null) {
            synchronized (WebUiNetworkGate.class) {
                client = sProbeClient;
                if (client == null) {
                    client = new OkHttpClient.Builder()
                            .connectTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
                            .readTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
                            .writeTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(false)
                            // 探测不复用连接（maxIdle=0）：连接池里的旧绑定连接
                            // 会让探测结论失真，而探测本身低频，重建代价可忽略。
                            .connectionPool(new ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                            .socketFactory(WebUiNetworkBinding.socketFactory())
                            .dns(WebUiNetworkBinding.dns())
                            .build();
                    sProbeClient = client;
                }
            }
        }
        return client;
    }

    // ---- 工具 ----

    @Nullable
    private ConnectivityManager connectivityManager() {
        return (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    private void notifyListener() {
        Runnable l = listener;
        if (l != null) {
            l.run();
        }
    }

    /**
     * 第一个 IPv4 链路地址的网络基址（{@code a.b.c.0/prefix}）；无则 null。
     */
    @Nullable
    static String ipv4Subnet(@Nullable LinkProperties linkProperties) {
        if (linkProperties == null) {
            return null;
        }
        for (LinkAddress linkAddress : linkProperties.getLinkAddresses()) {
            InetAddress address = linkAddress.getAddress();
            if (!(address instanceof Inet4Address)) {
                continue;
            }
            int prefix = linkAddress.getPrefixLength();
            if (prefix < 0 || prefix > 32) {
                continue;
            }
            return ipv4SubnetString(address.getAddress(), prefix);
        }
        return null;
    }

    /**
     * 纯掩码/格式化（包私有供单测：指纹比对是字符串相等、格式即协议；
     * {@code LinkAddress} 在目标 SDK 无公开构造器，测试从字节层钉）。
     */
    @NonNull
    static String ipv4SubnetString(@NonNull byte[] v4, int prefix) {
        int raw = ((v4[0] & 0xFF) << 24) | ((v4[1] & 0xFF) << 16)
                | ((v4[2] & 0xFF) << 8) | (v4[3] & 0xFF);
        int mask = prefix == 0 ? 0 : (int) (0xFFFFFFFFL << (32 - prefix));
        int base = raw & mask;
        return ((base >>> 24) & 0xFF) + "." + ((base >>> 16) & 0xFF) + "."
                + ((base >>> 8) & 0xFF) + "." + (base & 0xFF) + "/" + prefix;
    }
}
