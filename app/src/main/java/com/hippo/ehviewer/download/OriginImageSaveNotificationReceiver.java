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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 接收原图保存结果通知上的「重试失败项」动作广播，避免在后台拉起 Service。
 */
public class OriginImageSaveNotificationReceiver extends BroadcastReceiver {

    public static final String ACTION_RETRY_FAILED =
            "com.hippo.ehviewer.action.RETRY_FAILED_ORIGIN_SAVES";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (ACTION_RETRY_FAILED.equals(intent.getAction())) {
            OriginImageSaveQueue queue = OriginImageSaveQueue.getInstance(context);
            if (queue.retryFailed() == 0) {
                queue.cancelNotification();
            }
        }
    }
}
