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

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.hippo.ehviewer.client.EhConfig;
import com.hippo.ehviewer.client.exception.ParseException;
import com.hippo.util.ReadableTime;
import com.hippo.util.IoThreadPoolExecutor;
import com.hippo.lib.yorozuya.FileUtils;
import com.hippo.lib.yorozuya.IOUtils;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Calendar;

public class AppConfig {

    private static final String APP_DIRNAME = "EhViewer";

    private static final String DOWNLOAD = "download";
    private static final String TEMP = "temp";
    private static final String ARCHIVER = "archiver";
    private static final String IMAGE = "image";
    private static final String PARSE_ERROR = "parse_error";
    private static final String LOGCAT = "logcat";
    private static final String DATA = "data";
    private static final String CRASH = "crash";

    private static volatile boolean sDeletingOldParseErrorFiles = false;
    private static final Object sDeleteOldParseErrorFilesLock = new Object();

    @SuppressLint("StaticFieldLeak")
    private static Context sContext;

    public static void initialize(Context context) {
        sContext = context.getApplicationContext();
    }

    /**
     * 是否可以向共享存储根目录写入。Android 11 及以上看「所有文件访问」，
     * 更低版本看写入外部存储的运行时权限。
     */
    public static boolean canUsePublicStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        if (sContext == null) {
            return false;
        }
        return ContextCompat.checkSelfPermission(sContext, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 应用数据根目录。已有公共存储权限时仍使用共享存储下的 EhViewer，
     * 未授权时改用应用专属外部目录，不需要存储权限。
     */
    @Nullable
    public static File getExternalAppDir() {
        if (canUsePublicStorage()
                && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            File dir = new File(Environment.getExternalStorageDirectory(), APP_DIRNAME);
            if (FileUtils.ensureDirectory(dir)) {
                return dir;
            }
        }
        return getAppSpecificRoot();
    }

    /**
     * 未授予公共存储权限时的根目录，对应 Android/data/包名/files。
     */
    @Nullable
    public static File getAppSpecificRoot() {
        if (sContext == null) {
            return null;
        }
        File dir = sContext.getExternalFilesDir(null);
        return dir != null && FileUtils.ensureDirectory(dir) ? dir : null;
    }

    /**
     * 路径是否位于本应用专属存储内。这类 file 路径不依赖公共存储权限。
     */
    public static boolean isUnderAppSpecificStorage(@NonNull String path) {
        if (sContext == null) {
            return false;
        }
        String normalized = normalizePath(path);
        File[] dirs = ContextCompat.getExternalFilesDirs(sContext, null);
        if (dirs != null) {
            for (File dir : dirs) {
                if (dir != null && isPathUnder(normalized, normalizePath(dir.getPath()))) {
                    return true;
                }
            }
        }
        File internal = sContext.getFilesDir();
        return internal != null && isPathUnder(normalized, normalizePath(internal.getPath()));
    }

    /**
     * 种子保存目录。已授权时仍写到公共 Download/Ehviewer/Torrent，否则写到应用专属目录。
     */
    @Nullable
    public static File getTorrentDir() {
        if (canUsePublicStorage()
                && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            File dir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    EhConfig.TORRENT_PATH);
            if (FileUtils.ensureDirectory(dir)) {
                return dir;
            }
        }
        return getDirInExternalAppDir("Torrent");
    }

    private static boolean isPathUnder(String path, String root) {
        if (path.equals(root)) {
            return true;
        }
        String prefix = root.endsWith(File.separator) ? root : root + File.separator;
        return path.startsWith(prefix);
    }

