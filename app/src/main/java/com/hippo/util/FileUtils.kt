package com.hippo.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.net.toUri
import com.hippo.content.FileProvider
import com.hippo.ehviewer.Analytics
import com.hippo.ehviewer.AppConfig
import com.hippo.lib.yorozuya.IOUtils
import com.hippo.unifile.UniFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FileUtils {
    companion object{
        private const val TAG = "FileUtils"

        @JvmStatic
        fun moveFile(sourceFile: File, destDir: File): Boolean {
            if (!sourceFile.exists()) {
                return false
            }


            // 确保目标目录存在
            if (!destDir.exists()) {
                destDir.mkdirs()
            }

            val newFile = File(destDir, sourceFile.name)

            try {
                // 重命名/移动文件
                return sourceFile.renameTo(newFile)
            } catch (e: SecurityException) {
                e.printStackTrace()
                return false
            }

        }
        @JvmStatic
        fun copyFile(fromFile: File?, toFile: File?): Boolean {
            return copyFile(fromFile, toFile, false)
        }
        @JvmStatic
        fun copyFile(fromFile: File?, toFile: File?, flush: Boolean = false): Boolean {
            try {
                val fileFrom: InputStream = FileInputStream(fromFile)
                val fileTo: OutputStream = FileOutputStream(toFile)
                val b = ByteArray(1024)
                var c: Int

                while ((fileFrom.read(b).also { c = it }) > 0) {
                    fileTo.write(b, 0, c)
                }
                if (flush) {
                    fileTo.flush()
                }
                fileFrom.close()
                fileTo.close()

                return true
            } catch (ioException: IOException) {
                ExceptionUtils.throwIfFatal(ioException)
                Analytics.recordException(ioException)
                return false
            }
        }

        @JvmStatic
        fun copyFile(fromFile: UniFile, toFile: UniFile, flush: Boolean): Boolean {
            try {
                val fileFrom = fromFile.openInputStream()
                val fileTo = toFile.openOutputStream()
                val b = ByteArray(1024)
                var c: Int

                while ((fileFrom.read(b).also { c = it }) > 0) {
                    fileTo.write(b, 0, c)
                }
                if (flush) {
                    fileTo.flush()
                }
                fileFrom.close()
                fileTo.close()

                return true
            } catch (ioException: IOException) {
                ExceptionUtils.throwIfFatal(ioException)
                Analytics.recordException(ioException)
                return false
            }
        }

        /**
         * 打开种子所在目录。公共存储走系统文档选择器并定位到实际目录；
         * 应用专属目录用 FileProvider 授权，避免仍打开公共 Download 而看不到文件。
         */
        @JvmStatic
        fun openAssignFolder(path: String, context: Context) {
            Log.d(TAG, path)
            val file = File(path)
            if (!file.exists()) {
                return
            }
            val intent = if (AppConfig.isUnderAppSpecificStorage(file.absolutePath)) {
                appSpecificFolderIntent(context, file)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                publicFolderIntent(file)
            } else {
                Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    setDataAndType(Uri.fromFile(file), "file/*")
                }
            }
            try {
                val chooser = Intent.createChooser(intent, "选择浏览工具")
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(chooser)
            } catch (e: ActivityNotFoundException) {
                e.printStackTrace()
            }
        }

        /**
         * 用 FileProvider 把应用专属目录交给外部文件管理器查看。
         */
        private fun appSpecificFolderIntent(context: Context, file: File): Intent {
            val authority = context.packageName + ".fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file)
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        /**
         * 按实际路径定位公共存储目录，不再固定打开 Download/Ehviewer/Torrent。
         */
        private fun publicFolderIntent(file: File): Intent {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            intent.addCategory(Intent.CATEGORY_OPENABLE)
            intent.type = "*/*"
            val root = Environment.getExternalStorageDirectory().absolutePath
            val absolute = file.absolutePath
            val prefix = if (root.endsWith("/")) root else "$root/"
            if (absolute == root || absolute.startsWith(prefix)) {
                val relative = absolute.removePrefix(prefix).trimStart('/', '\\')
                val documentUri = (
                    "content://com.android.externalstorage.documents/document/primary%3A" +
                        Uri.encode(relative, "/")
                    ).toUri()
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, documentUri)
            }
            return intent
        }

        @JvmStatic
        fun getPath(context: Context, uri: Uri?): String? {
            var path = ""
            val cursor = context.contentResolver.query(uri!!, null, null, null, null) ?: return null
            if (cursor.moveToFirst()) {
                try {
                    path = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA))
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            cursor.close()
            return path
        }

        /**
         * @return `null` for get exception
         */
        fun read(file: File?): String? {
            if (file == null) {
                return null
            }

            var `is`: InputStream? = null
            try {
                `is` = FileInputStream(file)
                return IOUtils.readString(`is`, "utf-8")
            } catch (e: IOException) {
                Analytics.recordException(e)
                Log.e(TAG, e.message, e)
                return null
            } finally {
                IOUtils.closeQuietly(`is`)
            }
        }

        @JvmStatic
        fun getFileName(context: Context, uri: Uri): String? {
            var fileName: String? = null
            if ("content" == uri.getScheme()) {
                try {
                    context.getContentResolver().query(uri, null, null, null, null).use { cursor ->
                        if (cursor != null && cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIndex >= 0) {
                                fileName = cursor.getString(nameIndex)
                            }
                        }
                    }
                } catch (e: java.lang.Exception) {
                    Log.e(TAG, "Failed to get file name", e)
                }
            }
            if (fileName == null) {
                fileName = uri.getLastPathSegment()
            }
            return fileName
        }
    }
}
