// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.data

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.ApplicationStartInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * How the previous app process ended and why this one started, as Android records them, for the
 * event log: a log that shows the app was ended by Android (low memory, a vendor battery rule, a
 * swipe from recent apps) explains why the notification was gone.
 */
object ProcessHistory {
    /** Logs the end of the previous process and, from Android 15, the reason for this start. */
    fun log(context: Context, log: EventLog) {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        runCatching {
            manager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()?.let {
                // With its time: Android keeps the record across restarts, so it may be logged twice.
                val time = LocalDateTime.ofInstant(Instant.ofEpochMilli(it.timestamp), ZoneId.systemDefault()).withNano(0)
                val detail = it.description?.takeIf(String::isNotBlank)?.let { text -> " ($text)" }.orEmpty()
                log.info(TAG, "the previous app process ended at $time: ${exitReason(it.reason)}$detail")
            }
        }.onFailure { log.warn(TAG, "the end of the previous app process cannot be read: ${it.message}") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) logStart(manager, log)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun logStart(manager: ActivityManager, log: EventLog) {
        runCatching {
            manager.getHistoricalProcessStartReasons(1).firstOrNull()?.let {
                log.info(TAG, "this app process started for: ${startReason(it.reason)}")
            }
        }.onFailure { log.warn(TAG, "the start reason cannot be read: ${it.message}") }
    }

    /** A readable name for an [ApplicationExitInfo] reason. */
    // Newer reasons are plain numbers that older Android versions never report.
    @SuppressLint("InlinedApi")
    fun exitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exited by itself"
        ApplicationExitInfo.REASON_SIGNALED -> "ended by a signal"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "a permission changed"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "too much resource use"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "ended by the user (force stop or swipe)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "the user profile stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a process it depended on ended"
        ApplicationExitInfo.REASON_OTHER -> "ended by Android"
        ApplicationExitInfo.REASON_FREEZER -> "frozen too long"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "the app was disabled or changed"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "the app was updated"
        else -> "unknown reason $reason"
    }

    /** A readable name for an [ApplicationStartInfo] reason. */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    fun startReason(reason: Int): String = when (reason) {
        ApplicationStartInfo.START_REASON_ALARM -> "an alarm"
        ApplicationStartInfo.START_REASON_BACKUP -> "a backup"
        ApplicationStartInfo.START_REASON_BOOT_COMPLETE -> "the phone's start"
        ApplicationStartInfo.START_REASON_BROADCAST -> "a broadcast"
        ApplicationStartInfo.START_REASON_CONTENT_PROVIDER -> "a content provider (Shizuku starting the app)"
        ApplicationStartInfo.START_REASON_JOB -> "a job"
        ApplicationStartInfo.START_REASON_LAUNCHER -> "the launcher"
        ApplicationStartInfo.START_REASON_LAUNCHER_RECENTS -> "recent apps"
        ApplicationStartInfo.START_REASON_OTHER -> "another reason"
        ApplicationStartInfo.START_REASON_PUSH -> "a push message"
        ApplicationStartInfo.START_REASON_SERVICE -> "a service (the tile, for example)"
        ApplicationStartInfo.START_REASON_START_ACTIVITY -> "an activity"
        else -> "unknown reason $reason"
    }

    private const val TAG = "app"
}