    private static String normalizePath(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException e) {
            return new File(path).getAbsolutePath();
        }
    }

    /**
     * mkdirs and get
     */
    @Nullable
    public static File getDirInExternalAppDir(String filename) {
        File appFolder = getExternalAppDir();
        if (appFolder != null) {
            File dir = new File(appFolder, filename);
            return FileUtils.ensureDirectory(dir) ? dir : null;
        }
        return null;
    }

    @Nullable
    public static File getFileInExternalAppDir(String filename) {
        File appFolder = getExternalAppDir();
        if (appFolder != null) {
            File file = new File(appFolder, filename);
            return FileUtils.ensureFile(file) ? file : null;
        }
        return null;
    }

    @Nullable
    public static File getDefaultDownloadDir() {
        return getDirInExternalAppDir(DOWNLOAD);
    }

    @Nullable
    public static File getExternalTempDir() {
        return getDirInExternalAppDir(TEMP);
    }
    @Nullable
    public static File getExternalArchiverDir() {
        return getDirInExternalAppDir(ARCHIVER);
    }

    @Nullable
    public static File getExternalImageDir() {
        return getDirInExternalAppDir(IMAGE);
    }

    @Nullable
    public static File getExternalParseErrorDir() {
//        Calendar calendar = Calendar.getInstance();
//
//        int year = calendar.get(Calendar.YEAR);
//        int month = calendar.get(Calendar.MONTH) + 1; // 注意：月份从0开始
//        int day = calendar.get(Calendar.DAY_OF_MONTH);
//        String dirName = year + "-" + month + "-" + day+"+"+PARSE_ERROR;
        return getDirInExternalAppDir(PARSE_ERROR);
    }

    @Nullable
    public static File getExternalLogcatDir() {
        return getDirInExternalAppDir(LOGCAT);
    }

    @Nullable
    public static File getExternalDataDir() {
        return getDirInExternalAppDir(DATA);
    }

    @Nullable
    public static File getExternalCrashDir() {
        return getDirInExternalAppDir(CRASH);
    }

//    @Nullable
//    public static File createExternalTempFile() {
//        return FileUtils.createTempFile(getExternalTempDir(), null);
//    }

    @Nullable
    public static File getTempDir() {
        if (sContext == null) {
            return null;
        }
        File dir = sContext.getCacheDir();
        File file;
        if (null != dir && FileUtils.ensureDirectory(file = new File(dir, TEMP))) {
            return file;
        } else {
            return null;
        }
    }

    @Nullable
    public static File getArchiverDir() {
        if (sContext == null) {
            return null;
        }
        File dir = sContext.getCacheDir();
        File file;
        if (null != dir && FileUtils.ensureDirectory(file = new File(dir, ARCHIVER))) {
            return file;
        } else {
            return null;
        }
    }

    @Nullable
    public static File createTempFile() {
        return FileUtils.createTempFile(getTempDir(), null);
    }

    public static void saveParseErrorBody(ParseException e) {
        File dir = getExternalParseErrorDir();
        if (null == dir) {
            return;
        }

        File file = new File(dir, ReadableTime.getFilenamableTime(System.currentTimeMillis()) + ".txt");
        OutputStream os = null;
        try {
            os = new FileOutputStream(file);
            String message = e.getMessage();
            String body = e.getBody();
            if (null != message) {
                os.write(message.getBytes(StandardCharsets.UTF_8));
                os.write('\n');
            }
            if (null != body) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            os.flush();
        } catch (IOException e1) {
            // Ignore
        } finally {
            IOUtils.closeQuietly(os);
        }
    }

    public static void deleteOldParseErrorFiles() {
        File dir = getExternalParseErrorDir();
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        
        synchronized (sDeleteOldParseErrorFilesLock) {
            if (sDeletingOldParseErrorFiles) {
                return;
            }
            sDeletingOldParseErrorFiles = true;
        }
        
        IoThreadPoolExecutor.Companion.getInstance().execute(() -> {
            try {
                String[] names = dir.list();
                if (names == null) {
                    return;
                }
                long threeDaysAgo = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000;
                for (String name : names) {
                    File file = new File(dir, name);
                    if (file.isFile() && file.lastModified() < threeDaysAgo) {
                        file.delete();
                    }
                }
            } catch (OutOfMemoryError e) {
                // 内存不足时静默放弃，并尝试删除整个目录，避免崩溃
                dir.delete();
            } finally {
                synchronized (sDeleteOldParseErrorFilesLock) {
                    sDeletingOldParseErrorFiles = false;
                }
            }
        });
    }

    @Nullable
    public static File getFilesDir(String name) {
        if (sContext == null) {
            return null;
        }
        File dir = sContext.getFilesDir();
        if (dir == null) {
            return null;
        }

        dir = new File(dir, name);
        if (dir.isDirectory() || dir.mkdirs()) {
            return dir;
        } else {
            return null;
        }
    }
}
