/*
 * Copyright 2018 Hippo Seven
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

package com.hippo.ehviewer.client;

/*
 * Created by Hippo on 2018/3/23.
 */

import android.content.Context;

import androidx.annotation.NonNull;

import com.hippo.ehviewer.EhApplication;
import com.hippo.ehviewer.Hosts;
import com.hippo.ehviewer.Settings;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;


public class EhHosts implements Dns {

    private static final int DNS_LOOKUP_POOL_SIZE = 4;

    /**
     * 系统 DNS 和 DoH 共用的查找线程。上限很小，避免直连卡死时无限建线程。
     */
    private static final ThreadPoolExecutor DNS_LOOKUP_EXECUTOR;

    static {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                1,
                DNS_LOOKUP_POOL_SIZE,
                30L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "EhHosts-dns");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        DNS_LOOKUP_EXECUTOR = executor;
    }

    private static final Map<String, List<InetAddress>> builtInHosts;

    static {
        Map<String, List<InetAddress>> map = new HashMap<>();
        if (Settings.getBuiltInHosts()) {
            put(map, "e-hentai.org",
                    "104.20.18.168",
                    "104.20.19.168",
                    "172.66.132.196",
                    "172.66.140.62",
                    "104.20.18.168",
                    "172.67.2.238"
//                    "194.126.173.115"
            );
            put(map, "repo.e-hentai.org",   "104.20.18.168",
                    "104.20.19.168",
                    "172.67.2.238");
            put(map, "forums.e-hentai.org",   "172.66.132.196",
                    "172.66.140.62");
            put(map, "upld.e-hentai.org", "89.149.221.236", "95.211.208.236");
            put(map, "ehgt.org",
//                    "109.236.85.28",
//                    "62.112.8.21",
//                    "89.39.106.43",
                    "185.132.132.79",
                    "62.112.8.152",
                    "185.132.132.76",
                    "2a00:7c80:0:123::3a85",
                    "2a00:7c80:0:12d::38a1",
                    "2a00:7c80:0:13b::37a4");
//            put(map, "ehgt.org",
//                    "109.236.85.28",
//                    "62.112.8.21",
//                    "89.39.106.43");
            put(map, "raw.githubusercontent.com", "151.101.0.133", "151.101.64.133", "151.101.128.133", "151.101.192.133");

        }

        if (Settings.getBuiltEXHosts()) {
            put(map, "exhentai.org",
                    "178.175.128.251",
                    "178.175.128.252",
                    "178.175.128.253",
                    "178.175.128.254",
                    "178.175.129.251",
                    "178.175.129.252",
                    "178.175.129.253",
                    "178.175.129.254",
                    "178.175.132.19",
                    "178.175.132.20",
                    "178.175.132.21",
                    "178.175.132.22"
            );
            put(map, "upld.exhentai.org", "178.175.132.22", "178.175.129.254", "178.175.128.254");
            put(map, "s.exhentai.org",
//                    "178.175.129.251",
//                    "178.175.129.252",
                    "178.175.129.253",
                    "178.175.129.254",
//                    "178.175.128.251",
//                    "178.175.128.252",
                    "178.175.128.253",
                    "178.175.128.254",
//                    "178.175.132.19",
//                    "178.175.132.20",
                    "178.175.132.21",
                    "178.175.132.22"
            );
        }

        builtInHosts = map;
    }

    private final Hosts hosts;
    private static DnsOverHttps dnsOverHttps;

    public EhHosts(Context context) {
        hosts = EhApplication.getHosts(context);
        DnsOverHttps.Builder builder = new DnsOverHttps.Builder()
                .client(new OkHttpClient.Builder().cache(EhApplication.getOkHttpCache(context)).build())
                .url(HttpUrl.get("https://77.88.8.1/dns-query"));
        dnsOverHttps = builder.post(true).build();
    }

    private static void put(Map<String, List<InetAddress>> map, String host, String... ips) {
        List<InetAddress> addresses = new ArrayList<>();
        for (String ip : ips) {
            addresses.add(Hosts.toInetAddress(host, ip));
        }
        map.put(host, addresses);
    }


    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        List<InetAddress> inetAddresses = hosts.getList(hostname);
        if (inetAddresses != null && !inetAddresses.isEmpty()) {
            Collections.shuffle(inetAddresses, new Random(System.currentTimeMillis()));
            return inetAddresses;
        }
        if (Settings.getBuiltInHosts() || Settings.getBuiltEXHosts()) {
            inetAddresses = builtInHosts.get(hostname);
            if (inetAddresses != null) {
                Collections.shuffle(inetAddresses, new Random(System.currentTimeMillis()));
                return inetAddresses;
            }
        }
        if (Settings.getDoH()) {
            inetAddresses = lookupWithTimeout(() -> dnsOverHttps.lookup(hostname));
            if (!inetAddresses.isEmpty()) {
                Collections.shuffle(inetAddresses, new Random(System.currentTimeMillis()));
                return inetAddresses;
            }
        }
        inetAddresses = lookupWithTimeout(() -> {
            try {
                return Arrays.asList(InetAddress.getAllByName(hostname));
            } catch (NullPointerException e) {
                UnknownHostException unknownHostException =
                        new UnknownHostException("Broken system behaviour for dns lookup of " + hostname);
                unknownHostException.initCause(e);
                throw unknownHostException;
            }
        });
        Collections.shuffle(inetAddresses, new Random(System.currentTimeMillis()));
        return inetAddresses;
    }

    /**
     * 在有界线程池里做 DNS，最多等待下载设置的有效超时秒数。
     * 池子占满或超时时抛出 {@link UnknownHostException}。取消后 {@code getAllByName} 仍可能要等系统 DNS 返回。
     */
    @NonNull
    private List<InetAddress> lookupWithTimeout(@NonNull Callable<List<InetAddress>> lookup) throws UnknownHostException {
        int timeoutSeconds = Settings.getEffectiveDownloadTimeout();
        Future<List<InetAddress>> future;
        try {
            future = DNS_LOOKUP_EXECUTOR.submit(lookup);
        } catch (RejectedExecutionException e) {
            UnknownHostException unknownHostException = new UnknownHostException("DNS lookup pool is full");
            unknownHostException.initCause(e);
            throw unknownHostException;
        }
        try {
            List<InetAddress> addresses = future.get(timeoutSeconds, TimeUnit.SECONDS);
            if (addresses == null) {
                return Collections.emptyList();
            }
            return addresses;
        } catch (TimeoutException e) {
            future.cancel(true);
            UnknownHostException unknownHostException = new UnknownHostException("DNS lookup timed out");
            unknownHostException.initCause(e);
            throw unknownHostException;
        } catch (ExecutionException e) {
            future.cancel(true);
            Throwable cause = e.getCause();
            if (cause instanceof UnknownHostException) {
                throw (UnknownHostException) cause;
            }
            UnknownHostException unknownHostException = new UnknownHostException(
                    cause == null ? "DNS lookup failed" : cause.getMessage());
            unknownHostException.initCause(cause);
            throw unknownHostException;
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            UnknownHostException unknownHostException = new UnknownHostException("DNS lookup interrupted");
            unknownHostException.initCause(e);
            throw unknownHostException;
        }
    }
}
