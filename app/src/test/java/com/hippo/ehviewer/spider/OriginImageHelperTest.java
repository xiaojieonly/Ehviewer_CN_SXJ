/*
 * Copyright 2026 Ehviewer Contributors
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

package com.hippo.ehviewer.spider;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.hippo.beerbelly.SimpleDiskCache;
import com.hippo.ehviewer.client.EhCacheKeyFactory;
import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.spider.OriginImageHelper.CallCancelHandle;
import com.hippo.ehviewer.spider.OriginImageHelper.OriginErrorCode;
import com.hippo.ehviewer.spider.OriginImageHelper.OriginFetchResult;
import com.hippo.ehviewer.spider.OriginImageHelper.OriginPageSource;
import com.hippo.ehviewer.spider.OriginImageHelper.OriginSaveAction;
import com.hippo.lib.yorozuya.IOUtils;
import com.hippo.streampipe.InputStreamPipe;

import org.joor.Reflect;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

public class OriginImageHelperTest {

    private static final String REFERER = "https://e-hentai.org/s/abc/123-1";
    private static final String FULLIMG_URL = "https://e-hentai.org/fullimg.php?gid=123&page=1&key=k1";
    private static final String CDN_URL = "https://cdn.hath.network/h/origin.png";
    private static final byte[] SAMPLE_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            (byte) 0xFF, (byte) 0xAA, 0x11, 0x22
    };

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private SimpleDiskCache previousCache;
    private SimpleDiskCache testCache;
    private SpiderDen spiderDen;

    @Before
    public void setUp() throws Exception {
        previousCache = Reflect.on(SpiderDen.class).field("sCache").get();
        testCache = new SimpleDiskCache(tempFolder.newFolder("image"), 4 * 1024 * 1024);
        Reflect.on(SpiderDen.class).set("sCache", testCache);

        GalleryInfo info = new GalleryInfo();
        info.gid = 123L;
        spiderDen = new SpiderDen(info);
    }

    @After
    public void tearDown() {
        Reflect.on(SpiderDen.class).set("sCache", previousCache);
    }

    @Test
    public void decisionMatrixAndCacheIsolation() {
        assertEquals(OriginSaveAction.USE_STANDARD_SAVE,
                OriginImageHelper.decideOriginSaveAction(false, true, true, true, true, true));
        assertEquals(OriginSaveAction.USE_STANDARD_SAVE,
                OriginImageHelper.decideOriginSaveAction(true, false, false, true, true, true));
        assertEquals(OriginSaveAction.USE_ORIGIN_CACHE,
                OriginImageHelper.decideOriginSaveAction(true, false, true, true, false, true));
        assertEquals(OriginSaveAction.USE_STANDARD_CACHE_AS_ORIGIN,
                OriginImageHelper.decideOriginSaveAction(true, true, false, false, true, true));
        assertEquals(OriginSaveAction.FETCH_ORIGIN_ON_DEMAND,
                OriginImageHelper.decideOriginSaveAction(true, false, true, false, false, true));

        assertEquals(FULLIMG_URL, OriginImageHelper.buildOriginRequestUrl(FULLIMG_URL, null));
        assertEquals(FULLIMG_URL, OriginImageHelper.buildOriginRequestUrl(FULLIMG_URL, ""));
        assertEquals(FULLIMG_URL + "&nl=12345", OriginImageHelper.buildOriginRequestUrl(FULLIMG_URL, "12345"));
        assertEquals("https://e-hentai.org/fullimg.php?nl=12345",
                OriginImageHelper.buildOriginRequestUrl("https://e-hentai.org/fullimg.php", "12345"));

        assertNotEquals(EhCacheKeyFactory.getImageKey(100L, 2),
                EhCacheKeyFactory.getOriginImageKey(100L, 2));
        assertEquals("origin_image:100:2", EhCacheKeyFactory.getOriginImageKey(100L, 2));
    }

    @Test
    public void rejectionClassificationAndAbortRules() {
        assertEquals(OriginErrorCode.GP_INSUFFICIENT,
                OriginImageHelper.classifyRedirectRejectionBody(
                        "Downloading original files of this gallery requires GP, and you do not have enough."));
        assertEquals(OriginErrorCode.NOT_LOGGED_IN,
                OriginImageHelper.classifyRedirectRejectionBody("You must be logged in to do this."));
        // 页面通用页头包含 Sign In 不应误判为未登录
        assertEquals(OriginErrorCode.UNKNOWN,
                OriginImageHelper.classifyRedirectRejectionBody(
                        "<html><nav>Sign In</nav><p>Temporary error</p></html>"));
        assertEquals(OriginErrorCode.QUOTA_509,
                OriginImageHelper.classifyRedirectRejectionBody("You have exceeded your image viewing limits."));
        assertEquals(OriginErrorCode.QUOTA_509,
                OriginImageHelper.classifyRedirectRejectionBody("Error 509 bandwidth limit"));

        assertTrue(OriginImageHelper.is509Url("https://ehgt.org/g/509.gif"));
        assertTrue(OriginImageHelper.is509Url("https://ehgt.org/g/509s.gif"));
        assertFalse(OriginImageHelper.is509Url(CDN_URL));

        assertTrue(OriginErrorCode.NOT_LOGGED_IN.shouldAbortRemainingQueue());
        assertTrue(OriginErrorCode.GP_INSUFFICIENT.shouldAbortRemainingQueue());
        assertTrue(OriginErrorCode.QUOTA_509.shouldAbortRemainingQueue());
        assertFalse(OriginErrorCode.NETWORK_TIMEOUT.shouldAbortRemainingQueue());
        assertFalse(OriginErrorCode.HIJACKED.shouldAbortRemainingQueue());
        assertFalse(OriginErrorCode.WRITE_FAILED.shouldAbortRemainingQueue());
    }

    @Test
    public void fetchOriginImageRedirectsDownloadsAndReportsProgress() throws Exception {
        List<String> requested = new ArrayList<>();
        OkHttpClient redirectClient = clientFor(chain -> {
            Request req = chain.request();
            requested.add(req.url().toString());
            return response(req, 302, CDN_URL, null);
        });
        OkHttpClient downloadClient = clientFor(chain -> {
            Request req = chain.request();
            requested.add(req.url().toString());
            return response(req, 200, null, ResponseBody.create(MediaType.get("image/png"), SAMPLE_PNG));
        });

        List<Long> reportedBytes = new ArrayList<>();
        OriginFetchResult result = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, "nl-key", REFERER, true,
                redirectClient, downloadClient, spiderDen, 0, null,
                (downloaded, total) -> reportedBytes.add(downloaded), null);

        assertTrue(result.success);
        assertEquals(OriginErrorCode.NONE, result.errorCode);
        assertEquals(FULLIMG_URL + "&nl=nl-key", requested.get(0));
        assertEquals(CDN_URL, requested.get(1));
        assertTrue(spiderDen.containOriginInCache(0));
        assertFalse(testCache.contain(EhCacheKeyFactory.getImageKey(123L, 0)));
        assertArrayEquals(SAMPLE_PNG, readCachedOrigin(0));
        assertFalse(reportedBytes.isEmpty());
        assertEquals(Long.valueOf(SAMPLE_PNG.length), reportedBytes.get(reportedBytes.size() - 1));
    }

    @Test
    public void fetchDirectFallbackWithoutRedirect() throws Exception {
        AtomicInteger redirectCalls = new AtomicInteger();
        OkHttpClient redirectClient = clientFor(chain -> {
            redirectCalls.incrementAndGet();
            throw new AssertionError("Should not call redirect client");
        });
        OkHttpClient downloadClient = clientFor(chain ->
                response(chain.request(), 200, null, ResponseBody.create(MediaType.get("image/png"), SAMPLE_PNG)));

        OriginFetchResult result = OriginImageHelper.fetchOriginImage(
                CDN_URL, null, REFERER, false,
                redirectClient, downloadClient, spiderDen, 1, null, null, null);

        assertTrue(result.success);
        assertEquals(0, redirectCalls.get());
        assertArrayEquals(SAMPLE_PNG, readCachedOrigin(1));
    }

    @Test
    public void redirectRejectionsAndHijackCleanCache() {
        OkHttpClient noDownload = clientFor(chain -> {
            throw new AssertionError("Should not download");
        });

        OriginFetchResult gpFail = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, null, REFERER, true,
                clientFor(c -> response(c.request(), 200, null,
                        ResponseBody.create(MediaType.get("text/html"), "Not enough GP"))),
                noDownload, spiderDen, 2, null, null, null);
        assertFalse(gpFail.success);
        assertEquals(OriginErrorCode.GP_INSUFFICIENT, gpFail.errorCode);

        OriginFetchResult quota509 = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, null, REFERER, true,
                clientFor(c -> response(c.request(), 302, "https://ehgt.org/g/509.gif", null)),
                noDownload, spiderDen, 2, null, null, null);
        assertFalse(quota509.success);
        assertEquals(OriginErrorCode.QUOTA_509, quota509.errorCode);

        OriginFetchResult hijacked = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, null, REFERER, true,
                clientFor(c -> response(c.request(), 302, "https://evil.example.com/fake.jpg", null)),
                clientFor(c -> response(c.request(), 200, null,
                        ResponseBody.create(MediaType.get("image/jpeg"), SAMPLE_PNG))),
                spiderDen, 2, null, null, null);
        assertFalse(hijacked.success);
        assertEquals(OriginErrorCode.HIJACKED, hijacked.errorCode);
        assertFalse(spiderDen.containOriginInCache(2));
    }

    @Test
    public void redirect4xxReloadsSourceOnce() throws Exception {
        AtomicInteger redirectCount = new AtomicInteger();
        AtomicInteger reloadCount = new AtomicInteger();
        List<String> requestedRedirectUrls = new ArrayList<>();

        OkHttpClient redirectClient = clientFor(chain -> {
            requestedRedirectUrls.add(chain.request().url().toString());
            if (redirectCount.incrementAndGet() == 1) {
                return response(chain.request(), 403, null, null);
            }
            return response(chain.request(), 302, CDN_URL, null);
        });
        OkHttpClient downloadClient = clientFor(chain ->
                response(chain.request(), 200, null, ResponseBody.create(MediaType.get("image/png"), SAMPLE_PNG)));

        OriginFetchResult result = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, "k-old", REFERER, true,
                redirectClient, downloadClient, spiderDen, 3,
                skipKey -> {
                    reloadCount.incrementAndGet();
                    return new OriginPageSource("https://e-hentai.org/fullimg.php?gid=123&page=4&key=k2", "k-new");
                },
                null, null);

        assertTrue(result.success);
        assertEquals(1, reloadCount.get());
        assertEquals(2, redirectCount.get());
        assertEquals("https://e-hentai.org/fullimg.php?gid=123&page=4&key=k2&nl=k-new", requestedRedirectUrls.get(1));
        assertArrayEquals(SAMPLE_PNG, readCachedOrigin(3));
    }

    @Test
    public void downloadFailureRetriesSameUrlThenReloadsSource() throws Exception {
        AtomicInteger redirectCount = new AtomicInteger();
        AtomicInteger downloadCount = new AtomicInteger();
        AtomicInteger reloadCount = new AtomicInteger();
        String newCdnUrl = "https://cdn2.hath.network/h/origin2.png";
        List<String> downloadUrls = new ArrayList<>();

        OkHttpClient redirectClient = clientFor(chain -> {
            if (redirectCount.incrementAndGet() == 1) {
                return response(chain.request(), 302, CDN_URL, null);
            }
            return response(chain.request(), 302, newCdnUrl, null);
        });
        OkHttpClient downloadClient = clientFor(chain -> {
            downloadUrls.add(chain.request().url().toString());
            // 前 3 次均失败（初始 1 次 + 同址重试 2 次），换源后的第 4 次成功
            if (downloadCount.incrementAndGet() <= 3) {
                return response(chain.request(), 500, null, null);
            }
            return response(chain.request(), 200, null, ResponseBody.create(MediaType.get("image/png"), SAMPLE_PNG));
        });

        OriginFetchResult result = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, "k1", REFERER, true,
                redirectClient, downloadClient, spiderDen, 6,
                skipKey -> {
                    reloadCount.incrementAndGet();
                    return new OriginPageSource("https://e-hentai.org/fullimg.php?gid=123&page=7&key=k2", "k2");
                },
                null, null);

        assertTrue(result.success);
        assertEquals(1, reloadCount.get());
        assertEquals(2, redirectCount.get());
        assertEquals(4, downloadCount.get());
        assertEquals(CDN_URL, downloadUrls.get(0));
        assertEquals(CDN_URL, downloadUrls.get(1));
        assertEquals(CDN_URL, downloadUrls.get(2));
        assertEquals(newCdnUrl, downloadUrls.get(3));
        assertArrayEquals(SAMPLE_PNG, readCachedOrigin(6));
    }

    @Test
    public void timeoutAndPlainTextFailuresFailAndCleanPartialCache() {
        OkHttpClient redirectClient = clientFor(c -> response(c.request(), 302, CDN_URL, null));

        OriginFetchResult timeoutRes = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, null, REFERER, true,
                redirectClient,
                clientFor(c -> {
                    throw new SocketTimeoutException("idle");
                }),
                spiderDen, 4, null, null, null);
        assertFalse(timeoutRes.success);
        assertEquals(OriginErrorCode.NETWORK_TIMEOUT, timeoutRes.errorCode);
        assertFalse(spiderDen.containOriginInCache(4));

        OriginFetchResult plainTextRes = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, null, REFERER, true,
                redirectClient,
                clientFor(c -> response(c.request(), 200, null,
                        ResponseBody.create(MediaType.get("text/plain"), "not an image"))),
                spiderDen, 4, null, null, null);
        assertFalse(plainTextRes.success);
        assertEquals(OriginErrorCode.READ_FAILED, plainTextRes.errorCode);
        assertFalse(spiderDen.containOriginInCache(4));
    }

    @Test
    public void callCancelHandleCancelsMidStreamAndCleansCache() {
        CallCancelHandle cancelHandle = new CallCancelHandle();
        OkHttpClient redirectClient = clientFor(c -> response(c.request(), 302, CDN_URL, null));
        OkHttpClient slowDownloadClient = clientFor(chain -> {
            ResponseBody delegate = ResponseBody.create(MediaType.get("image/png"), new byte[1024]);
            ResponseBody cancellingBody = new ResponseBody() {
                @Override
                public MediaType contentType() {
                    return delegate.contentType();
                }

                @Override
                public long contentLength() {
                    return delegate.contentLength();
                }

                @Override
                public BufferedSource source() {
                    return Okio.buffer(new ForwardingSource(delegate.source()) {
                        @Override
                        public long read(Buffer sink, long byteCount) throws IOException {
                            cancelHandle.cancel();
                            return super.read(sink, byteCount);
                        }
                    });
                }
            };
            return response(chain.request(), 200, null, cancellingBody);
        });

        OriginFetchResult res = OriginImageHelper.fetchOriginImage(
                FULLIMG_URL, null, REFERER, true,
                redirectClient, slowDownloadClient, spiderDen, 5, null, null, cancelHandle);

        assertFalse(res.success);
        assertEquals(OriginErrorCode.CANCELLED, res.errorCode);
        assertFalse(spiderDen.containOriginInCache(5));

        // 已取消的句柄在注册 Call 时应立即取消
        CallCancelHandle preCancelled = new CallCancelHandle();
        preCancelled.cancel();
        okhttp3.Call call = slowDownloadClient.newCall(new Request.Builder().url(CDN_URL).build());
        preCancelled.register(call);
        assertTrue(call.isCanceled());
    }

    @Test
    public void allowedHostsAndRedirectChainHijackDetection() {
        assertTrue(OriginImageHelper.isAllowedImageHost("cdn.hath.network"));
        assertTrue(OriginImageHelper.isAllowedImageHost("ul.ehgt.org"));
        assertTrue(OriginImageHelper.isAllowedImageHost("192.0.2.10"));
        assertTrue(OriginImageHelper.isAllowedImageHost("2001:db8::1"));
        assertFalse(OriginImageHelper.isAllowedImageHost("evil.example.com"));
        assertFalse(OriginImageHelper.isAllowedImageHost(""));

        Request initialReq = new Request.Builder().url(CDN_URL).build();
        Response prior = new Response.Builder()
                .request(initialReq)
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "https://ul.ehgt.org/image.png")
                .build();
        Response allowedRedirect = new Response.Builder()
                .request(new Request.Builder().url("https://ul.ehgt.org/image.png").build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .priorResponse(prior)
                .body(ResponseBody.create(null, new byte[0]))
                .build();
        assertFalse(OriginImageHelper.isImageResponseHijacked(CDN_URL, allowedRedirect));
    }

    private byte[] readCachedOrigin(int index) throws IOException {
        InputStreamPipe pipe = spiderDen.openOriginCacheInputStreamPipe(index);
        assertTrue(pipe != null);
        try {
            pipe.obtain();
            try (InputStream is = pipe.open()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                IOUtils.copy(is, baos);
                return baos.toByteArray();
            }
        } finally {
            pipe.close();
            pipe.release();
        }
    }

    private static OkHttpClient clientFor(Interceptor interceptor) {
        return new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(interceptor)
                .build();
    }

    private static Response response(Request request, int code, String location, ResponseBody body) {
        Response.Builder builder = new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP " + code);
        if (location != null) {
            builder.header("Location", location);
        }
        if (body != null) {
            builder.body(body);
        } else {
            builder.body(ResponseBody.create(null, new byte[0]));
        }
        return builder.build();
    }
}
