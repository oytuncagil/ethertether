// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.content.Context
import android.net.ConnectivityManager
import android.os.UserManager

/**
 * Settings outside EtherTether that end or refuse tethering, readable without Shizuku. They are
 * only ever named in messages; EtherTether never blocks a start because of them.
 *
 * @property dataSaver Data Saver is on; Android ends all tethering when it is switched on
 * @property restricted a device policy (DISALLOW_CONFIG_TETHERING, set by a work profile, an
 *   organization or parental controls) does not allow tethering, so a start fails with error 3
 */
data class TetherLimits(val dataSaver: Boolean = false, val restricted: Boolean = false)

/** Reads [TetherLimits]; neither call needs a permission beyond ACCESS_NETWORK_STATE. */
fun readTetherLimits(context: Context): TetherLimits {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val users = context.getSystemService(UserManager::class.java)
    // The tethering module's own test: any status but "disabled" means Data Saver is on.
    val dataSaver = connectivity?.restrictBackgroundStatus?.let { it != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED } ?: false
    val restricted = users?.hasUserRestriction(UserManager.DISALLOW_CONFIG_TETHERING) ?: false
    return TetherLimits(dataSaver, restricted)
}
