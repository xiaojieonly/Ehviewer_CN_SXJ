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

import android.graphics.BitmapFactory;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.ehviewer.client.EhRequestBuilder;
import com.hippo.lib.yorozuya.IOUtils;
import com.hippo.streampipe.InputStreamPipe;
import com.hippo.streampipe.OutputStreamPipe;
import com.hippo.unifile.UniFile;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 原图按需拉取策略、响应校验与流式缓存写入辅助类。
 */
public final class OriginImageHelper {

    private static final int MAX_FETCH_ATTEMPTS = 5;
    private static final int SAME_URL_RETRY_LIMIT = 2;
    private static final int REJECTION_BODY_MAX_BYTES = 16 * 1024;
    private static final long PROGRESS_MIN_BYTES = 64 * 1024;
    private static final long PROGRESS_MIN_INTERVAL_MS = 150L;
    private static final Pattern PATTERN_509_WORD = Pattern.compile("\\berror\\s*509\\b|\\(509\\)");

    private OriginImageHelper() {
    }

    public enum OriginErrorCode {
        NONE,
        CANCELLED,
        NOT_LOGGED_IN,
        GP_INSUFFICIENT,
        QUOTA_509,
        HIJACKED,
        NETWORK_TIMEOUT,
        HTTP_ERROR,
        WRITE_FAILED,
        READ_FAILED,
        UNKNOWN;

        /**
         * 配额或账号鉴权类失败应当中止队列中剩余等待任务，避免继续消耗配额或重复报错。
         */
        public boolean shouldAbortRemainingQueue() {
            return this == NOT_LOGGED_IN || this == GP_INSUFFICIENT || this == QUOTA_509;
        }
    }

    public enum OriginSaveAction {
        /** 未开启原图保存或非在线画廊，走原有保存逻辑 */
        USE_STANDARD_SAVE,
        /** 专用 origin_image 缓存命中，直接导出 */
        USE_ORIGIN_CACHE,
        /** 普通页面缓存本就是以原图模式下载完成的，直接导出 */
        USE_STANDARD_CACHE_AS_ORIGIN,
        /** 需要按需拉取原图 */
        FETCH_ORIGIN_ON_DEMAND
    }

    private enum RetryAction {
        RETRY_SAME,
        RELOAD_SOURCE,
        FAIL
    }

    public static OriginSaveAction decideOriginSaveAction(
            boolean supportsOriginSave,
            boolean downloadOriginEnabled,
            boolean saveOriginOnLongPressEnabled,
            boolean hasOriginCache,
            boolean hasStandardOriginalDownloaded,
            boolean hasStandardCache) {
        if (!supportsOriginSave || (!downloadOriginEnabled && !saveOriginOnLongPressEnabled)) {
            return OriginSaveAction.USE_STANDARD_SAVE;
        }
        if (hasOriginCache) {
            return OriginSaveAction.USE_ORIGIN_CACHE;
        }
        if (hasStandardOriginalDownloaded && hasStandardCache) {
            return OriginSaveAction.USE_STANDARD_CACHE_AS_ORIGIN;
        }
        return OriginSaveAction.FETCH_ORIGIN_ON_DEMAND;
    }

    /**
     * 仅在 skipHathKey 非空时拼接 nl 参数，避免出现 nl=null。
     */
    @NonNull
    public static String buildOriginRequestUrl(@NonNull String originImageUrl, @Nullable String skipHathKey) {
        if (skipHathKey == null || skipHathKey.isEmpty()) {
            return originImageUrl;
        }
        return originImageUrl + (originImageUrl.contains("?") ? "&nl=" : "?nl=") + skipHathKey;
    }

    public static boolean is509Url(@Nullable String url) {
        return url != null && (url.endsWith("/509.gif") || url.endsWith("/509s.gif"));
    }

    /**
     * 判断图片响应是否被劫持。跳转链的第一个地址必须是请求的图片地址，
     * 最终主机也必须是已知图床或 IP。普通重定向不算劫持。
     */
    public static boolean isImageResponseHijacked(@NonNull String targetImageUrl, @NonNull Response response) {
        Response first = response;
        while (first.priorResponse() != null) {
            first = first.priorResponse();
        }
        HttpUrl expected = HttpUrl.parse(targetImageUrl);
        HttpUrl original = first.request().url();
        if (expected == null || !original.equals(expected)) {
            return true;
        }
        return !isAllowedImageHost(response.request().url().host());
    }

