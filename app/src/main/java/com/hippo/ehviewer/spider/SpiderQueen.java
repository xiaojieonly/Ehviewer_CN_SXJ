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
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Queue;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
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

    private long receiveBytesBefore;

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
        boolean checkLocalFirst = false;
        synchronized (mRequestPageQueue) {
            if (state == STATE_NONE) {
                if (force) {
                    mForceRequestPageQueue.add(index);
                } else {
                    // 仍立即入队，保证 cancelRequest 能撤销；同时另派一个 IO 任务，
                    // 本地已有图片时直接把这一页标记完成，不必等被下载任务占满的 worker
                    mRequestPageQueue.add(index);
                    checkLocalFirst = true;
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

        if (checkLocalFirst) {
            // 本地已有图片的页直接在 IO 线程标记完成，不必占用下载 worker 的名额
            IoThreadPoolExecutor.Companion.getInstance().execute(() -> checkLocalPage(index));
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

    /**
     * 在 IO 线程确认这一页本地是否已有图片。
     * 已下载或已缓存的页直接标记完成，后续由 listener 回到 GL 线程重新请求进入解码队列；
     * 该页在调用前已照常排入请求队列，本地缺失时无需额外处理，worker 会自行下载。
     * 运行期间状态可能被强制刷新或 cancel 改变，因此标记完成前复查状态。
     *
     * @param index 页号
     */
    private void checkLocalPage(int index) {
        if (mQueenThread == null) {
            return;
        }
        int[] pageStateArray = mPageStateArray;
        if (pageStateArray == null || index < 0 || index >= pageStateArray.length) {
            // 总页数尚未就绪时 worker 会按原流程处理，这里不介入
            return;
        }
        // 期间可能已被强制请求、取消或其它请求处理
        if (STATE_NONE != getPageState(index)) {
            return;
        }

        int mode = mSpiderDen.getMode();
        if (!mSpiderDen.containsExistingImage(index, mode)) {
            return;
        }

        // 文件检查耗时，不能放在状态锁内；拿到结果后再原子地确认这一页仍是待处理状态，
        // 否则可能把已经交给下载线程的页覆盖成完成
        if (markPageFinishedIfNone(index, pageStateArray)) {
            // 已经从请求队列消失，避免 worker 再取一次；worker 侧的状态检查也能兜住
            synchronized (mRequestPageQueue) {
                mRequestPageQueue.remove(index);
                mRequestPageQueue2.remove(index);
            }
            // 通知放在锁外，避免 listener 回主流程时再抢状态锁
            notifyPageSuccess(index);
        }
    }

    /**
     * 仅当这一页仍是待处理状态时把它标记为已完成，并同步完成计数与进度清理。
     * 标记与判定必须在同一把状态锁内完成，调用方负责在锁外发通知。
     *
     * @param expectedArray 调用方读取状态时看到的状态数组，用来发现数组已被重建
     * @return true 表示本次成功把该页标记为完成
     */
    private boolean markPageFinishedIfNone(int index, int[] expectedArray) {
        synchronized (mPageStateLock) {
            if (mPageStateArray != expectedArray || expectedArray[index] != STATE_NONE) {
                return false;
            }
            applyPageStateLocked(index, STATE_FINISHED, null);
            return true;
        }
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

    /**
     * 单页原图的保存结果。成功时 {@link #file} 是已经写到调用方目录的文件；
     * {@link #noOrigin} 表示页面没有原图链接，当前阅读图就是原图；
     * {@link #cancelled} 表示用户取消，不当成失败；
     * {@link #error} 是失败原因。这个结果不表示阅读缓存被改过。
     */
    public static final class OriginSaveResult {
        @Nullable
        public final UniFile file;
        public final boolean noOrigin;
        public final boolean cancelled;
        @Nullable
        public final String error;

        private OriginSaveResult(@Nullable UniFile file, boolean noOrigin, boolean cancelled, @Nullable String error) {
            this.file = file;
            this.noOrigin = noOrigin;
            this.cancelled = cancelled;
            this.error = error;
        }

        @NonNull
        public static OriginSaveResult success(@NonNull UniFile file) {
            return new OriginSaveResult(file, false, false, null);
        }

        @NonNull
        public static OriginSaveResult noOrigin() {
            return new OriginSaveResult(null, true, false, null);
        }

        @NonNull
        public static OriginSaveResult cancelled() {
            return new OriginSaveResult(null, false, true, null);
        }

        @NonNull
        public static OriginSaveResult failure(@Nullable String error) {
            return new OriginSaveResult(null, false, false, error);
        }
    }

    /**
     * 原图下载进度。在下载线程回调。{@code percent} 为 0 到 100；
     * {@code lengthKnown} 为 false 时响应没有总长度。
     */
    public interface OriginSaveProgressListener {
        void onProgress(int percent, boolean lengthKnown);
    }

    /**
     * 一次原图保存的取消开关。取消会中断当前请求，并让保存线程在检查点停下来。
     */
    public static final class OriginSaveControl {
        private final AtomicBoolean mCancelled = new AtomicBoolean();
        private final AtomicReference<Call> mCall = new AtomicReference<>();
        private volatile Thread mWorker;

        /**
         * 绑定执行保存的线程。若此时已经取消，立刻中断该线程。
         */
        public void attachWorker(@NonNull Thread worker) {
            mWorker = worker;
            if (mCancelled.get()) {
                worker.interrupt();
            }
        }

        /**
         * 标记取消并中断正在进行的请求。
         */
        public void cancel() {
            mCancelled.set(true);
            Thread worker = mWorker;
            if (worker != null) {
                worker.interrupt();
            }
            Call current = mCall.get();
            if (current != null) {
                current.cancel();
            }
        }

        /**
         * 是否已经取消。
         */
        public boolean isCancelled() {
            return mCancelled.get();
        }

        /**
         * 供页面请求登记当前 {@link Call}，取消时能把它停掉。
         */
        @NonNull
        AtomicReference<Call> callSlot() {
            return mCall;
        }

        /**
         * 登记跳转或图片下载的请求。若已经取消，立刻取消这个请求。
         */
        void bind(@NonNull Call call) {
            mCall.set(call);
            if (mCancelled.get() || Thread.currentThread().isInterrupted()) {
                call.cancel();
            }
        }

        /**
         * 请求结束后移除登记，避免取消到下一次请求。
         */
        void unbind(@NonNull Call call) {
            mCall.compareAndSet(call, null);
        }
    }

    /**
     * 请求指定页的站点原图并写到 {@code dir}，文件名是 {@code filename} 加上图片扩展名。
     * 会拉取页面并跟随原图跳转，可能消耗 GP。不写入阅读缓存，也不修改页状态。
     * {@code progressListener} 只在写出图片字节时回调，可为 null。
     * {@code control} 用于取消本次请求，可为 null。
     */
    @NonNull
    public OriginSaveResult saveOrigin(int index, @NonNull UniFile dir, @NonNull String filename,
                                       @Nullable OriginSaveProgressListener progressListener,
                                       @Nullable OriginSaveControl control) {
        if (isOriginSaveCancelled(control)) {
            return OriginSaveResult.cancelled();
        }
        String pToken = getPTokenFromInternet(index);
        if (isOriginSaveCancelled(control)) {
            return OriginSaveResult.cancelled();
        }
        if (pToken == null || SpiderInfo.TOKEN_FAILED.equals(pToken)) {
            return OriginSaveResult.failure(GetText.getString(R.string.error_get_ptoken_error));
        }

        long gid = mGalleryInfo.gid;
        String pageUrl = EhUrl.getPageUrl(gid, index, pToken);
        GalleryPageParser.Result pageResult;
        try {
            pageResult = EhEngine.getGalleryPage(null, mHttpClient, pageUrl, gid, mGalleryInfo.token,
                    control == null ? null : control.callSlot());
        } catch (Throwable e) {
            if (isOriginSaveCancelled(control)) {
                return OriginSaveResult.cancelled();
            }
            ExceptionUtils.throwIfFatal(e);
            return OriginSaveResult.failure(ExceptionUtils.getReadableString(e));
        }
        if (isOriginSaveCancelled(control)) {
            return OriginSaveResult.cancelled();
        }
        if (pageResult.imageUrl != null && StringUtils.endsWith(pageResult.imageUrl, URL_509_SUFFIX_ARRAY)) {
            return OriginSaveResult.failure(GetText.getString(R.string.error_509));
        }
        if (TextUtils.isEmpty(pageResult.originImageUrl)) {
            return OriginSaveResult.noOrigin();
        }

        String targetImageUrl = pageResult.originImageUrl;
        if (!TextUtils.isEmpty(pageResult.skipHathKey)) {
            if (targetImageUrl.contains("?")) {
                targetImageUrl = targetImageUrl + "&nl=" + pageResult.skipHathKey;
            } else {
                targetImageUrl = targetImageUrl + "?nl=" + pageResult.skipHathKey;
            }
        }

        Call redirectCall = mHttpImageClient.newBuilder()
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
                .newCall(new EhRequestBuilder(targetImageUrl, pageUrl).build());
        if (control != null) {
            control.bind(redirectCall);
        }
        try {
            Response redirectResponse = redirectCall.execute();
            try {
                targetImageUrl = redirectResponse.header("location");
            } finally {
                IOUtils.closeQuietly(redirectResponse);
            }
        } catch (IOException | NoSuchElementException e) {
            if (isOriginSaveCancelled(control)) {
                return OriginSaveResult.cancelled();
            }
            Analytics.recordException(new IOException("原图链接获取失败", e));
            return OriginSaveResult.failure(GetText.getString(R.string.error_cant_save_image));
        } finally {
            if (control != null) {
                control.unbind(redirectCall);
            }
        }
        if (isOriginSaveCancelled(control)) {
            return OriginSaveResult.cancelled();
        }
        if (targetImageUrl == null) {
            return OriginSaveResult.failure(GetText.getString(R.string.error_cant_save_image));
        }

        InputStream is = null;
        OutputStream os = null;
        UniFile dst = null;
        Response response = null;
        Call call = newImageDownloadClient()
                .newCall(new EhRequestBuilder(targetImageUrl, pageUrl).build());
        if (control != null) {
            control.bind(call);
        }
        try {
            response = call.execute();
            ResponseBody responseBody = response.body();
            String responseUrl = null;
            if (response.networkResponse() != null) {
                responseUrl = response.networkResponse().request().url().toString();
            } else if (response.cacheResponse() != null) {
                responseUrl = response.cacheResponse().request().url().toString();
            }
            if (!targetImageUrl.equals(responseUrl)) {
                return OriginSaveResult.failure(GetText.getString(R.string.error_cant_save_image));
            }
            if (response.code() >= 400 || responseBody == null) {
                return OriginSaveResult.failure(GetText.getString(R.string.error_cant_save_image));
            }

            String extension = extensionFromImageType(responseBody.contentType());
            dst = dir.subFile(filename + extension);
            if (dst == null) {
                return OriginSaveResult.failure(GetText.getString(R.string.error_write_failed));
            }

            long contentLength = responseBody.contentLength();
            is = responseBody.byteStream();
            os = dst.openOutputStream();
            byte[] data = new byte[1024 * 4];
            long receivedSize = 0;
            int bytesRead;
            int lastPercent = -1;
            boolean lengthKnown = contentLength > 0;
            if (progressListener != null) {
                progressListener.onProgress(0, lengthKnown);
            }
            while ((bytesRead = is.read(data)) != -1) {
                if (isOriginSaveCancelled(control)) {
                    dst.delete();
                    dst = null;
                    return OriginSaveResult.cancelled();
                }
                os.write(data, 0, bytesRead);
                receivedSize += bytesRead;
                if (lengthKnown && progressListener != null) {
                    int percent = (int) (receivedSize * 100 / contentLength);
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        progressListener.onProgress(percent, true);
                    }
                }
            }
            if (isOriginSaveCancelled(control)) {
                dst.delete();
                dst = null;
                return OriginSaveResult.cancelled();
            }
            os.flush();
            if (contentLength >= 0 && receivedSize < contentLength) {
                dst.delete();
                dst = null;
                return OriginSaveResult.failure(GetText.getString(R.string.error_socket));
            }
            return OriginSaveResult.success(dst);
        } catch (IOException e) {
            if (dst != null) {
                dst.delete();
            }
            if (isOriginSaveCancelled(control)) {
                return OriginSaveResult.cancelled();
            }
            return OriginSaveResult.failure(GetText.getString(R.string.error_socket));
        } finally {
            if (control != null) {
                control.unbind(call);
            }
            IOUtils.closeQuietly(is);
            IOUtils.closeQuietly(os);
            IOUtils.closeQuietly(response);
        }
    }

    /**
     * 本次原图保存是否已被取消。没有控制对象时视为未取消。
     */
    private static boolean isOriginSaveCancelled(@Nullable OriginSaveControl control) {
        return control != null && (control.isCancelled() || Thread.currentThread().isInterrupted());
    }

    /**
     * 从图片响应类型得到阅读器支持的扩展名，带前导点。认不出来时用 jpg。
     */
    @NonNull
    private static String extensionFromImageType(@Nullable MediaType mediaType) {
        String extension = null;
        if (mediaType != null) {
            extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mediaType.toString());
            if (extension != null && !extension.startsWith(".")) {
                extension = "." + extension;
            }
        }
        if (!Utilities.contain(GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS, extension)) {
            extension = GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[0];
        }
        return extension;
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
            Response response = mHttpClient.newCall(request).execute();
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
            Response response = mHttpClient.newCall(request).execute();
            String body = response.body().string();
            List<String> pTokenList = GalleryMultiPageViewerParser.parsePToken(body);
            if (pTokenList.isEmpty()) {
                return null;
            }
            String pToken;
            synchronized (mPTokenLock) {
                for (int i = 0, n = pTokenList.size(); i < n; i++) {
                    spiderInfo.pTokenMap.put(i, pTokenList.get(i));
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
            Response response = mHttpClient.newCall(request).execute();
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
        String notifyError;
        synchronized (mPageStateLock) {
            notifyError = applyPageStateLocked(index, state, error);
        }
        notifyPageStateChanged(index, state, notifyError);
    }

    /**
     * 在已持有 {@link #mPageStateLock} 的前提下写入页面状态，并同步完成计数与进度清理。
     *
     * @return 需要随失败通知一起上报的错误文案
     */
    private String applyPageStateLocked(int index, @State int state, String error) {
        int oldState = mPageStateArray[index];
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
        return error;
    }

    /**
     * 在状态锁外通知页面状态变化，避免 listener 回调时再次进入状态锁。
     */
    private void notifyPageStateChanged(int index, @State int state, String error) {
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
        private Timer downloadSpeedZeroTimeCount;

        private boolean cancelDownload = false;

        private final long mGid;

        public SpiderWorker() {
            mGid = mGalleryInfo.gid;
        }

        private String getPageUrl(long gid, int index, String pToken,
                                  String oldPageUrl, String skipHathKey) {
            String pageUrl;
            if (oldPageUrl != null) {
                pageUrl = oldPageUrl;
            } else {
                pageUrl = EhUrl.getPageUrl(gid, index, pToken);
            }
            // Add skipHathKey
            if (skipHathKey != null) {
                if (pageUrl.contains("?")) {
                    pageUrl += "&nl=" + skipHathKey;
                } else {
                    pageUrl += "?nl=" + skipHathKey;
                }
            }
            return pageUrl;
        }

        private void waitBeforePageRequest() {
            if (mDownloadDelay <= 0) {
                return;
            }
            synchronized (mPageRequestPaceLock) {
                long now = System.currentTimeMillis();
                long wait = mDownloadDelay - (now - mLastPageRequestTime);
                if (wait > 0) {
                    try {
                        mPageRequestPaceLock.wait(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                mLastPageRequestTime = System.currentTimeMillis();
            }
        }

        private GalleryPageParser.Result fetchPageResultFromHtml(int index, String pageUrl) throws Throwable {
            waitBeforePageRequest();
            GalleryPageParser.Result result = EhEngine.getGalleryPage(null, mHttpClient, pageUrl, mGalleryInfo.gid, mGalleryInfo.token);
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
            GalleryPageApiParser.Result result = EhEngine.getGalleryPageApi(null, mHttpClient, gid, index, pToken, showKey, previousPToken);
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
            String skipHathKey = null;
            List<String> skipHathKeys = new ArrayList<>(5);
            String originImageUrl = null;
            String pageUrl = null;
            String error = null;
            boolean forceHtml = false;
            boolean interrupt = false;
            boolean leakSkipHathKey = false;

            for (int i = 0; i < 5; i++) {
                String imageUrl = null;
                String localShowKey;

                // Check show key
                synchronized (showKeyLock) {
                    localShowKey = showKey.get();
                    if (localShowKey == null || forceHtml) {
                        if (leakSkipHathKey) {
                            break;
                        }

                        // Try to get show key
                        pageUrl = getPageUrl(gid, index, pToken, pageUrl, skipHathKey);
                        try {
                            GalleryPageParser.Result result = fetchPageResultFromHtml(index, pageUrl);
                            imageUrl = result.imageUrl;
                            skipHathKey = result.skipHathKey;
                            originImageUrl = result.originImageUrl;
                            localShowKey = result.showKey;

                            if (!TextUtils.isEmpty(skipHathKey)) {
                                if (skipHathKeys.contains(skipHathKey)) {
                                    // Duplicate skip hath key
                                    leakSkipHathKey = true;
                                } else {
                                    skipHathKeys.add(skipHathKey);
                                }
                            } else {
                                leakSkipHathKey = true;
                            }

                            showKey.lazySet(result.showKey);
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
                        skipHathKey = result.skipHathKey;
                        originImageUrl = result.originImageUrl;
                    } catch (Image509Exception e) {
                        error = GetText.getString(R.string.error_509);
                        break;
                    } catch (Throwable e) {
                        ExceptionUtils.throwIfFatal(e);
                        // Any showpage failure: clear showkey and refetch page HTML next loop
                        showKey.compareAndSet(localShowKey, null);
                        forceHtml = true;
                        continue;
                    }

                    // Check interrupted
                    if (Thread.currentThread().isInterrupted()) {
                        error = "Interrupted";
                        interrupt = true;
                        break;
                    }
                }

                String targetImageUrl;
                String referer;
                referer = EhUrl.getPageUrl(gid, index, pToken);
                if (Settings.getDownloadOriginImage() && !TextUtils.isEmpty(originImageUrl)) {
                    targetImageUrl = originImageUrl;
//                    String refNew;
//                    if (targetImageUrl.contains("?")) {
//                        refNew = referer + "&nl=" + skipHathKey;
//                    } else {
//                        refNew = referer + "?nl=" + skipHathKey;
//                    }
                    if (targetImageUrl.contains("?")) {
                        targetImageUrl = targetImageUrl + "&nl=" + skipHathKey;
                    } else {
                        targetImageUrl = targetImageUrl + "?nl=" + skipHathKey;
                    }

                    Call call = mHttpImageClient.newBuilder()
                            .callTimeout(30, TimeUnit.SECONDS).build()
                            .newCall(new EhRequestBuilder(targetImageUrl, referer).build());
                    Response response;
                    try {
                        response = call.execute();
                        targetImageUrl = response.header("location");
                    } catch (IOException | NoSuchElementException e) {
                        error = "GP不足/Insufficient GP";
                        IOException ioException = new IOException("原图链接获取失败", e);
                        Analytics.recordException(ioException);
                        break;
                    }
                } else {
                    targetImageUrl = imageUrl;
                }

                if (targetImageUrl == null) {
                    error = "GP不足/Insufficient GP";
                    break;
                }
                if (DEBUG_LOG) {
                    Log.d(TAG, targetImageUrl);
                }

                // Download image
                InputStream is = null;
                try {

                    if (DEBUG_LOG) {
                        Log.d(TAG, "Start download image " + index);
                    }

                    Call call = newImageDownloadClient()
                            .newCall(new EhRequestBuilder(targetImageUrl, referer).build());
                    Response response = call.execute();
                    ResponseBody responseBody = response.body();

                    String responseUrl = null;
                    if (response.networkResponse() != null) {
                        responseUrl = response.networkResponse().request().url().toString();
                    } else if (response.cacheResponse() != null) {
                        responseUrl = response.cacheResponse().request().url().toString();
                    }
                    // 反劫持校验
                    if (!targetImageUrl.equals(responseUrl)) {
                        error = "链接疑似被劫持\nThe link is suspected to be hijacked";
                        response.close();
                        forceHtml = true;
                        continue;
                    }

                    if (response.code() >= 400) {
                        // Maybe 404
                        response.close();
                        error = "Bad code: " + response.code();
                        forceHtml = true;
                        continue;
                    }

                    if (responseBody == null) {
                        error = "Empty response body";
                        forceHtml = true;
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
                            if (receivedSize == receiveBytesBefore) {
                                if (downloadSpeedZeroTimeCount == null) {
                                    try {
                                        downloadSpeedZeroTimeCount = new Timer();
                                        cancelDownload = false;
                                        downloadSpeedZeroTimeCount.schedule(new TimeCount(), 3000);
                                    } catch (Throwable e) {
                                        Analytics.recordException(e);
                                    }
                                }
                                if (cancelDownload) {
                                    cancelTimeCount();
                                    response.close();
                                    break;
                                }
                            } else {
                                cancelTimeCount();
                                receiveBytesBefore = receivedSize;
                            }
                            // Notify listener
                            notifyPageDownload(index, contentLength, receivedSize, bytesRead);
                        }
                        os.flush();

                        // check download size
                        if (contentLength >= 0) {
                            if (!DownloadVerifier.isSizeSufficient(contentLength, receivedSize)) {
                                Log.e(TAG, "Can't download all of image data");
                                error = "Incomplete";
                                forceHtml = true;
                                continue;
                            } else if (receivedSize > contentLength) {
                                Log.w(TAG, "Received data is more than contentLength");
                            }
                        } else {
                            // No content length (e.g. a chunked response): fall
                            // back to the byte count embedded in the image URL
                            // when it is present.
                            long expectedSize = DownloadVerifier.expectedSizeFromUrl(targetImageUrl);
                            if (!DownloadVerifier.isSizeSufficient(expectedSize, receivedSize)) {
                                Log.e(TAG, "Can't download all of image data, expected "
                                        + expectedSize + " bytes, got " + receivedSize);
                                error = "Incomplete";
                                forceHtml = true;
                                continue;
                            }
                        }
                    } finally {
                        if (osPipe != null) {
                            osPipe.close();
                            osPipe.release();
                        }
                    }

                    // When this run wrote into the download dir, the freshly
                    // downloaded bytes sit in an uncommitted temporary file;
                    // read those back for the plain-text check. Otherwise read
                    // through the regular pipe (read cache).
                    boolean wroteToDownloadDir = false;
                    InputStreamPipe isPipe = null;
                    if (mSpiderDen.shouldWriteToDownloadDir()) {
                        isPipe = mSpiderDen.openDownloadTempInputStreamPipe(index, extension);
                        wroteToDownloadDir = isPipe != null;
                    }
                    try {
                        // Get InputStreamPipe
                        if (isPipe == null) {
                            isPipe = mSpiderDen.openInputStreamPipe(index);
                        }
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
                            forceHtml = true;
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

                    // Publish the verified file under its final name before
                    // marking the page as finished. A failure here retries the
                    // download instead of leaving a partial file behind.
                    if (wroteToDownloadDir && !mSpiderDen.commitDownloadFile(index, extension)) {
                        Log.e(TAG, "Can't commit the downloaded file, index = " + index);
                        error = GetText.getString(R.string.error_write_failed);
                        continue;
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
                    forceHtml = true;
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

        private void cancelTimeCount() {
            if (downloadSpeedZeroTimeCount != null) {
                downloadSpeedZeroTimeCount.cancel();
                downloadSpeedZeroTimeCount = null;
            }
            cancelDownload = false;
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
            cancelTimeCount();
            if (DEBUG_LOG) {
                Log.i(TAG, Thread.currentThread().getName() + ": end");
            }
        }

        private class TimeCount extends TimerTask {
            public TimeCount() {

            }

            @Override
            public void run() {
                cancelDownload = true;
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
     * 为这一张图创建客户端。设置大于 0 时作为读超时，连续这段时间没有新字节就中断；
     * 0 沿用 {@code mHttpClient} 默认的 10 秒，避免 OkHttp 把 {@code readTimeout(0)} 当成不限时。
     */
    private OkHttpClient newImageDownloadClient() {
        int readTimeoutSeconds = Settings.getDownloadTimeout();
        if (readTimeoutSeconds <= 0) {
            return mHttpClient;
        }
        return mHttpClient.newBuilder()
                .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                .addNetworkInterceptor(chain -> applyHttp1ReadTimeout(chain, readTimeoutSeconds))
                .build();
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
}
