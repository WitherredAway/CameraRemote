package com.cameraremote.mobile

import android.content.Context
import android.util.Log
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

class UpdateChecker(private val context: Context) {

    companion object {
        private const val TAG = "CameraRemoteUpdate"
        private const val GITHUB_API_URL = "https://api.github.com/repos/WitherredAway/CameraRemote/releases/latest"
        private const val PREFS_NAME = "update_checker_prefs"
        private const val KEY_LAST_CHECK = "last_check_time"
        private const val KEY_LATEST_VERSION = "latest_version"
        private const val KEY_RELEASE_URL = "release_url"
        private const val RELEASES_URL = "https://github.com/WitherredAway/CameraRemote/releases/latest"
        private const val KEY_RELEASE_NOTES = "release_notes"
        private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L // 6 hours
    }

    data class UpdateInfo(
        val latestVersion: String,
        val currentVersion: String,
        val releaseUrl: String,
        val releaseNotes: String,
        val isUpdateAvailable: Boolean
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun checkForUpdate(forceCheck: Boolean = false, callback: (UpdateInfo?) -> Unit) {
        val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0)
        val now = System.currentTimeMillis()

        if (!forceCheck && now - lastCheck < CHECK_INTERVAL_MS) {
            val cached = getCachedUpdateInfo()
            if (cached != null) {
                callback(cached)
                return
            }
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val url = URL(GITHUB_API_URL)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/vnd.github.v3+json")
                conn.connectTimeout = 10000
                conn.readTimeout = 10000

                if (conn.responseCode == 200) {
                    val response = conn.inputStream.bufferedReader().readText()
                    val json = JSONObject(response)

                    val tagName = json.getString("tag_name").removePrefix("v")
                    val releaseNotes = json.optString("body", "")
                    val releaseUrl = json.optString("html_url", RELEASES_URL)

                    val currentVersion = getCurrentVersion()
                    val isNewer = isVersionNewer(tagName, currentVersion)

                    prefs.edit()
                        .putLong(KEY_LAST_CHECK, now)
                        .putString(KEY_LATEST_VERSION, tagName)
                        .putString(KEY_RELEASE_URL, releaseUrl)
                        .putString(KEY_RELEASE_NOTES, releaseNotes)
                        .apply()

                    val info = UpdateInfo(
                        latestVersion = tagName,
                        currentVersion = currentVersion,
                        releaseUrl = releaseUrl,
                        releaseNotes = releaseNotes,
                        isUpdateAvailable = isNewer
                    )
                    callback(info)
                } else {
                    Log.w(TAG, "GitHub API returned ${conn.responseCode}")
                    callback(null)
                }
                conn.disconnect()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check for updates", e)
                callback(null)
            }
        }
    }

    private fun getCurrentVersion(): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    private fun isVersionNewer(remote: String, local: String): Boolean {
        try {
            val remoteParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
            val localParts = local.split(".").map { it.toIntOrNull() ?: 0 }

            for (i in 0 until maxOf(remoteParts.size, localParts.size)) {
                val r = remoteParts.getOrElse(i) { 0 }
                val l = localParts.getOrElse(i) { 0 }
                if (r > l) return true
                if (r < l) return false
            }
        } catch (_: Exception) {}
        return false
    }

    private fun getCachedUpdateInfo(): UpdateInfo? {
        val latestVersion = prefs.getString(KEY_LATEST_VERSION, null) ?: return null
        val releaseUrl = prefs.getString(KEY_RELEASE_URL, null) ?: RELEASES_URL
        val releaseNotes = prefs.getString(KEY_RELEASE_NOTES, "") ?: ""
        val currentVersion = getCurrentVersion()

        return UpdateInfo(
            latestVersion = latestVersion,
            currentVersion = currentVersion,
            releaseUrl = releaseUrl,
            releaseNotes = releaseNotes,
            isUpdateAvailable = isVersionNewer(latestVersion, currentVersion)
        )
    }
}
