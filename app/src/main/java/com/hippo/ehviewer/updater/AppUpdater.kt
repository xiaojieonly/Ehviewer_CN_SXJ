package com.hippo.ehviewer.updater

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.alibaba.fastjson.JSON
import com.alibaba.fastjson.JSONException
import com.alibaba.fastjson.JSONObject
import com.hippo.ehviewer.Analytics
import com.hippo.ehviewer.AppConfig
import com.hippo.ehviewer.BuildConfig
import com.hippo.ehviewer.EhApplication
import com.hippo.ehviewer.R
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.ui.dialog.UpdateDialog
import com.hippo.lib.yorozuya.FileUtils
import com.hippo.lib.yorozuya.IOUtils
import com.hippo.util.AppHelper
import com.hippo.util.ExceptionUtils
import com.hippo.util.IoThreadPoolExecutor
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Date
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.Volatile

class AppUpdater(private val name: String, source: BufferedSource) {
    private val updateData = parseData(source.readUtf8()) ?: JSONObject()

    companion object {
        const val VERSION: String = "version"
        const val VERSION_CODE: String = "versionCode"
        const val FILE_DOWNLOAD_URL: String = "fileDownloadUrl"
        const val MUST_UPDATE: String = "mustUpdate"
        const val UPDATE_CONTENT: String = "updateContent"
        const val TITLE: String = "title"
        const val CONTENT: String = "content"

        @Volatile
        private var instance: AppUpdater? = null

        // TODO more lock for different language
        private val lock: Lock = ReentrantLock()

        fun getInstance(context: Context): AppUpdater? {
            if (isPossible(context)) {
                return instance
            } else {
                instance = null
                return null
            }
        }

        fun isPossible(context: Context): Boolean {
            return getMetadata(context) != null
        }

        private fun getMetadata(context: Context): Array<String>? {
            val metadata = context.resources.getStringArray(R.array.update_metadata)
            return if (metadata.size == 2) {
                metadata
            } else {
                null
            }
        }

        @JvmStatic
        fun update(activity: Activity, manualChecking: Boolean) {
            val urls = getMetadata(activity)
            if (urls == null || urls.size != 2) {
                // Clear tags if it's not possible
                instance = null
                return
            }


            if (!Settings.getIsUpdateTime() && !manualChecking) {
                return
            }
            val dataName = urls[0]
            val dataUrl = urls[1]
            // Clear tags if name if different
            val tmp = instance
            if (tmp != null && tmp.name != dataName) {
                instance = null
            }

            IoThreadPoolExecutor.instance.execute {
                if (!lock.tryLock()) {
                    return@execute
                }
                try {
                    val dir = AppConfig.getFilesDir("update-json") ?: return@execute

                    val dataFile = File(dir, dataName)
                    // Read current AppUpdater
                    if (instance == null && dataFile.exists()) {
                        try {
                            dataFile.source().buffer().use { source ->
                                instance = AppUpdater(dataName, source)
                            }
                        } catch (e: IOException) {
                            FileUtils.delete(dataFile)
                        }
                    }

                    val client =
                        EhApplication.getOkHttpClient(EhApplication.getInstance())

                    // Save new json data
                    val tempDataFile = File(dir, "$dataName.tmp")
                    if (!save(client, dataUrl, tempDataFile)) {
                        if (manualChecking) {
                            UpdateDialog(activity).showCheckFailDialog()
                        }
                        FileUtils.delete(tempDataFile)
                        return@execute
                    }

                    val tempUpdateData = parseData(FileUtils.read(tempDataFile))
                    if (tempUpdateData == null || !checkData(instance?.updateData, tempUpdateData, manualChecking)) {
                        FileUtils.delete(tempDataFile)
                        if (manualChecking) {
                            ContextCompat.getMainExecutor(activity).execute {
                                Toast.makeText(activity, R.string.update_to_date, Toast.LENGTH_LONG)
                                    .show()
                            }
                        }
                        return@execute
                    }

                    // Replace current  current data with  new data
                    FileUtils.delete(dataFile)
                    tempDataFile.renameTo(dataFile)

                    // Read new AppUpdater
                    try {
                        dataFile.source().buffer().use { source ->
                            instance = AppUpdater(dataName, source)
                        }
                    } catch (e: IOException) {
                        // Ignore
                    }
                    UpdateDialog(activity).showUpdateDialog(tempUpdateData)
                    Settings.putUpdateTime(Date().time)
                } finally {
                    lock.unlock()
                }
            }
        }

        private fun parseData(json: String?): JSONObject? = try {
            JSON.parseObject(json)
        } catch (_: JSONException) {
            null
        }

        private class Release(val version: AppHelper.Version, val code: Int) : Comparable<Release> {
            override fun compareTo(other: Release): Int =
                compareValuesBy(this, other, Release::version, Release::code)
        }

        private fun JSONObject.release(): Release? {
            val name = this[VERSION] as? String ?: return null
            val version = AppHelper.parseVersion(name) ?: return null
            val code = this[VERSION_CODE]?.toString()?.toIntOrNull() ?: return null
            return Release(version, code)
        }

        private fun checkData(
            updateData: JSONObject?,
            tempUpdateData: JSONObject?,
            manualChecking: Boolean
        ): Boolean {
            val remote = tempUpdateData?.release() ?: return false
            val installed = AppHelper.parseVersion(BuildConfig.VERSION_NAME) ?: return false
            if (remote <= Release(installed, BuildConfig.VERSION_CODE)) return false
            if (updateData == null) return true

            val cached = updateData.release() ?: return false
            return manualChecking || remote > cached
        }

        private fun save(client: OkHttpClient, url: String, file: File): Boolean {
            val request = Request.Builder().url(url).build()
            val call = client.newCall(request)
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        return false
                    }
                    val body = response.body() ?: return false

                    body.byteStream().use { `is` ->
                        FileOutputStream(file).use { os ->
                            IOUtils.copy(`is`, os)
                        }
                    }
                    return true
                }
            } catch (t: Throwable) {
                ExceptionUtils.throwIfFatal(t)
                Analytics.recordException(t)
                return false
            }
        }
    }
}
