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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.ehviewer.spider.OriginImageHelper.OriginErrorCode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 原图单页保存队列的纯 Java 状态机协调器（FIFO 排队、同页去重、配额错误自动止损、失败重试）。
 * 非线程安全，需由调用方加锁保护。
 */
public final class OriginSaveQueueCoordinator<P> {

    public enum EnqueueStatus {
        ENQUEUED,
        ALREADY_QUEUED,
        REQUEUED_FAILED
    }

    public enum Outcome {
        SUCCEEDED,
        FAILED
    }

    public static final class TaskItem<P> {
        public final long gid;
        public final int pageIndex;
        @NonNull
        public final String key;
        @NonNull
        public final P payload;

        TaskItem(long gid, int pageIndex, @NonNull String key, @NonNull P payload) {
            this.gid = gid;
            this.pageIndex = pageIndex;
            this.key = key;
            this.payload = payload;
        }
    }

    public static final class BatchEntry {
        public final long gid;
        public final int pageIndex;
        @NonNull
        public final String key;
        @NonNull
        public final Outcome outcome;
        @NonNull
        public final OriginErrorCode errorCode;
        @Nullable
        public final String message;

        BatchEntry(
                long gid,
                int pageIndex,
                @NonNull String key,
                @NonNull Outcome outcome,
                @NonNull OriginErrorCode errorCode,
                @Nullable String message) {
            this.gid = gid;
            this.pageIndex = pageIndex;
            this.key = key;
            this.outcome = outcome;
            this.errorCode = errorCode;
            this.message = message;
        }
    }

    public static final class FailureResolution<P> {
        public final boolean abortedRemaining;
        @NonNull
        public final List<TaskItem<P>> abortedWaitingTasks;

        FailureResolution(boolean abortedRemaining, @NonNull List<TaskItem<P>> abortedWaitingTasks) {
            this.abortedRemaining = abortedRemaining;
            this.abortedWaitingTasks = abortedWaitingTasks;
        }
    }

    public static final class Snapshot<P> {
        @Nullable
        public final TaskItem<P> runningTask;
        public final int waitingCount;
        public final int completedCount;
        public final int succeededCount;
        public final int failedCount;
        public final int retryableFailedCount;
        public final int totalInBatch;
        @NonNull
        public final List<BatchEntry> batchEntries;

        Snapshot(
                @Nullable TaskItem<P> runningTask,
                int waitingCount,
                int completedCount,
                int succeededCount,
                int failedCount,
                int retryableFailedCount,
                @NonNull List<BatchEntry> batchEntries) {
            this.runningTask = runningTask;
            this.waitingCount = waitingCount;
            this.completedCount = completedCount;
            this.succeededCount = succeededCount;
            this.failedCount = failedCount;
            this.retryableFailedCount = retryableFailedCount;
            this.totalInBatch = completedCount + (runningTask != null ? 1 : 0) + waitingCount;
            this.batchEntries = batchEntries;
        }
    }

    private final Deque<TaskItem<P>> waitingTasks = new ArrayDeque<>();
    private final Set<String> waitingKeys = new HashSet<>();
    private final Map<String, TaskItem<P>> failedTasks = new LinkedHashMap<>();
    private final Map<String, BatchEntry> batchEntries = new LinkedHashMap<>();
    @Nullable
    private TaskItem<P> runningTask;

    @NonNull
    public static String makeKey(long gid, int pageIndex) {
        return gid + ":" + pageIndex;
    }

    @NonNull
    public EnqueueStatus enqueue(long gid, int pageIndex, @NonNull P payload) {
        String key = makeKey(gid, pageIndex);
        if ((runningTask != null && runningTask.key.equals(key)) || waitingKeys.contains(key)) {
            return EnqueueStatus.ALREADY_QUEUED;
        }
        if (runningTask == null && waitingTasks.isEmpty()) {
            batchEntries.clear();
        }
        boolean replacedFailed = failedTasks.remove(key) != null;
        TaskItem<P> item = new TaskItem<>(gid, pageIndex, key, payload);
        waitingTasks.addLast(item);
        waitingKeys.add(key);
        return replacedFailed ? EnqueueStatus.REQUEUED_FAILED : EnqueueStatus.ENQUEUED;
    }

    @Nullable
    public TaskItem<P> pollNext() {
        if (runningTask != null) {
            throw new IllegalStateException("Cannot poll next task while another task is running");
        }
        TaskItem<P> next = waitingTasks.pollFirst();
        if (next != null) {
            waitingKeys.remove(next.key);
            runningTask = next;
        }
        return next;
    }

    public void finishCurrentSuccess(@Nullable String savedInfo) {
        if (runningTask == null) {
            return;
        }
        TaskItem<P> done = runningTask;
        runningTask = null;
        failedTasks.remove(done.key);
        batchEntries.put(done.key, new BatchEntry(
                done.gid, done.pageIndex, done.key,
                Outcome.SUCCEEDED, OriginErrorCode.NONE, savedInfo));
    }

    @NonNull
    public FailureResolution<P> finishCurrentFailure(
            @NonNull OriginErrorCode errorCode,
            @Nullable String errorMessage,
            @Nullable String abortedWaitingMessage) {
        if (runningTask == null) {
            return new FailureResolution<>(false, Collections.emptyList());
        }
        TaskItem<P> failed = runningTask;
        runningTask = null;

        failedTasks.put(failed.key, failed);
        batchEntries.put(failed.key, new BatchEntry(
                failed.gid, failed.pageIndex, failed.key,
                Outcome.FAILED, errorCode, errorMessage));

        if (!errorCode.shouldAbortRemainingQueue() || waitingTasks.isEmpty()) {
            return new FailureResolution<>(false, Collections.emptyList());
        }

        List<TaskItem<P>> aborted = new ArrayList<>(waitingTasks.size());
        String waitingMsg = abortedWaitingMessage != null ? abortedWaitingMessage : errorMessage;
        while (!waitingTasks.isEmpty()) {
            TaskItem<P> waiting = waitingTasks.pollFirst();
            waitingKeys.remove(waiting.key);
            failedTasks.put(waiting.key, waiting);
            batchEntries.put(waiting.key, new BatchEntry(
                    waiting.gid, waiting.pageIndex, waiting.key,
                    Outcome.FAILED, errorCode, waitingMsg));
            aborted.add(waiting);
        }
        return new FailureResolution<>(true, Collections.unmodifiableList(aborted));
    }

    public int retryFailed() {
        if (failedTasks.isEmpty()) {
            return 0;
        }
        if (runningTask == null && waitingTasks.isEmpty()) {
            batchEntries.clear();
        }
        int requeued = 0;
        Iterator<Map.Entry<String, TaskItem<P>>> it = failedTasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, TaskItem<P>> entry = it.next();
            TaskItem<P> item = entry.getValue();
            if ((runningTask != null && runningTask.key.equals(item.key)) || waitingKeys.contains(item.key)) {
                continue;
            }
            it.remove();
            waitingTasks.addLast(item);
            waitingKeys.add(item.key);
            requeued++;
        }
        return requeued;
    }

    @NonNull
    public Snapshot<P> snapshot() {
        int succeeded = 0;
        int failed = 0;
        List<BatchEntry> entries = new ArrayList<>(batchEntries.values());
        for (BatchEntry entry : entries) {
            if (entry.outcome == Outcome.SUCCEEDED) {
                succeeded++;
            } else {
                failed++;
            }
        }
        return new Snapshot<>(
                runningTask,
                waitingTasks.size(),
                entries.size(),
                succeeded,
                failed,
                failedTasks.size(),
                Collections.unmodifiableList(entries)
        );
    }
}