    /**
     * 已知图片主机：H@H、E 站图床及其子域，以及直接用 IP 出图的源站。
     */
    public static boolean isAllowedImageHost(@Nullable String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.US);
        if (normalized.indexOf(':') >= 0 || normalized.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
            return true;
        }
        return normalized.equals("hath.network") || normalized.endsWith(".hath.network")
                || normalized.equals("ehgt.org") || normalized.endsWith(".ehgt.org")
                || normalized.equals("e-hentai.org") || normalized.endsWith(".e-hentai.org")
                || normalized.equals("exhentai.org") || normalized.endsWith(".exhentai.org");
    }

    public static boolean isTimeoutFailure(@Nullable Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    public static boolean isPlainTextOrEmpty(@NonNull InputStream inputStream) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(inputStream);
        int b;
        while ((b = bis.read()) != -1) {
            if (b > 126) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    public static String resolveRedirectLocation(@NonNull Response response) {
        String location = response.header("location");
        if (location == null || location.isEmpty()) {
            return null;
        }
        HttpUrl resolved = response.request().url().resolve(location);
        return resolved != null ? resolved.toString() : location;
    }

    /**
     * 识别 fullimg.php 无重定向时返回的 HTML/文本拒绝原因。
     * 注意避免仅因完整页头导航栏包含 "Sign In" 等通用词就误判为未登录。
     */
    @NonNull
    public static OriginErrorCode classifyRedirectRejectionBody(@Nullable String body) {
        if (body == null || body.isEmpty()) {
            return OriginErrorCode.UNKNOWN;
        }
        String lower = body.toLowerCase(Locale.US);
        if (lower.contains("downloading original files of this gallery requires gp")
                || lower.contains("do not have enough gp")
                || lower.contains("not enough gp")
                || lower.contains("insufficient gp")
                || lower.contains("requires gp")) {
            return OriginErrorCode.GP_INSUFFICIENT;
        }
        if (lower.contains("you must be logged in")
                || lower.contains("you need to be logged in")
                || lower.contains("need to log in")
                || lower.contains("please log in")
                || lower.contains("must log in")
                || lower.contains("not logged in")
                || (lower.contains("act=login") && (lower.contains("username") || lower.contains("password")))) {
            return OriginErrorCode.NOT_LOGGED_IN;
        }
        if (lower.contains("exceeded your image viewing limits")
                || lower.contains("bandwidth limit")
                || lower.contains("temporarily reached the limit")
                || lower.contains("509.gif")
                || lower.contains("509s.gif")
                || PATTERN_509_WORD.matcher(lower).find()) {
            return OriginErrorCode.QUOTA_509;
        }
        return OriginErrorCode.UNKNOWN;
    }

    @FunctionalInterface
    public interface SourceReloader {
        @Nullable
        OriginPageSource reload(@Nullable String skipHathKey);
    }

    public static final class OriginPageSource {
        @Nullable
        public final String originImageUrl;
        @Nullable
        public final String skipHathKey;
        @NonNull
        public final OriginErrorCode errorCode;
        @Nullable
        public final String error;

        public OriginPageSource(@Nullable String originImageUrl, @Nullable String skipHathKey) {
            this(originImageUrl, skipHathKey, OriginErrorCode.NONE, null);
        }

        public OriginPageSource(
                @Nullable String originImageUrl,
                @Nullable String skipHathKey,
                @NonNull OriginErrorCode errorCode,
                @Nullable String error) {
            this.originImageUrl = originImageUrl;
            this.skipHathKey = skipHathKey;
            this.errorCode = errorCode;
            this.error = error;
        }
    }

    public interface ProgressListener {
        void onProgress(long downloadedBytes, long totalBytes);
    }

    /**
     * 线程安全的 OkHttp 请求取消句柄，支持在 Call 注册前取消且无竞态窗口。
     */
    public static final class CallCancelHandle {
        private final Object lock = new Object();
        private boolean cancelled;
        @Nullable
        private Call currentCall;

        public void register(@Nullable Call call) {
            boolean shouldCancel = false;
            synchronized (lock) {
                if (cancelled) {
                    shouldCancel = true;
                } else {
                    currentCall = call;
                }
            }
            if (shouldCancel && call != null) {
                call.cancel();
            }
        }

        public void clear(@Nullable Call call) {
            synchronized (lock) {
                if (currentCall == call) {
                    currentCall = null;
                }
            }
        }

        public void cancel() {
            Call toCancel;
            synchronized (lock) {
                cancelled = true;
                toCancel = currentCall;
                currentCall = null;
            }
            if (toCancel != null) {
                toCancel.cancel();
            }
        }

        public boolean isCancelled() {
            synchronized (lock) {
                return cancelled;
            }
        }
    }

    public static final class OriginFetchResult {
        public final boolean success;
        @NonNull
        public final OriginErrorCode errorCode;
        @Nullable
        public final String detail;

        private OriginFetchResult(boolean success, @NonNull OriginErrorCode errorCode, @Nullable String detail) {
            this.success = success;
            this.errorCode = errorCode;
            this.detail = detail;
        }

        public static OriginFetchResult success() {
            return new OriginFetchResult(true, OriginErrorCode.NONE, null);
        }

        public static OriginFetchResult failure(@NonNull OriginErrorCode errorCode, @Nullable String detail) {
            return new OriginFetchResult(false, errorCode, detail);
        }
    }

    private static final class RetryState {
        int sameUrlRetries;
        boolean sourceReloaded;
        boolean retrySameUrl;
        boolean retryableFailure;
        boolean reloadOnlyOnFailure;
        @Nullable
        String originImageUrl;
        @Nullable
        String skipHathKey;
        @Nullable
        String targetImageUrl;
        @NonNull
        OriginErrorCode errorCode = OriginErrorCode.READ_FAILED;
        @Nullable
        String detail;

        RetryState(@NonNull String originImageUrl, @Nullable String skipHathKey) {
            this.originImageUrl = originImageUrl;
            this.skipHathKey = skipHathKey;
        }
    }

    /**
     * 将缓存管道中的原图导出到目标目录，写入异常时自动清理残余坏文件。
     */
    @Nullable
    public static UniFile writePipeToDir(
            @NonNull InputStreamPipe pipe,
            @NonNull UniFile dir,
            @NonNull String filename) {
        OutputStream os = null;
        UniFile dst = null;
        try {
            pipe.obtain();
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(pipe.open(), null, options);
            pipe.close();
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(options.outMimeType);
            dst = dir.subFile(extension != null ? filename + "." + extension : filename);
            if (dst == null) {
                return null;
            }
            os = dst.openOutputStream();
            IOUtils.copy(pipe.open(), os);
            os.flush();
            return dst;
        } catch (IOException e) {
            if (dst != null) {
                dst.delete();
            }
            return null;
        } finally {
            pipe.close();
            pipe.release();
            IOUtils.closeQuietly(os);
        }
    }

    /**
     * 按需拉取单张原图并写入 SpiderDen 专用原图缓存，支持实时进度回调与即时取消，失败时自动清理残余缓存。
     */
    @NonNull
    public static OriginFetchResult fetchOriginImage(
            @NonNull String initialOriginImageUrl,
            @Nullable String initialSkipHathKey,
            @NonNull String referer,
            boolean resolveRedirect,
            @NonNull OkHttpClient redirectClient,
            @NonNull OkHttpClient downloadClient,
            @NonNull SpiderDen spiderDen,
            int pageIndex,
            @Nullable SourceReloader reloader,
            @Nullable ProgressListener progressListener,
            @Nullable CallCancelHandle cancelHandle) {
        RetryState state = new RetryState(initialOriginImageUrl, initialSkipHathKey);

        for (int attempt = 0; attempt < MAX_FETCH_ATTEMPTS; attempt++) {
            if (isCancelled(cancelHandle)) {
                state.errorCode = OriginErrorCode.CANCELLED;
                state.detail = null;
                break;
            }
            state.retryableFailure = false;
            state.reloadOnlyOnFailure = false;

            boolean skipRedirect = state.retrySameUrl && !isEmpty(state.targetImageUrl);
            if (!skipRedirect) {
                if (resolveRedirect) {
                    if (!resolveRedirectTarget(state, referer, redirectClient, cancelHandle)) {
                        if (handleAttemptFailure(state, reloader)) {
                            continue;
                        }
                        break;
                    }
                } else {
                    state.targetImageUrl = state.originImageUrl;
                }
            }
            state.retrySameUrl = false;

            if (isCancelled(cancelHandle)) {
                state.errorCode = OriginErrorCode.CANCELLED;
                state.detail = null;
                break;
            }
            if (isEmpty(state.targetImageUrl)) {
                state.errorCode = OriginErrorCode.UNKNOWN;
                state.detail = null;
                break;
            }

            if (downloadToOriginCache(
                    state, referer, downloadClient, spiderDen, pageIndex, progressListener, cancelHandle)) {
                return OriginFetchResult.success();
            }
            if (handleAttemptFailure(state, reloader)) {
                continue;
            }
            break;
        }

        spiderDen.removeOriginFromCache(pageIndex);
        return OriginFetchResult.failure(state.errorCode, state.detail);
    }

    private static boolean resolveRedirectTarget(
            @NonNull RetryState state,
            @NonNull String referer,
            @NonNull OkHttpClient redirectClient,
            @Nullable CallCancelHandle cancelHandle) {
        if (isEmpty(state.originImageUrl)) {
            state.errorCode = OriginErrorCode.UNKNOWN;
            state.detail = null;
            return false;
        }
        String fullImgUrl = buildOriginRequestUrl(state.originImageUrl, state.skipHathKey);
        Call redirectCall = redirectClient.newCall(new EhRequestBuilder(fullImgUrl, referer).build());
        if (cancelHandle != null) {
            cancelHandle.register(redirectCall);
        }
        Response response = null;
        try {
            response = redirectCall.execute();
            if (is509Url(response.request().url().toString())) {
                state.errorCode = OriginErrorCode.QUOTA_509;
                state.detail = null;
                return false;
            }
            String location = resolveRedirectLocation(response);
            if (location != null) {
                if (is509Url(location)) {
                    state.errorCode = OriginErrorCode.QUOTA_509;
                    state.detail = null;
                    return false;
                }
                state.targetImageUrl = location;
                return true;
            }
            if (response.code() >= 500) {
                state.errorCode = OriginErrorCode.HTTP_ERROR;
                state.detail = "Bad code: " + response.code();
                state.retryableFailure = true;
                return false;
            }
            if (response.code() >= 400) {
                state.errorCode = OriginErrorCode.HTTP_ERROR;
                state.detail = "Bad code: " + response.code();
                // 4xx 可能由页面久置后 fullimg.php key 过期引起，允许刷新一次页面源链接
                state.retryableFailure = true;
                state.reloadOnlyOnFailure = true;
                return false;
            }
            OriginErrorCode rejectionCode = classifyRedirectRejectionBody(
                    readBodyPrefix(response.body(), REJECTION_BODY_MAX_BYTES));
            state.errorCode = rejectionCode;
            state.detail = null;
            if (rejectionCode == OriginErrorCode.UNKNOWN) {
                state.retryableFailure = true;
                state.reloadOnlyOnFailure = true;
            }
            return false;
        } catch (IOException | NoSuchElementException e) {
            if (isCancelled(cancelHandle)) {
                state.errorCode = OriginErrorCode.CANCELLED;
                state.detail = null;
                return false;
            }
            state.errorCode = isTimeoutFailure(e) ? OriginErrorCode.NETWORK_TIMEOUT : OriginErrorCode.READ_FAILED;
            state.detail = null;
            state.retryableFailure = true;
            return false;
        } finally {
            if (cancelHandle != null) {
                cancelHandle.clear(redirectCall);
            }
            if (response != null) {
                response.close();
            }
        }
    }

    private static boolean downloadToOriginCache(
            @NonNull RetryState state,
            @NonNull String referer,
            @NonNull OkHttpClient downloadClient,
            @NonNull SpiderDen spiderDen,
            int pageIndex,
            @Nullable ProgressListener progressListener,
            @Nullable CallCancelHandle cancelHandle) {
        Call downloadCall = downloadClient.newCall(new EhRequestBuilder(state.targetImageUrl, referer).build());
        if (cancelHandle != null) {
            cancelHandle.register(downloadCall);
        }
        InputStream is = null;
        Response response = null;
        boolean writingToPipe = false;
        try {
            response = downloadCall.execute();
            if (isImageResponseHijacked(state.targetImageUrl, response)) {
                state.errorCode = OriginErrorCode.HIJACKED;
                state.detail = null;
                return false;
            }
            if (is509Url(response.request().url().toString())) {
                state.errorCode = OriginErrorCode.QUOTA_509;
                state.detail = null;
                return false;
            }
            if (response.code() >= 400) {
                state.errorCode = OriginErrorCode.HTTP_ERROR;
                state.detail = "Bad code: " + response.code();
                state.retryableFailure = true;
                return false;
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) {
                state.errorCode = OriginErrorCode.READ_FAILED;
                state.detail = "Empty response body";
                state.retryableFailure = true;
                return false;
            }

            OutputStreamPipe osPipe = spiderDen.openOriginCacheOutputStreamPipe(pageIndex);
            if (osPipe == null) {
                state.errorCode = OriginErrorCode.WRITE_FAILED;
                state.detail = null;
                return false;
            }

            long contentLength = responseBody.contentLength();
            long receivedSize = 0;
            long lastNotifyBytes = 0;
            long lastNotifyTime = System.currentTimeMillis();
            if (progressListener != null) {
                progressListener.onProgress(0L, contentLength);
            }
            try {
                is = responseBody.byteStream();
                osPipe.obtain();
                OutputStream os = osPipe.open();
                byte[] buffer = new byte[1024 * 4];
                while (!isCancelled(cancelHandle)) {
                    int bytesRead = is.read(buffer);
                    if (bytesRead == -1) {
                        break;
                    }
                    writingToPipe = true;
                    os.write(buffer, 0, bytesRead);
                    writingToPipe = false;
                    receivedSize += bytesRead;
                    if (progressListener != null) {
                        long now = System.currentTimeMillis();
                        if (receivedSize - lastNotifyBytes >= PROGRESS_MIN_BYTES
                                || now - lastNotifyTime >= PROGRESS_MIN_INTERVAL_MS) {
                            progressListener.onProgress(receivedSize, contentLength);
                            lastNotifyBytes = receivedSize;
                            lastNotifyTime = now;
                        }
                    }
                }
                if (!isCancelled(cancelHandle)) {
                    writingToPipe = true;
                    os.flush();
                    writingToPipe = false;
                    if (progressListener != null && receivedSize > lastNotifyBytes) {
                        progressListener.onProgress(receivedSize, contentLength);
                    }
                }
            } finally {
                IOUtils.closeQuietly(is);
                is = null;
                response.close();
                response = null;
                osPipe.close();
                osPipe.release();
            }

            if (isCancelled(cancelHandle)) {
                state.errorCode = OriginErrorCode.CANCELLED;
                state.detail = null;
                return false;
            }
            if (contentLength >= 0 && receivedSize < contentLength) {
                spiderDen.removeOriginFromCache(pageIndex);
                state.errorCode = OriginErrorCode.READ_FAILED;
                state.detail = "Incomplete";
                state.retryableFailure = true;
                return false;
            }

            InputStreamPipe isPipe = spiderDen.openOriginCacheInputStreamPipe(pageIndex);
            if (isPipe == null) {
                spiderDen.removeOriginFromCache(pageIndex);
                state.errorCode = OriginErrorCode.READ_FAILED;
                state.detail = null;
                return false;
            }
            boolean isPlainTxt;
            try {
                isPipe.obtain();
                isPlainTxt = isPlainTextOrEmpty(isPipe.open());
            } finally {
                isPipe.close();
                isPipe.release();
            }
            if (isPlainTxt) {
                spiderDen.removeOriginFromCache(pageIndex);
                state.errorCode = OriginErrorCode.READ_FAILED;
                state.detail = null;
                state.retryableFailure = true;
                return false;
            }
            if (isCancelled(cancelHandle)) {
                state.errorCode = OriginErrorCode.CANCELLED;
                state.detail = null;
                return false;
            }
            return true;
        } catch (IOException | NoSuchElementException e) {
            spiderDen.removeOriginFromCache(pageIndex);
            if (isCancelled(cancelHandle)) {
                state.errorCode = OriginErrorCode.CANCELLED;
                state.detail = null;
                return false;
            }
            if (writingToPipe) {
                state.errorCode = OriginErrorCode.WRITE_FAILED;
                state.detail = null;
                return false;
            }
            state.errorCode = isTimeoutFailure(e) ? OriginErrorCode.NETWORK_TIMEOUT : OriginErrorCode.READ_FAILED;
            state.detail = null;
            state.retryableFailure = true;
            return false;
        } finally {
            if (cancelHandle != null) {
                cancelHandle.clear(downloadCall);
            }
            IOUtils.closeQuietly(is);
            if (response != null) {
                response.close();
            }
        }
    }

    private static boolean isEmpty(@Nullable String s) {
        return s == null || s.isEmpty();
    }

    private static boolean isCancelled(@Nullable CallCancelHandle cancelHandle) {
        return Thread.currentThread().isInterrupted()
                || (cancelHandle != null && cancelHandle.isCancelled());
    }

    @NonNull
    private static RetryAction nextRetryAction(
            int sameUrlRetries,
            boolean sourceReloaded,
            @Nullable String skipHathKey) {
        if (sourceReloaded) {
            return RetryAction.FAIL;
        }
        if (sameUrlRetries < SAME_URL_RETRY_LIMIT) {
            return RetryAction.RETRY_SAME;
        }
        if (!isEmpty(skipHathKey)) {
            return RetryAction.RELOAD_SOURCE;
        }
        return RetryAction.FAIL;
    }

    /**
     * 按失败类型与重试策略推进状态；若可继续下一轮尝试返回 true，否则返回 false。
     */
    private static boolean handleAttemptFailure(
            @NonNull RetryState state,
            @Nullable SourceReloader reloader) {
        state.retrySameUrl = false;
        if (!state.retryableFailure) {
            return false;
        }
        if (state.reloadOnlyOnFailure) {
            return !state.sourceReloaded && tryReloadSource(state, reloader);
        }
        switch (nextRetryAction(state.sameUrlRetries, state.sourceReloaded, state.skipHathKey)) {
            case RETRY_SAME:
                state.sameUrlRetries++;
                state.retrySameUrl = true;
                return true;
            case RELOAD_SOURCE:
                return tryReloadSource(state, reloader);
            case FAIL:
            default:
                return false;
        }
    }

    private static boolean tryReloadSource(
            @NonNull RetryState state,
            @Nullable SourceReloader reloader) {
        OriginPageSource reloaded = reloadSourceIntoState(state, reloader);
        if (reloaded == null) {
            return false;
        }
        if (reloaded.errorCode != OriginErrorCode.NONE) {
            state.errorCode = reloaded.errorCode;
            state.detail = reloaded.error;
            return false;
        }
        return true;
    }

    @Nullable
    private static OriginPageSource reloadSourceIntoState(
            @NonNull RetryState state,
            @Nullable SourceReloader reloader) {
        if (reloader == null) {
            return null;
        }
        OriginPageSource reloaded = reloader.reload(state.skipHathKey);
        if (reloaded == null) {
            return null;
        }
        if (reloaded.errorCode != OriginErrorCode.NONE) {
            return reloaded;
        }
        if (reloaded.originImageUrl == null || reloaded.originImageUrl.isEmpty()) {
            return null;
        }
        state.originImageUrl = reloaded.originImageUrl;
        state.skipHathKey = reloaded.skipHathKey;
        state.targetImageUrl = null;
        state.sourceReloaded = true;
        state.sameUrlRetries = 0;
        state.retrySameUrl = false;
        return reloaded;
    }

    @NonNull
    private static String readBodyPrefix(@Nullable ResponseBody body, int maxBytes) throws IOException {
        if (body == null || maxBytes <= 0) {
            return "";
        }
        try (InputStream is = body.byteStream()) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buffer = new byte[Math.min(2048, maxBytes)];
            int total = 0;
            while (total < maxBytes) {
                int toRead = Math.min(buffer.length, maxBytes - total);
                int read = is.read(buffer, 0, toRead);
                if (read == -1) {
                    break;
                }
                baos.write(buffer, 0, read);
                total += read;
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
