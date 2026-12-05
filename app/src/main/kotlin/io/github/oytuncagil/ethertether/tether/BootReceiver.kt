// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.oytuncagil.ethertether.EtherTetherApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After the phone starts, arms the selected profile when the user turned on "Start after
 * restart". The service then waits for Shizuku; without Shizuku nothing happens.
 *
 * After EtherTether itself was updated, Android ended the old app; a profile that was armed is
 * then restored at once, as after any other end of the app, instead of only on the next opening.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as EtherTetherApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val settings = withTimeoutOrNull(5_000) { app.settings.settings.first { it.loaded } }
                // Both broadcasts allow starting a connectedDevice foreground service.
                if (action == Intent.ACTION_BOOT_COMPLETED && settings?.startAtBoot == true) {
                    app.log.info("boot", "start after restart is on")
                    TetherService.boot(context)
                } else if (action == Intent.ACTION_MY_PACKAGE_REPLACED && settings?.armedProfileId != null) {
                    app.log.info("update", "updated while armed, restoring")
                    TetherService.restore(context)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
