// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import io.github.oytuncagil.ethertether.EtherTetherApplication
import io.github.oytuncagil.ethertether.MainActivity
import io.github.oytuncagil.ethertether.backend.EngineReadiness
import io.github.oytuncagil.ethertether.data.EventLog
import io.github.oytuncagil.ethertether.data.ProfileStore
import io.github.oytuncagil.ethertether.data.Settings
import io.github.oytuncagil.ethertether.model.ProfileList
import io.github.oytuncagil.ethertether.testing.FakeEngine
import io.github.oytuncagil.ethertether.testing.FakeProfiles
import io.github.oytuncagil.ethertether.testing.FakeSettings
import io.github.oytuncagil.ethertether.testing.servingStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.time.Duration

/** The foreground service's own life: when it stops itself, and what it counts as running. */
@RunWith(AndroidJUnit4::class)
@Config(application = EtherTetherApplication::class)
class TetherServiceTest {
    private val app = ApplicationProvider.getApplicationContext<EtherTetherApplication>()
    private val services = mutableListOf<ServiceController<TetherService>>()

    /** The service's running flag lives in the class, across tests: destroy what a test made. */
    @After
    fun destroyServices() {
        services.forEach { runCatching { it.destroy() } }
    }

    private fun build(action: String) = Robolectric.buildService(TetherService::class.java, intent(action)).also(services::add)

    /** Profiles whose read from storage waits for [gate], as a slow DataStore read would. */
    private class GatedProfiles(private val inner: FakeProfiles) : ProfileStore by inner {
        val gate = CompletableDeferred<Unit>()

        override suspend fun stored(): ProfileList {
            gate.await()
            return inner.stored()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun drainStarted() {
        val shadowApp = shadowOf(app)
        do {
            val next = shadowApp.nextStartedService
        } while (next != null)
    }

    /** Puts [controller] in place of the app's own one, which talks to the real Shizuku. */
    private fun useController(controller: TetherController) {
        EtherTetherApplication::class.java.getDeclaredField("controller").apply { isAccessible = true }.set(app, controller)
    }

    private fun controller(
        readiness: EngineReadiness,
        settings: Settings = Settings(loaded = true),
        profiles: ProfileStore = FakeProfiles(),
        engine: FakeEngine = FakeEngine(),
    ) =
        TetherController(
            engine = engine,
            readinessCheck = { readiness },
            profiles = profiles,
            settings = FakeSettings(settings),
            log = EventLog(file = null) { 0L },
            foreground = app::ensureServiceRunning,
            alerts = { _, _ -> },
            scope = app.appScope,
        ).also(::useController)

    private fun intent(action: String) = Intent(app, TetherService::class.java).setAction(action)

    @Test
    fun aServiceCreatedBeforeTheStateNeedsItWaitsForItsCommand() {
        controller(EngineReadiness.Ready)
        idle()
        val service = build(ACTION_TOGGLE).create().get()
        assertFalse("the first render is inside the grace time", shadowOf(service).isStoppedBySelf)
        assertTrue(TetherService.running)
    }

    @Test
    fun aRestoreRebuiltAfterTheServiceWasCreatedKeepsIt() {
        val profiles = GatedProfiles(FakeProfiles())
        val controller = controller(
            EngineReadiness.ShizukuNotRunning,
            Settings(loaded = true, armedProfileId = "preset-car", armedServed = true, armedInterface = "eth0"),
            profiles,
        )
        idle()
        drainStarted()
        // After an update: the boot receiver starts the service while the restore reads the profiles.
        val built = build(ACTION_RESTORE)
        val service = built.create().get()
        built.startCommand(0, 1)
        profiles.gate.complete(Unit)
        idle()
        assertTrue(controller.state.value.waitingToResume)
        assertFalse("the service stays for the waiting profile", shadowOf(service).isStoppedBySelf)
        assertTrue(TetherService.running)
    }

    @Test
    fun aServiceThatStoppedItselfNoLongerCountsAsRunning() {
        controller(EngineReadiness.Ready)
        idle()
        val built = build(ACTION_RESTORE)
        val service = built.create().get()
        built.startCommand(0, 1)
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue("nothing needs it once the grace time is over", shadowOf(service).isStoppedBySelf)
        assertFalse("not running from the decision on, before Android destroys it", TetherService.running)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertNull(shadowOf(manager).getNotification(Notifications.ID_ONGOING))
        drainStarted()
        app.ensureServiceRunning()
        assertNotNull("a start now creates a new service", shadowOf(app).nextStartedService)
    }

    @Test
    fun aServiceThatDecidedToStopPostsNothingMore() {
        val controller = controller(EngineReadiness.Ready)
        idle()
        val built = build(ACTION_RESTORE)
        val service = built.create().get()
        built.startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(shadowOf(service).isStoppedBySelf)
        // A start before Android destroyed it: the new service shows the state, not this one.
        app.appScope.launch { controller.start() }
        idle()
        assertTrue(controller.state.value.serving)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertNull("no notification left behind by the stopping service", shadowOf(manager).getNotification(Notifications.ID_ONGOING))
    }

    @Test
    fun theEndOfAnOldServiceDoesNotEndTheNewOne() {
        controller(EngineReadiness.Ready)
        idle()
        val old = build(ACTION_RESTORE)
        old.create()
        old.startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertFalse(TetherService.running)
        build(ACTION_START).create()
        assertTrue(TetherService.running)
        old.destroy()
        assertTrue("Android destroys the old one after the new one started", TetherService.running)
    }

    @Test
    fun theTileSendsWhatItShows() {
        controller(EngineReadiness.Ready)
        idle()
        drainStarted()
        val tile = Robolectric.buildService(TetherTileService::class.java).create().get()
        // SystemUI keeps what the tile showed, also for a new app process not restored yet.
        tile.qsTile.state = Tile.STATE_ACTIVE
        tile.onClick()
        assertEquals(ACTION_STOP, shadowOf(app).nextStartedService.action)
        tile.qsTile.state = Tile.STATE_INACTIVE
        tile.onClick()
        assertEquals(ACTION_START, shadowOf(app).nextStartedService.action)
    }

    @Test
    fun openingTheAppStartsNoServiceForTetheringStartedElsewhere() {
        val engine = FakeEngine().apply { push(servingStatus()) }
        val controller = controller(EngineReadiness.Ready, engine = engine)
        idle()
        assertTrue(controller.state.value.serving && !controller.state.value.armed)
        drainStarted()
        ActivityScenario.launch(MainActivity::class.java).use {
            idle()
            assertNull(shadowOf(app).nextStartedService)
        }
    }

    @Test
    fun openingTheAppBringsBackTheServiceOfAWaitingProfile() {
        controller(EngineReadiness.ShizukuNotRunning, Settings(loaded = true, armedProfileId = "preset-car", armedServed = true, armedInterface = "eth0"))
        idle()
        drainStarted()
        ActivityScenario.launch(MainActivity::class.java).use {
            idle()
            assertNotNull("Android ended the service with the app; the app in front starts it again", shadowOf(app).nextStartedService)
        }
    }

    private companion object {
        const val ACTION_TOGGLE = "io.github.oytuncagil.ethertether.action.TOGGLE"
        const val ACTION_RESTORE = "io.github.oytuncagil.ethertether.action.RESTORE"
        const val ACTION_START = "io.github.oytuncagil.ethertether.action.START"
        const val ACTION_STOP = "io.github.oytuncagil.ethertether.action.STOP"
    }
}
