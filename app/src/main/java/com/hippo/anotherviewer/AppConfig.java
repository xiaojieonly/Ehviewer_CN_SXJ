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

package com.hippo.anotherviewer;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Environment;
import androidx.annotation.Nullable;
import com.hippo.anotherviewer.client.exception.ParseException;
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

    private static final String APP_DIRNAME = "AnotherViewer";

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

    @Nullable
    public static File getExternalAppDir() {
        if (Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            File dir = new File(Environment.getExternalStorageDirectory(), APP_DIRNAME);
            return FileUtils.ensureDirectory(dir) ? dir : null;
        }
        return null;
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
