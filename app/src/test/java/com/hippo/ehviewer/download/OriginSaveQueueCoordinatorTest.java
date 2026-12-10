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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.EnqueueStatus;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.FailureResolution;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.Outcome;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.Snapshot;
import com.hippo.ehviewer.download.OriginSaveQueueCoordinator.TaskItem;
import com.hippo.ehviewer.spider.OriginImageHelper.OriginErrorCode;

import org.junit.Test;

public class OriginSaveQueueCoordinatorTest {

    @Test
    public void fifoOrderAndDeduplicationWorkCorrectly() {
        OriginSaveQueueCoordinator<String> coordinator = new OriginSaveQueueCoordinator<>();

        assertEquals(EnqueueStatus.ENQUEUED, coordinator.enqueue(100L, 0, "p0"));
        assertEquals(EnqueueStatus.ENQUEUED, coordinator.enqueue(100L, 1, "p1"));
        assertEquals(EnqueueStatus.ENQUEUED, coordinator.enqueue(200L, 0, "g2p0"));
        // 相同 (gid, pageIndex) 处于等待中应去重
        assertEquals(EnqueueStatus.ALREADY_QUEUED, coordinator.enqueue(100L, 1, "p1-dup"));

        TaskItem<String> first = coordinator.pollNext();
        assertNotNull(first);
        assertEquals("p0", first.payload);
        // 正在运行的任务再次入队同样应去重
        assertEquals(EnqueueStatus.ALREADY_QUEUED, coordinator.enqueue(100L, 0, "p0-dup"));

        coordinator.finishCurrentSuccess("/img/p0.jpg");

        TaskItem<String> second = coordinator.pollNext();
        assertNotNull(second);
        assertEquals("p1", second.payload);
        coordinator.finishCurrentSuccess("/img/p1.jpg");

        TaskItem<String> third = coordinator.pollNext();
        assertNotNull(third);
        assertEquals("g2p0", third.payload);
        coordinator.finishCurrentSuccess("/img/g2p0.jpg");

        assertNull(coordinator.pollNext());

        Snapshot<String> snap = coordinator.snapshot();
        assertEquals(3, snap.succeededCount);
        assertEquals(0, snap.failedCount);
        assertEquals(0, snap.retryableFailedCount);
        assertEquals(3, snap.batchEntries.size());
    }

    @Test
    public void nonQuotaFailureContinuesRemainingTasksAndSupportsRetry() {
        OriginSaveQueueCoordinator<String> coordinator = new OriginSaveQueueCoordinator<>();
        coordinator.enqueue(100L, 0, "p0");
        coordinator.enqueue(100L, 1, "p1");
        coordinator.enqueue(100L, 2, "p2");

        TaskItem<String> t0 = coordinator.pollNext();
        assertNotNull(t0);
        FailureResolution<String> res0 = coordinator.finishCurrentFailure(
                OriginErrorCode.NETWORK_TIMEOUT, "Socket timeout", "paused");
        assertFalse(res0.abortedRemaining);
        assertTrue(res0.abortedWaitingTasks.isEmpty());

        // 队列继续执行后续页面
        TaskItem<String> t1 = coordinator.pollNext();
        assertNotNull(t1);
        assertEquals("p1", t1.payload);
        coordinator.finishCurrentSuccess("/img/p1.jpg");

        TaskItem<String> t2 = coordinator.pollNext();
        assertNotNull(t2);
        assertEquals("p2", t2.payload);
        coordinator.finishCurrentSuccess("/img/p2.jpg");

        Snapshot<String> snap = coordinator.snapshot();
        assertEquals(2, snap.succeededCount);
        assertEquals(1, snap.failedCount);
        assertEquals(1, snap.retryableFailedCount);

        // 重试失败项只重入第 0 页并清空失败池
        int retried = coordinator.retryFailed();
        assertEquals(1, retried);
        assertEquals(0, coordinator.snapshot().retryableFailedCount);

        TaskItem<String> retryTask = coordinator.pollNext();
        assertNotNull(retryTask);
        assertEquals(100L, retryTask.gid);
        assertEquals(0, retryTask.pageIndex);
        coordinator.finishCurrentSuccess("/img/p0.jpg");

        assertEquals(1, coordinator.snapshot().succeededCount);
        assertEquals(0, coordinator.snapshot().failedCount);
    }

    @Test
    public void quotaAndAuthFailuresAbortRemainingQueueAndRequeueOnRetry() {
        OriginErrorCode[] abortCodes = {
                OriginErrorCode.NOT_LOGGED_IN,
                OriginErrorCode.GP_INSUFFICIENT,
                OriginErrorCode.QUOTA_509
        };

        for (OriginErrorCode code : abortCodes) {
            OriginSaveQueueCoordinator<String> coordinator = new OriginSaveQueueCoordinator<>();
            coordinator.enqueue(100L, 0, "p0");
            coordinator.enqueue(100L, 1, "p1");
            coordinator.enqueue(100L, 2, "p2");

            TaskItem<String> t0 = coordinator.pollNext();
            assertNotNull(t0);
            coordinator.finishCurrentSuccess("/img/p0.jpg");

            TaskItem<String> t1 = coordinator.pollNext();
            assertNotNull(t1);
            FailureResolution<String> resolution = coordinator.finishCurrentFailure(
                    code, "primary fail", "paused waiting");
            assertTrue(resolution.abortedRemaining);
            assertEquals(1, resolution.abortedWaitingTasks.size());
            assertEquals(2, resolution.abortedWaitingTasks.get(0).pageIndex);
            assertNull(coordinator.pollNext());

            Snapshot<String> snap = coordinator.snapshot();
            assertEquals(1, snap.succeededCount);
            assertEquals(2, snap.failedCount);
            assertEquals(2, snap.retryableFailedCount);
            assertEquals(Outcome.SUCCEEDED, snap.batchEntries.get(0).outcome);
            assertEquals(Outcome.FAILED, snap.batchEntries.get(1).outcome);
            assertEquals("primary fail", snap.batchEntries.get(1).message);
            assertEquals(Outcome.FAILED, snap.batchEntries.get(2).outcome);
            assertEquals("paused waiting", snap.batchEntries.get(2).message);

            int requeued = coordinator.retryFailed();
            assertEquals(2, requeued);
            assertEquals(2, coordinator.snapshot().waitingCount);

            TaskItem<String> r1 = coordinator.pollNext();
            assertNotNull(r1);
            assertEquals(1, r1.pageIndex);
            coordinator.finishCurrentSuccess("/img/p1.jpg");

            TaskItem<String> r2 = coordinator.pollNext();
            assertNotNull(r2);
            assertEquals(2, r2.pageIndex);
            coordinator.finishCurrentSuccess("/img/p2.jpg");

            assertEquals(0, coordinator.snapshot().retryableFailedCount);
        }
    }

    @Test
    public void manualRequeueReplacesFailedRecord() {
        OriginSaveQueueCoordinator<String> coordinator = new OriginSaveQueueCoordinator<>();
        coordinator.enqueue(100L, 5, "old-payload");

        assertNotNull(coordinator.pollNext());
        coordinator.finishCurrentFailure(OriginErrorCode.WRITE_FAILED, "disk full", null);
        assertEquals(1, coordinator.snapshot().retryableFailedCount);

        assertEquals(EnqueueStatus.REQUEUED_FAILED, coordinator.enqueue(100L, 5, "new-payload"));
        assertEquals(0, coordinator.snapshot().retryableFailedCount);

        TaskItem<String> next = coordinator.pollNext();
        assertNotNull(next);
        assertEquals("new-payload", next.payload);
    }
}
