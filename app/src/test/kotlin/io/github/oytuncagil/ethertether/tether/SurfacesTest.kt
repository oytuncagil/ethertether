// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.oytuncagil.ethertether.MainActivity
import io.github.oytuncagil.ethertether.R
import io.github.oytuncagil.ethertether.backend.EngineReadiness
import io.github.oytuncagil.ethertether.data.Settings
import io.github.oytuncagil.ethertether.engine.ServingScope
import io.github.oytuncagil.ethertether.testing.noAdapterStatus
import io.github.oytuncagil.ethertether.testing.servingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The notification, the widget content and the notification channels. */
@RunWith(AndroidJUnit4::class)
class SurfacesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val ready = TetherState(readiness = EngineReadiness.Ready)

    @Test
    fun widgetFollowsTheState() {
        assertEquals(WidgetContent(R.string.widget_off, "Car", R.string.action_start, true, stops = false), widgetContent(ready, "Car"))
        assertTrue("its button sends the Stop it shows", widgetContent(ready.copy(armed = true, status = servingStatus()), "Car").stops)
        assertEquals(R.string.widget_on, widgetContent(ready.copy(armed = true, status = servingStatus()), "Car").title)
        assertEquals(R.string.action_stop, widgetContent(ready.copy(armed = true, status = servingStatus()), "Car").action)
        assertEquals(R.string.widget_waiting, widgetContent(ready.copy(armed = true, status = noAdapterStatus()), "Car").title)
        val noShizuku = widgetContent(TetherState(readiness = EngineReadiness.ShizukuNotRunning), "Car")
        assertEquals(R.string.widget_needs_shizuku, noShizuku.title)
        assertFalse(noShizuku.canToggle)
        assertTrue("before the first check the widget may toggle", widgetContent(TetherState(), "Car").canToggle)
    }

    @Test
    fun ongoingTitleFollowsTheState() {
        assertEquals(R.string.notification_starting, Notifications.ongoingTitle(ready.copy(operation = Operation.STARTING)))
        assertEquals(R.string.notification_stopping, Notifications.ongoingTitle(ready.copy(operation = Operation.STOPPING)))
        assertEquals(R.string.notification_on, Notifications.ongoingTitle(ready.copy(status = servingStatus())))
        assertEquals(R.string.notification_rearming, Notifications.ongoingTitle(ready.copy(rearming = true)))
        assertEquals(R.string.notification_waiting, Notifications.ongoingTitle(ready.copy(armed = true)))
        assertEquals(R.string.notification_waiting_shizuku, Notifications.ongoingTitle(TetherState(waitingForShizuku = true)))
        val resume = TetherState(statusUnknown = true, resumeProfileId = "preset-car")
        assertEquals(R.string.notification_waiting_shizuku, Notifications.ongoingTitle(resume))
        assertEquals(R.string.notification_waiting_shizuku, Notifications.ongoingTitle(TetherState(statusUnknown = true, stopPending = true)))
    }

    @Test
    fun whileAStopWaitsForShizukuTheNotificationSaysSoWithoutASecondStop() {
        Notifications.createChannels(context)
        val state = TetherState(statusUnknown = true, stopPending = true)
        assertFalse("nothing is armed", state.active)
        assertTrue("the service stays to send the stop", state.keepsService)
        val notification = Notifications.ongoing(context, state, "Car")
        assertEquals("Waiting for Shizuku", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("The stop is sent when Shizuku runs again. Tap to open EtherTether.", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue("a second Stop could not reach Android either", notification.actions.isNullOrEmpty())
        assertFalse("without a pending stop only active keeps the service", TetherState(statusUnknown = true).keepsService)
    }

    @Test
    fun theServiceStopsOnlyWhenNothingNeedsIt() {
        val idle = TetherState(readiness = EngineReadiness.Ready)
        assertTrue(TetherService.mayStop(idle, commands = 0, seenActive = true, inGrace = false))
        val stopWaits = TetherState(statusUnknown = true, stopPending = true)
        assertFalse("a stop waits for Shizuku", TetherService.mayStop(stopWaits, commands = 0, seenActive = true, inGrace = false))
        assertFalse("serving", TetherService.mayStop(ready.copy(armed = true, status = servingStatus()), commands = 0, seenActive = true, inGrace = false))
        assertFalse("a command runs", TetherService.mayStop(idle, commands = 1, seenActive = true, inGrace = false))
        assertFalse("just started, before the controller is busy", TetherService.mayStop(idle, commands = 0, seenActive = false, inGrace = true))
        assertTrue("busy once, then idle again", TetherService.mayStop(idle, commands = 0, seenActive = true, inGrace = true))
        assertTrue("the grace time is over", TetherService.mayStop(idle, commands = 0, seenActive = false, inGrace = false))
    }

    @Test
    fun theWidgetButtonSendsWhatItShows() {
        assertEquals("io.github.oytuncagil.ethertether.action.STOP", TetherService.widgetIntent(context, stops = true).action)
        assertEquals("io.github.oytuncagil.ethertether.action.START", TetherService.widgetIntent(context, stops = false).action)
    }

    @Test
    fun onlyEtherTethersOwnWorkStartsTheService() {
        val elsewhere = ready.copy(status = servingStatus())
        assertTrue("tethering started elsewhere keeps a running service", elsewhere.keepsService)
        assertFalse("but does not start one", elsewhere.startsService)
        assertTrue(ready.copy(armed = true).startsService)
        assertTrue(ready.copy(rearming = true).startsService)
        assertTrue(ready.copy(operation = Operation.STARTING).startsService)
        assertTrue(TetherState(statusUnknown = true, resumeProfileId = "preset-car").startsService)
        assertTrue(TetherState(statusUnknown = true, stopPending = true).startsService)
        assertFalse(ready.startsService)
    }

    @Test
    fun whileAnArmedProfileWaitsForShizukuTheNotificationSaysSo() {
        Notifications.createChannels(context)
        val extras = Notifications.ongoing(context, TetherState(statusUnknown = true, resumeProfileId = "preset-car"), "Car").extras
        assertEquals("Waiting for Shizuku", extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(extras.getCharSequence(Notification.EXTRA_TEXT).toString().startsWith("Start Shizuku"))
    }

    @Test
    fun onlyTheMatchingBroadcastAndSettingStartTheService() {
        val boot = Intent.ACTION_BOOT_COMPLETED
        val update = Intent.ACTION_MY_PACKAGE_REPLACED
        val atBoot = Settings(loaded = true, startAtBoot = true)
        val armed = Settings(loaded = true, armedProfileId = "preset-car")
        assertEquals(BootCommand.BOOT, bootCommand(boot, atBoot))
        assertEquals(BootCommand.BOOT, bootCommand(boot, atBoot.copy(armedProfileId = "preset-car")))
        assertNull("a restart alone restores nothing", bootCommand(boot, armed))
        assertEquals(BootCommand.RESTORE, bootCommand(update, armed))
        assertEquals(BootCommand.RESTORE, bootCommand(update, armed.copy(startAtBoot = true)))
        assertNull("an update does not start a profile that was not armed", bootCommand(update, atBoot))
        assertEquals("a stop that waited is sent after an update", BootCommand.RESTORE, bootCommand(update, Settings(loaded = true, stopPending = true)))
        assertNull("nor after a restart", bootCommand(boot, Settings(loaded = true, stopPending = true)))
        assertNull("settings not read in time", bootCommand(boot, null))
        assertNull(bootCommand(update, null))
        assertNull(bootCommand(Intent.ACTION_LOCKED_BOOT_COMPLETED, atBoot))
    }

    @Test
    fun whileStartAfterRestartWaitsTheNotificationNamesShizuku() {
        Notifications.createChannels(context)
        val extras = Notifications.ongoing(context, TetherState(waitingForShizuku = true), "Car").extras
        assertEquals("Waiting for Shizuku", extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("Tap to open EtherTether"))
    }

    @Test
    fun anAppUpdateReachesTheBootReceiver() {
        listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED).forEach { action ->
            // WorkManager, which Glance brings, listens for the restart too.
            val receivers = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0).map { it.activityInfo.name }
            assertTrue("$action reaches $receivers", BootReceiver::class.java.name in receivers)
        }
    }

    @Test
    fun theOngoingNotificationHasStopAndStaysOn() {
        Notifications.createChannels(context)
        val notification = Notifications.ongoing(context, ready.copy(armed = true, status = servingStatus(ServingScope.GLOBAL)), "Car")
        val extras = notification.extras
        assertEquals("Ethernet tethering is on", extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Car, eth0, sharing the internet connection", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Stop", notification.actions.single().title.toString())
        assertNotNull(notification.actions.single().actionIntent)
        assertEquals(Notifications.CHANNEL_ONGOING, notification.channelId)
    }

    @Test
    fun channelsAreQuietForTheStatusAndNormalForAlerts() {
        Notifications.createChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(Notifications.CHANNEL_ONGOING).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(Notifications.CHANNEL_ALERTS).importance)
    }

    @Test
    fun alertsAreShownForEachWatchdogEvent() {
        Notifications.createChannels(context)
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        WatchdogEvent.entries.forEach { event ->
            Notifications.alert(context, event, "Car")
            val shown = manager.allNotifications.last()
            assertEquals(Notifications.CHANNEL_ALERTS, shown.channelId)
            val text = shown.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            if (event == WatchdogEvent.STOP_PENDING) {
                assertEquals(STOP_PENDING_TEXT, text)
            } else {
                assertTrue("$event names the profile: $text", text.contains("Car"))
            }
        }
        // A stop can concern tethering EtherTether did not start, so this alert names no profile.
        Notifications.alert(context, WatchdogEvent.STOP_PENDING, null)
        assertEquals(STOP_PENDING_TEXT, manager.allNotifications.last().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    private companion object {
        const val STOP_PENDING_TEXT = "Shizuku is not running, so the stop could not reach Android. EtherTether sends it when Shizuku runs again. " +
            "To end tethering now, turn it off in Android's tethering settings."
    }

    @Test
    fun aLongPressOnTheTileOpensTheApp() {
        val intent = Intent(TileService.ACTION_QS_TILE_PREFERENCES).setPackage(context.packageName)
        val match = context.packageManager.queryIntentActivities(intent, 0).single().activityInfo
        assertEquals(MainActivity::class.java.name, match.name)
    }

    @Test
    fun noAlertWithoutPermission() {
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        Notifications.alert(context, WatchdogEvent.STOPPED_OUTSIDE, "Car")
        assertTrue(shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.isEmpty())
    }
}
