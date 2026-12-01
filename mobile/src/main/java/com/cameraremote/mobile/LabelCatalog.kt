package com.cameraremote.mobile

import android.content.Context
import java.io.File

/**
 * Every distinct label seen on camera screens, per app and version, kept across restarts
 * so exports show which buttons an app has without digging through the logs.
 */
class LabelCatalog(context: Context) {
    private val file = File(context.filesDir, "camera_labels.tsv")
    // app -> label -> screen it was first seen on
    private val apps = LinkedHashMap<String, LinkedHashMap<String, String>>()

    init {
        if (file.exists()) {
            file.forEachLine { line ->
                val parts = line.split('\t')
                if (parts.size == 3) apps.getOrPut(parts[0]) { LinkedHashMap() }.putIfAbsent(parts[2], parts[1])
            }
        }
    }

    @Synchronized
    fun add(app: String, screen: String, labels: List<String>) {
        val known = apps.getOrPut(clean(app)) { LinkedHashMap() }
        var added = false
        for (label in labels) {
            val key = fold(label)
            val seenOn = known[key]
            if (seenOn == null && known.size >= MAX_LABELS_PER_APP) break
            if (seenOn == null || (seenOn == UNKNOWN && screen != UNKNOWN)) {
                known[key] = screen
                added = true
            }
        }
        if (added) save()
    }

    @Synchronized
    fun export(): String = buildString {
        appendLine("=== CAMERA LABELS (every label seen, first screen it showed up on) ===")
        if (apps.isEmpty()) appendLine("(None yet — open the camera from the watch first)")
        for ((app, labels) in apps) {
            appendLine()
            appendLine("--- $app (${labels.size} labels) ---")
            for ((label, screen) in labels) appendLine("  [$screen] $label")
        }
    }

    private fun save() {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(buildString {
            for ((app, labels) in apps) for ((label, screen) in labels) appendLine("$app\t$screen\t$label")
        })
        tmp.renameTo(file)
    }

    companion object {
        private const val MAX_LABELS_PER_APP = 300
        const val UNKNOWN = "unknown"

        private fun clean(text: String) = text.replace(Regex("\\s+"), " ")

        // Timers and counters ("Recording time, 7 seconds") would otherwise add a label per second
        private fun fold(label: String) = clean(label).replace(Regex("\\d+"), "#")
    }
}
