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

package com.hippo.ehviewer;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.util.Log;

import com.hippo.conaco.ValueHelper;
import com.hippo.lib.image.Image;
//import com.hippo.lib.image.ImageBitmap;
import com.hippo.streampipe.InputStreamPipe;

import java.io.FileInputStream;
import java.io.IOException;

public class ImageBitmapHelper implements ValueHelper<Image> {
    private static final String TAG = "ImageBitmapHelper";

    // 一张约 4000×292 的雪碧图解码后大约 5MB。放进内存缓存后，同一页的格子共用一次解码。
    // 阅读页原图更大，仍然不进这块缓存。
    private static final int MAX_CACHE_BYTE_COUNT = 8 * 1024 * 1024;

    @Nullable
    @Override
    public Image decode(@NonNull InputStreamPipe isPipe) {
        return decode(isPipe,true);
    }

    @Nullable
    public Image decode(@NonNull InputStreamPipe isPipe,boolean hardware) {
        try {
            isPipe.obtain();
            FileInputStream is = (FileInputStream) isPipe.open();
            Image image = Image.decode(is,hardware);
            if (image == null) {
                Log.w(TAG, "Image decode failed, result is null. hardware=" + hardware);
            }
            return image;
//            return ImageBitmap.decode(is,hardware);
        } catch (OutOfMemoryError e) {
            Analytics.recordException(e);
            return null;
        } catch (ClassCastException e) {
            Analytics.recordException(e);
            Log.w(TAG, "InputStream is not FileInputStream. hardware=" + hardware, e);
            return null;
        } catch (IOException e) {
            Log.w(TAG, "Open image stream failed. hardware=" + hardware, e);
            return null;
        } finally {
            isPipe.close();
            isPipe.release();
        }
    }

    @Override
    public int sizeOf(@NonNull String key, @NonNull Image value) {
        return value.getWidth() * value.getHeight() * 4 /* value.getByteCount() TODO Update Image */;
    }

//    @Override
//    public void onAddToMemoryCache(@NonNull String key, @NonNull Image value) {
//        value.obtain();
//    }

    @Override
    public void onAddToMemoryCache(@NonNull Image oldValue) {
        oldValue.obtain();
    }

    @Override
    public void onRemoveFromMemoryCache(@NonNull String key, @NonNull Image oldValue) {
        oldValue.release();
    }

    @Override
    public boolean useMemoryCache(@NonNull String key, Image value) {
        if (value != null) {
            return value.getWidth() * value.getHeight() * 4 <= MAX_CACHE_BYTE_COUNT;
        } else {
            return true;
        }
    }
}
