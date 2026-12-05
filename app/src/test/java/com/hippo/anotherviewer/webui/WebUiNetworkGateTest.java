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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * ADR-0007 网络归属门控的策略矩阵测试。{@code decide} 是纯函数，直接钉
 * 「是否尝试 / 是否降频 / 状态」三元组在各输入组合下的取值；外加子网指纹
 * 算法（掩码 + 格式，指纹比对是字符串相等、格式即协议）。
 *
 * <p>运行时不测（联通 ConnectivityManager 的部分由 Robolectric shadow 兜底，
 * 真正的行为验证在实机）。
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner.class)
public class WebUiNetworkGateTest {

    private static WebUiNetworkGate.Inputs inputs(boolean hasWifi, boolean subnetMatch,
            boolean cellularAllowed, boolean hasAnyNetwork) {
        WebUiNetworkGate.Inputs in = new WebUiNetworkGate.Inputs();
        in.hasWifi = hasWifi;
        in.subnetMatch = subnetMatch;
        in.cellularAllowed = cellularAllowed;
        in.hasAnyNetwork = hasAnyNetwork;
        return in;
    }

    // ==================== fail-open ====================

    @Test
    public void observationFailure_failsOpenToLegacyBehavior() {
        WebUiNetworkGate.Inputs in = new WebUiNetworkGate.Inputs();
        in.observationsValid = false; // 观察不可用：一切放行（ADR-0007 前行为）
        in.hasWifi = false;
        in.cellularAllowed = false;

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertTrue("观察不可用必须放行", d.attempt);
        assertFalse("fail-open 不叠加降频", d.slow);
        assertEquals(WebUiNetworkGate.State.UNKNOWN, d.state);
    }

    // ==================== 蜂窝门控 ====================

    @Test
    public void noWifi_cellularOff_isSilent() {
        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(
                inputs(false, false, false, true));

        assertFalse("蜂窝关闭：零流量", d.attempt);
        assertEquals(WebUiNetworkGate.State.SILENT_CELLULAR, d.state);
    }

    @Test
    public void noWifi_noNetworkAtAll_isSilentOffline() {
        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(
                inputs(false, false, false, false));

        assertFalse(d.attempt);
        assertEquals(WebUiNetworkGate.State.SILENT_OFFLINE, d.state);
    }

    @Test
    public void noWifi_cellularAllowed_unproven_attemptsSlowly() {
        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(
                inputs(false, false, true, true));

        assertTrue("开关放开后尝试（公网服务器场景）", d.attempt);
        assertTrue("未证实可达前不烧流量：慢节拍", d.slow);
        assertEquals(WebUiNetworkGate.State.MOBILE_NETWORK, d.state);
    }

    @Test
    public void noWifi_cellularAllowed_provenReachable_attemptsFast() {
        WebUiNetworkGate.Inputs in = inputs(false, false, true, true);
        in.reachableElsewhere = true;

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertTrue(d.attempt);
        assertFalse("已证实可达：正常节拍", d.slow);
        assertEquals(WebUiNetworkGate.State.MOBILE_NETWORK, d.state);
    }

    @Test
    public void noWifi_cellularAllowed_demoted_reportsUnreachable() {
        WebUiNetworkGate.Inputs in = inputs(false, false, true, true);
        in.consecutiveFailures = WebUiNetworkGate.FAILURE_DEMOTE_THRESHOLD;

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertTrue("降频只降频不静默：仍然尝试以便恢复", d.attempt);
        assertTrue(d.slow);
        assertEquals(WebUiNetworkGate.State.SERVER_UNREACHABLE, d.state);
    }

    // ==================== 同网络 ====================

    @Test
    public void wifi_subnetMatch_attemptsFast() {
        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(
                inputs(true, true, false, true));

        assertTrue(d.attempt);
        assertFalse("同网络正常节拍（蜂窝开关无关）", d.slow);
        assertEquals(WebUiNetworkGate.State.PAIRED_NETWORK, d.state);
    }

    @Test
    public void wifi_subnetMatch_belowThreshold_staysFast() {
        WebUiNetworkGate.Inputs in = inputs(true, true, false, true);
        in.consecutiveFailures = WebUiNetworkGate.FAILURE_DEMOTE_THRESHOLD - 1;

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertFalse("阈值-1 仍快节拍（服务器重启要秒级回来）", d.slow);
        assertEquals(WebUiNetworkGate.State.PAIRED_NETWORK, d.state);
    }

    @Test
    public void wifi_subnetMatch_atThreshold_demotes() {
        WebUiNetworkGate.Inputs in = inputs(true, true, false, true);
        in.consecutiveFailures = WebUiNetworkGate.FAILURE_DEMOTE_THRESHOLD;

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertTrue(d.attempt);
        assertTrue("连续失败达阈值降频", d.slow);
        assertEquals(WebUiNetworkGate.State.SERVER_UNREACHABLE, d.state);
    }

    // ==================== 异网络 ====================

    @Test
    public void wifi_subnetMismatch_unproven_attemptsSlowly() {
        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(
                inputs(true, false, false, true));

        assertTrue("「保持现有逻辑」：仍然尝试，只是降频", d.attempt);
        assertTrue(d.slow);
        assertEquals(WebUiNetworkGate.State.OTHER_NETWORK, d.state);
    }

    @Test
    public void wifi_subnetMismatch_reachableElsewhere_attemptsFast() {
        WebUiNetworkGate.Inputs in = inputs(true, false, false, true);
        in.reachableElsewhere = true; // 公网 IP / 同 LAN 异子网：探测或实周期已证实

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertTrue(d.attempt);
        assertFalse(d.slow);
        assertEquals(WebUiNetworkGate.State.OTHER_NETWORK_REACHABLE, d.state);
    }

    @Test
    public void wifi_subnetMismatch_demoted_reportsUnreachable() {
        WebUiNetworkGate.Inputs in = inputs(true, false, false, true);
        in.consecutiveFailures = WebUiNetworkGate.FAILURE_DEMOTE_THRESHOLD;

        WebUiNetworkGate.Decision d = WebUiNetworkGate.decide(in);

        assertTrue(d.attempt);
        assertTrue(d.slow);
        assertEquals(WebUiNetworkGate.State.SERVER_UNREACHABLE, d.state);
    }

    // ==================== 子网指纹 ====================

    @Test
    public void ipv4SubnetString_masksHostBits_keepsPrefix() {
        byte[] address = {(byte) 192, (byte) 168, 6, (byte) 141};

        assertEquals("<lan-subnet>/24", WebUiNetworkGate.ipv4SubnetString(address, 24));
    }

    @Test
    public void ipv4SubnetString_prefix16_masksWider() {
        byte[] address = {10, 7, 3, 9};

        assertEquals("10.7.0.0/16", WebUiNetworkGate.ipv4SubnetString(address, 16));
    }

    @Test
    public void ipv4SubnetString_prefix0_masksEverything() {
        byte[] address = {(byte) 192, (byte) 168, 6, (byte) 141};

        assertEquals("0.0.0.0/0", WebUiNetworkGate.ipv4SubnetString(address, 0));
    }

    @Test
    public void ipv4Subnet_nullInput_isNull() {
        assertNull("无链路属性：不做指纹（保存时保留旧值）", WebUiNetworkGate.ipv4Subnet(null));
    }
}
