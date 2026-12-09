/*
 * Copyright 2016 Hippo Seven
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

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.os.AsyncTask;
import android.os.Process;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.webkit.MimeTypeMap;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import com.hippo.beerbelly.SimpleDiskCache;
import com.hippo.ehviewer.Analytics;
import com.hippo.ehviewer.EhApplication;
import com.hippo.ehviewer.GetText;
import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhEngine;
import com.hippo.ehviewer.client.EhRequestBuilder;
import com.hippo.ehviewer.client.EhUrl;
import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.client.data.PreviewSet;
import com.hippo.ehviewer.client.exception.Image509Exception;
import com.hippo.ehviewer.client.exception.ParseException;
import com.hippo.ehviewer.client.parser.GalleryDetailParser;
import com.hippo.ehviewer.client.parser.GalleryMultiPageViewerParser;
import com.hippo.ehviewer.client.parser.GalleryPageApiParser;
import com.hippo.ehviewer.client.parser.GalleryPageParser;
import com.hippo.ehviewer.client.parser.GalleryPageUrlParser;
import com.hippo.ehviewer.gallery.GalleryProvider2;
import com.hippo.lib.glgallery.GalleryPageView;
import com.hippo.lib.glgallery.GalleryProvider;
import com.hippo.lib.image.Image;
//import com.hippo.lib.image.Image1;
import com.hippo.streampipe.InputStreamPipe;
import com.hippo.streampipe.OutputStreamPipe;
import com.hippo.unifile.UniFile;
import com.hippo.util.ExceptionUtils;
import com.hippo.util.IoThreadPoolExecutor;
import com.hippo.lib.yorozuya.IOUtils;
import com.hippo.lib.yorozuya.MathUtils;
import com.hippo.lib.yorozuya.OSUtils;
import com.hippo.lib.yorozuya.StringUtils;
import com.hippo.lib.yorozuya.Utilities;
import com.hippo.lib.yorozuya.collect.SparseJLArray;
import com.hippo.lib.yorozuya.thread.PriorityThread;
import com.hippo.lib.yorozuya.thread.PriorityThreadFactory;

import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

public final class SpiderQueen implements Runnable {

    public static final int MODE_READ = 0;
    public static final int MODE_DOWNLOAD = 1;
    public static final int STATE_NONE = 0;
    public static final int STATE_DOWNLOADING = 1;
    public static final int STATE_FINISHED = 2;
    public static final int STATE_FAILED = 3;
    public static final int DECODE_THREAD_NUM = 2;
    public static final String SPIDER_INFO_FILENAME = ".ehviewer";

    public static final String SPIDER_INFO_BACKUP_DIR = "backupDir";
    private static final String TAG = SpiderQueen.class.getSimpleName();
    private static final AtomicInteger sIdGenerator = new AtomicInteger();
    private static final boolean DEBUG_LOG = false;
    private static final boolean DEBUG_PTOKEN = true;
    private static final String[] URL_509_SUFFIX_ARRAY = {
            "/509.gif",
            "/509s.gif"
    };
    private static final Pattern P_TOKEN_PATTERN = Pattern.compile("[0-9a-f]{10}");
    private static final int SAME_URL_RETRY_LIMIT = 2;
    private static final SparseJLArray<SpiderQueen> sQueenMap = new SparseJLArray<>();
    @NonNull
    private final OkHttpClient mHttpClient;
    @NonNull
    private final OkHttpClient mHttpImageClient;
    @NonNull
    private final SimpleDiskCache mSpiderInfoCache;
    @NonNull
    private final GalleryInfo mGalleryInfo;
    @NonNull
    private final SpiderDen mSpiderDen;
    private final Object mQueenLock = new Object();
    private final Thread[] mDecodeThreadArray = new Thread[DECODE_THREAD_NUM];
    private final int[] mDecodeIndexArray = new int[DECODE_THREAD_NUM];
    private final Queue<Integer> mDecodeRequestQueue = new LinkedList<>();
    private final Object mWorkerLock = new Object();
    private final Object mPTokenLock = new Object();
    private final AtomicReference<SpiderInfo> mSpiderInfo = new AtomicReference<>();
    private final Queue<Integer> mRequestPTokenQueue = new ConcurrentLinkedQueue<>();
    private final Object mPageStateLock = new Object();
    // Store request page. The index may be invalid
    private final Queue<Integer> mRequestPageQueue = new LinkedList<>();
    // Store preload page. The index may be invalid
    private final Queue<Integer> mRequestPageQueue2 = new LinkedList<>();
    // Store force request page. The index may be invalid
    private final Queue<Integer> mForceRequestPageQueue = new LinkedList<>();
    private final AtomicInteger mDownloadedPages = new AtomicInteger(0);
    private final AtomicInteger mFinishedPages = new AtomicInteger(0);
    private final Object showKeyLock = new Object();
    // Store page error
    private final ConcurrentHashMap<Integer, String> mPageErrorMap = new ConcurrentHashMap<>();
    // Store page download percent
    private final ConcurrentHashMap<Integer, Float> mPagePercentMap = new ConcurrentHashMap<>();
    private final List<OnSpiderListener> mSpiderListeners = new ArrayList<>();
    private final int mWorkerMaxCount;
    private final int mPreloadNumber;
    private final int mDownloadDelay;
    private int mReadReference = 0;
    private int mDownloadReference = 0;
    // It mQueenThread is null, failed or stopped
    @Nullable
    private volatile Thread mQueenThread;
    private ThreadPoolExecutor mWorkerPoolExecutor;
    private int mWorkerCount;
    private volatile int[] mPageStateArray;
    // For download, when it go to mPageStateArray.size(), done
    private volatile int mDownloadPage = -1;
    private final AtomicReference<String> showKey = new AtomicReference<>();
    private final Object mPageRequestPaceLock = new Object();
    private long mLastPageRequestTime;
    private final AtomicBoolean mTriedMultiPageViewer = new AtomicBoolean(false);

    /**
     * 各次下载共用的空闲计时线程。任务只取消对应请求，不在这里读响应体。
     */
    private static final ScheduledExecutorService IDLE_TIMEOUT_SCHEDULER;

    static {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(2, runnable -> {
            Thread thread = new Thread(runnable, "SpiderQueen-idle-timeout");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        IDLE_TIMEOUT_SCHEDULER = executor;
    }

    private SpiderQueen(EhApplication application, @NonNull GalleryInfo galleryInfo) {
        mHttpClient = EhApplication.getOkHttpClient(application);
        mHttpImageClient = EhApplication.getImageOkHttpClient(application);
        mSpiderInfoCache = EhApplication.getSpiderInfoCache(application);
        mGalleryInfo = galleryInfo;
        mSpiderDen = new SpiderDen(mGalleryInfo);

        mWorkerMaxCount = MathUtils.clamp(Settings.getMultiThreadDownload(), 1, 10);
        mPreloadNumber = MathUtils.clamp(Settings.getPreloadImage(), 0, 100);

        for (int i = 0; i < DECODE_THREAD_NUM; i++) {
            mDecodeIndexArray[i] = GalleryPageView.INVALID_INDEX;
        }

        mWorkerPoolExecutor = new ThreadPoolExecutor(mWorkerMaxCount, mWorkerMaxCount,
                0, TimeUnit.SECONDS, new LinkedBlockingDeque<>(),
                new PriorityThreadFactory(SpiderWorker.class.getSimpleName(), Process.THREAD_PRIORITY_BACKGROUND));
        mDownloadDelay = Settings.getDownloadDelay();
    }

    @UiThread
    public static SpiderQueen obtainSpiderQueen(@NonNull Context context,
                                                @NonNull GalleryInfo galleryInfo, @Mode int mode) {
        OSUtils.checkMainLoop();

        SpiderQueen queen = sQueenMap.get(galleryInfo.gid);
        if (queen == null) {
            EhApplication application = (EhApplication) context.getApplicationContext();
            queen = new SpiderQueen(application, galleryInfo);
            sQueenMap.put(galleryInfo.gid, queen);
            // Set mode
            queen.setMode(mode);
            queen.start();
        } else {
            // Set mode
            queen.setMode(mode);
        }
        return queen;
    }

    /**
     * Reset the in-memory reading progress for an existing gallery reader.
     * The caller runs on the main thread, alongside the queen map lifecycle.
     */
    @UiThread
    public static void resetReadingProgress(long gid) {
        SpiderQueen queen = sQueenMap.get(gid);
        if (queen == null) {
            return;
        }
        SpiderInfo spiderInfo = queen.mSpiderInfo.get();
        if (spiderInfo != null) {
            spiderInfo.startPage = 0;
        }
    }

//    @UiThread
//    public static int findStartPage(@NonNull Context context, @NonNull GalleryInfo galleryInfo) {
//        Log.e("StartTime",System.currentTimeMillis()+"");
//        SpiderInfo fromDownload = SpiderInfo.getSpiderInfo(galleryInfo);
//        SpiderInfo fromCache = readSpiderInfoFromCache(context, galleryInfo.gid);
//
//        int startPage = 0;
//        if (isValidSpiderInfo(fromDownload, galleryInfo)) {
//            startPage = fromDownload.startPage;
//        }
//        if (isValidSpiderInfo(fromCache, galleryInfo)) {
//            startPage = Math.max(startPage, fromCache.startPage);
//        }
//        Log.e("EndTime",System.currentTimeMillis()+"");
//        return startPage;
//    }

    public static int findStartPage(@NonNull Context context, @NonNull GalleryInfo galleryInfo) {
        Log.e("StartTime",System.currentTimeMillis()+"");
        SpiderInfo spiderInfo = null;
        SimpleDiskCache msic;
        EhApplication application = (EhApplication) context.getApplicationContext();
        msic = EhApplication.getSpiderInfoCache(application);
        InputStreamPipe pipe = msic.getInputStreamPipe(Long.toString(galleryInfo.gid));
        if (null != pipe) {
            try {
                pipe.obtain();
                spiderInfo = SpiderInfo.read(pipe.open());
            } catch (IOException ignore) {
                // Ignore
//                Crashes.trackError(ignore);
            } finally {
                pipe.close();
                pipe.release();
            }
        }

        int startPage = 0;
        if (spiderInfo != null) {
            startPage = spiderInfo.startPage;
        }
        Log.e("EndTime",System.currentTimeMillis()+"");
        return startPage;
    }

    @Nullable
    private static SpiderInfo readSpiderInfoFromCache(@NonNull Context context, long gid) {
        EhApplication application = (EhApplication) context.getApplicationContext();
        SimpleDiskCache cache = EhApplication.getSpiderInfoCache(application);
        InputStreamPipe pipe = cache.getInputStreamPipe(Long.toString(gid));
        if (pipe == null) {
            return null;
        }
        try {
            pipe.obtain();
            return SpiderInfo.read(pipe.open());
        } catch (IOException ignore) {
            return null;
        } finally {
            pipe.close();
            pipe.release();
        }
    }

    private static boolean isValidSpiderInfo(@Nullable SpiderInfo spiderInfo,
                                             @NonNull GalleryInfo galleryInfo) {
        return spiderInfo != null && spiderInfo.gid == galleryInfo.gid
                && TextUtils.equals(spiderInfo.token, galleryInfo.token);
    }

    @UiThread
    public static void releaseSpiderQueen(@NonNull SpiderQueen queen, @Mode int mode) {
        OSUtils.checkMainLoop();

        // Clear mode
        queen.clearMode(mode);

        if (queen.mReadReference == 0 && queen.mDownloadReference == 0) {
            // Stop and remove if there is no reference
            queen.stop();
            sQueenMap.remove(queen.mGalleryInfo.gid);
        }
    }

    public static boolean contain(int[] array, int value) {
        for (int v : array) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }

    public void addOnSpiderListener(OnSpiderListener listener) {
        synchronized (mSpiderListeners) {
            mSpiderListeners.add(listener);
        }
    }

    public void removeOnSpiderListener(OnSpiderListener listener) {
        synchronized (mSpiderListeners) {
            mSpiderListeners.remove(listener);
        }
    }

    private void notifyGetPages(int pages) {
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onGetPages(pages);
            }
        }
    }

    private void notifyGet509(int index) {
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onGet509(index);
            }
        }
    }

    private void notifyPageDownload(int index, long contentLength, long receivedSize, int bytesRead) {
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onPageDownload(index, contentLength, receivedSize, bytesRead);
            }
        }
    }

    private void notifyPageSuccess(int index) {
        int size = -1;
        int[] temp = mPageStateArray;
        if (temp != null) {
            size = temp.length;
        }
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onPageSuccess(index, mFinishedPages.get(), mDownloadedPages.get(), size);
            }
        }
    }

    private void notifyPageFailure(int index, String error) {
        int size = -1;
        int[] temp = mPageStateArray;
        if (temp != null) {
            size = temp.length;
        }
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onPageFailure(index, error, mFinishedPages.get(), mDownloadedPages.get(), size);
            }
        }
    }

    private void notifyFinish() {
        int size = -1;
        int[] temp = mPageStateArray;
        if (temp != null) {
            size = temp.length;
        }
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onFinish(mFinishedPages.get(), mDownloadedPages.get(), size);
            }
        }
    }

    private void notifyGetImageSuccess(int index, Image image) {
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onGetImageSuccess(index, image);
            }
        }
    }

    private void notifyGetImageFailure(int index, String error) {
        if (error == null) {
            error = GetText.getString(R.string.error_unknown);
        }
        synchronized (mSpiderListeners) {
            for (OnSpiderListener listener : mSpiderListeners) {
                listener.onGetImageFailure(index, error);
            }
        }
    }

    private void updateMode() {
        int mode;
        if (mDownloadReference > 0) {
            mode = MODE_DOWNLOAD;
        } else {
            mode = MODE_READ;
        }

        mSpiderDen.setMode(mode);

        // Update download page
        boolean intoDownloadMode = false;
        synchronized (mRequestPageQueue) {
            if (mode == MODE_DOWNLOAD) {
                if (mDownloadPage < 0) {
                    mDownloadPage = 0;
                    intoDownloadMode = true;
                }
            } else {
                mDownloadPage = -1;
            }
        }

        if (intoDownloadMode && mPageStateArray != null) {
            // Clear download state
            synchronized (mPageStateLock) {
                int[] temp = mPageStateArray;
                for (int i = 0, n = temp.length; i < n; i++) {
                    int oldState = temp[i];
                    if (STATE_DOWNLOADING != oldState) {
                        temp[i] = STATE_NONE;
                    }
                }
                mDownloadedPages.lazySet(0);
                mFinishedPages.lazySet(0);
                mPageErrorMap.clear();
                mPagePercentMap.clear();
            }
            // Ensure download workers
            ensureWorkers();
        }
    }

    private void setMode(@Mode int mode) {
        switch (mode) {
            case MODE_READ:
                mReadReference++;
                break;
            case MODE_DOWNLOAD:
                mDownloadReference++;
                break;
        }

        if (mDownloadReference > 1) {
            throw new IllegalStateException("mDownloadReference can't more than 0");
        }

        updateMode();
    }

    private void clearMode(@Mode int mode) {
        switch (mode) {
            case MODE_READ:
                mReadReference--;
                break;
            case MODE_DOWNLOAD:
                mDownloadReference--;
                break;
        }

        if (mReadReference < 0 || mDownloadReference < 0) {
            throw new IllegalStateException("Mode reference < 0");
        }

        updateMode();
    }

    private void start() {
        Thread queenThread = new PriorityThread(this, TAG + '-' + sIdGenerator.incrementAndGet(),
                Process.THREAD_PRIORITY_BACKGROUND);
        mQueenThread = queenThread;
        queenThread.start();
    }

    private void stop() {
        Thread queenThread = mQueenThread;
        if (queenThread != null) {
            queenThread.interrupt();
            mQueenThread = null;
        }
    }

    public int size() {
        if (mQueenThread == null) {
            return GalleryProvider.STATE_ERROR;
        } else if (mPageStateArray == null) {
            return GalleryProvider.STATE_WAIT;
        } else {
            return mPageStateArray.length;
        }
    }

    public String getError() {
        if (mQueenThread == null) {
            return "Error";
        } else {
            return null;
        }
    }

    public Object forceRequest(int index) {
        return request(index, true, true, false);
    }

    public Object request(int index) {
        return request(index, true, false, true);
    }

    private int getPageState(int index) {
        synchronized (mPageStateLock) {
            if (mPageStateArray != null && index >= 0 && index < mPageStateArray.length) {
                return mPageStateArray[index];
            } else {
                return STATE_NONE;
            }
        }
    }

    private void tryToEnsureWorkers() {
        boolean startWorkers = false;
        synchronized (mRequestPageQueue) {
            if (mPageStateArray != null &&
                    (!mForceRequestPageQueue.isEmpty() ||
                            !mRequestPageQueue.isEmpty() ||
                            !mRequestPageQueue2.isEmpty() ||
                            mDownloadPage >= 0 && mDownloadPage < mPageStateArray.length)) {
                startWorkers = true;
            }
        }

        if (startWorkers) {
            ensureWorkers();
        }
    }

    public void cancelRequest(int index) {
        if (mQueenThread == null) {
            return;
        }

        synchronized (mRequestPageQueue) {
            mRequestPageQueue.remove(index);
        }
        synchronized (mDecodeRequestQueue) {
            mDecodeRequestQueue.remove(index);
        }
    }

    /**
     * @return String for error<br>
     * Float for download percent<br>
     * null for wait
     */
    private Object request(int index, boolean ignoreError, boolean force, boolean addNeighbor) {
        if (mQueenThread == null) {
            return null;
        }

        // Get page state
        int state = getPageState(index);

        // Fix state for force
        if ((force && (state == STATE_FINISHED || state == STATE_FAILED)) ||
                (ignoreError && state == STATE_FAILED)) {
            // Update state to none at once
            updatePageState(index, STATE_NONE);
            state = STATE_NONE;
        }

        // Add to request
        synchronized (mRequestPageQueue) {
            if (state == STATE_NONE) {
                if (force) {
                    mForceRequestPageQueue.add(index);
                } else {
                    mRequestPageQueue.add(index);
                }
            }

            // Add next some pages to request queue
            if (addNeighbor) {
                mRequestPageQueue2.clear();
                int[] pageStateArray = mPageStateArray;
                // Skip preload until page count is known; avoid queuing invalid indexes
                if (pageStateArray != null) {
                    int size = pageStateArray.length;
                    int preloadCount = Math.min(mPreloadNumber, Math.max(0, size - index - 1));
                    for (int i = index + 1, n = index + 1 + preloadCount; i < n && i < size; i++) {
                        if (STATE_NONE == getPageState(i)) {
                            mRequestPageQueue2.add(i);
                        }
                    }
                }
            }
        }

        Object result;

        switch (state) {
            default:
            case STATE_NONE:
                result = null;
                break;
            case STATE_DOWNLOADING:
                result = mPagePercentMap.get(index);
                break;
            case STATE_FAILED:
                String error = mPageErrorMap.get(index);
                if (error == null) {
                    error = GetText.getString(R.string.error_unknown);
                }
                result = error;
                break;
            case STATE_FINISHED:
                synchronized (mDecodeRequestQueue) {
                    if (!contain(mDecodeIndexArray, index) && !mDecodeRequestQueue.contains(index)) {
                        mDecodeRequestQueue.add(index);
                        mDecodeRequestQueue.notify();
                    }
                }
                result = null;
                break;
        }

        tryToEnsureWorkers();

        return result;
    }

    private void ensureWorkers() {
        synchronized (mWorkerLock) {
            if (null == mWorkerPoolExecutor) {
                Log.e(TAG, "Try to start worker after stopped");
                return;
            }

            int[] pageStateArray = mPageStateArray;
            int pageCount = pageStateArray != null ? pageStateArray.length : 0;
            if (pageCount <= 0) {
                return;
            }
            int workerLimit = Math.min(mWorkerMaxCount, pageCount);

            try {
                for (; mWorkerCount < workerLimit; mWorkerCount++) {
                    mWorkerPoolExecutor.execute(new SpiderWorker());
                }
            } catch (OutOfMemoryError outOfMemoryError) {
                Analytics.recordException(outOfMemoryError);
                notifyFinish();
            }
        }
    }

    public boolean save(int index, @NonNull UniFile file) {
        int state = getPageState(index);
        if (STATE_FINISHED != state) {
            return false;
        }

        InputStreamPipe pipe = mSpiderDen.openInputStreamPipe(index);
        if (null == pipe) {
            return false;
        }

        OutputStream os = null;
        try {
            os = file.openOutputStream();
            pipe.obtain();
            IOUtils.copy(pipe.open(), os);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            pipe.close();
            pipe.release();
            IOUtils.closeQuietly(os);
        }
    }

    @Nullable
    public UniFile save(int index, @NonNull UniFile dir, @NonNull String filename) {
        int state = getPageState(index);
        if (STATE_FINISHED != state) {
            return null;
        }

        InputStreamPipe pipe = mSpiderDen.openInputStreamPipe(index);
        if (null == pipe) {
            return null;
        }

        OutputStream os = null;
        try {
            pipe.obtain();

            // Get dst file
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(pipe.open(), null, options);
            pipe.close();
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(options.outMimeType);
            UniFile dst = dir.subFile(null != extension ? filename + "." + extension : filename);
            if (null == dst) {
                return null;
            }

            // Copy
            os = dst.openOutputStream();
            IOUtils.copy(pipe.open(), os);
            return dst;
        } catch (IOException e) {
            return null;
        } finally {
            pipe.close();
            pipe.release();
            IOUtils.closeQuietly(os);
        }
    }

    @Nullable
    public String getExtension(int index) {
        int state = getPageState(index);
        if (STATE_FINISHED != state) {
            return null;
        }

        InputStreamPipe pipe = mSpiderDen.openInputStreamPipe(index);
        if (null == pipe) {
            return null;
        }

        OutputStream os = null;
        try {
            pipe.obtain();

            // Get dst file
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(pipe.open(), null, options);
            pipe.close();

            return MimeTypeMap.getSingleton().getExtensionFromMimeType(options.outMimeType);
        } catch (IOException e) {
            return null;
        } finally {
            pipe.close();
            pipe.release();
            IOUtils.closeQuietly(os);
        }
    }

    public int getStartPage() {
        SpiderInfo spiderInfo = readSpiderInfoFromLocal();
        if (spiderInfo != null) {
            mSpiderInfo.lazySet(spiderInfo);
            return spiderInfo.startPage;
        } else {
            return 0;
        }
    }

    @SuppressLint("StaticFieldLeak")
    public void putStartPage(int page) {
        SpiderInfo spiderInfo = mSpiderInfo.get();
        if (spiderInfo == null) {
            spiderInfo = readSpiderInfoFromLocal();
            if (spiderInfo != null) {
                mSpiderInfo.lazySet(spiderInfo);
            }
        }
        if (spiderInfo != null) {
            spiderInfo.startPage = page;
            final SpiderInfo infoToWrite = spiderInfo;
            new AsyncTask<Void, Void, Void>() {
                @Override
                protected Void doInBackground(Void... params) {
                    writeSpiderInfoToLocal(infoToWrite);
                    return null;
                }
            }.executeOnExecutor(IoThreadPoolExecutor.Companion.getInstance());
        }
    }

    private synchronized SpiderInfo readSpiderInfoFromLocal() {
        SpiderInfo spiderInfo = mSpiderInfo.get();
        if (spiderInfo != null) {
            return spiderInfo;
        }

        SpiderInfo fromDownload = null;
        UniFile downloadDir = mSpiderDen.getDownloadDir();
        if (downloadDir != null) {
            UniFile file = downloadDir.findFile(SPIDER_INFO_FILENAME);
            SpiderInfo read = SpiderInfo.read(file);
            if (isValidSpiderInfo(read, mGalleryInfo)) {
                fromDownload = read;
            }
        }

        SpiderInfo fromCache = readSpiderInfoFromCache(mGalleryInfo.gid);
        if (!isValidSpiderInfo(fromCache, mGalleryInfo)) {
            fromCache = null;
        }

        if (fromDownload == null) {
            return fromCache;
        }
        if (fromCache == null) {
            return fromDownload;
        }
        fromDownload.startPage = Math.max(fromDownload.startPage, fromCache.startPage);
        return fromDownload;
    }

    @Nullable
    private SpiderInfo readSpiderInfoFromCache(long gid) {
        InputStreamPipe pipe = mSpiderInfoCache.getInputStreamPipe(Long.toString(gid));
        if (pipe == null) {
            return null;
        }
        try {
            pipe.obtain();
            return SpiderInfo.read(pipe.open());
        } catch (IOException e) {
            return null;
        } finally {
            pipe.close();
            pipe.release();
        }
    }

    private void readPreviews(String body, int index, SpiderInfo spiderInfo) throws ParseException {
        spiderInfo.pages = GalleryDetailParser.parsePages(body);
        spiderInfo.previewPages = GalleryDetailParser.parsePreviewPages(body);
        PreviewSet previewSet = GalleryDetailParser.parsePreviewSet(body);

        if (previewSet.size() > 0) {
            if (index == 0) {
                spiderInfo.previewPerPage = previewSet.size();
            } else {
                spiderInfo.previewPerPage = previewSet.getPosition(0) / index;
            }
        }

        for (int i = 0, n = previewSet.size(); i < n; i++) {
            GalleryPageUrlParser.Result result = GalleryPageUrlParser.parse(previewSet.getPageUrlAt(i));
            if (result != null) {
                synchronized (mPTokenLock) {
                    spiderInfo.pTokenMap.put(result.page, result.pToken);
                }
            }
        }
    }

    private SpiderInfo readSpiderInfoFromInternet() {
        try {
            SpiderInfo spiderInfo = new SpiderInfo();
            spiderInfo.gid = mGalleryInfo.gid;
            spiderInfo.token = mGalleryInfo.token;

            Request request = new EhRequestBuilder(EhUrl.getGalleryDetailUrl(
                    mGalleryInfo.gid, mGalleryInfo.token, 0, false), EhUrl.getReferer()).build();
            Response response = newIdleTimeoutClient(mHttpClient).client.newCall(request).execute();
            String body = response.body().string();

            spiderInfo.pages = GalleryDetailParser.parsePages(body);
            spiderInfo.pTokenMap = new SparseArray<>(spiderInfo.pages);
            readPreviews(body, 0, spiderInfo);
            return spiderInfo;
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            Analytics.recordException(e);
            return null;
        }
    }

    private String getPTokenFromMultiPageViewer(int index, SpiderInfo spiderInfo) {
        if (!mTriedMultiPageViewer.compareAndSet(false, true)) {
            synchronized (mPTokenLock) {
                return spiderInfo.pTokenMap.get(index);
            }
        }

        try {
            String url = EhUrl.getGalleryMultiPageViewerUrl(mGalleryInfo.gid, mGalleryInfo.token);
            String referer = EhUrl.getGalleryDetailUrl(mGalleryInfo.gid, mGalleryInfo.token);
            if (DEBUG_PTOKEN) {
                Log.d(TAG, "Fetch pToken from multi page viewer, url " + url);
            }
            Request request = new EhRequestBuilder(url, referer).build();
            Response response = newIdleTimeoutClient(mHttpClient).client.newCall(request).execute();
            String body = response.body().string();
            List<String> pTokenList = GalleryMultiPageViewerParser.parsePToken(body);
            if (pTokenList.isEmpty()) {
                return null;
            }
            String pToken;
            synchronized (mPTokenLock) {
                for (int i = 0, n = pTokenList.size(); i < n; i++) {
                    if (spiderInfo.pTokenMap.get(i) != null) {
                        continue;
                    }
                    String token = pTokenList.get(i);
                    if (token != null && P_TOKEN_PATTERN.matcher(token).matches()) {
                        spiderInfo.pTokenMap.put(i, token);
                    }
                }
                pToken = spiderInfo.pTokenMap.get(index);
            }
            writeSpiderInfoToLocal(spiderInfo);
            return pToken;
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            if (DEBUG_PTOKEN) {
                Log.d(TAG, "Fetch pToken from multi page viewer failed", e);
            }
            return null;
        }
    }

    private String getPTokenFromInternet(int index) {
        SpiderInfo spiderInfo = mSpiderInfo.get();
        if (spiderInfo == null) {
            return null;
        }

        String pTokenFromMpv = getPTokenFromMultiPageViewer(index, spiderInfo);
        if (pTokenFromMpv != null) {
            return pTokenFromMpv;
        }
        synchronized (mPTokenLock) {
            String existing = spiderInfo.pTokenMap.get(index);
            if (existing != null) {
                return existing;
            }
        }

        // Check previewIndex
        int previewIndex;
        if (spiderInfo.previewPerPage >= 0) {
            previewIndex = index / spiderInfo.previewPerPage;
        } else {
            previewIndex = 0;
        }
        if (spiderInfo.previewPages > 0) {
            previewIndex = Math.min(previewIndex, spiderInfo.previewPages - 1);
        }

        try {
            String url = EhUrl.getGalleryDetailUrl(
                    mGalleryInfo.gid, mGalleryInfo.token, previewIndex, false);
            String referer = EhUrl.getReferer();
            if (DEBUG_PTOKEN) {
                Log.d(TAG, "index " + index + ", previewIndex " + previewIndex +
                        ", previewPerPage " + spiderInfo.previewPerPage + ", url " + url);
            }
            Request request = new EhRequestBuilder(url, referer).build();
            Response response = newIdleTimeoutClient(mHttpClient).client.newCall(request).execute();
            String body = response.body().string();
            readPreviews(body, previewIndex, spiderInfo);

            // Save to local
            writeSpiderInfoToLocal(spiderInfo);

            String pToken;
            synchronized (mPTokenLock) {
                pToken = spiderInfo.pTokenMap.get(index);
            }
            return pToken;
        } catch (Throwable e) {
            ExceptionUtils.throwIfFatal(e);
            return null;
        }
    }

    private synchronized void writeSpiderInfoToLocal(@NonNull SpiderInfo spiderInfo) {
        // Sync reading progress into an existing download folder; does not create one.
        UniFile downloadDir = mSpiderDen.getDownloadDir();
        if (downloadDir != null) {
            UniFile file = downloadDir.createFile(SPIDER_INFO_FILENAME);
            try {
                spiderInfo.write(file.openOutputStream());
            } catch (Throwable e) {
                ExceptionUtils.throwIfFatal(e);
                // Ignore
            }
        }

        // Write to cache
        OutputStreamPipe pipe = mSpiderInfoCache.getOutputStreamPipe(Long.toString(mGalleryInfo.gid));
        try {
            pipe.obtain();
            spiderInfo.write(pipe.open());
        } catch (IOException e) {
            // Ignore
        } finally {
            pipe.close();
            pipe.release();
        }
    }

    private void runInternal() {
        // Read spider info
        SpiderInfo spiderInfo = readSpiderInfoFromLocal();

        // Check interrupted
        if (Thread.currentThread().isInterrupted()) {
            return;
        }

        // Spider info from internet
        if (spiderInfo == null) {
            spiderInfo = readSpiderInfoFromInternet();
        }

        // Error! Can't get spiderInfo
        if (spiderInfo == null) {
            return;
        }
        mSpiderInfo.lazySet(spiderInfo);

        // Check interrupted
        if (Thread.currentThread().isInterrupted()) {
            return;
        }

        // Write spider info to file
        writeSpiderInfoToLocal(spiderInfo);

        // Check interrupted
        if (Thread.currentThread().isInterrupted()) {
            return;
        }

        // Setup page state
        synchronized (mPageStateLock) {
            mPageStateArray = new int[spiderInfo.pages];
        }

        // Notify get pages
        notifyGetPages(spiderInfo.pages);

        // Ensure worker
        tryToEnsureWorkers();

        // Start decoder
        for (int i = 0; i < DECODE_THREAD_NUM; i++) {
            Thread decoderThread = new PriorityThread(new SpiderDecoder(i),
                    "SpiderDecoder-" + i, Process.THREAD_PRIORITY_DEFAULT);
            mDecodeThreadArray[i] = decoderThread;
            decoderThread.start();
        }

        // handle pToken request
        while (!Thread.currentThread().isInterrupted()) {
            Integer index = mRequestPTokenQueue.poll();

            if (index == null) {
                // No request index, wait here
                synchronized (mQueenLock) {
                    try {
                        mQueenLock.wait();
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                continue;
            }

            // Check it in spider info
            String pToken;
            synchronized (mPTokenLock) {
                pToken = spiderInfo.pTokenMap.get(index);
            }
            if (pToken != null) {
                // Get pToken from spider info, notify worker
                synchronized (mWorkerLock) {
                    mWorkerLock.notifyAll();
                }
                continue;
            }

            // Get pToken from internet
            pToken = getPTokenFromInternet(index);
            if (null == pToken) {
                // Preview size may changed, so try to get pToken twice
                pToken = getPTokenFromInternet(index);
            }

            if (null == pToken) {
                // If failed, set the pToken "failed"
                synchronized (mPTokenLock) {
                    spiderInfo.pTokenMap.put(index, SpiderInfo.TOKEN_FAILED);
                }
            }

            // Notify worker
            synchronized (mWorkerLock) {
                mWorkerLock.notifyAll();
            }
        }
    }

    @Override
    public void run() {
        if (DEBUG_LOG) {
            Log.i(TAG, Thread.currentThread().getName() + ": start");
        }

        runInternal();

        // Set mQueenThread null
        mQueenThread = null;

        // Interrupt decoder
        for (Thread decoderThread : mDecodeThreadArray) {
            if (decoderThread != null) {
                decoderThread.interrupt();
            }
        }

        // Interrupt all workers
        synchronized (mWorkerLock) {
            mWorkerPoolExecutor.shutdownNow();
            mWorkerPoolExecutor = null;
        }
        notifyFinish();

        if (DEBUG_LOG) {
            Log.i(TAG, Thread.currentThread().getName() + ": end");
        }
    }

    private void updatePageState(int index, @State int state) {
        updatePageState(index, state, null);
    }

    private boolean isStateDone(int state) {
        return state == STATE_FINISHED || state == STATE_FAILED;
    }

    private void updatePageState(int index, @State int state, String error) {
        int oldState;
        synchronized (mPageStateLock) {
            oldState = mPageStateArray[index];
            mPageStateArray[index] = state;

            if (!isStateDone(oldState) && isStateDone(state)) {
                mDownloadedPages.incrementAndGet();
            } else if (isStateDone(oldState) && !isStateDone(state)) {
                mDownloadedPages.decrementAndGet();
            }
            if (oldState != STATE_FINISHED && state == STATE_FINISHED) {
                mFinishedPages.incrementAndGet();
            } else if (oldState == STATE_FINISHED && state != STATE_FINISHED) {
                mFinishedPages.decrementAndGet();
            }

            // Clear
            if (state == STATE_DOWNLOADING) {
                mPageErrorMap.remove(index);
            } else if (state == STATE_FINISHED || state == STATE_FAILED) {
                mPagePercentMap.remove(index);
            }

            // Get default error
            if (state == STATE_FAILED) {
                if (error == null) {
                    error = GetText.getString(R.string.error_unknown);
                }
                mPageErrorMap.put(index, error);
            }
        }

        // Notify listeners
        if (state == STATE_FAILED) {
            notifyPageFailure(index, error);
        } else if (state == STATE_FINISHED) {
            notifyPageSuccess(index);
        }
    }

    @IntDef({MODE_READ, MODE_DOWNLOAD})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Mode {
    }

    @IntDef({STATE_NONE, STATE_DOWNLOADING, STATE_FINISHED, STATE_FAILED})
    @Retention(RetentionPolicy.SOURCE)
    public @interface State {
    }

    public interface OnSpiderListener {

        void onGetPages(int pages);

        void onGet509(int index);

        /**
         * @param contentLength -1 for unknown
         */
        void onPageDownload(int index, long contentLength, long receivedSize, int bytesRead);

        void onPageSuccess(int index, int finished, int downloaded, int total);

        void onPageFailure(int index, String error, int finished, int downloaded, int total);

        /**
         * All workers end
         */
        void onFinish(int finished, int downloaded, int total);

        void onGetImageSuccess(int index, Image image);

        void onGetImageFailure(int index, String error);
    }

    private static class AutoCloseInputStream extends InputStream {

        private final InputStreamPipe mPipe;
        private final InputStream mIs;

        public AutoCloseInputStream(InputStreamPipe pipe, InputStream is) {
            mPipe = pipe;
            mIs = is;
        }

        @Override
        public int read() throws IOException {
            return mIs.read();
        }

        @Override
        public int read(@NonNull byte[] buffer, int byteOffset, int byteCount) throws IOException {
            return mIs.read(buffer, byteOffset, byteCount);
        }

        @Override
        public void close() throws IOException {
            mPipe.close();
            mPipe.release();
        }
    }

    private class SpiderWorker implements Runnable {

        private final long mGid;

        public SpiderWorker() {
            mGid = mGalleryInfo.gid;
        }

        /**
         * 一页图片的取址状态。换源和重下原地址都改这里，避免再打开一次图片页。
         */
        private static final class PageFetch {
            private String pageUrl;
            private String skipHathKey;
            private boolean forceHtml;
            private boolean retrySameUrl;
            private int sameUrlRetries;
            private boolean sourceReloaded;
        }

        /**
         * 拼图片页地址。只有换源时才附加 nl，刷新 showkey 不带这个参数。
         */
        private String getPageUrl(long gid, int index, String pToken,
                                  String oldPageUrl, boolean reloadSource, String skipHathKey) {
            String pageUrl;
            if (oldPageUrl != null) {
                pageUrl = oldPageUrl;
            } else {
                pageUrl = EhUrl.getPageUrl(gid, index, pToken);
            }
            if (reloadSource && skipHathKey != null) {
                if (pageUrl.contains("?")) {
                    pageUrl += "&nl=" + skipHathKey;
                } else {
                    pageUrl += "?nl=" + skipHathKey;
                }
            }
            return pageUrl;
        }

        /**
         * 图片字节下载失败后的下一步。普通失败先重下同一地址；空闲超时不重试同一地址。
         * 已经换过源后再失败则结束本页，避免反复打开图片页。
         *
         * @return true 表示继续下一轮，false 表示本页失败
         */
        private boolean advanceImageByteRetry(PageFetch fetch, boolean idleTimeout) {
            switch (SpiderQueen.nextAfterImageByteFailure(fetch.sameUrlRetries, fetch.sourceReloaded,
                    fetch.skipHathKey, idleTimeout)) {
                case RETRY_SAME:
                    fetch.sameUrlRetries++;
                    fetch.retrySameUrl = true;
                    return true;
                case RELOAD_SOURCE:
                    fetch.sourceReloaded = true;
                    fetch.sameUrlRetries = 0;
                    fetch.forceHtml = true;
                    fetch.pageUrl = null;
                    fetch.retrySameUrl = false;
                    return true;
                case FAIL:
                default:
                    return false;
            }
        }

        /**
         * 判断图片响应是否被劫持。跳转链的第一个地址必须是请求的图片地址，
         * 最终主机也必须是已知图床或 IP。普通重定向不算劫持。
         */
        private boolean isImageResponseHijacked(String targetImageUrl, Response response) {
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
        private boolean isAllowedImageHost(String host) {
            if (TextUtils.isEmpty(host)) {
                return false;
            }
            String normalized = host.toLowerCase(Locale.US);
            if (normalized.indexOf(':') >= 0) {
                return true;
            }
            if (normalized.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
                return true;
            }
            return normalized.equals("hath.network") || normalized.endsWith(".hath.network")
                    || normalized.equals("ehgt.org") || normalized.endsWith(".ehgt.org")
                    || normalized.equals("e-hentai.org") || normalized.endsWith(".e-hentai.org")
                    || normalized.equals("exhentai.org") || normalized.endsWith(".exhentai.org");
        }

        /**
         * 在发图片页或 showpage 之前占住下一个时间片。等待被提前唤醒时继续等到预定时间。
         */
        private void waitBeforePageRequest() {
            if (mDownloadDelay <= 0) {
                return;
            }
            synchronized (mPageRequestPaceLock) {
                long now = System.currentTimeMillis();
                long scheduled = Math.max(now, mLastPageRequestTime + mDownloadDelay);
                mLastPageRequestTime = scheduled;
                while (true) {
                    now = System.currentTimeMillis();
                    long wait = scheduled - now;
                    if (wait <= 0) {
                        break;
                    }
                    try {
                        mPageRequestPaceLock.wait(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        private GalleryPageParser.Result fetchPageResultFromHtml(int index, String pageUrl) throws Throwable {
            waitBeforePageRequest();
            GalleryPageParser.Result result = EhEngine.getGalleryPage(null,
                    newIdleTimeoutClient(mHttpClient).client, pageUrl, mGalleryInfo.gid, mGalleryInfo.token);
            if (StringUtils.endsWith(result.imageUrl, URL_509_SUFFIX_ARRAY)) {
                // Get 509
                // Notify listeners
                notifyGet509(index);
                throw new Image509Exception();
            }

            return result;
        }

        private GalleryPageApiParser.Result fetchPageResultFromApi(long gid, int index, String pToken, String showKey, String previousPToken) throws Throwable {
            waitBeforePageRequest();
            GalleryPageApiParser.Result result = EhEngine.getGalleryPageApi(null,
                    newIdleTimeoutClient(mHttpClient).client, gid, index, pToken, showKey, previousPToken);
            if (StringUtils.endsWith(result.imageUrl, URL_509_SUFFIX_ARRAY)) {
                // Get 509
                // Notify listeners
                notifyGet509(index);
                throw new Image509Exception();
            }

            return result;
        }

        // false for stop
        private boolean downloadImage(long gid, int index, String pToken, String previousPToken, boolean force) {
            List<String> skipHathKeys = new ArrayList<>(5);
            String originImageUrl = null;
            String error = null;
            boolean interrupt = false;
            boolean leakSkipHathKey = false;
            String targetImageUrl = null;
            String referer = EhUrl.getPageUrl(gid, index, pToken);
            PageFetch fetch = new PageFetch();

            for (int i = 0; i < 5; i++) {
                String imageUrl = null;
                String localShowKey = null;

                if (!fetch.retrySameUrl) {
                // Check show key
                synchronized (showKeyLock) {
                    localShowKey = showKey.get();
                    if (localShowKey == null || fetch.forceHtml) {
                        if (leakSkipHathKey) {
                            break;
                        }

                        // Try to get show key. 换源才带 nl，刷新 showkey 不带。
                        fetch.pageUrl = getPageUrl(gid, index, pToken, fetch.pageUrl, fetch.sourceReloaded, fetch.skipHathKey);
                        try {
                            GalleryPageParser.Result result = fetchPageResultFromHtml(index, fetch.pageUrl);
                            imageUrl = result.imageUrl;
                            fetch.skipHathKey = result.skipHathKey;
                            originImageUrl = result.originImageUrl;
                            localShowKey = result.showKey;

                            if (!TextUtils.isEmpty(fetch.skipHathKey)) {
                                if (skipHathKeys.contains(fetch.skipHathKey)) {
                                    // Duplicate skip hath key
                                    leakSkipHathKey = true;
                                } else {
                                    skipHathKeys.add(fetch.skipHathKey);
                                }
                            } else {
                                leakSkipHathKey = true;
                            }

                            showKey.lazySet(result.showKey);
                            fetch.forceHtml = false;
                        } catch (Image509Exception e) {
                            error = GetText.getString(R.string.error_509);
                            break;
                        } catch (Throwable e) {
                            ExceptionUtils.throwIfFatal(e);
                            error = ExceptionUtils.getReadableString(e);
                            break;
                        }

                        // Check interrupted
                        if (Thread.currentThread().isInterrupted()) {
                            error = "Interrupted";
                            interrupt = true;
                            break;
                        }
                    }
                }
                if (imageUrl == null) {
                    if (localShowKey == null) {
                        error = "ShowKey error";
                        break;
                    }

                    try {
                        GalleryPageApiParser.Result result = fetchPageResultFromApi(gid, index, pToken, localShowKey, previousPToken);
                        if (result.imageUrl != null) {
                            imageUrl = result.imageUrl;
                        } else {
                            imageUrl = result.otherImageUrl;
                        }
                        fetch.skipHathKey = result.skipHathKey;
                        originImageUrl = result.originImageUrl;
                    } catch (Image509Exception e) {
                        error = GetText.getString(R.string.error_509);
                        break;
                    } catch (ParseException e) {
                        ExceptionUtils.throwIfFatal(e);
                        if ("Key mismatch".equals(e.getMessage())) {
                            showKey.compareAndSet(localShowKey, null);
                            fetch.forceHtml = true;
                            continue;
                        }
                        error = ExceptionUtils.getReadableString(e);
                        break;
                    } catch (Throwable e) {
                        ExceptionUtils.throwIfFatal(e);
                        error = ExceptionUtils.getReadableString(e);
                        break;
                    }

                    // Check interrupted
                    if (Thread.currentThread().isInterrupted()) {
                        error = "Interrupted";
                        interrupt = true;
                        break;
                    }
                }

                if (Settings.getDownloadOriginImage() && !TextUtils.isEmpty(originImageUrl)) {
                    targetImageUrl = originImageUrl;
//                    String refNew;
//                    if (targetImageUrl.contains("?")) {
//                        refNew = referer + "&nl=" + skipHathKey;
//                    } else {
//                        refNew = referer + "?nl=" + skipHathKey;
//                    }
                    if (targetImageUrl.contains("?")) {
                        targetImageUrl = targetImageUrl + "&nl=" + fetch.skipHathKey;
                    } else {
                        targetImageUrl = targetImageUrl + "?nl=" + fetch.skipHathKey;
                    }

                    IdleTimeoutClient idleClient = newIdleTimeoutClient(mHttpImageClient);
                    Call call = idleClient.client
                            .newCall(new EhRequestBuilder(targetImageUrl, referer).build());
                    Response response = null;
                    try {
                        response = call.execute();
                        targetImageUrl = response.header("location");
                    } catch (IOException | NoSuchElementException e) {
                        if (idleClient.timedOut.get() || isIdleTimeoutFailure(e)) {
                            error = GetText.getString(R.string.error_socket);
                            if (!advanceImageByteRetry(fetch, true)) {
                                break;
                            }
                            continue;
                        }
                        error = "GP不足/Insufficient GP";
                        IOException ioException = new IOException("原图链接获取失败", e);
                        Analytics.recordException(ioException);
                        break;
                    } finally {
                        if (response != null) {
                            response.close();
                        }
                    }
                } else {
                    targetImageUrl = imageUrl;
                }

                if (targetImageUrl == null) {
                    error = "GP不足/Insufficient GP";
                    break;
                }
                } // 重下同一图片地址时不再请求图片页
                fetch.retrySameUrl = false;
                if (targetImageUrl == null) {
                    error = "GP不足/Insufficient GP";
                    break;
                }
                if (DEBUG_LOG) {
                    Log.d(TAG, targetImageUrl);
                }

                // Download image
                InputStream is = null;
                IdleTimeoutClient idleClient = newIdleTimeoutClient(mHttpClient);
                try {

                    if (DEBUG_LOG) {
                        Log.d(TAG, "Start download image " + index);
                    }

                    Call call = idleClient.client
                            .newCall(new EhRequestBuilder(targetImageUrl, referer).build());
                    Response response = call.execute();
                    ResponseBody responseBody = response.body();

                    // 重定向到已知图床不算劫持，命中后直接失败，不再打开图片页
                    if (isImageResponseHijacked(targetImageUrl, response)) {
                        error = "链接疑似被劫持\nThe link is suspected to be hijacked";
                        response.close();
                        break;
                    }

                    if (response.code() >= 400) {
                        // Maybe 404
                        response.close();
                        error = "Bad code: " + response.code();
                        if (!advanceImageByteRetry(fetch, false)) {
                            break;
                        }
                        continue;
                    }

                    if (responseBody == null) {
                        error = "Empty response body";
                        response.close();
                        if (!advanceImageByteRetry(fetch, false)) {
                            break;
                        }
                        continue;
                    }

                    // Get extension
                    String extension = null;
                    MediaType mediaType = responseBody.contentType();
                    if (mediaType != null) {
                        extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mediaType.toString());
                        if (extension != null&&!extension.contains(".")){
                            extension= "."+extension;
                        }
                    }
                    // Ensure extension
                    if (!Utilities.contain(GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS, extension)) {
                        extension = GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[0];
                    }

                    OutputStreamPipe osPipe = null;
                    try {
                        // Get out put pipe
                        osPipe = mSpiderDen.openOutputStreamPipe(index, extension);
                        if (osPipe == null) {
                            // Can't get pipe
                            error = GetText.getString(R.string.error_write_failed);
                            response.close();
                            break;
                        }

                        long contentLength = responseBody.contentLength();
                        is = responseBody.byteStream();
                        osPipe.obtain();
                        OutputStream os = osPipe.open();

                        final byte[] data = new byte[1024 * 4];
                        long receivedSize = 0;

                        while (!Thread.currentThread().isInterrupted()) {
                            int bytesRead = is.read(data);
                            if (bytesRead == -1) {
                                response.close();
                                break;
                            }
                            os.write(data, 0, bytesRead);
                            receivedSize += bytesRead;
                            // Update page percent
                            if (contentLength > 0) {
                                mPagePercentMap.put(index, (float) receivedSize / contentLength);
                            }
                            notifyPageDownload(index, contentLength, receivedSize, bytesRead);
                        }
                        os.flush();

                        // check download size
                        if (contentLength >= 0) {
                            if (receivedSize < contentLength) {
                                Log.e(TAG, "Can't download all of image data");
                                error = "Incomplete";
                                if (!advanceImageByteRetry(fetch, false)) {
                                    break;
                                }
                                continue;
                            } else if (receivedSize > contentLength) {
                                Log.w(TAG, "Received data is more than contentLength");
                            }
                        }
                    } finally {
                        if (osPipe != null) {
                            osPipe.close();
                            osPipe.release();
                        }
                    }

                    InputStreamPipe isPipe = null;
                    try {
                        // Get InputStreamPipe
                        isPipe = mSpiderDen.openInputStreamPipe(index);
                        if (isPipe == null) {
                            // Can't get pipe
                            error = GetText.getString(R.string.error_reading_failed);
                            break;
                        }

                        // Check plain txt
                        isPipe.obtain();
                        InputStream inputStream = new BufferedInputStream(isPipe.open());
                        boolean isPlainTxt = true;
                        for (; ; ) {
                            int b = inputStream.read();
                            if (b == -1) {
                                break;
                            }
                            if (b > 126) {
                                isPlainTxt = false;
                                break;
                            }
                        }
                        if (isPlainTxt) {
                            error = GetText.getString(R.string.error_reading_failed);
                            if (!advanceImageByteRetry(fetch, false)) {
                                break;
                            }
                            continue;
                        }
                    } finally {
                        if (isPipe != null) {
                            isPipe.close();
                            isPipe.release();
                        }
                    }

                    // Check interrupted
                    if (Thread.currentThread().isInterrupted()) {
                        interrupt = true;
                        error = "Interrupted";
                        break;
                    }

                    if (DEBUG_LOG) {
                        Log.d(TAG, "Download image succeed " + index);
                    }

                    // Download finished
                    updatePageState(index, STATE_FINISHED);
                    return true;
                } catch (IOException | NoSuchElementException e) {
                    e.printStackTrace();
                    error = GetText.getString(R.string.error_socket);
                    boolean idleTimeout = idleClient.timedOut.get() || isIdleTimeoutFailure(e);
                    if (!advanceImageByteRetry(fetch, idleTimeout)) {
                        break;
                    }
                } finally {
                    IOUtils.closeQuietly(is);

                    if (DEBUG_LOG) {
                        Log.d(TAG, "End download image " + index);
                    }
                }
            }

            // Remove download failed image
            mSpiderDen.remove(index);

            updatePageState(index, STATE_FAILED, error);
            return !interrupt;
        }

        // false for stop
        private boolean runInternal() {
            SpiderInfo spiderInfo = mSpiderInfo.get();
            UniFile downloadDir = mSpiderDen.getDownloadDir();
            SpiderInfo oldInfo;

            if (spiderInfo == null) {
                return false;
            }

            int size = mPageStateArray.length;

            // Get request index
            int index;
            // From force request
            boolean force = false;
            synchronized (mRequestPageQueue) {
                if (!mForceRequestPageQueue.isEmpty()) {
                    index = mForceRequestPageQueue.remove();
                    force = true;
                } else if (!mRequestPageQueue.isEmpty()) {
                    index = mRequestPageQueue.remove();
                } else if (!mRequestPageQueue2.isEmpty()) {
                    index = mRequestPageQueue2.remove();
                } else if (mDownloadPage >= 0 && mDownloadPage < size) {
                    index = mDownloadPage;
                    mDownloadPage++;
                } else {
                    // No index any more, stop
                    return false;
                }

                // Check out of range
                if (index < 0 || index >= size) {
                    // Invalid index
                    return true;
                }
            }

            synchronized (mPageStateLock) {
                // Check the page state
                int state = mPageStateArray[index];
                if (state == STATE_DOWNLOADING || (!force && (state == STATE_FINISHED || state == STATE_FAILED))) {
                    return true;
                }

                // Set state downloading
                updatePageState(index, STATE_DOWNLOADING);
            }

            // Check exist for not force request
            if (!force && mSpiderDen.contain(index)) {
                updatePageState(index, STATE_FINISHED);
                return true;
            }

            // Clear TOKEN_FAILED for force request
            if (force) {
                synchronized (mPTokenLock) {
                    int i = spiderInfo.pTokenMap.indexOfKey(index);
                    if (i >= 0) {
                        String pToken = spiderInfo.pTokenMap.valueAt(i);
                        if (SpiderInfo.TOKEN_FAILED.equals(pToken)) {
                            spiderInfo.pTokenMap.remove(i);
                        }
                    }
                }
            }

            String pToken = null;
            // Get token
            while (!Thread.currentThread().isInterrupted()) {
                synchronized (mPTokenLock) {
                    pToken = spiderInfo.pTokenMap.get(index);
                }
                if (pToken == null) {
                    mRequestPTokenQueue.add(index);
                    // Notify Queen
                    synchronized (mQueenLock) {
                        mQueenLock.notify();
                    }
                    // Wait
                    synchronized (mWorkerLock) {
                        try {
                            mWorkerLock.wait();
                        } catch (InterruptedException e) {
                            // Interrupted
                            if (DEBUG_LOG) {
                                Log.d(TAG, Thread.currentThread().getName() + " Interrupted");
                            }
                            break;
                        }
                    }
                } else {
                    break;
                }
            }

            if (pToken == null) {
                // Interrupted
                // Get token failed
                updatePageState(index, STATE_FAILED, "Interrupted");
                return false;
            }

            String previousPToken = null;
            int previousIndex = index - 1;
            // Get token
            while (previousIndex >= 0 && !Thread.currentThread().isInterrupted()) {
                synchronized (mPTokenLock) {
                    previousPToken = spiderInfo.pTokenMap.get(previousIndex);
                }
                if (previousPToken == null) {
                    mRequestPTokenQueue.add(previousIndex);
                    // Notify Queen
                    synchronized (mQueenLock) {
                        mQueenLock.notify();
                    }
                    // Wait
                    synchronized (mWorkerLock) {
                        try {
                            mWorkerLock.wait();
                        } catch (InterruptedException e) {
                            // Interrupted
                            if (DEBUG_LOG) {
                                Log.d(TAG, Thread.currentThread().getName() + " Interrupted");
                            }
                            break;
                        }
                    }
                } else {
                    break;
                }
            }

            if (SpiderInfo.TOKEN_FAILED.equals(pToken)) {
                // Get token failed
                updatePageState(index, STATE_FAILED, GetText.getString(R.string.error_get_ptoken_error));
                return true;
            }

            // Get image url
            return downloadImage(mGid, index, pToken, previousPToken, force);
        }

        @Override
        @SuppressWarnings("StatementWithEmptyBody")
        public void run() {
            if (DEBUG_LOG) {
                Log.i(TAG, Thread.currentThread().getName() + ": start");
            }

            mSpiderDen.prepareDownloadStorage();

            while (mSpiderDen.isReady() && !Thread.currentThread().isInterrupted() && runInternal())
                ;

            boolean finish;
            // Clear in spider worker array
            synchronized (mWorkerLock) {
                mWorkerCount--;
                if (mWorkerCount < 0) {
                    Log.e(TAG, "WTF, mWorkerCount < 0, not thread safe or something wrong");
                    mWorkerCount = 0;
                }
                finish = mWorkerCount <= 0;
            }

            if (finish) {
                notifyFinish();
            }
            if (DEBUG_LOG) {
                Log.i(TAG, Thread.currentThread().getName() + ": end");
            }
        }
    }

    private class SpiderDecoder implements Runnable {

        private final int mThreadIndex;

        public SpiderDecoder(int index) {
            mThreadIndex = index;
        }

        private void resetDecodeIndex() {
            synchronized (mDecodeRequestQueue) {
                mDecodeIndexArray[mThreadIndex] = GalleryPageView.INVALID_INDEX;
            }
        }

        @Override
        public void run() {
            if (DEBUG_LOG) {
                Log.i(TAG, Thread.currentThread().getName() + ": start");
            }

            while (!Thread.currentThread().isInterrupted()) {
                int index;
                synchronized (mDecodeRequestQueue) {
                    if (mDecodeRequestQueue.isEmpty()) {
                        try {
                            mDecodeRequestQueue.wait();
                        } catch (InterruptedException e) {
                            // Interrupted
                            break;
                        }
                        continue;
                    }
                    index = mDecodeRequestQueue.remove();
                    mDecodeIndexArray[mThreadIndex] = index;
                }

                // Check index valid
                if (index < 0 || index >= mPageStateArray.length) {
                    resetDecodeIndex();
                    notifyGetImageFailure(index, GetText.getString(R.string.error_out_of_range));
                    continue;
                }

                InputStreamPipe pipe = mSpiderDen.openInputStreamPipe(index);
                if (pipe == null) {
                    resetDecodeIndex();
                    // Can't find the file, it might be removed from cache,
                    // Reset it state and request it
                    updatePageState(index, STATE_NONE, null);
                    request(index, false, false, false);
                    continue;
                }

                Image image = null;
                String error = null;
                InputStream is;

                pipe.obtain();
                try {
                    is = pipe.open();
                } catch (IOException e) {
                    // Can't open pipe
                    error = GetText.getString(R.string.error_reading_failed);
                    is = null;
                    pipe.close();
                    pipe.release();
                }

                if (is != null) {
                    try {
                        image = Image.decode((FileInputStream) is, false);
                    } catch (OutOfMemoryError e){
                        Analytics.recordException(e);
                    } finally {
                        try {
                            is.close();
                        } catch (IOException e) {
                            Log.e(TAG, "解码失败", e);
                            Analytics.recordException(e);
                        }
                    }
                    if (image == null) {
                        error = GetText.getString(R.string.error_decoding_failed);
                    }
                }

                // Notify
                if (image != null) {
                    notifyGetImageSuccess(index, image);
                } else {
                    notifyGetImageFailure(index, error);
                }

                resetDecodeIndex();
            }

            if (DEBUG_LOG) {
                Log.i(TAG, Thread.currentThread().getName() + ": end");
            }
        }
    }

    /**
     * 图片字节失败后的下一步。普通失败先重试同一地址；空闲超时不重试同一地址。
     * 还没换过源且有换源键时换源一次，否则结束本页。
     */
    static ImageByteNext nextAfterImageByteFailure(int sameUrlRetries, boolean sourceReloaded,
                                                   @Nullable String skipHathKey, boolean idleTimeout) {
        if (sourceReloaded) {
            return ImageByteNext.FAIL;
        }
        if (!idleTimeout && sameUrlRetries < SAME_URL_RETRY_LIMIT) {
            return ImageByteNext.RETRY_SAME;
        }
        if (skipHathKey != null && skipHathKey.length() > 0) {
            return ImageByteNext.RELOAD_SOURCE;
        }
        return ImageByteNext.FAIL;
    }

    /**
     * 沿异常链查找读超时。socket 超时和空闲取消都表示连续没有新数据。
     */
    private static boolean isIdleTimeoutFailure(@Nullable Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SocketTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 为这一次请求派生客户端。连续有效超时秒数没有新字节就取消调用。
     * 连接、读、写使用同一秒数，直连卡在建连或首包时也会中断。
     */
    private IdleTimeoutClient newIdleTimeoutClient(@NonNull OkHttpClient base) {
        int timeoutSeconds = Settings.getEffectiveDownloadTimeout();
        IdleTimeoutInterceptor interceptor = new IdleTimeoutInterceptor(timeoutSeconds);
        OkHttpClient client = base.newBuilder()
                .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .addInterceptor(interceptor)
                .addNetworkInterceptor(chain -> applyHttp1ReadTimeout(chain, timeoutSeconds))
                .build();
        return new IdleTimeoutClient(client, interceptor.timedOut);
    }

    /**
     * 一次带空闲超时的客户端。连续有效秒数没有新字节并取消请求后，timedOut 为 true。
     */
    private static final class IdleTimeoutClient {
        final OkHttpClient client;
        final AtomicBoolean timedOut;

        IdleTimeoutClient(OkHttpClient client, AtomicBoolean timedOut) {
            this.client = client;
            this.timedOut = timedOut;
        }
    }

    /**
     * 普通失败先重试同一地址，空闲超时则换源或结束本页。
     */
    enum ImageByteNext {
        RETRY_SAME,
        RELOAD_SOURCE,
        FAIL
    }

    /**
     * 复用的 HTTP/1.1 连接不会随本次 {@code readTimeout} 更新 SO_TIMEOUT。
     * 只改这一次请求，并在响应体关闭后恢复，HTTP/2 的 socket 超时必须保持 0。
     */
    private static Response applyHttp1ReadTimeout(Interceptor.Chain chain, int readTimeoutSeconds) throws IOException {
        Connection connection = chain.connection();
        if (connection == null) {
            return chain.proceed(chain.request());
        }
        Protocol protocol = connection.protocol();
        if (protocol != Protocol.HTTP_1_1 && protocol != Protocol.HTTP_1_0) {
            return chain.proceed(chain.request());
        }
        Socket socket = connection.socket();
        int previousTimeoutMillis = socket.getSoTimeout();
        socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(readTimeoutSeconds));
        try {
            Response response = chain.proceed(chain.request());
            ResponseBody body = response.body();
            if (body == null) {
                restoreReadTimeout(socket, previousTimeoutMillis);
                return response;
            }
            return response.newBuilder()
                    .body(new RestoreSocketTimeoutResponseBody(body, socket, previousTimeoutMillis))
                    .build();
        } catch (IOException e) {
            restoreReadTimeout(socket, previousTimeoutMillis);
            throw e;
        }
    }

    /**
     * 把 socket 读超时恢复为借出前的值。连接已经关闭时忽略失败。
     */
    private static void restoreReadTimeout(Socket socket, int timeoutMillis) {
        try {
            socket.setSoTimeout(timeoutMillis);
        } catch (IOException ignored) {
        }
    }

    /**
     * 在响应体关闭时恢复 HTTP/1.1 连接原来的读超时，避免本次下载的超时留在连接池里。
     * 关闭流或关闭响应都会走到这里，并且先恢复超时再释放连接。
     */
    private static final class RestoreSocketTimeoutResponseBody extends ResponseBody {
        private final ResponseBody delegate;
        private final Socket socket;
        private final int previousTimeoutMillis;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private BufferedSource bufferedSource;

        RestoreSocketTimeoutResponseBody(ResponseBody delegate, Socket socket, int previousTimeoutMillis) {
            this.delegate = delegate;
            this.socket = socket;
            this.previousTimeoutMillis = previousTimeoutMillis;
        }

        @Nullable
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
            synchronized (this) {
                if (bufferedSource == null) {
                    bufferedSource = Okio.buffer(new ForwardingSource(delegate.source()) {
                        @Override
                        public void close() throws IOException {
                            if (!closed.compareAndSet(false, true)) {
                                return;
                            }
                            restoreReadTimeout(socket, previousTimeoutMillis);
                            super.close();
                        }
                    });
                }
                return bufferedSource;
            }
        }

        @Override
        public void close() {
            try {
                source().close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 在请求发出前开始计时，响应体每读到新字节就重新计时。到点取消这一次调用。
     * 每次 {@code intercept} 使用自己的计时，OkHttp 重试不会把上一次的计时留在下一次上。
     */
    private static final class IdleTimeoutInterceptor implements Interceptor {
        private final long timeoutMillis;
        final AtomicBoolean timedOut = new AtomicBoolean(false);

        IdleTimeoutInterceptor(int timeoutSeconds) {
            this.timeoutMillis = TimeUnit.SECONDS.toMillis(timeoutSeconds);
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            IdleWatch watch = new IdleWatch(chain.call(), timeoutMillis, timedOut);
            watch.arm();
            try {
                Response response = chain.proceed(chain.request());
                ResponseBody body = response.body();
                if (body == null) {
                    watch.disarm();
                    return response;
                }
                watch.arm();
                return response.newBuilder()
                        .body(new IdleTimeoutResponseBody(body, watch))
                        .build();
            } catch (IOException e) {
                watch.disarm();
                throw e;
            }
        }
    }

    /**
     * 一次尝试的空闲计时。解除之后不再预约，避免请求结束后仍取消连接。
     */
    private static final class IdleWatch {
        private final Call call;
        private final long timeoutMillis;
        private final AtomicBoolean timedOut;
        private ScheduledFuture<?> future;
        private boolean disarmed;

        IdleWatch(Call call, long timeoutMillis, AtomicBoolean timedOut) {
            this.call = call;
            this.timeoutMillis = timeoutMillis;
            this.timedOut = timedOut;
        }

        /**
         * 开始或重置空闲计时。已经解除或已经超时后不再预约。
         */
        void arm() {
            synchronized (this) {
                if (disarmed || timedOut.get()) {
                    return;
                }
                if (future != null) {
                    future.cancel(false);
                }
                future = IDLE_TIMEOUT_SCHEDULER.schedule(this::onTimeout, timeoutMillis, TimeUnit.MILLISECONDS);
            }
        }

        /**
         * 取消计时。请求结束、响应体关闭或本次尝试失败时调用。
         */
        void disarm() {
            synchronized (this) {
                disarmed = true;
                if (future != null) {
                    future.cancel(false);
                    future = null;
                }
            }
        }

        private void onTimeout() {
            synchronized (this) {
                if (disarmed) {
                    return;
                }
                disarmed = true;
                future = null;
                timedOut.set(true);
            }
            call.cancel();
        }
    }

    /**
     * 读到新字节时重置空闲计时，响应体关闭时解除计时。
     */
    private static final class IdleTimeoutResponseBody extends ResponseBody {
        private final ResponseBody delegate;
        private final IdleWatch watch;
        private BufferedSource bufferedSource;

        IdleTimeoutResponseBody(ResponseBody delegate, IdleWatch watch) {
            this.delegate = delegate;
            this.watch = watch;
        }

        @Nullable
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
            synchronized (this) {
                if (bufferedSource == null) {
                    bufferedSource = Okio.buffer(new ForwardingSource(delegate.source()) {
                        @Override
                        public long read(Buffer sink, long byteCount) throws IOException {
                            long read = super.read(sink, byteCount);
                            if (read > 0) {
                                watch.arm();
                            } else if (read < 0) {
                                watch.disarm();
                            }
                            return read;
                        }

                        @Override
                        public void close() throws IOException {
                            watch.disarm();
                            super.close();
                        }
                    });
                }
                return bufferedSource;
            }
        }

        @Override
        public void close() {
            try {
                source().close();
            } catch (IOException ignored) {
            }
        }
    }
}
