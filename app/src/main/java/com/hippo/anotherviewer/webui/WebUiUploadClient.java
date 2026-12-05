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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.alibaba.fastjson.JSON;
import com.hippo.unifile.UniFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSink;

/**
 * Thin REST client for the WebUI companion server's download-upload (push)
 * endpoints (see {@code contracts/openapi.yaml}, prefix
 * {@code /api/v1/download/upload/}).
 *
 * <p>Mirrors {@link WebUiApiClient} in style (dedicated OkHttp client, bearer
 * auth, fastjson) but lives in its own file so the sync client can evolve
 * independently. All calls are synchronous and must run off the main thread;
 * pages stream from the {@link UniFile} without being buffered into memory.
 */
public final class WebUiUploadClient {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final MediaType OCTET_MEDIA = MediaType.get("application/octet-stream");

    private static volatile OkHttpClient sClient;

    private WebUiUploadClient() {}

    private static OkHttpClient client() {
        OkHttpClient client = sClient;
        if (client == null) {
            synchronized (WebUiUploadClient.class) {
                client = sClient;
                if (client == null) {
                    client = new OkHttpClient.Builder()
                            .connectTimeout(10, TimeUnit.SECONDS)
                            .readTimeout(120, TimeUnit.SECONDS)
                            .writeTimeout(60, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            // ADR-0007 D4：与同步客户端同源绑定（上传是最重的
                            // 流量，默认网络翻转时最不能被打断）。
                            .socketFactory(WebUiNetworkBinding.socketFactory())
                            .dns(WebUiNetworkBinding.dns())
                            .build();
                    sClient = client;
                }
            }
        }
        return client;
    }

    /** 驱逐连接池（绑定目标变化时由 {@link WebUiNetworkBinding} 调用）。 */
    static void invalidateConnections() {
        OkHttpClient client = sClient;
        if (client != null) {
            client.connectionPool().evictAll();
        }
    }

    /**
     * PUT /api/v1/download/upload/{gid} — registers or updates the download
     * row and returns the pages the server already has (resume support).
     * The server answers a non-force gid conflict with 400 + an
     * InitResponse(success=false); the caller decides to skip that gallery.
     */
    @NonNull
    public static WebUiUploadModels.InitResponse uploadInit(@NonNull WebUiConfig config, long gid,
            @NonNull WebUiUploadModels.UploadInitRequest request) throws IOException {
        Request.Builder builder = new Request.Builder()
                .url(config.baseUrl() + "/api/v1/download/upload/" + gid)
                .put(RequestBody.create(JSON.toJSONString(request), JSON_MEDIA));
        addAuth(builder, config.getToken());
        try (Response response = client().newCall(builder.build()).execute()) {
            ResponseBody body = response.body();
            String text = body != null ? body.string() : "";
            WebUiUploadModels.InitResponse parsed;
            try {
                parsed = JSON.parseObject(text, WebUiUploadModels.InitResponse.class);
            } catch (RuntimeException e) {
                // 反代/错误页返回非 JSON（如 HTML 502）：包装成 IOException，
                // 调用方（pushOne）只捕 IOException——否则 RuntimeException 逃逸
                // executor 线程导致前台服务崩溃。
                throw new IOException("Malformed init response (HTTP " + response.code() + "): " + e.getMessage(), e);
            }
            if (parsed == null) {
                throw new IOException("HTTP " + response.code() + " " + response.message());
            }
            return parsed;
        }
    }

    /**
     * POST /api/v1/download/upload/{gid}/page/{page} — uploads one page
     * (multipart, streamed from the {@link UniFile}). Content-type is inferred
     * from the file extension; the server keeps the original extension.
     */
    public static boolean uploadPage(@NonNull WebUiConfig config, long gid, int page,
            @NonNull UniFile file) throws IOException {
        String name = file.getName();
        MultipartBody body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", name != null ? name : ("page" + page),
                        streamBody(file, mediaTypeOf(name)))
                .build();
        Request.Builder builder = new Request.Builder()
                .url(config.baseUrl() + "/api/v1/download/upload/" + gid + "/page/" + page)
                .post(body);
        addAuth(builder, config.getToken());
        try (Response response = client().newCall(builder.build()).execute()) {
            return response.isSuccessful();
        }
    }

