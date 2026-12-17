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

import android.content.Context;
import android.graphics.BitmapFactory;
import android.os.Looper;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.hippo.beerbelly.SimpleDiskCache;
import com.hippo.ehviewer.EhDB;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.EhCacheKeyFactory;
import com.hippo.ehviewer.client.EhUtils;
import com.hippo.ehviewer.client.data.GalleryInfo;
import com.hippo.ehviewer.gallery.GalleryProvider2;
import com.hippo.io.UniFileInputStreamPipe;
import com.hippo.io.UniFileOutputStreamPipe;
import com.hippo.streampipe.InputStreamPipe;
import com.hippo.streampipe.OutputStreamPipe;
import com.hippo.unifile.FilenameFilter;
import com.hippo.unifile.UniFile;
import com.hippo.lib.yorozuya.FileUtils;
import com.hippo.lib.yorozuya.IOUtils;
import com.hippo.lib.yorozuya.MathUtils;
import com.hippo.lib.yorozuya.Utilities;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

public final class SpiderDen {

    @NonNull
    private final GalleryInfo mGalleryInfo;
    private final Object mDownloadDirLock = new Object();
    @Nullable
    private UniFile mDownloadDir;
    private volatile int mMode = SpiderQueen.MODE_READ;


    private long mGid;

    @Nullable
    private static SimpleDiskCache sCache;

    public static void initialize(Context context) {
        sCache = new SimpleDiskCache(new File(context.getCacheDir(), "image"),
                MathUtils.clamp(Settings.getReadCacheSize(), 40, 640) * 1024 * 1024);
    }

    public static class StartWithFilenameFilter implements FilenameFilter {

        private final String mPrefix;

        public StartWithFilenameFilter(String prefix) {
            mPrefix = prefix;
        }

        @Override
        public boolean accept(UniFile dir, String filename) {
            return filename.startsWith(mPrefix);
        }
    }

    /**
     * 回读已保存的下载目录名。清洗结果与原名相同时直接沿用。
     * 主线程不访问存储，避免删除下载时在界面线程探测 SAF。
     * 后台仅在旧目录不存在时改用清洗后的名字；旧目录还在则保持原名，避免已完成的下载被指到新文件夹。
     * 清洗结果为空时退回 gid。
     */
    private static String reuseOrReplaceDownloadDirname(
            GalleryInfo galleryInfo, UniFile parentDir, String dirname) {
        String sanitized = FileUtils.sanitizeFilename(dirname);
        if (sanitized.isEmpty()) {
            sanitized = Long.toString(galleryInfo.gid);
        }
        if (sanitized.equals(dirname)) {
            return dirname;
        }
        if (Looper.getMainLooper().getThread() == Thread.currentThread()) {
            return dirname;
        }
        try {
            UniFile existing = parentDir.findFile(dirname);
            if (existing != null && existing.isDirectory()) {
                return dirname;
            }
        } catch (Exception e) {
            android.util.Log.w("SpiderDen", "Failed to check existing download directory", e);
            return dirname;
        }
        EhDB.putDownloadDirname(galleryInfo.gid, sanitized);
        return sanitized;
    }

    @Nullable
    private static String findDownloadDirname(GalleryInfo galleryInfo, UniFile parentDir) {
        String dirname = EhDB.getDownloadDirname(galleryInfo.gid);
        if (null != dirname) {
            return reuseOrReplaceDownloadDirname(galleryInfo, parentDir, dirname);
        }

        // Directory listing is slow on SAF and must not run on the main thread.
        if (Looper.getMainLooper().getThread() == Thread.currentThread()) {
            return null;
        }

        try {
            UniFile[] files = parentDir.listFiles(new StartWithFilenameFilter(galleryInfo.gid + "-"));
            if (null != files) {
                // Get max-length-name dir
                int maxLength = -1;
                for (UniFile file : files) {
                    if (file.isDirectory()) {
                        String name = file.getName();
                        int length = name.length();
                        if (length > maxLength) {
                            maxLength = length;
                            dirname = name;
                        }
                    }
                }
                if (null != dirname) {
                    EhDB.putDownloadDirname(galleryInfo.gid, dirname);
                }
            }
        } catch (Exception e) {
            // Failed to list files, maybe storage is unavailable or permission lost
            android.util.Log.w("SpiderDen", "Failed to list files in download directory", e);
        }
        return dirname;
    }

