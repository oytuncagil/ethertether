// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.oytuncagil.ethertether.EtherTetherApplication
import io.github.oytuncagil.ethertether.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * After the phone starts, arms the selected profile when the user turned on "Start after
 * restart". The service then waits for Shizuku; without Shizuku nothing happens.
 *
 * After EtherTether itself was updated, Android ended the old app; a profile that was armed, or
 * a stop that waited for Shizuku, is then restored at once, as after any other end of the app,
 * instead of only on the next opening.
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
                when (bootCommand(action, settings)) {
                    BootCommand.BOOT -> {
                        app.log.info("boot", "start after restart is on")
                        TetherService.boot(context)
                    }
                    BootCommand.RESTORE -> {
                        app.log.info("update", "updated while armed, restoring")
                        TetherService.restore(context)
                    }
                    null -> Unit
                }
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException, should Android refuse after all: the
                // app is not ended over it, and the next opening shows the state.
                app.log.warn("boot", "foreground service not allowed now: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}

/** What [BootReceiver] asks the service to do. */
enum class BootCommand {
    /** Wait for Shizuku, then start the selected profile (start after restart). */
    BOOT,

    /** Restore the profile that was armed, or the stop that waited, before the app was updated. */
    RESTORE,
}

/**
 * The command for the broadcast [action] with the saved [settings] (null when they could not be
 * read in time): only start after restart starts after a restart, and only an armed profile or
 * a waiting stop is restored after an update.
 */
fun bootCommand(action: String?, settings: Settings?): BootCommand? = when {
    action == Intent.ACTION_BOOT_COMPLETED && settings?.startAtBoot == true -> BootCommand.BOOT
    action == Intent.ACTION_MY_PACKAGE_REPLACED && (settings?.armedProfileId != null || settings?.stopPending == true) -> BootCommand.RESTORE
    else -> null
}