    /** POST /api/v1/download/upload/{gid}/complete — finalizes the push. */
    public static boolean uploadComplete(@NonNull WebUiConfig config, long gid, int total)
            throws IOException {
        WebUiUploadModels.CompleteRequest request = new WebUiUploadModels.CompleteRequest();
        request.total = total;
        request.done = total;
        Request.Builder builder = new Request.Builder()
                .url(config.baseUrl() + "/api/v1/download/upload/" + gid + "/complete")
                .post(RequestBody.create(JSON.toJSONString(request), JSON_MEDIA));
        addAuth(builder, config.getToken());
        try (Response response = client().newCall(builder.build()).execute()) {
            return response.isSuccessful();
        }
    }

    /**
     * Outcome of one integrity evidence push, decidable by the caller without
     * inspecting status codes: accepted (done for now), retryable failure
     * (transient — leave the ledger entry and try again next sync cycle) or
     * permanent failure (the server deterministically rejected this payload —
     * retrying the identical body can never succeed, stop retrying).
     */
    public enum IntegrityPushResult {
        ACCEPTED, RETRYABLE_FAILURE, PERMANENT_FAILURE
    }

    /**
     * POST /api/v1/integrity/hashes/{gid} — pushes one gallery's per-page
     * hashes as peer evidence (download file-integrity Wave 3 A5; contract
     * {@code pushIntegrityHashes}). {@code jsonBody} is the pre-serialized
     * contract array ({@code [{"page":1-based,"ext","size","hash","algo"},...]}),
     * built by the sync engine from the {@code page_file_hash} baselines.
     *
     * <p>Never throws and never interrupts the sync cycle — a failure is
     * silent by contract (the engine keeps the ledger entry and retries on a
     * later cycle): HTTP 200 → {@link IntegrityPushResult#ACCEPTED};
     * 400 (malformed hash/page/algo/oversized batch) and 404 (server has no
     * download row for the gid) → {@link IntegrityPushResult#PERMANENT_FAILURE};
     * every other status (401/403/429/5xx), {@link IOException} or a network
     * error → {@link IntegrityPushResult#RETRYABLE_FAILURE}.
     */
    @NonNull
    public static IntegrityPushResult postIntegrityHashes(@NonNull WebUiConfig config, long gid,
            @NonNull String jsonBody) {
        Request.Builder builder = new Request.Builder()
                .url(config.baseUrl() + "/api/v1/integrity/hashes/" + gid)
                .post(RequestBody.create(jsonBody, JSON_MEDIA));
        addAuth(builder, config.getToken());
        try (Response response = client().newCall(builder.build()).execute()) {
            if (response.isSuccessful()) {
                return IntegrityPushResult.ACCEPTED;
            }
            int code = response.code();
            return code == 400 || code == 404
                    ? IntegrityPushResult.PERMANENT_FAILURE
                    : IntegrityPushResult.RETRYABLE_FAILURE;
        } catch (IOException e) {
            return IntegrityPushResult.RETRYABLE_FAILURE;
        }
    }

    private static void addAuth(Request.Builder builder, String token) {
        if (token != null && !token.isEmpty()) {
            builder.header("Authorization", "Bearer " + token);
        }
    }

    /** Content-type by file extension; unknown extensions fall back to octet-stream. */
    private static MediaType mediaTypeOf(@Nullable String name) {
        if (name == null) {
            return OCTET_MEDIA;
        }
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return MediaType.get("image/jpeg");
        }
        if (lower.endsWith(".png")) {
            return MediaType.get("image/png");
        }
        if (lower.endsWith(".gif")) {
            return MediaType.get("image/gif");
        }
        if (lower.endsWith(".webp")) {
            return MediaType.get("image/webp");
        }
        return OCTET_MEDIA;
    }

    /**
     * Streams a {@link UniFile} into the request body in 64 KiB chunks — a
     * SAF document never needs to be buffered into memory, however large.
     */
    private static RequestBody streamBody(@NonNull final UniFile file,
            @NonNull final MediaType mediaType) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return mediaType;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                try (InputStream in = file.openInputStream()) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        sink.write(buffer, 0, read);
                    }
                }
            }
        };
    }
}