    /**
     * Returns the gallery download folder if it already exists or is known in DB.
     * Never creates a new folder. Safe to call from the UI thread when deleting downloads.
     */
    @Nullable
    public static UniFile getExistingGalleryDownloadDir(GalleryInfo galleryInfo) {
        UniFile dir = Settings.getDownloadLocation();
        if (dir == null) {
            return null;
        }
        String dirname = findDownloadDirname(galleryInfo, dir);
        return dirname != null ? dir.subFile(dirname) : null;
    }

    public static UniFile getGalleryDownloadDir(GalleryInfo galleryInfo) {
        UniFile dir = Settings.getDownloadLocation();
        if (dir != null) {
            String dirname = findDownloadDirname(galleryInfo, dir);

            // Create it
            if (null == dirname) {
                dirname = FileUtils.sanitizeFilename(galleryInfo.gid + "-" + EhUtils.getSuitableTitle(galleryInfo));
                EhDB.putDownloadDirname(galleryInfo.gid, dirname);
            }

            return dir.subFile(dirname);
        } else {
            return null;
        }
    }

    public SpiderDen(GalleryInfo galleryInfo) {
        mGalleryInfo = galleryInfo;
        mGid = galleryInfo.gid;
    }

    /**
     * Resolves {@link #mDownloadDir}. Must be called with {@link #mDownloadDirLock} held.
     * On the main thread, skips SAF directory listing when the DB has no folder name yet
     * (that listing runs on a worker via {@link #prepareDownloadStorage()}).
     */
    @Nullable
    private UniFile resolveDownloadDirLocked() {
        if (mDownloadDir != null) {
            return mDownloadDir;
        }
        if (Looper.getMainLooper().getThread() == Thread.currentThread()
                && EhDB.getDownloadDirname(mGalleryInfo.gid) == null) {
            return null;
        }
        mDownloadDir = getGalleryDownloadDir(mGalleryInfo);
//        if (mDownloadDir!=null){
//            mDownloadDir.ensureDir();
//        }
        return mDownloadDir;
    }

    /**
     * Ensures the gallery download folder exists. Call from downloader worker threads only.
     */
    public boolean prepareDownloadStorage() {
        if (mMode != SpiderQueen.MODE_DOWNLOAD) {
            return true;
        }
        synchronized (mDownloadDirLock) {
            if (mDownloadDir == null) {
                mDownloadDir = getGalleryDownloadDir(mGalleryInfo);
            }
            return mDownloadDir != null && mDownloadDir.ensureDir();
        }
    }

    public void setMGid(long mGid) {
        this.mGid = mGid;
    }

    public void setMode(@SpiderQueen.Mode int mode) {
        mMode = mode;
    }

    /**
     * 返回当前 SpiderDen 的工作模式，供调用方在异步检查前后判断模式是否被切换。
     */
    public int getMode() {
        return mMode;
    }

    public boolean isDownloadMode() {
        return mMode == SpiderQueen.MODE_DOWNLOAD;
    }

    private boolean shouldSyncDownloadWhileReading() {
        return mMode == SpiderQueen.MODE_READ && Settings.getSyncDownloadWhileReading();
    }

    public boolean shouldWriteToDownloadDir() {
        return isDownloadMode() || shouldSyncDownloadWhileReading();
    }

    private boolean ensureDownloadDirExists() {
        synchronized (mDownloadDirLock) {
            if (mDownloadDir == null) {
                mDownloadDir = getGalleryDownloadDir(mGalleryInfo);
            }
            return mDownloadDir != null && mDownloadDir.ensureDir();
        }
    }

