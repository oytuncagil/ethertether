// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.data

import android.content.Context
import android.os.SystemClock
import kotlin.math.abs

/**
 * One boot of the phone, so a state saved by an earlier app process can tell whether the phone
 * restarted since.
 *
 * @property count Android's boot count (`Settings.Global.BOOT_COUNT`), or -1 when the phone
 *   does not keep it
 * @property startedAtMs when the phone started, in wall-clock milliseconds
 */
data class BootMark(val count: Int, val startedAtMs: Long) {
    /**
     * True when this and [other] are the same boot: the same boot count, or, without one, start
     * times within a minute, as the wall clock may be corrected in between.
     */
    fun sameBootAs(other: BootMark): Boolean =
        if (count >= 0 && other.count >= 0) count == other.count else abs(startedAtMs - other.startedAtMs) < TOLERANCE_MS

    /** Reads the current boot. */
    companion object {
        private const val TOLERANCE_MS = 60_000L

        /** The phone's current boot. */
        fun current(context: Context): BootMark = BootMark(
            count = runCatching {
                android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
            }.getOrDefault(-1),
            startedAtMs = System.currentTimeMillis() - SystemClock.elapsedRealtime(),
        )
    }
}
