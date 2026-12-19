package dev.harrypulvirenti.fire2mqtt.system

import co.touchlab.kermit.Logger
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val logger = Logger.withTag("Fire2MQTT/CorrectionLog")

/**
 * A small file that records each time an opt-in detection aid corrected (or confirmed against)
 * the reported app, plus setting changes, so they can be reviewed days later. Logcat's ring
 * buffer only holds about an hour on a TV device.
 *
 * Lives in the app's external files dir, readable over ADB without root:
 * `adb shell cat /sdcard/Android/data/dev.harrypulvirenti.fire2mqtt/files/detection-corrections.log`
 *
 * Capped at [maxBytes]: when exceeded, the oldest half of the lines is dropped.
 */
class CorrectionLog(
    private val file: File?,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun append(message: String) {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.appendText("${format.format(Date(nowMs()))} $message\n")
            if (f.length() > maxBytes) {
                val lines = f.readLines()
                f.writeText(lines.drop(lines.size / 2).joinToString("\n", postfix = "\n"))
            }
        }.onFailure { logger.w(it) { "Could not write ${f.path}: ${it.message}" } }
    }

    companion object {
        const val FILE_NAME = "detection-corrections.log"
        const val DEFAULT_MAX_BYTES = 200_000L
    }
}