    public boolean isReady() {
        switch (mMode) {
            case SpiderQueen.MODE_READ:
                return sCache != null;
            case SpiderQueen.MODE_DOWNLOAD:
                synchronized (mDownloadDirLock) {
                    return mDownloadDir != null && mDownloadDir.isDirectory();
                }
            default:
                return false;
        }
    }

    @Nullable
    public UniFile getDownloadDir() {
        UniFile dir;
        synchronized (mDownloadDirLock) {
            dir = resolveDownloadDirLocked();
        }
        return dir != null && dir.isDirectory() ? dir : null;
    }

    @Nullable
    public UniFile getDownloadDirName() {
        synchronized (mDownloadDirLock) {
            return resolveDownloadDirLocked();
        }
    }

    private boolean containInCache(int index) {
        if (sCache == null) {
            return false;
        }

        String key = EhCacheKeyFactory.getImageKey(mGid, index);
        return sCache.contain(key);
    }

    /**
     * @param extension with dot
     */
    public static String generateImageFilename(int index, String extension) {
        return String.format(Locale.US, "%08d%s", index + 1, extension);
    }

    @Nullable
    public static UniFile findImageFile(UniFile dir, int index) {
        for (String extension : GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS) {
            String filename = generateImageFilename(index, extension);
            UniFile file = dir.findFile(filename);
            if (file != null) {
                return file;
            }
        }
        return null;
    }

