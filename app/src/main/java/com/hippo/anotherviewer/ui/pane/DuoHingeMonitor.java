/*
 * Copyright 2026 Pegion Fish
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

package com.hippo.anotherviewer.ui.pane;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Surface Duo 铰链角度监听。部分非原厂系统（GSI/AOSP）不会向应用暴露
 * {@code FoldingFeature}，但 Duo 的 Hinge Angle 传感器始终存在，因此用角度
 * 兜底判断"当前是双屏还是折到背面的单屏"。
 *
 * <p>Microsoft 的角度语义：0° 合上、90° 笔记本、180° 平放、360° 折到背面
 * 只用一块屏。角度大于等于 {@link #FOLDED_BACK_ANGLE} 视为单屏；低于
 * {@code 阈值 - HYSTERESIS} 才回到双屏，避免在阈值附近来回抖动。
 *
 * <p>只在 {@link DuoSupport#isDuoHardware()} 为真时使用；没有该传感器的
 * 设备 {@link #isAvailable()} 返回 false，调用方继续走 WindowLayoutInfo。
 */
public final class DuoHingeMonitor implements SensorEventListener {

    private static final String TAG = "DuoHingeMonitor";
    private static final String SENSOR_NAME = "Hinge Angle";
    /** 折到背面（只使用一块屏幕）的角度阈值。 */
    private static final float FOLDED_BACK_ANGLE = 340f;
    /** 回差：低于 340° - 10° 才回到双屏，避免 340° 附近抖动。 */
    private static final float HYSTERESIS = 10f;
    /** 小于该角度视为合上（屏幕通常已熄灭），按单屏处理。 */
    private static final float CLOSED_ANGLE = 10f;

    @Nullable
    private final SensorManager mSensorManager;
    @Nullable
    private final Sensor mSensor;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<>();
    private boolean mStarted;
    private boolean mHasReading;
    private boolean mDual;

    public interface Listener {
        /** 主线程回调；{@code dual} 为 true 表示当前应使用双屏布局。 */
        void onHingeChanged(boolean dual);
    }

    public DuoHingeMonitor(@Nullable Context context) {
        Context appContext = context != null ? context.getApplicationContext() : null;
        mSensorManager = appContext != null
                ? (SensorManager) appContext.getSystemService(Context.SENSOR_SERVICE)
                : null;
        mSensor = findHingeSensor(mSensorManager);
    }

    /**
     * 按名称查找铰链传感器。原厂 Duo 的 Android 10 上该传感器可能不是
     * {@code Sensor.TYPE_HINGE_ANGLE}（API 30 才加入常量），按名称查找可同时
     * 覆盖原厂与 GSI。优先非唤醒实例，避免监听本身点亮屏幕。
     */
    @Nullable
    private static Sensor findHingeSensor(@Nullable SensorManager sensorManager) {
        if (sensorManager == null) {
            return null;
        }
        Sensor wakeup = null;
        for (Sensor sensor : sensorManager.getSensorList(Sensor.TYPE_ALL)) {
            String name = sensor.getName();
            if (name == null || !name.contains(SENSOR_NAME)) {
                continue;
            }
            if (!sensor.isWakeUpSensor()) {
                return sensor;
            }
            if (wakeup == null) {
                wakeup = sensor;
            }
        }
        return wakeup;
    }

    /** 设备是否有可用的铰链角度传感器。 */
    public boolean isAvailable() {
        return mSensor != null && mSensorManager != null;
    }

    /** 当前是否应使用双屏布局；尚未收到读数时保守返回 false。 */
    public boolean isDual() {
        return mHasReading && mDual;
    }

    /** 是否已经收到过有效读数；没有读数时调用方应回退 WindowLayoutInfo。 */
    public boolean hasReading() {
        return mHasReading;
    }

    public void addListener(@Nullable Listener listener) {
        if (listener != null) {
            mListeners.addIfAbsent(listener);
        }
    }

    public void removeListener(@Nullable Listener listener) {
        if (listener != null) {
            mListeners.remove(listener);
        }
    }

    public void start() {
        if (mStarted || mSensorManager == null || mSensor == null) {
            return;
        }
        mStarted = true;
        mSensorManager.registerListener(this, mSensor,
                SensorManager.SENSOR_DELAY_UI, mMainHandler);
        Log.i(TAG, "start listening: " + mSensor.getName());
    }

    public void stop() {
        if (!mStarted) {
            return;
        }
        mStarted = false;
        if (mSensorManager != null) {
            mSensorManager.unregisterListener(this, mSensor);
        }
        Log.i(TAG, "stop listening");
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor != mSensor || event.values.length == 0) {
            return;
        }
        float angle = event.values[0];
        if (Float.isNaN(angle)) {
            return;
        }
        boolean dual;
        if (angle < CLOSED_ANGLE || angle >= FOLDED_BACK_ANGLE) {
            dual = false;
        } else if (angle <= FOLDED_BACK_ANGLE - HYSTERESIS) {
            dual = true;
        } else {
            // 回差区：保持当前状态；首次读数落在回差区时按单屏保守处理。
            if (!mHasReading) {
                mHasReading = true;
                mDual = false;
                Log.i(TAG, "hinge angle=" + angle + " dual=false (hysteresis)");
                for (Listener listener : mListeners) {
                    listener.onHingeChanged(false);
                }
            }
            return;
        }
        if (mHasReading && mDual == dual) {
            return;
        }
        mHasReading = true;
        mDual = dual;
        Log.i(TAG, "hinge angle=" + angle + " dual=" + dual);
        for (Listener listener : mListeners) {
            listener.onHingeChanged(dual);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // 无需处理
    }
}
