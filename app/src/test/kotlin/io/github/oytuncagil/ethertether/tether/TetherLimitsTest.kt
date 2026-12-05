// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.content.Context
import android.net.ConnectivityManager
import android.os.Process
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** Data Saver and the device policy against tethering, read from Android. */
@RunWith(AndroidJUnit4::class)
class TetherLimitsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val users = context.getSystemService(UserManager::class.java)

    @Test
    fun nothingIsSetByDefault() {
        shadowOf(connectivity).setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED)
        assertEquals(TetherLimits(), readTetherLimits(context))
    }

    @Test
    fun dataSaverIsOnWhetherOrNotThisAppIsExempt() {
        shadowOf(connectivity).setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
        assertEquals(TetherLimits(dataSaver = true), readTetherLimits(context))
        shadowOf(connectivity).setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED)
        assertEquals(TetherLimits(dataSaver = true), readTetherLimits(context))
    }

    @Test
    fun aDevicePolicyAgainstTetheringIsSeen() {
        shadowOf(connectivity).setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED)
        // Robolectric's direct way; a real phone gets it from a device policy.
        @Suppress("DEPRECATION")
        shadowOf(users).setUserRestriction(Process.myUserHandle(), UserManager.DISALLOW_CONFIG_TETHERING, true)
        assertEquals(TetherLimits(restricted = true), readTetherLimits(context))
    }
}
