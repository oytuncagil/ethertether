// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.oytuncagil.ethertether.engine.ServingScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper

/** Android's TETHER_STATE_CHANGED broadcast, read without Shizuku. */
@RunWith(AndroidJUnit4::class)
class SystemTetheringTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun broadcast(tethered: List<String>? = null, localOnly: List<String>? = null) = Intent(SystemTethering.ACTION).apply {
        tethered?.let { putStringArrayListExtra(SystemTethering.EXTRA_TETHERED, ArrayList(it)) }
        localOnly?.let { putStringArrayListExtra(SystemTethering.EXTRA_LOCAL_ONLY, ArrayList(it)) }
    }

    @Test
    fun theListsAreReadFromTheBroadcast() {
        val system = SystemTethering.from(broadcast(tethered = listOf("wlan1"), localOnly = listOf("eth0")), sdkInt = 36)
        assertEquals(SystemTethering(listOf("wlan1"), listOf("eth0"), 36), system)
        assertEquals(SystemTethering(sdkInt = 36), SystemTethering.from(Intent(SystemTethering.ACTION), sdkInt = 36))
    }

    @Test
    fun ethernetIsTheKnownInterfaceOrAnEthernetName() {
        val hotspotAndUsb = SystemTethering(tethered = listOf("wlan1", "rndis0"), sdkInt = 36)
        assertNull(hotspotAndUsb.ethernetServing(knownInterface = null))
        assertEquals("eth0" to ServingScope.GLOBAL, SystemTethering(tethered = listOf("wlan1", "eth0"), sdkInt = 36).ethernetServing(null))
        assertEquals("lan0" to ServingScope.LOCAL, SystemTethering(localOnly = listOf("lan0"), sdkInt = 36).ethernetServing("lan0"))
    }

    @Test
    fun usbNamesCountAsEthernetFromAndroid15() {
        assertNull(SystemTethering(localOnly = listOf("usb0"), sdkInt = 34).ethernetServing(null))
        assertEquals("usb0" to ServingScope.LOCAL, SystemTethering(localOnly = listOf("usb0"), sdkInt = 35).ethernetServing(null))
    }

    @Test
    fun theStickyBroadcastArrivesAtRegistration() {
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(broadcast(localOnly = listOf("eth0")))
        val received = mutableListOf<SystemTethering>()
        SystemTethering.register(context) { received += it }
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("eth0"), received.last().localOnly)
    }
}
