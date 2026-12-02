package com.cameraremote.wear

import android.os.Build
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class LogCollectorService : WearableListenerService() {

    companion object {
        private const val TAG = "LogCollectorService"
        private const val LOGCAT_LINES = 5000
        private const val MAX_PAYLOAD_BYTES = 90_000
    }

    private fun watchInfo(): String = buildString {
        appendLine("Watch: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Firmware: ${Build.DISPLAY}")
        val metrics = resources.displayMetrics
        appendLine("Screen: ${metrics.widthPixels}x${metrics.heightPixels} @ ${metrics.densityDpi}dpi " +
            "(${resources.configuration.screenWidthDp}dp wide)")
        try {
            val pInfo = packageManager.getPackageInfo(packageName, 0)
            appendLine("Watch app version: ${pInfo.versionName} (code ${pInfo.longVersionCode})")
        } catch (_: Exception) {}
        appendLine()
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == "/request_logcat") {
            Log.d(TAG, "Logcat request received from phone")
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "$LOGCAT_LINES"))
                    val logcatOutput = process.inputStream.bufferedReader().readText()
                    val payload = fitPayload(watchInfo(), logcatOutput)

                    val nodes = Wearable.getNodeClient(this@LogCollectorService).connectedNodes.await()
                    for (node in nodes) {
                        Wearable.getMessageClient(this@LogCollectorService)
                            .sendMessage(node.id, "/logcat_response", payload)
                            .await()
                    }
                    Log.d(TAG, "Sent logcat response (${payload.size} bytes gzipped)")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to send logcat response", e)
                }
            }
        }
    }

    /** Gzips the logs, dropping the oldest quarter until they fit the MessageClient's ~100KB limit. */
    private fun fitPayload(header: String, logcat: String): ByteArray {
        var text = logcat
        var note = ""
        while (true) {
            val bytes = gzip(header + note + text)
            if (bytes.size <= MAX_PAYLOAD_BYTES || text.length < 1000) return bytes
            text = text.takeLast(text.length * 3 / 4).substringAfter('\n')
            note = "(Truncated \u2014 showing the last ${text.lines().size} lines of logcat)\n"
        }
    }

    private fun gzip(text: String): ByteArray =
        ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
}
