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

package com.hippo.ehviewer.download;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import com.hippo.ehviewer.R;
import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.BatchEntry;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.EnqueueStatus;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.FailureResolution;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.Outcome;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.Snapshot;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.TaskItem;
import com.hippo.ehviewer.gallery.GalleryProvider2;
import com.hippo.ehviewer.spider.OriginImageHelper;
import com.hippo.ehviewer.spider.SpiderQueen;
import com.hippo.lib.yorozuya.SimpleHandler;
import com.hippo.unifile.UniFile;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 进程内单张原图异步保存队列与通知反馈管理器（FIFO 单线程顺序拉取，同画廊复用 SpiderQueen）。
 */
public final class OriginImageSaveQueue {

    private static final int NOTIFICATION_ID = 0x4F524947;
    private static final long PROGRESS_NOTIFY_INTERVAL_MS = 300L;
    private static final int MAX_INBOX_LINES = 6;

    private static volatile OriginImageSaveQueue sInstance;

    private static final class SavePayload {
        @NonNull
        final GalleryInfo galleryInfo;
        @NonNull
        final String baseFilename;
        @NonNull
        final UniFile targetDir;

        SavePayload(
                @NonNull GalleryInfo galleryInfo,
                @NonNull String baseFilename,
                @NonNull UniFile targetDir) {
            this.galleryInfo = galleryInfo;
            this.baseFilename = baseFilename;
            this.targetDir = targetDir;
        }
    }

