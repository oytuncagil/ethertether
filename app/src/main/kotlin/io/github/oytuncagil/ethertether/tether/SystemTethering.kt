// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.oytuncagil.ethertether.engine.EthernetNames
import io.github.oytuncagil.ethertether.engine.ServingScope

/**
 * The interfaces Android tethers, from its sticky TETHER_STATE_CHANGED broadcast, which every app
 * may read without a permission and without Shizuku. EtherTether reads it only to tell whether
 * Ethernet tethering still serves while Shizuku is away; starting and stopping always go through
 * the engine.
 *
 * @property tethered interfaces that share the phone's connection
 * @property localOnly interfaces that serve without sharing it
 * @property sdkInt the Android version, for its default Ethernet name pattern
 */
data class SystemTethering(
    val tethered: List<String> = emptyList(),
    val localOnly: List<String> = emptyList(),
    val sdkInt: Int,
) {
    /**
     * The Ethernet interface that serves and its scope, or null. The broadcast names interfaces
     * only, so Ethernet is [knownInterface] (the one the engine reported last) or a name that
     * matches Android's default Ethernet pattern.
     */
    fun ethernetServing(knownInterface: String?): Pair<String, ServingScope>? {
        fun ethernet(name: String) = name == knownInterface || EthernetNames.matches(name, sdkInt)
        tethered.firstOrNull(::ethernet)?.let { return it to ServingScope.GLOBAL }
        localOnly.firstOrNull(::ethernet)?.let { return it to ServingScope.LOCAL }
        return null
    }

    /** The broadcast and how to listen for it. */
    companion object {
        /** ConnectivityManager.ACTION_TETHER_STATE_CHANGED, hidden from the public SDK. */
        const val ACTION = "android.net.conn.TETHER_STATE_CHANGED"

        /** ConnectivityManager.EXTRA_ACTIVE_TETHER. */
        const val EXTRA_TETHERED = "tetherArray"

        /** ConnectivityManager.EXTRA_ACTIVE_LOCAL_ONLY. */
        const val EXTRA_LOCAL_ONLY = "android.net.extra.ACTIVE_LOCAL_ONLY"

        /** The lists in [intent]; a missing list is empty. */
        fun from(intent: Intent, sdkInt: Int = Build.VERSION.SDK_INT) = SystemTethering(
            tethered = intent.getStringArrayListExtra(EXTRA_TETHERED).orEmpty(),
            localOnly = intent.getStringArrayListExtra(EXTRA_LOCAL_ONLY).orEmpty(),
            sdkInt = sdkInt,
        )

        /**
         * Calls [onChange] with the current lists before it returns (the broadcast is sticky), so
         * a new app process knows at once what serves, and again with every change.
         */
        fun register(context: Context, onChange: (SystemTethering) -> Unit) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == ACTION) onChange(from(intent))
                }
            }
            // Exported, because the tethering service may run as the network stack's own uid,
            // which a not-exported receiver refuses. Android declares the action a protected
            // broadcast, so no app can send it.
            val current = ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
            // The receiver gets the same sticky broadcast a moment later; the second call changes nothing.
            current?.takeIf { it.action == ACTION }?.let { onChange(from(it)) }
        }
    }
}
