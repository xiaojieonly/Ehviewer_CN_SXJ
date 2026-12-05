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

import android.net.Network;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import javax.net.SocketFactory;

import okhttp3.Dns;

/**
 * Socket-level network binding for all WebUI-server REST clients (sync /
 * upload / preference legs). ADR-0007 D4.
 *
 * <p>Why: every server request would otherwise ride OkHttp's system-default
 * route. When a degraded Wi-Fi momentarily fails Android's internet
 * validation the default network flips to cellular — LAN-server traffic then
 * leaves through the wrong interface and fails even though Wi-Fi is up. With
 * a bound {@link Network} the sockets are pinned to the Wi-Fi interface
 * regardless of the default-network selection, which also makes LAN-only
 * (no-internet) Wi-Fi usable.
 *
 * <p>Why socket-level and not {@code bindProcessToNetwork}: the process
 * carries both LAN-server traffic (Tier-2 proxy, sync) and direct-EH traffic
 * (default route); a process-wide bind would drag the latter onto the Wi-Fi
 * interface too. Only the dedicated clients install this factory.
 *
 * <p>The binding is a process-wide static because the REST clients are
 * static-facade singletons; {@link WebUiNetworkGate} recomputes the target
 * (the Wi-Fi network iff the subnet fingerprint matches, else {@code null} =
 * default route) and pushes it here. A change evicts the clients' connection
 * pools so pooled keep-alive sockets from the previous interface are not
 * reused.
 */
final class WebUiNetworkBinding {

    /** {@code null} = ride the system default network (also the pre-ADR-0007 behavior). */
    private static volatile Network sBound;

    private WebUiNetworkBinding() {}

    /**
     * Points the clients at {@code network}, or back at the default route when
     * {@code null}. No-op when unchanged; any real change evicts the clients'
     * connection pools (stale sockets must not survive an interface switch).
     */
    static void setBoundNetwork(@Nullable Network network) {
        Network previous = sBound;
        if (previous == network) {
            return;
        }
        sBound = network;
        WebUiApiClient.invalidateConnections();
        WebUiUploadClient.invalidateConnections();
        PreferenceSyncHelper.invalidateConnections();
    }

    /** Socket factory for the dedicated clients; delegates per newly opened socket. */
    static SocketFactory socketFactory() {
        return DelegatingSocketFactory.INSTANCE;
    }

    /** DNS resolver for the dedicated clients; resolves through the bound network. */
    static Dns dns() {
        return DELEGATING_DNS;
    }

    private static SocketFactory currentFactory() {
        Network network = sBound;
        return network != null ? network.getSocketFactory() : SocketFactory.getDefault();
    }

    /**
     * Delegates every socket creation to the currently bound network's
     * factory at open time (OkHttp caches only the factory, so reading the
     * binding lazily is what makes rebinding take effect without rebuilding
     * the clients).
     */
    private static final class DelegatingSocketFactory extends SocketFactory {
        static final DelegatingSocketFactory INSTANCE = new DelegatingSocketFactory();

        @Override
        public Socket createSocket() throws IOException {
            return currentFactory().createSocket();
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException, UnknownHostException {
            return currentFactory().createSocket(host, port);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
                throws IOException, UnknownHostException {
            return currentFactory().createSocket(host, port, localHost, localPort);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return currentFactory().createSocket(host, port);
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                throws IOException {
            return currentFactory().createSocket(address, port, localAddress, localPort);
        }
    }

    /**
     * Unlike the plain system resolver, a bound network resolves hostnames
     * through that network's DNS servers ({@link Network#getAllByName}) — on
     * LAN-only Wi-Fi the default-route resolver may be cellular's and unable
     * to answer LAN names at all.
     */
    private static final Dns DELEGATING_DNS = new Dns() {
        @NonNull
        @Override
        public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
            Network network = sBound;
            if (network == null) {
                return Dns.SYSTEM.lookup(hostname);
            }
            InetAddress[] addresses = network.getAllByName(hostname);
            return addresses != null ? Arrays.asList(addresses) : Collections.emptyList();
        }
    };
}