    @NonNull
    private final Context mAppContext;
    @NonNull
    private final String mChannelId;
    private final Object mLock = new Object();
    private final OriginSaveQueueCoordinator<SavePayload> mCoordinator = new OriginSaveQueueCoordinator<>();
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "OriginImageSaveQueue");
        thread.setDaemon(true);
        return thread;
    });

    private boolean mLoopScheduled;
    private boolean mChannelCreated;

    private OriginImageSaveQueue(@NonNull Context appContext) {
        mAppContext = appContext;
        mChannelId = appContext.getPackageName() + ".origin_image_save";
    }

    @NonNull
    public static OriginImageSaveQueue getInstance(@NonNull Context context) {
        OriginImageSaveQueue instance = sInstance;
        if (instance == null) {
            synchronized (OriginImageSaveQueue.class) {
                instance = sInstance;
                if (instance == null) {
                    instance = new OriginImageSaveQueue(context.getApplicationContext());
                    sInstance = instance;
                }
            }
        }
        return instance;
    }

    @NonNull
    public EnqueueStatus enqueue(
            @NonNull GalleryInfo galleryInfo,
            int pageIndex,
            @NonNull String baseFilename,
            @NonNull UniFile targetDir) {
        EnqueueStatus status;
        boolean accepted;
        synchronized (mLock) {
            status = mCoordinator.enqueue(
                    galleryInfo.gid,
                    pageIndex,
                    new SavePayload(galleryInfo, baseFilename, targetDir));
            accepted = status != EnqueueStatus.ALREADY_QUEUED;
        }
        if (accepted) {
            dispatchOrRefreshLoop();
        }
        return status;
    }

    public int retryFailed() {
        int requeued;
        synchronized (mLock) {
            requeued = mCoordinator.retryFailed();
        }
        if (requeued > 0) {
            showToast(mAppContext.getString(R.string.origin_save_retry_enqueued, requeued), Toast.LENGTH_SHORT);
            dispatchOrRefreshLoop();
        }
        return requeued;
    }

    private void dispatchOrRefreshLoop() {
        boolean needStartLoop = false;
        Snapshot<SavePayload> activeSnapshot = null;
        synchronized (mLock) {
            if (!mLoopScheduled) {
                mLoopScheduled = true;
                needStartLoop = true;
            } else {
                activeSnapshot = mCoordinator.snapshot();
            }
        }
        if (needStartLoop) {
            mExecutor.execute(this::drainLoop);
        } else if (activeSnapshot != null && activeSnapshot.runningTask != null) {
            showProgressNotification(activeSnapshot, 0L, -1L);
        }
    }

    public void cancelNotification() {
        NotificationManagerCompat.from(mAppContext).cancel(NOTIFICATION_ID);
    }

    private void drainLoop() {
        long heldGid = -1L;
        SpiderQueen heldQueen = null;
        Snapshot<SavePayload> finalSnapshot = null;

        try {
            while (true) {
                TaskItem<SavePayload> task;
                Snapshot<SavePayload> startSnapshot;
                synchronized (mLock) {
                    task = mCoordinator.pollNext();
                    if (task == null) {
                        finalSnapshot = mCoordinator.snapshot();
                        mLoopScheduled = false;
                        break;
                    }
                    startSnapshot = mCoordinator.snapshot();
                }

                if (heldQueen != null && heldGid != task.gid) {
                    releaseSpiderQueenOnMain(heldQueen);
                    heldQueen = null;
                    heldGid = -1L;
                }
                if (heldQueen == null) {
                    heldQueen = obtainSpiderQueenOnMain(task.payload.galleryInfo);
                    heldGid = task.gid;
                }

                if (heldQueen == null) {
                    String err = mAppContext.getString(R.string.error_reading_failed);
                    synchronized (mLock) {
                        mCoordinator.finishCurrentFailure(
                                OriginImageHelper.OriginErrorCode.READ_FAILED, err, null);
                    }
                    showToast(mAppContext.getString(
                            R.string.origin_save_page_failed, task.pageIndex + 1, err), Toast.LENGTH_LONG);
                    continue;
                }

                showProgressNotification(startSnapshot, 0L, -1L);

                AtomicBoolean taskFinished = new AtomicBoolean(false);
                AtomicLong lastProgressNotifyMs = new AtomicLong(0L);
                OriginImageHelper.ProgressListener progressListener = (downloadedBytes, totalBytes) -> {
                    if (taskFinished.get()) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    long prev = lastProgressNotifyMs.get();
                    if (now - prev >= PROGRESS_NOTIFY_INTERVAL_MS && lastProgressNotifyMs.compareAndSet(prev, now)) {
                        Snapshot<SavePayload> currentSnapshot;
                        synchronized (mLock) {
                            currentSnapshot = mCoordinator.snapshot();
                        }
                        if (!taskFinished.get() && currentSnapshot.runningTask != null) {
                            showProgressNotification(currentSnapshot, downloadedBytes, totalBytes);
                        }
                    }
                };

                GalleryProvider2.OriginSaveResult result = heldQueen.saveOrigin(
                        task.pageIndex,
                        task.payload.targetDir,
                        task.payload.baseFilename,
                        progressListener,
                        null);
                taskFinished.set(true);

                if (result.file != null) {
                    mAppContext.sendBroadcast(
                            new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, result.file.getUri()));
                    synchronized (mLock) {
                        mCoordinator.finishCurrentSuccess(result.file.getName());
                    }
                    showToast(mAppContext.getString(
                            R.string.origin_save_page_succeeded, task.pageIndex + 1), Toast.LENGTH_SHORT);
                } else {
                    String reason = !TextUtils.isEmpty(result.error)
                            ? result.error
                            : mAppContext.getString(R.string.error_cant_save_image);
                    String pausedReason = mAppContext.getString(R.string.origin_save_queue_paused_reason, reason);
                    FailureResolution<SavePayload> resolution;
                    synchronized (mLock) {
                        resolution = mCoordinator.finishCurrentFailure(result.errorCode, reason, pausedReason);
                    }
                    if (resolution.abortedRemaining) {
                        showToast(mAppContext.getString(
                                R.string.origin_save_page_failed_aborted,
                                task.pageIndex + 1,
                                reason,
                                resolution.abortedWaitingTasks.size()), Toast.LENGTH_LONG);
                    } else {
                        showToast(mAppContext.getString(
                                R.string.origin_save_page_failed,
                                task.pageIndex + 1,
                                reason), Toast.LENGTH_LONG);
                    }
                }
            }
        } finally {
            if (heldQueen != null) {
                releaseSpiderQueenOnMain(heldQueen);
            }
            // 防御异常退出导致 mLoopScheduled 永久卡死
            synchronized (mLock) {
                if (finalSnapshot == null) {
                    mLoopScheduled = false;
                }
            }
        }

        if (finalSnapshot != null && !finalSnapshot.batchEntries.isEmpty()) {
            showSummaryNotification(finalSnapshot);
        }
    }

    @Nullable
    private SpiderQueen obtainSpiderQueenOnMain(@NonNull GalleryInfo galleryInfo) {
        AtomicReference<SpiderQueen> ref = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        SimpleHandler.getInstance().post(() -> {
            try {
                ref.set(SpiderQueen.obtainSpiderQueen(mAppContext, galleryInfo, SpiderQueen.MODE_READ));
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return ref.get();
    }

    private void releaseSpiderQueenOnMain(@NonNull SpiderQueen queen) {
        SimpleHandler.getInstance().post(
                () -> SpiderQueen.releaseSpiderQueen(queen, SpiderQueen.MODE_READ));
    }

    private void showToast(@NonNull String message, int duration) {
        SimpleHandler.getInstance().post(() -> Toast.makeText(mAppContext, message, duration).show());
    }

    private void ensureChannel() {
        if (mChannelCreated || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager manager = (NotificationManager) mAppContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                mChannelId,
                mAppContext.getString(R.string.origin_save_notification_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.enableVibration(false);
        channel.setSound(null, null);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
        mChannelCreated = true;
    }

    private boolean canPostNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(mAppContext, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return NotificationManagerCompat.from(mAppContext).areNotificationsEnabled();
    }

    private void postNotification(@NonNull Notification notification) {
        if (!canPostNotification()) {
            return;
        }
        ensureChannel();
        try {
            NotificationManagerCompat.from(mAppContext).notify(NOTIFICATION_ID, notification);
        } catch (SecurityException ignored) {
            // 用户在系统设置中关闭了通知权限
        }
    }

    private void showProgressNotification(
            @NonNull Snapshot<SavePayload> snapshot,
            long downloadedBytes,
            long totalBytes) {
        TaskItem<SavePayload> running = snapshot.runningTask;
        if (running == null) {
            return;
        }
        int currentIndex = snapshot.completedCount + 1;
        int total = Math.max(currentIndex, snapshot.totalInBatch);
        String title = mAppContext.getString(R.string.origin_save_progress_title, currentIndex, total);

        String detail;
        int progress = 0;
        boolean indeterminate = true;
        if (totalBytes > 0L) {
            progress = (int) Math.min(100L, Math.max(0L, (downloadedBytes * 100L) / totalBytes));
            indeterminate = false;
            detail = mAppContext.getString(
                    R.string.origin_save_progress_detail_percent,
                    running.pageIndex + 1,
                    progress);
        } else {
            detail = mAppContext.getString(
                    R.string.origin_save_progress_detail_indeterminate,
                    running.pageIndex + 1);
        }

        Notification notification = new NotificationCompat.Builder(mAppContext, mChannelId)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle(title)
                .setContentText(detail)
                .setProgress(100, progress, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
        postNotification(notification);
    }

    private void showSummaryNotification(@NonNull Snapshot<SavePayload> snapshot) {
        boolean hasFailures = snapshot.failedCount > 0;
        String title = mAppContext.getString(hasFailures
                ? R.string.origin_save_summary_title_finished_with_errors
                : R.string.origin_save_summary_title_done);

        String summaryText;
        if (!hasFailures) {
            summaryText = mAppContext.getString(R.string.origin_save_summary_succeeded, snapshot.succeededCount);
        } else if (snapshot.succeededCount == 0) {
            summaryText = mAppContext.getString(R.string.origin_save_summary_failed_only, snapshot.failedCount);
        } else {
            summaryText = mAppContext.getString(
                    R.string.origin_save_summary_mix, snapshot.succeededCount, snapshot.failedCount);
        }

        NotificationCompat.InboxStyle inboxStyle = new NotificationCompat.InboxStyle()
                .setBigContentTitle(title)
                .setSummaryText(summaryText);

        List<BatchEntry> entries = snapshot.batchEntries;
        int count = entries.size();
        int displayLimit = count > MAX_INBOX_LINES ? MAX_INBOX_LINES - 1 : count;
        for (int i = 0; i < displayLimit; i++) {
            BatchEntry entry = entries.get(i);
            String line;
            if (entry.outcome == Outcome.SUCCEEDED) {
                line = mAppContext.getString(R.string.origin_save_summary_line_succeeded, entry.pageIndex + 1);
            } else {
                String msg = !TextUtils.isEmpty(entry.message)
                        ? entry.message
                        : mAppContext.getString(R.string.error_unknown);
                line = mAppContext.getString(R.string.origin_save_summary_line_failed, entry.pageIndex + 1, msg);
            }
            inboxStyle.addLine(line);
        }
        if (count > MAX_INBOX_LINES) {
            inboxStyle.addLine(mAppContext.getString(R.string.origin_save_summary_more, count));
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(mAppContext, mChannelId)
                .setSmallIcon(hasFailures ? R.drawable.ic_stat_alert : R.drawable.ic_stat_download_done)
                .setContentTitle(title)
                .setContentText(summaryText)
                .setStyle(inboxStyle)
                .setAutoCancel(true)
                .setOngoing(false)
                .setOnlyAlertOnce(false)
                .setPriority(NotificationCompat.PRIORITY_LOW);

        if (snapshot.retryableFailedCount > 0) {
            Intent retryIntent = new Intent(mAppContext, OriginImageSaveNotificationReceiver.class);
            retryIntent.setAction(OriginImageSaveNotificationReceiver.ACTION_RETRY_FAILED);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent retryPi = PendingIntent.getBroadcast(mAppContext, 0, retryIntent, flags);
            builder.addAction(
                    R.drawable.ic_stat_download,
                    mAppContext.getString(R.string.origin_save_retry_failed),
                    retryPi);
        }

        postNotification(builder.build());
    }
}