    private boolean containInDownloadDir(int index) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return false;
        }

        // Find image file in download dir
        return findImageFile(dir, index) != null;
    }

    /**
     * @param extension with dot
     */
    private String fixExtension(String extension) {
        if (Utilities.contain(GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS, extension)) {
            return extension;
        } else {
            return GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[0];
        }
    }

    /**
     * Normalize the download file extension the same way for opening the
     * output pipe, reading back the temporary file and committing.
     */
    @NonNull
    private String normalizeDownloadExtension(@Nullable String extension) {
        if (extension == null || !extension.contains(".")) {
            return fixExtension('.' + extension);
        } else {
            return fixExtension(extension);
        }
    }

    private boolean copyFromCacheToDownloadDir(int index) {
        if (sCache == null) {
            return false;
        }
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return false;
        }
        // Find image file in cache
        String key = EhCacheKeyFactory.getImageKey(mGid, index);
        InputStreamPipe pipe = sCache.getInputStreamPipe(key);
        if (pipe == null) {
            return false;
        }

        OutputStream os = null;
        try {
            // Get extension
            String extension;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            pipe.obtain();
            BitmapFactory.decodeStream(pipe.open(), null, options);
            pipe.close();
            extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(options.outMimeType);
            if (extension != null) {
                extension = '.' + extension;
            } else {
                return false;
            }
            // Fix extension
            extension = fixExtension(extension);
            // Copy from cache to download dir through a temporary file: the
            // final name is only published after the copy succeeded, so an
            // interrupted copy can never leave a truncated file behind.
            String finalFilename = generateImageFilename(index, extension);
            removeDownloadDirTempFiles(dir, index);
            UniFile tempFile = dir.createFile(DownloadVerifier.tempFilename(finalFilename));
            if (tempFile == null) {
                return false;
            }
            boolean success = false;
            try {
                os = tempFile.openOutputStream();
                IOUtils.copy(pipe.open(), os);
                IOUtils.closeQuietly(os);
                os = null;
                success = publishDownloadFile(dir, index, finalFilename, tempFile);
            } finally {
                if (!success) {
                    removeDownloadDirTempFiles(dir, index);
                }
            }
            return success;
        } catch (IOException e) {
            return false;
        } finally {
            IOUtils.closeQuietly(os);
            pipe.close();
            pipe.release();
        }
    }

    public boolean contain(int index) {
        if (mMode == SpiderQueen.MODE_READ) {
            return containInCache(index) || containInDownloadDir(index);
        } else if (mMode == SpiderQueen.MODE_DOWNLOAD) {
            return containInDownloadDir(index) || copyFromCacheToDownloadDir(index);
        } else {
            return false;
        }
    }

    /**
     * 只检查本地是否已有这一页的图片，不做任何拷贝或删除。
     * 阅读时用来在下载线程之外尽快把已下载的页标记为完成，
     * 因此不能像 {@link #contain(int)} 那样在下载模式下触发缓存回拷。
     *
     * @param mode 调用方读到的当前模式，用于判断缓存是否需要计入
     */
    public boolean containsExistingImage(int index, @SpiderQueen.Mode int mode) {
        return (mode == SpiderQueen.MODE_READ && containInCache(index)) || containInDownloadDir(index);
    }

    private boolean removeFromCache(int index) {
        if (sCache == null) {
            return false;
        }

        String key = EhCacheKeyFactory.getImageKey(mGid, index);
        return sCache.remove(key);
    }

    private boolean removeFromDownloadDir(int index) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return false;
        }

        boolean result = false;
        for (int i = 0, n = GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS.length; i < n; i++) {
            String filename = generateImageFilename(index, GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[i]);
            UniFile file = dir.subFile(filename);
            if (file != null) {
                result |= file.delete();
            }
            // Remove the temporary file of an interrupted download too.
            UniFile tempFile = dir.subFile(DownloadVerifier.tempFilename(filename));
            if (tempFile != null) {
                result |= tempFile.delete();
            }
        }
        return result;
    }

    /**
     * Delete every temporary download file of {@code index} (all extension
     * variants), e.g. leftovers of an interrupted download.
     */
    private static void removeDownloadDirTempFiles(UniFile dir, int index) {
        for (int i = 0, n = GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS.length; i < n; i++) {
            String tempFilename = DownloadVerifier.tempFilename(
                    generateImageFilename(index, GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[i]));
            UniFile file = dir.subFile(tempFilename);
            if (file != null) {
                file.delete();
            }
        }
    }

    public boolean remove(int index) {
        boolean result = removeFromCache(index);
        result |= removeFromDownloadDir(index);
        return result;
    }

    @Nullable
    private OutputStreamPipe openCacheOutputStreamPipe(int index) {
        if (sCache == null) {
            return null;
        }

        String key = EhCacheKeyFactory.getImageKey(mGid, index);
        return sCache.getOutputStreamPipe(key);
    }

    /**
     * @param extension without dot
     */
    @Nullable
    private OutputStreamPipe openDownloadOutputStreamPipe(int index, @Nullable String extension) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return null;
        }
        extension = normalizeDownloadExtension(extension);

        // Download into a temporary file first: it is renamed onto its final
        // name by commitDownloadFile() after every check passed, so an
        // interrupted download can never be picked up as a finished image.
        removeDownloadDirTempFiles(dir, index);
        String tempFilename = DownloadVerifier.tempFilename(generateImageFilename(index, extension));
        UniFile file = dir.findFile(tempFilename);
        if (file == null) {
            file = dir.createFile(tempFilename);
        }
        if (file != null) {
            return new UniFileOutputStreamPipe(file);
        } else {
            return null;
        }
    }

    /**
     * Publish the verified temporary download file under its final name.
     *
     * @return false when there is no temporary file (or the download dir is
     * not available); the caller must then retry instead of marking the page
     * as finished.
     */
    public boolean commitDownloadFile(int index, @Nullable String extension) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return false;
        }

        String finalFilename = generateImageFilename(index, normalizeDownloadExtension(extension));
        UniFile tempFile = dir.findFile(DownloadVerifier.tempFilename(finalFilename));
        if (tempFile == null) {
            return false;
        }

        return publishDownloadFile(dir, index, finalFilename, tempFile);
    }

    /**
     * Publish a fully written temporary file under its final name: keeps at
     * most one final file per index, renames when the provider supports it
     * and falls back to a copy when it does not.
     */
    private static boolean publishDownloadFile(UniFile dir, int index, String finalFilename, UniFile tempFile) {
        // Only one final file may exist per index: drop leftovers of older
        // (possibly truncated) downloads before publishing the new one.
        for (int i = 0, n = GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS.length; i < n; i++) {
            UniFile file = dir.subFile(generateImageFilename(index, GalleryProvider2.SUPPORT_IMAGE_EXTENSIONS[i]));
            if (file != null) {
                file.delete();
            }
        }

        if (tempFile.renameTo(finalFilename)) {
            return true;
        }

        // Some providers cannot rename; fall back to copying the completed
        // temporary file and drop it afterwards.
        UniFile finalFile = dir.createFile(finalFilename);
        if (finalFile == null) {
            return false;
        }
        InputStream is = null;
        OutputStream os = null;
        try {
            is = tempFile.openInputStream();
            os = finalFile.openOutputStream();
            IOUtils.copy(is, os);
            os.flush();
        } catch (IOException e) {
            android.util.Log.w("SpiderDen", "Failed to publish the downloaded file " + finalFilename, e);
            finalFile.delete();
            return false;
        } finally {
            IOUtils.closeQuietly(is);
            IOUtils.closeQuietly(os);
        }
        tempFile.delete();
        return true;
    }

    @Nullable
    public OutputStreamPipe openOutputStreamPipe(int index, @Nullable String extension) {
        if (mMode == SpiderQueen.MODE_READ) {
            if (shouldSyncDownloadWhileReading() && ensureDownloadDirExists()) {
                OutputStreamPipe pipe = openDownloadOutputStreamPipe(index, extension);
                if (pipe != null) {
                    return pipe;
                }
            }
            return openCacheOutputStreamPipe(index);
        } else if (mMode == SpiderQueen.MODE_DOWNLOAD) {
            return openDownloadOutputStreamPipe(index, extension);
        } else {
            return null;
        }
    }


    @Nullable
    private InputStreamPipe openCacheInputStreamPipe(int index) {
        if (sCache == null) {
            return null;
        }

        String key = EhCacheKeyFactory.getImageKey(mGid, index);
        return sCache.getInputStreamPipe(key);
    }

    @Nullable
    public InputStreamPipe openDownloadInputStreamPipe(int index) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return null;
        }

        for (int i = 0; i < 2; i++) {
            UniFile file = findImageFile(dir, index);
            if (file != null) {
                return new UniFileInputStreamPipe(file);
            } else if (!copyFromCacheToDownloadDir(index)) {
                return null;
            }
        }

        return null;
    }

    @Nullable
    private InputStreamPipe openDownloadInputStreamPipeReadOnly(int index) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return null;
        }
        UniFile file = findImageFile(dir, index);
        return file != null ? new UniFileInputStreamPipe(file) : null;
    }

    /**
     * Input pipe of the temporary download file written by the current
     * download attempt, used to verify freshly downloaded bytes before
     * commit. Returns null when there is no temporary file.
     */
    @Nullable
    public InputStreamPipe openDownloadTempInputStreamPipe(int index, @Nullable String extension) {
        UniFile dir = getDownloadDir();
        if (dir == null) {
            return null;
        }

        String tempFilename = DownloadVerifier.tempFilename(
                generateImageFilename(index, normalizeDownloadExtension(extension)));
        UniFile file = dir.findFile(tempFilename);
        return file != null ? new UniFileInputStreamPipe(file) : null;
    }

    @Nullable
    public InputStreamPipe openInputStreamPipe(int index) {
        if (mMode == SpiderQueen.MODE_READ) {
            if (shouldSyncDownloadWhileReading()) {
                InputStreamPipe pipe = openDownloadInputStreamPipe(index);
                if (pipe == null) {
                    pipe = openCacheInputStreamPipe(index);
                }
                return pipe;
            }
            InputStreamPipe pipe = openCacheInputStreamPipe(index);
            if (pipe == null) {
                // Read mode must not trigger cache-to-download copy.
                pipe = openDownloadInputStreamPipeReadOnly(index);
            }
            return pipe;
        } else if (mMode == SpiderQueen.MODE_DOWNLOAD) {
            return openDownloadInputStreamPipe(index);
        } else {
            return null;
        }
    }
}
