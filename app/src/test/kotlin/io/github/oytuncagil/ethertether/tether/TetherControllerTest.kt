// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import io.github.oytuncagil.ethertether.R
import io.github.oytuncagil.ethertether.backend.EngineReadiness
import io.github.oytuncagil.ethertether.backend.EngineUnavailable
import io.github.oytuncagil.ethertether.backend.UnavailableReason
import io.github.oytuncagil.ethertether.data.BootMark
import io.github.oytuncagil.ethertether.data.EventLog
import io.github.oytuncagil.ethertether.data.LogLevel
import io.github.oytuncagil.ethertether.data.ProfileStore
import io.github.oytuncagil.ethertether.data.Settings
import io.github.oytuncagil.ethertether.engine.FailureReason
import io.github.oytuncagil.ethertether.engine.InterfaceInfo
import io.github.oytuncagil.ethertether.engine.Outcome
import io.github.oytuncagil.ethertether.engine.ServingScope
import io.github.oytuncagil.ethertether.model.Ipv4Address
import io.github.oytuncagil.ethertether.model.Ipv4Subnet
import io.github.oytuncagil.ethertether.model.ProfileList
import io.github.oytuncagil.ethertether.testing.FakeEngine
import io.github.oytuncagil.ethertether.testing.FakeProfiles
import io.github.oytuncagil.ethertether.testing.FakeSettings
import io.github.oytuncagil.ethertether.testing.idleStatus
import io.github.oytuncagil.ethertether.testing.noAdapterStatus
import io.github.oytuncagil.ethertether.testing.servingStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TetherControllerTest {
    private val engine = FakeEngine()
    private val profiles = FakeProfiles()
    private var readiness: EngineReadiness = EngineReadiness.Ready
    private var foregroundStarts = 0
    private val alerts = mutableListOf<WatchdogEvent>()
    private val alertProfiles = mutableListOf<String?>()

    private var settingsStore = FakeSettings()
    private val log = EventLog(file = null) { 0L }
    private var phoneNetworks = emptyList<Ipv4Subnet>()
    private var limits = TetherLimits()
    private var bootMark: BootMark? = BootMark(count = 5, startedAtMs = 1_000_000)

    private fun TestScope.controller(settings: Settings = Settings(loaded = true), store: ProfileStore = profiles) = TetherController(
        engine = engine,
        readinessCheck = { readiness },
        profiles = store,
        settings = FakeSettings(settings).also { settingsStore = it },
        log = log,
        foreground = { foregroundStarts++ },
        alerts = { event, profileId ->
            alerts += event
            alertProfiles += profileId
        },
        scope = backgroundScope,
        boot = { bootMark },
        phoneNetworks = { phoneNetworks },
        limits = { limits },
    )

    @Test
    fun startServesTheSelectedProfileAndStartsTheForegroundService() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        val state = controller.state.value
        assertTrue(state.serving && state.armed && state.active)
        assertEquals("preset-car", state.profileId)
        assertEquals("169.254.0.42", engine.started.single().phoneAddress)
        assertEquals(1, foregroundStarts)
        assertTrue(engine.watching)
    }

    @Test
    fun anAddressRangeThePhoneUsesIsLoggedButStillStarted() = runTest {
        // The car preset is 169.254.0.42/16; a link-local network on Wi-Fi overlaps it.
        phoneNetworks = listOf(Ipv4Subnet.of(Ipv4Address.parse("169.254.10.1")!!, 16))
        val controller = controller()
        controller.start()
        runCurrent()
        assertTrue(controller.state.value.serving)
        assertTrue(log.entries.value.any { it.level == LogLevel.WARNING && "overlaps a network the phone uses" in it.message })
    }

    @Test
    fun noOverlapWarningForASeparateRange() = runTest {
        phoneNetworks = listOf(Ipv4Subnet.of(Ipv4Address.parse("192.168.1.20")!!, 24))
        val controller = controller()
        controller.start()
        runCurrent()
        assertTrue(controller.state.value.serving)
        assertFalse(log.entries.value.any { "overlaps" in it.message })
    }

    @Test
    fun startWithoutAdapterIsArmedAndWaiting() = runTest {
        engine.adapterPresent = false
        val controller = controller()
        controller.start()
        runCurrent()
        assertTrue(controller.state.value.waitingForAdapter)
    }

    @Test
    fun startIsRefusedWhenShizukuIsNotReady() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller()
        controller.start()
        assertTrue(engine.started.isEmpty())
        assertEquals(0, foregroundStarts)
        assertEquals(EngineReadiness.ShizukuNotRunning, controller.state.value.readiness)
    }

    @Test
    fun failedStartIsNotArmed() = runTest {
        engine.startOutcome = Outcome.Failed(FailureReason.RESULT_CODE, 12)
        val controller = controller()
        controller.start()
        assertFalse(controller.state.value.armed)
        assertEquals(Outcome.Failed(FailureReason.RESULT_CODE, 12), controller.state.value.lastReport?.outcome)
    }

    @Test
    fun unreachableEngineIsReported() = runTest {
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_TIMEOUT)
        val controller = controller()
        controller.start()
        assertEquals(UnavailableReason.BIND_TIMEOUT, controller.state.value.lastError?.reason)
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun stopDisarmsWithoutAWatchdogAlert() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        controller.stop()
        runCurrent()
        assertFalse(controller.state.value.active)
        assertTrue(alerts.isEmpty())
        assertNull(controller.state.value.event)
    }

    @Test
    fun stoppedOutsideIsReportedAndDisarms() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        engine.push(idleStatus())
        runCurrent()
        assertEquals(WatchdogEvent.STOPPED_OUTSIDE, controller.state.value.event)
        assertEquals(listOf(WatchdogEvent.STOPPED_OUTSIDE), alerts)
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun aStopRightAfterDataSaverWasSwitchedOnNamesDataSaver() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        limits = TetherLimits(dataSaver = true)
        engine.push(idleStatus())
        runCurrent()
        assertEquals(WatchdogEvent.DATA_SAVER, controller.state.value.event)
        assertEquals(listOf(WatchdogEvent.DATA_SAVER), alerts)
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun dataSaverThatWasAlreadyOnIsNotBlamedForAStop() = runTest {
        limits = TetherLimits(dataSaver = true)
        val controller = controller()
        controller.start()
        runCurrent()
        assertTrue("Data Saver never blocks a start", controller.state.value.serving)
        engine.push(idleStatus())
        runCurrent()
        assertEquals(WatchdogEvent.STOPPED_OUTSIDE, controller.state.value.event)
    }

    @Test
    fun aDevicePolicyIsNamedButTheStartIsStillSent() = runTest {
        limits = TetherLimits(restricted = true)
        engine.startOutcome = Outcome.Failed(FailureReason.RESULT_CODE, 3)
        val controller = controller()
        controller.start()
        runCurrent()
        assertEquals("Android decides, not EtherTether", 1, engine.started.size)
        assertTrue(controller.state.value.limits.restricted)
        assertTrue(log.entries.value.any { it.level == LogLevel.WARNING && "DISALLOW_CONFIG_TETHERING" in it.message })
    }

    @Test
    fun adapterRemovedWithoutKeepArmedIsReported() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        engine.push(noAdapterStatus())
        runCurrent()
        assertEquals(WatchdogEvent.ADAPTER_REMOVED, controller.state.value.event)
        assertFalse(controller.state.value.active)
        assertEquals(1, engine.started.size)
    }

    @Test
    fun adapterRemovedWithKeepArmedArmsAgainSilently() = runTest {
        val controller = controller(Settings(loaded = true, keepArmed = true))
        controller.start()
        runCurrent()
        engine.adapterPresent = false
        engine.push(noAdapterStatus())
        runCurrent()
        assertEquals(2, engine.started.size)
        assertTrue(controller.state.value.waitingForAdapter)
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun rearmRetriesWithPausesThenGivesUp() = runTest {
        val controller = controller(Settings(loaded = true, keepArmed = true))
        controller.start()
        runCurrent()
        engine.startOutcome = Outcome.Failed(FailureReason.NO_RESULT)
        engine.push(noAdapterStatus())
        runCurrent()
        assertEquals(2, engine.started.size)
        assertTrue("the service must stay up while re-arming", controller.state.value.active)
        advanceTimeBy(2_001)
        assertEquals(3, engine.started.size)
        advanceTimeBy(4_001)
        assertEquals(4, engine.started.size)
        advanceTimeBy(8_001)
        assertEquals(WatchdogEvent.REARM_FAILED, controller.state.value.event)
        assertFalse(controller.state.value.active)
    }

    @Test
    fun stopDuringRearmEndsTheRetries() = runTest {
        val controller = controller(Settings(loaded = true, keepArmed = true))
        controller.start()
        runCurrent()
        engine.startOutcome = Outcome.Failed(FailureReason.NO_RESULT)
        engine.push(noAdapterStatus())
        runCurrent()
        controller.stop()
        advanceTimeBy(20_000)
        assertEquals(2, engine.started.size)
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun alertsCanBeTurnedOff() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        engine.push(idleStatus())
        runCurrent()
        assertEquals(WatchdogEvent.STOPPED_OUTSIDE, controller.state.value.event)
        assertTrue(alerts.isEmpty())
        controller.dismissEvent()
        assertNull(controller.state.value.event)
    }

    @Test
    fun toggleStartsThenStops() = runTest {
        val controller = controller()
        controller.toggle()
        runCurrent()
        assertTrue(controller.state.value.serving)
        controller.toggle()
        runCurrent()
        assertFalse(controller.state.value.active)
        assertEquals(1, engine.stops)
    }

    @Test
    fun startOfAnotherProfileRunsThatProfile() = runTest {
        val controller = controller()
        controller.start("preset-lab")
        assertEquals("192.168.50.1", engine.started.single().phoneAddress)
        assertEquals("preset-lab", controller.state.value.profileId)
    }

    @Test
    fun aCancelledStartNeverStaysStarting() = runTest {
        engine.startGate = CompletableDeferred()
        val controller = controller()
        val start = backgroundScope.launch { controller.start() }
        runCurrent()
        assertEquals(Operation.STARTING, controller.state.value.operation)
        start.cancel()
        runCurrent()
        assertNull(controller.state.value.operation)
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun stopInterruptsAStartInProgress() = runTest {
        engine.startGate = CompletableDeferred()
        val controller = controller()
        val start = backgroundScope.launch { controller.start() }
        runCurrent()
        controller.stop()
        runCurrent()
        assertTrue("the interrupted start returns normally", start.isCompleted && !start.isCancelled)
        assertEquals(1, engine.stops)
        assertNull(controller.state.value.operation)
        assertFalse(controller.state.value.active)
    }

    @Test
    fun anUnexpectedErrorEndsTheOperationAndIsReported() = runTest {
        engine.startError = IllegalStateException("boom")
        val controller = controller()
        controller.start()
        assertNull(controller.state.value.operation)
        assertFalse(controller.state.value.armed)
        assertEquals(UnavailableReason.DIED, controller.state.value.lastError?.reason)
    }

    @Test
    fun losingShizukuWhileServingMakesTheStateUnknown() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        val state = controller.state.value
        assertTrue(state.statusUnknown)
        assertNull(state.status)
        assertFalse(state.armed)
        assertEquals("preset-car", state.resumeProfileId)
        assertTrue("the service keeps running, so the app is still there when Shizuku returns", state.active && state.waitingToResume)
        assertEquals(EngineReadiness.ShizukuNotRunning, state.readiness)
        readiness = EngineReadiness.Ready
        controller.refreshStatus()
        assertFalse("a status read again ends the unknown state", controller.state.value.statusUnknown)
    }

    @Test
    fun aServingProfileIsWatchedAgainWhenShizukuComesBack() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        runCurrent()
        assertEquals("preset-car", controller.state.value.resumeProfileId)
        assertEquals("the armed profile stays saved while Shizuku is away", "preset-car", settingsStore.settings.value.armedProfileId)
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        val state = controller.state.value
        assertTrue(state.armed && state.serving && !state.statusUnknown)
        assertNull(state.resumeProfileId)
        assertEquals("serving is only watched, never restarted", 1, engine.started.size)
        assertEquals("the notification comes back", 2, foregroundStarts)
        assertEquals("preset-car", settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun aRequestThatWaitedForTheAdapterIsSentAgainWhenShizukuComesBack() = runTest {
        engine.adapterPresent = false
        val controller = controller(Settings(loaded = true, keepArmed = true))
        controller.start("preset-lab")
        runCurrent()
        assertTrue(controller.state.value.waitingForAdapter)
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        val lab = profiles.profiles.value.find("preset-lab")!!.input
        assertEquals("the request is sent again", listOf(lab, lab), engine.started)
        assertTrue(controller.state.value.waitingForAdapter)
        assertNull(controller.state.value.resumeProfileId)
        // Keep armed works again: the adapter comes, goes, and the profile is armed again silently.
        engine.push(servingStatus())
        runCurrent()
        engine.push(noAdapterStatus())
        runCurrent()
        assertEquals("armed again after the adapter was removed", listOf(lab, lab, lab), engine.started)
        assertTrue(controller.state.value.armed)
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun tetheringThatStoppedWhileShizukuWasAwayIsReportedAndNotArmedAgain() = runTest {
        // Without Android's broadcast, the stop shows only when Shizuku returns. Keep armed cannot
        // act while Shizuku is away, so it does not arm afterwards either.
        val controller = controller(Settings(loaded = true, keepArmed = true))
        controller.start("preset-lab")
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.statuses.addLast(idleStatus())
        engine.statuses.addLast(idleStatus())
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals("not sent again", 1, engine.started.size)
        val state = controller.state.value
        assertFalse(state.armed || state.statusUnknown || state.active)
        assertNull(state.resumeProfileId)
        assertEquals(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU, state.event)
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertEquals(listOf<String?>("preset-lab"), alertProfiles)
        runCurrent()
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun aProfileThatServedIsStillReportedWhenShizukuStopsTwiceBeforeItReturns() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        // Shizuku came without EtherTether's permission and stopped again.
        controller.onShizukuBack()
        controller.onShizukuLost()
        runCurrent()
        assertTrue("still saved as serving", settingsStore.settings.value.armedServed)
        readiness = EngineReadiness.Ready
        engine.push(idleStatus())
        controller.onShizukuBack()
        runCurrent()
        assertEquals("not started again", 1, engine.started.size)
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
    }

    @Test
    fun whenShizukuStopsAgainDuringTheResumeTheProfileWaitsForItsNextReturn() = runTest {
        engine.adapterPresent = false
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        readiness = EngineReadiness.Ready
        engine.startGate = CompletableDeferred()
        val back = launch { controller.onShizukuBack() }
        runCurrent()
        assertEquals("the request is being sent again", 2, engine.started.size)
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        back.join()
        val waiting = controller.state.value
        assertEquals("preset-car", waiting.resumeProfileId)
        assertTrue(waiting.statusUnknown && waiting.active)
        assertNull(waiting.operation)
        runCurrent()
        assertEquals("still saved for a restart of the app", "preset-car", settingsStore.settings.value.armedProfileId)
        engine.startGate = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals(3, engine.started.size)
        assertTrue(controller.state.value.armed)
        assertNull(controller.state.value.resumeProfileId)
    }

    @Test
    fun aStatusThatArrivesBeforeTheResumeDecidesKeepsTheServiceRunning() = runTest {
        engine.adapterPresent = false
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        readiness = EngineReadiness.Ready
        // The engine pushes its status as soon as it is bound again, before the resume reads it.
        engine.push(noAdapterStatus())
        runCurrent()
        assertFalse(controller.state.value.statusUnknown)
        assertTrue("still active until the resume has decided", controller.state.value.active)
        controller.onShizukuBack()
        runCurrent()
        assertTrue(controller.state.value.waitingForAdapter)
        assertNull(controller.state.value.resumeProfileId)
        assertEquals(2, engine.started.size)
    }

    @Test
    fun aFailedFirstStatusReadAfterShizukuReturnsIsTriedAgain() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.statusFailures = 1
        engine.statuses.addLast(idleStatus())
        engine.statuses.addLast(idleStatus())
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals("decided on the second read: it stopped meanwhile", listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertEquals(1, engine.started.size)
    }

    @Test
    fun aServedProfileWhoseStatusCannotBeReadIsNotStartedAgain() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_TIMEOUT)
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals("a start could interrupt tethering that still serves", 1, engine.started.size)
        assertNull(controller.state.value.resumeProfileId)
        assertFalse(controller.state.value.armed)
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun aRequestThatServedOnlyWhileShizukuWasAwayIsReportedWhenItStoppedBeforeTheReturn() = runTest {
        engine.adapterPresent = false
        val controller = controller(Settings(loaded = true, keepArmed = true))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        // The adapter is plugged in while Shizuku is away: Android serves the waiting request.
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth1"), sdkInt = 36))
        // Shizuku returns, and the adapter is pulled before the resume reads the engine.
        readiness = EngineReadiness.Ready
        controller.refreshReadiness()
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        assertTrue("Shizuku is back: the engine's status decides", controller.state.value.statusUnknown)
        assertEquals("preset-car", controller.state.value.resumeProfileId)
        assertTrue(alerts.isEmpty())
        controller.onShizukuBack()
        runCurrent()
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertEquals("not sent again, keep armed included", 1, engine.started.size)
        assertNull(controller.state.value.resumeProfileId)
    }

    @Test
    fun aStopWhileShizukuIsAwayIsSentWhenItComesBack() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        val waiting = controller.state.value
        assertTrue(waiting.stopPending && waiting.statusUnknown)
        assertFalse("nothing is armed any more", waiting.active)
        assertTrue("the service stays, so the app is still there to send it", waiting.keepsService)
        assertEquals("the user is told, also with stop alerts off", listOf(WatchdogEvent.STOP_PENDING), alerts)
        assertEquals(0, engine.stops)
        engine.unavailable = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals("the stop is sent now", 1, engine.stops)
        val after = controller.state.value
        assertFalse(after.stopPending || after.statusUnknown || after.serving || after.armed)
        assertFalse("nothing keeps the service any more", after.keepsService)
        assertEquals(1, engine.started.size)
    }

    /** Starts [controller], loses Shizuku and stops: the stop waits for Shizuku. */
    private suspend fun TestScope.stopWhileShizukuIsAway(controller: TetherController) {
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        assertTrue(controller.state.value.stopPending)
        engine.unavailable = null
        readiness = EngineReadiness.Ready
    }

    @Test
    fun aPendingStopThatFailsOnceWhenShizukuReturnsIsTriedAgain() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        stopWhileShizukuIsAway(controller)
        engine.stopFailures = 1
        controller.onShizukuBack()
        runCurrent()
        assertEquals("sent on the second try", 1, engine.stops)
        assertFalse(controller.state.value.stopPending)
    }

    @Test
    fun aPendingStopThatStillFailsWithShizukuRunningIsNotKeptForever() = runTest {
        engine.adapterPresent = false
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        stopWhileShizukuIsAway(controller)
        engine.stopFailures = 2
        controller.onShizukuBack()
        runCurrent()
        advanceTimeBy(3_600_000)
        runCurrent()
        val state = controller.state.value
        assertEquals(0, engine.stops)
        assertFalse("dropped, since Shizuku runs and nothing would send it again", state.stopPending)
        assertFalse("nothing keeps the service or its notification", state.keepsService)
        assertFalse(state.statusUnknown)
    }

    /** Starts [controller] and loses Shizuku; it is back, but its return is not handled yet. */
    private suspend fun TestScope.shizukuJustBack(controller: TetherController) {
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertTrue(controller.state.value.statusUnknown)
        readiness = EngineReadiness.Ready
    }

    @Test
    fun aStopThatFailsJustAfterShizukuReturnedIsTriedAgain() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        shizukuJustBack(controller)
        engine.stopFailures = 1
        controller.stop()
        runCurrent()
        assertEquals("sent on the second try", 1, engine.stops)
        assertFalse(controller.state.value.stopPending)
    }

    @Test
    fun aStopThatFailsWithShizukuRunningNeverWaitsForIt() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        shizukuJustBack(controller)
        engine.stopFailures = 2
        controller.stop()
        runCurrent()
        assertEquals(0, engine.stops)
        assertFalse("Shizuku runs, so the stop does not wait for it", controller.state.value.stopPending)
        assertTrue("and nobody is told that Shizuku is not running", alerts.isEmpty())
    }

    @Test
    fun aPendingStopIsKeptWhenShizukuStopsAgainWhileItIsSent() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        stopWhileShizukuIsAway(controller)
        engine.beforeStop = {
            readiness = EngineReadiness.ShizukuNotRunning
            throw EngineUnavailable(UnavailableReason.DIED, "binder died")
        }
        controller.onShizukuBack()
        runCurrent()
        val again = controller.state.value
        assertEquals(0, engine.stops)
        assertTrue("kept for the next return", again.stopPending && again.statusUnknown && again.keepsService)
        engine.beforeStop = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals(1, engine.stops)
        assertFalse(controller.state.value.keepsService)
    }

    @Test
    fun aStopWhileKeepArmedWaitsToArmAgainWithoutShizukuIsNotUndone() = runTest {
        val controller = controller(Settings(loaded = true, keepArmed = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        // The adapter is removed and Shizuku stops: keep armed waits before its next try.
        readiness = EngineReadiness.ShizukuNotRunning
        engine.push(noAdapterStatus())
        runCurrent()
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        val waiting = controller.state.value
        assertTrue(waiting.stopPending)
        assertNull("the user's stop wins over the re-arm", waiting.resumeProfileId)
        assertEquals(R.string.notification_waiting_shizuku, Notifications.ongoingTitle(waiting))
        // A late report of the loss, while the re-arm still pauses, keeps the profile once more.
        controller.onShizukuLost()
        advanceTimeBy(30_000)
        runCurrent()
        engine.unavailable = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals(1, engine.stops)
        assertEquals("not armed again", 1, engine.started.size)
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun aStopDuringWhichShizukuStopsIsKeptForItsReturn() = runTest {
        engine.adapterPresent = false
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        assertTrue("armed, waiting for the adapter", controller.state.value.armed)
        // Android's broadcast shows nothing serving: it cannot show a request that waits.
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        // Shizuku dies during the stop, before its listener has reported it.
        readiness = EngineReadiness.ShizukuNotRunning
        engine.unavailable = EngineUnavailable(UnavailableReason.DIED, "binder died")
        controller.stop()
        runCurrent()
        val waiting = controller.state.value
        assertTrue(waiting.stopPending && waiting.statusUnknown && waiting.keepsService)
        assertNull("the last status no longer holds", waiting.status)
        assertEquals(listOf(WatchdogEvent.STOP_PENDING), alerts)
        engine.unavailable = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals("Android's waiting request is cancelled now", 1, engine.stops)
        assertFalse(controller.state.value.keepsService)
    }

    @Test
    fun aStopWaitingForShizukuIsSentOnceItsPermissionIsGranted() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        stopWhileShizukuIsAway(controller)
        // Shizuku returns without EtherTether's permission; the user grants it afterwards.
        readiness = EngineReadiness.PermissionRequired
        controller.onShizukuBack()
        runCurrent()
        assertTrue(controller.state.value.stopPending)
        assertEquals(0, engine.stops)
        readiness = EngineReadiness.Ready
        controller.refreshReadiness()
        runCurrent()
        assertEquals("sent although Shizuku's binder did not come again", 1, engine.stops)
        assertFalse(controller.state.value.keepsService)
        controller.refreshReadiness()
        runCurrent()
        assertEquals("sent once", 1, engine.stops)
    }

    @Test
    fun anArmedProfileIsWatchedAgainOnceShizukusPermissionIsGranted() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        readiness = EngineReadiness.PermissionRequired
        controller.onShizukuBack()
        runCurrent()
        assertEquals("preset-car", controller.state.value.resumeProfileId)
        readiness = EngineReadiness.Ready
        controller.refreshReadiness()
        runCurrent()
        val state = controller.state.value
        assertNull(state.resumeProfileId)
        assertTrue(state.armed && state.serving && !state.statusUnknown)
        assertEquals("watched, not started again", 1, engine.started.size)
    }

    /**
     * Starts [controller] serving, then stops it: the stop reaches Android, which reports the end,
     * but Shizuku dies before it answers. With [lostFirst], Shizuku's listener reports the loss
     * before the broadcast.
     */
    private suspend fun TestScope.stopThatAndroidEndsWhileShizukuDies(controller: TetherController, lostFirst: Boolean) {
        controller.start()
        runCurrent()
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        assertTrue(controller.state.value.serving)
        engine.beforeStop = {
            readiness = EngineReadiness.ShizukuNotRunning
            engine.unavailable = EngineUnavailable(UnavailableReason.DIED, "binder died")
            if (lostFirst) controller.onShizukuLost()
            controller.onSystemTethering(SystemTethering(sdkInt = 36))
        }
        controller.stop()
        runCurrent()
    }

    @Test
    fun aStopThatAndroidReportsDoneIsNotKeptWhenShizukuDiesDuringIt() = runTest {
        listOf(false, true).forEach { lostFirst ->
            alerts.clear()
            engine.beforeStop = null
            engine.unavailable = null
            readiness = EngineReadiness.Ready
            val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
            stopThatAndroidEndsWhileShizukuDies(controller, lostFirst)
            val state = controller.state.value
            assertFalse("nothing is left to stop (lost first: $lostFirst)", state.stopPending)
            assertFalse("Android's broadcast shows that nothing serves (lost first: $lostFirst)", state.statusUnknown)
            assertFalse(state.keepsService)
            assertTrue("nobody is told that a stop waits (lost first: $lostFirst)", alerts.isEmpty())
        }
    }

    @Test
    fun aPendingStopThatAndroidReportsDoneWhileItIsSentIsNotKept() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        assertTrue(controller.state.value.stopPending)
        engine.unavailable = null
        readiness = EngineReadiness.Ready
        // Shizuku is back and the engine reports tethering still on. The stop reaches Android,
        // which reports the end, but Shizuku dies again before it answers.
        engine.beforeStop = {
            controller.onStatus(servingStatus())
            readiness = EngineReadiness.ShizukuNotRunning
            engine.unavailable = EngineUnavailable(UnavailableReason.DIED, "binder died")
            controller.onSystemTethering(SystemTethering(sdkInt = 36))
        }
        controller.onShizukuBack()
        runCurrent()
        val state = controller.state.value
        assertFalse("nothing is left to send", state.stopPending)
        assertFalse(state.statusUnknown)
        assertFalse(state.keepsService)
    }

    @Test
    fun aPendingStopThatAndroidEndsWhileItIsSentIsNotKeptAgain() = runTest {
        engine.adapterPresent = false
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        stopWhileShizukuIsAway(controller)
        assertNull("the request only waited for the adapter", controller.state.value.systemServing)
        // While the stop is sent, Shizuku dies again, and the adapter serves for a moment before
        // Android reports the end.
        engine.beforeStop = {
            readiness = EngineReadiness.ShizukuNotRunning
            engine.unavailable = EngineUnavailable(UnavailableReason.DIED, "binder died")
            controller.onShizukuLost()
            controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
            controller.onSystemTethering(SystemTethering(sdkInt = 36))
        }
        controller.onShizukuBack()
        runCurrent()
        assertFalse("the broadcast ended the wait", controller.state.value.stopPending)
        assertFalse(controller.state.value.keepsService)
    }

    @Test
    fun aStopThatWaitsForShizukuStartsTheServiceWhenItDoesNotRun() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        // Tethering started elsewhere: home offers Stop, and no service runs.
        engine.push(servingStatus())
        runCurrent()
        assertTrue(controller.state.value.serving)
        assertEquals(0, foregroundStarts)
        engine.beforeStop = {
            readiness = EngineReadiness.ShizukuNotRunning
            engine.unavailable = EngineUnavailable(UnavailableReason.DIED, "binder died")
        }
        controller.stop()
        runCurrent()
        assertTrue(controller.state.value.stopPending)
        assertEquals("the service is started to keep the app until the stop is sent", 1, foregroundStarts)
    }

    @Test
    fun aResumeThatAndroidReportsEndedWhileShizukuStopsAgainDoesNotWaitAgain() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        readiness = EngineReadiness.Ready
        // While the resume reads the status, Shizuku stops again and Android reports the end.
        engine.beforeStatus = {
            engine.beforeStatus = null
            readiness = EngineReadiness.ShizukuNotRunning
            engine.unavailable = EngineUnavailable(UnavailableReason.BIND_TIMEOUT)
            controller.onShizukuLost()
            controller.onSystemTethering(SystemTethering(sdkInt = 36))
        }
        controller.onShizukuBack()
        runCurrent()
        val state = controller.state.value
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertNull("the end is not undone", state.resumeProfileId)
        assertFalse(state.statusUnknown)
        assertFalse(state.keepsService)
    }

    @Test
    fun aStopWhileShizukuIsAwayNeverLetsTheServiceEndBeforeItIsSent() = runTest {
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        // Every state the service could render, in order, from the moment the user stops.
        val seen = mutableListOf<TetherState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.state.collect { seen += it } }
        controller.stop()
        runCurrent()
        assertTrue("the stop is pending", seen.last().stopPending)
        assertTrue("no state in between lets the service stop: $seen", seen.all { it.keepsService })
    }

    @Test
    fun aStartWhileTheResumeReadsTheProfilesWins() = runTest {
        val gated = GatedProfiles(profiles)
        val controller = controller(store = gated)
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        readiness = EngineReadiness.Ready
        val back = launch { controller.onShizukuBack() }
        runCurrent()
        // The resume waits for the stored profiles; meanwhile the user starts another profile.
        controller.start("preset-lab")
        runCurrent()
        gated.gate.complete(Unit)
        back.join()
        val car = profiles.profiles.value.find("preset-car")!!.input
        val lab = profiles.profiles.value.find("preset-lab")!!.input
        assertEquals(listOf(car, lab), engine.started)
        assertEquals("preset-lab", controller.state.value.profileId)
        assertTrue(controller.state.value.armed)
    }

    @Test
    fun aStopWhileTheResumeReadsTheProfilesWins() = runTest {
        val gated = GatedProfiles(profiles)
        val controller = controller(store = gated)
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        readiness = EngineReadiness.Ready
        val back = launch { controller.onShizukuBack() }
        runCurrent()
        // The resume waits for the stored profiles; meanwhile the user stops.
        controller.stop()
        runCurrent()
        gated.gate.complete(Unit)
        back.join()
        runCurrent()
        assertEquals(1, engine.started.size)
        assertFalse(controller.state.value.armed)
        assertTrue("no alert for a stop the user made", alerts.isEmpty())
        assertNull(controller.state.value.event)
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun aStopWhileShizukuIsAwayIsNotUndoneWhenItComesBack() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        engine.unavailable = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals(1, engine.started.size)
        assertEquals("the stop asked while Shizuku was away is sent", 1, engine.stops)
        assertFalse(controller.state.value.armed)
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun tetheringStartedElsewhereIsNotArmedWhenShizukuComesBack() = runTest {
        val controller = controller()
        engine.push(servingStatus())
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertNull(controller.state.value.resumeProfileId)
        assertTrue(controller.state.value.statusUnknown)
        assertFalse("nothing armed waits for Shizuku, so the service may stop", controller.state.value.active)
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertTrue(engine.started.isEmpty())
        assertFalse(controller.state.value.armed)
        assertFalse(controller.state.value.statusUnknown)
    }

    @Test
    fun stopWithShizukuGoneMakesTheStateUnknown() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        assertTrue(controller.state.value.statusUnknown)
        assertTrue("sent when Shizuku runs again", controller.state.value.stopPending)
        assertNull(controller.state.value.operation)
    }

    @Test
    fun withoutShizukuAndroidsBroadcastStillShowsServing() = runTest {
        val controller = controller()
        controller.onSystemTethering(SystemTethering(localOnly = listOf("eth0"), sdkInt = 36))
        controller.start()
        runCurrent()
        assertNull("only used while Shizuku is away", controller.state.value.systemServing)
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertEquals("eth0" to ServingScope.LOCAL, controller.state.value.systemServing)
        assertTrue(controller.state.value.statusUnknown)
        readiness = EngineReadiness.Ready
        controller.refreshStatus()
        assertNull("the engine's status replaces it", controller.state.value.systemServing)
    }

    @Test
    fun tetheringThatEndsWhileShizukuIsAwayIsReported() = runTest {
        val controller = controller()
        controller.onSystemTethering(SystemTethering(localOnly = listOf("eth0"), sdkInt = 36))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        val state = controller.state.value
        assertNull(state.systemServing)
        assertFalse("Android's report makes the state known again", state.statusUnknown)
        assertNull("the user or the phone wanted it off: not armed again", state.resumeProfileId)
        assertFalse(state.active)
        assertEquals(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU, state.event)
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertEquals(listOf<String?>("preset-car"), alertProfiles)
        engine.statuses.addLast(idleStatus())
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals("nothing is sent when Shizuku comes back", 1, engine.started.size)
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun theEndOfTetheringEtherTetherDidNotArmIsNotReported() = runTest {
        val controller = controller()
        controller.onSystemTethering(SystemTethering(localOnly = listOf("eth0"), sdkInt = 36))
        engine.push(servingStatus())
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertEquals("eth0" to ServingScope.LOCAL, controller.state.value.systemServing)
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        assertTrue(alerts.isEmpty())
        assertNull(controller.state.value.event)
        assertFalse(controller.state.value.statusUnknown)
    }

    @Test
    fun aStopThatFailedWithoutShizukuIsNotReportedWhenTetheringEnds() = runTest {
        val controller = controller()
        controller.onSystemTethering(SystemTethering(localOnly = listOf("eth0"), sdkInt = 36))
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        assertTrue(controller.state.value.statusUnknown)
        assertEquals("only the note that the stop waits for Shizuku", listOf(WatchdogEvent.STOP_PENDING), alerts)
        // The user then turns tethering off in Android's settings, as home suggests.
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        assertEquals("no stop alert for a stop the user asked for", listOf(WatchdogEvent.STOP_PENDING), alerts)
        assertNull(controller.state.value.event)
        assertFalse(controller.state.value.active)
        assertFalse("the request ended: nothing left to stop", controller.state.value.stopPending)
        engine.unavailable = null
        readiness = EngineReadiness.Ready
        controller.onShizukuBack()
        runCurrent()
        assertEquals(0, engine.stops)
    }

    @Test
    fun anInterfaceWithAnotherNameIsFoundInAndroidsBroadcast() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        // The engine reports a name outside Android's default pattern, as some phones use.
        val lan = servingStatus().copy(serving = "lan0" to ServingScope.LOCAL, interfaces = listOf(InterfaceInfo("lan0", true, true, 1000, emptyList())))
        engine.push(lan)
        runCurrent()
        controller.onSystemTethering(SystemTethering(localOnly = listOf("lan0"), sdkInt = 34))
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertEquals("lan0" to ServingScope.LOCAL, controller.state.value.systemServing)
        controller.onSystemTethering(SystemTethering(sdkInt = 34))
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
    }

    @Test
    fun aRequestThatStartsServingWhileShizukuIsAwayIsShown() = runTest {
        engine.adapterPresent = false
        val controller = controller()
        controller.start()
        runCurrent()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertNull(controller.state.value.systemServing)
        // The adapter is plugged in: Android serves the pending request without Shizuku.
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth1"), sdkInt = 36))
        assertEquals("eth1" to ServingScope.GLOBAL, controller.state.value.systemServing)
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun androidsBroadcastIsIgnoredWhileShizukuRuns() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        assertNull(controller.state.value.systemServing)
        assertNull(controller.state.value.event)
        assertTrue(controller.state.value.serving)
    }

    @Test
    fun losingShizukuWhileOffChangesNothing() = runTest {
        val controller = controller()
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        assertFalse(controller.state.value.statusUnknown)
    }

    @Test
    fun theArmedProfileIsSavedAndClearedOnStop() = runTest {
        val controller = controller()
        controller.start("preset-lab")
        runCurrent()
        assertEquals("preset-lab", settingsStore.settings.value.armedProfileId)
        controller.stop()
        runCurrent()
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun afterTheAppEndedAServingProfileIsWatchedAgainWithoutARestart() = runTest {
        engine.push(servingStatus())
        val controller = controller(Settings(loaded = true, armedProfileId = "preset-car"))
        runCurrent()
        val state = controller.state.value
        assertTrue(state.armed && state.serving)
        assertEquals("preset-car", state.profileId)
        assertTrue("serving is only watched, never restarted", engine.started.isEmpty())
        assertEquals("started as the restore begins, asked again as it watches (then a no-op)", 2, foregroundStarts)
    }

    @Test
    fun aProfileWatchedAgainAfterTheAppEndedStillNamesDataSaver() = runTest {
        engine.push(servingStatus())
        val controller = controller(Settings(loaded = true, armedProfileId = "preset-car"))
        runCurrent()
        assertTrue(controller.state.value.armed)
        limits = TetherLimits(dataSaver = true)
        engine.push(idleStatus())
        runCurrent()
        assertEquals(WatchdogEvent.DATA_SAVER, controller.state.value.event)
    }

    @Test
    fun afterTheAppEndedAnArmedProfileThatNoLongerServesIsArmedAgain() = runTest {
        engine.adapterPresent = false
        engine.push(noAdapterStatus())
        val controller = controller(Settings(loaded = true, armedProfileId = "preset-car"))
        runCurrent()
        assertEquals(1, engine.started.size)
        assertTrue(controller.state.value.waitingForAdapter)
    }

    @Test
    fun theSavedStateRecordsWhatANewProcessNeeds() = runTest {
        val controller = controller()
        controller.start()
        runCurrent()
        val serving = settingsStore.settings.value
        assertEquals("preset-car", serving.armedProfileId)
        assertTrue(serving.armedServed)
        assertEquals("eth0", serving.armedInterface)
        assertEquals(bootMark, serving.savedBoot)
        readiness = EngineReadiness.ShizukuNotRunning
        controller.onShizukuLost()
        runCurrent()
        val away = settingsStore.settings.value
        assertEquals("still saved while Shizuku is away", "preset-car", away.armedProfileId)
        assertTrue(away.armedServed)
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        val stopping = settingsStore.settings.value
        assertNull(stopping.armedProfileId)
        assertTrue("the stop that waits is saved too", stopping.stopPending)
        assertTrue("with what Android reported serving", stopping.armedServed)
        assertEquals("eth0", stopping.armedInterface)
    }

    @Test
    fun aProfileThatServedButStoppedWhileTheAppWasEndedIsNotArmedAgain() = runTest {
        // Shizuku ended (tethering with it), Android ended the app, and Shizuku started it again.
        val controller = controller(saved(served = true))
        runCurrent()
        assertTrue("a request that served is not sent again", engine.started.isEmpty())
        assertFalse(controller.state.value.armed)
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertEquals(listOf<String?>("preset-car"), alertProfiles)
        assertNull(settingsStore.settings.value.armedProfileId)
        assertFalse(settingsStore.settings.value.armedServed)
    }

    @Test
    fun aRestoredProfileWaitsForShizukuAndIsReportedWhenItStoppedMeanwhile() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller(saved(served = true))
        runCurrent()
        val waiting = controller.state.value
        assertTrue(waiting.statusUnknown && waiting.keepsService)
        assertEquals("preset-car", waiting.resumeProfileId)
        assertEquals("the notification comes back while it waits", 1, foregroundStarts)
        assertEquals("kept until Shizuku is back", "preset-car", settingsStore.settings.value.armedProfileId)
        readiness = EngineReadiness.Ready
        controller.refreshReadiness()
        runCurrent()
        assertTrue(engine.started.isEmpty())
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertFalse(controller.state.value.keepsService)
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun aRestoredProfileThatStillServesIsWatchedOnceShizukuIsBack() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        // Not Android's default Ethernet name: only the saved interface finds it.
        val controller = controller(saved(served = true, iface = "lan3"))
        controller.onSystemTethering(SystemTethering(tethered = listOf("lan3"), sdkInt = 36))
        runCurrent()
        assertEquals("the saved interface finds it in the broadcast", "lan3" to ServingScope.GLOBAL, controller.state.value.systemServing)
        readiness = EngineReadiness.Ready
        engine.current = servingStatus()
        controller.refreshReadiness()
        runCurrent()
        val state = controller.state.value
        assertTrue(state.armed && state.serving)
        assertTrue("serving is only watched, never restarted", engine.started.isEmpty())
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun aRestoredProfileThatAndroidReportsStoppedBeforeShizukuIsBackIsNotArmedAgain() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller(saved(served = true))
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        runCurrent()
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        runCurrent()
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertFalse(controller.state.value.keepsService)
        readiness = EngineReadiness.Ready
        controller.refreshReadiness()
        runCurrent()
        assertTrue(engine.started.isEmpty())
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun whenAndroidAlreadyReportsTheEndAtTheRestoreNothingWaits() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller(saved(served = true))
        // The sticky broadcast arrives as the app starts, before the saved state is read.
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        runCurrent()
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
        assertFalse(controller.state.value.keepsService)
        assertEquals("nothing to wait for, so no notification", 0, foregroundStarts)
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun aRestoredRequestThatWaitedForTheAdapterIsSentAgainOnceShizukuIsBack() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        engine.adapterPresent = false
        val controller = controller(saved(served = false))
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        runCurrent()
        assertTrue("nothing served, so the broadcast ends nothing", controller.state.value.keepsService)
        assertTrue(alerts.isEmpty())
        readiness = EngineReadiness.Ready
        engine.current = noAdapterStatus()
        controller.refreshReadiness()
        runCurrent()
        assertEquals(1, engine.started.size)
        assertTrue(controller.state.value.waitingForAdapter)
    }

    @Test
    fun aStopThatWaitedIsSentByTheNewProcess() = runTest {
        engine.current = servingStatus()
        val controller = controller(saved(profile = null, served = true, stopPending = true))
        runCurrent()
        assertEquals(1, engine.stops)
        val state = controller.state.value
        assertFalse(state.stopPending || state.statusUnknown || state.keepsService)
        assertTrue(engine.started.isEmpty())
        assertFalse(settingsStore.settings.value.stopPending)
    }

    @Test
    fun aStopThatWaitsForShizukuInTheNewProcessKeepsTheNotification() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller(saved(profile = null, served = true, stopPending = true))
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        runCurrent()
        assertTrue(controller.state.value.stopPending && controller.state.value.keepsService)
        assertEquals(1, foregroundStarts)
        readiness = EngineReadiness.Ready
        engine.current = servingStatus()
        controller.refreshReadiness()
        runCurrent()
        assertEquals(1, engine.stops)
        assertFalse(controller.state.value.stopPending)
    }

    @Test
    fun aStopThatWaitedIsNotNeededWhenAndroidReportsTheEnd() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller(saved(profile = null, served = true, stopPending = true))
        controller.onSystemTethering(SystemTethering(sdkInt = 36))
        runCurrent()
        assertFalse(controller.state.value.keepsService)
        assertTrue("the user stopped it, so no alert", alerts.isEmpty())
        assertFalse(settingsStore.settings.value.stopPending)
        readiness = EngineReadiness.Ready
        controller.refreshReadiness()
        runCurrent()
        assertEquals(0, engine.stops)
    }

    @Test
    fun nothingIsRestoredAfterThePhoneRestarted() = runTest {
        engine.current = idleStatus()
        val controller = controller(saved(served = true, stopPending = true).copy(savedBoot = BootMark(4, 1_000_000)))
        runCurrent()
        assertTrue(engine.started.isEmpty())
        assertEquals(0, engine.stops)
        assertFalse(controller.state.value.keepsService)
        assertTrue("the restart ended tethering; start after restart decides alone", alerts.isEmpty())
        assertNull(settingsStore.settings.value.armedProfileId)
        assertFalse(settingsStore.settings.value.stopPending)
    }

    @Test
    fun withoutABootCountTheStartTimeTellsARestart() = runTest {
        bootMark = BootMark(-1, 5_000_000)
        val controller = controller(saved(served = true).copy(savedBoot = BootMark(-1, 1_000_000)))
        runCurrent()
        assertTrue(alerts.isEmpty())
        assertFalse(controller.state.value.keepsService)
    }

    @Test
    fun aStartWhileTheRestoreReadsTheProfilesWins() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val gated = GatedProfiles(profiles)
        val controller = controller(saved(served = true), store = gated)
        runCurrent()
        // The restore waits for the stored profiles; meanwhile Shizuku comes and the user starts.
        readiness = EngineReadiness.Ready
        controller.start("preset-lab")
        runCurrent()
        gated.gate.complete(Unit)
        runCurrent()
        assertEquals("preset-lab", controller.state.value.profileId)
        assertTrue(controller.state.value.armed && controller.state.value.serving)
        assertTrue("the old saved state is not reported", alerts.isEmpty())
        assertEquals("preset-lab", settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun aRestoredRequestThatAndroidReportsServingCountsAsServed() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        // Saved while it waited for the adapter; plugged in while the app was ended.
        val controller = controller(saved(served = false))
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        runCurrent()
        assertTrue("saved as served for the next process", settingsStore.settings.value.armedServed)
        // Pulled before Shizuku is ready, with no broadcast seen yet.
        readiness = EngineReadiness.Ready
        engine.current = idleStatus()
        controller.refreshReadiness()
        runCurrent()
        assertTrue("tethering that stopped is not started again", engine.started.isEmpty())
        assertEquals(listOf(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU), alerts)
    }

    @Test
    fun aStartWhileTheSavedStateLoadsWins() = runTest {
        val controller = controller(Settings())
        // The widget starts the app process; the settings are still being read.
        controller.start()
        runCurrent()
        settingsStore.update { saved(profile = null, served = true, stopPending = true) }
        runCurrent()
        assertEquals("the saved stop does not undo the start", 0, engine.stops)
        assertTrue(controller.state.value.armed && controller.state.value.serving)
        assertFalse(controller.state.value.stopPending)
    }

    @Test
    fun aToggleInANewProcessActsOnTheRestoredState() = runTest {
        engine.current = servingStatus()
        val controller = controller(saved(served = true))
        // The widget still shows "On" from the ended process: its tap means stop.
        controller.toggle()
        runCurrent()
        assertTrue("not started over the tethering that serves", engine.started.isEmpty())
        assertEquals(1, engine.stops)
        assertFalse(controller.state.value.active)
    }

    @Test
    fun aRestoredStopThatMustWaitAgainBringsTheNotification() = runTest {
        engine.current = servingStatus()
        engine.beforeStop = {
            // Shizuku stops just as the restored stop is sent.
            readiness = EngineReadiness.ShizukuNotRunning
            engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        }
        val controller = controller(saved(profile = null, served = true, stopPending = true))
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        runCurrent()
        assertTrue(controller.state.value.stopPending && controller.state.value.keepsService)
        assertEquals("the service keeps the app until Shizuku is back", 1, foregroundStarts)
    }

    @Test
    fun aRestoreStartsTheServiceBeforeItCallsTheEngine() = runTest {
        var startsAtFirstStatus = -1
        engine.beforeStatus = { if (startsAtFirstStatus < 0) startsAtFirstStatus = foregroundStarts }
        engine.current = servingStatus()
        controller(saved(served = true))
        runCurrent()
        assertEquals("allowed now, maybe not after slow engine calls", 1, startsAtFirstStatus)
    }

    @Test
    fun aStopInANewProcessWithoutShizukuWaitsForIt() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        val controller = controller(saved(served = true))
        controller.onSystemTethering(SystemTethering(tethered = listOf("eth0"), sdkInt = 36))
        // The widget's Stop starts the app process; its state is not rebuilt yet.
        controller.stop()
        runCurrent()
        val state = controller.state.value
        assertTrue("kept for Shizuku's return instead of lost", state.stopPending && state.keepsService)
        assertEquals(listOf(WatchdogEvent.STOP_PENDING), alerts)
        assertTrue(settingsStore.settings.value.stopPending)
    }

    @Test
    fun aStopInANewProcessInterruptsTheRestoresStart() = runTest {
        engine.adapterPresent = false
        engine.startGate = CompletableDeferred()
        val controller = controller(saved(served = false))
        runCurrent()
        assertEquals("the restore sends the waiting request again; it hangs", 1, engine.started.size)
        controller.stop()
        runCurrent()
        assertEquals("Stop does not wait for the restore to finish", 1, engine.stops)
        assertFalse(controller.state.value.active)
    }

    @Test
    fun aStopInANewProcessEndsTheRestoredTethering() = runTest {
        engine.current = servingStatus()
        val controller = controller(saved(served = true))
        controller.stop()
        runCurrent()
        assertEquals(1, engine.stops)
        assertTrue(engine.started.isEmpty())
        assertFalse(controller.state.value.active || controller.state.value.keepsService)
        assertTrue("the user stopped it: no alert", alerts.isEmpty())
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    /** The state an earlier app process saved in this boot. */
    private fun saved(profile: String? = "preset-car", served: Boolean, stopPending: Boolean = false, iface: String = "eth0") = Settings(
        loaded = true,
        armedProfileId = profile,
        armedServed = served,
        armedInterface = iface,
        stopPending = stopPending,
        savedBoot = bootMark,
    )

    @Test
    fun aDeletedProfileIsNotRestored() = runTest {
        val controller = controller(Settings(loaded = true, armedProfileId = "gone"))
        runCurrent()
        assertFalse(controller.state.value.armed)
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    @Test
    fun afterARestartTheStartWaitsForShizukuWithoutPolling() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller()
        val shizukuChanges = MutableStateFlow(0)
        val boot = async { controller.startAfterBoot(shizukuChanges, waitMs = 60_000) }
        advanceTimeBy(30_000)
        assertTrue(engine.started.isEmpty())
        readiness = EngineReadiness.Ready
        shizukuChanges.value = 1
        runCurrent()
        assertTrue(boot.await())
        assertTrue(controller.state.value.serving)
    }

    @Test
    fun afterARestartNothingStartsWhenShizukuNeverComes() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller()
        val boot = async { controller.startAfterBoot(MutableStateFlow(0), waitMs = 60_000) }
        advanceTimeBy(61_000)
        assertFalse(boot.await())
        assertTrue(engine.started.isEmpty())
        assertFalse(controller.state.value.active)
    }

    @Test
    fun whileStartAfterRestartWaitsTheStateSaysSo() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller()
        val shizukuChanges = MutableStateFlow(0)
        val boot = async { controller.startAfterBoot(shizukuChanges, waitMs = 60_000) }
        runCurrent()
        assertTrue(controller.state.value.waitingForShizuku)
        readiness = EngineReadiness.Ready
        shizukuChanges.value = 1
        runCurrent()
        assertTrue(boot.await())
        assertFalse(controller.state.value.waitingForShizuku)
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun aStopWhileStartAfterRestartWaitsEndsTheWait() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller()
        val shizukuChanges = MutableStateFlow(0)
        val boot = async { controller.startAfterBoot(shizukuChanges, waitMs = 60_000) }
        runCurrent()
        assertTrue(controller.state.value.waitingForShizuku)
        engine.unavailable = EngineUnavailable(UnavailableReason.BIND_FAILED, "binder haven't been received")
        controller.stop()
        runCurrent()
        assertTrue("Stop ends the wait at once", boot.isCompleted)
        assertFalse("nothing was asked of Android, so no stop waits for Shizuku", controller.state.value.stopPending)
        assertFalse(controller.state.value.keepsService)
        engine.unavailable = null
        assertFalse("the notification ends at once", controller.state.value.waitingForShizuku)
        assertFalse(boot.await())
        assertFalse("the notification ends", controller.state.value.waitingForShizuku)
        readiness = EngineReadiness.Ready
        shizukuChanges.value = 1
        advanceTimeBy(61_000)
        runCurrent()
        assertTrue("Shizuku's later start does not arm the profile", engine.started.isEmpty())
        assertTrue(alerts.isEmpty())
        assertNull(controller.state.value.event)
    }

    @Test
    fun aStartByTheUserDuringTheWaitIsNotRepeatedOrReportedAfterIt() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        val controller = controller()
        val boot = async { controller.startAfterBoot(MutableStateFlow(0), waitMs = 60_000) }
        runCurrent()
        // Shizuku becomes ready without a change reaching the wait, and the user starts by hand.
        readiness = EngineReadiness.Ready
        controller.start("preset-lab")
        runCurrent()
        advanceTimeBy(61_000)
        assertFalse(boot.await())
        assertEquals(1, engine.started.size)
        assertTrue(alerts.isEmpty())
        assertNull(controller.state.value.event)
    }

    @Test
    fun whenShizukuNeverComesAfterARestartTheUserIsTold() = runTest {
        readiness = EngineReadiness.ShizukuNotRunning
        // Even with the stop alerts turned off: the user turned on start after restart.
        val controller = controller(Settings(loaded = true, alertOnExternalStop = false))
        val boot = async { controller.startAfterBoot(MutableStateFlow(0), waitMs = 60_000) }
        advanceTimeBy(61_000)
        assertFalse(boot.await())
        assertEquals(listOf(WatchdogEvent.SHIZUKU_NOT_STARTED), alerts)
        assertEquals(WatchdogEvent.SHIZUKU_NOT_STARTED, controller.state.value.event)
        assertFalse(controller.state.value.waitingForShizuku)
    }

    @Test
    fun aRestoreCanBeAwaited() = runTest {
        engine.push(servingStatus())
        val controller = controller(Settings(loaded = true, armedProfileId = "preset-car"))
        controller.awaitRestore()
        assertTrue(controller.state.value.armed)
    }

    @Test
    fun nothingToRestoreEndsTheWaitAtOnce() = runTest {
        val controller = controller()
        controller.awaitRestore()
        assertFalse(controller.state.value.armed)
    }

    @Test
    fun manyTogglesFromEverySurfaceNeverLeaveTheControllerBusy() = runTest {
        val controller = controller(Settings(loaded = true, keepArmed = true))
        val random = kotlin.random.Random(7)
        val jobs = (1..80).map { index ->
            backgroundScope.launch {
                when (random.nextInt(5)) {
                    0 -> controller.start()
                    1 -> controller.stop()
                    2 -> controller.toggle()
                    3 -> engine.push(if (random.nextBoolean()) noAdapterStatus() else idleStatus())
                    else -> controller.refreshStatus()
                }
            }.also { if (index % 10 == 0) runCurrent() }
        }
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(jobs.all { it.isCompleted })
        assertNull("never left busy", controller.state.value.operation)
        controller.stop()
        advanceTimeBy(60_000)
        runCurrent()
        val end = controller.state.value
        assertFalse("a final Stop leaves nothing serving, armed or re-arming", end.active)
        assertNull(settingsStore.settings.value.armedProfileId)
    }

    /** Profiles whose read from storage waits for [gate], as a slow DataStore read would. */
    private class GatedProfiles(private val inner: FakeProfiles) : ProfileStore by inner {
        val gate = CompletableDeferred<Unit>()

        override suspend fun stored(): ProfileList {
            gate.await()
            return inner.stored()
        }
    }
}
