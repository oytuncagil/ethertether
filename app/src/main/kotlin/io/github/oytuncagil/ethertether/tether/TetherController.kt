// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.tether

import io.github.oytuncagil.ethertether.backend.EngineApi
import io.github.oytuncagil.ethertether.backend.EngineReadiness
import io.github.oytuncagil.ethertether.backend.EngineUnavailable
import io.github.oytuncagil.ethertether.backend.UnavailableReason
import io.github.oytuncagil.ethertether.data.BootMark
import io.github.oytuncagil.ethertether.data.EventLog
import io.github.oytuncagil.ethertether.data.LogLevel
import io.github.oytuncagil.ethertether.data.ProfileStore
import io.github.oytuncagil.ethertether.data.SettingsStore
import io.github.oytuncagil.ethertether.engine.EngineReport
import io.github.oytuncagil.ethertether.engine.EngineStatus
import io.github.oytuncagil.ethertether.engine.Outcome
import io.github.oytuncagil.ethertether.model.Ipv4Subnet
import io.github.oytuncagil.ethertether.model.Profile
import io.github.oytuncagil.ethertether.model.ValidationResult
import io.github.oytuncagil.ethertether.model.ValidationWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps the foreground service running while it is needed ([TetherState.keepsService]). */
fun interface ForegroundControl {
    /** Starts the foreground service if it is not running; it stops itself when nothing needs it. */
    fun ensureRunning()
}

/** Tells the user about watchdog events outside the app. */
fun interface Alerts {
    /** Shows [event] for the profile with [profileId]. */
    fun show(event: WatchdogEvent, profileId: String?)
}

/**
 * The one place that starts and stops tethering for the app, the notification, the tile, the
 * widget and the boot receiver. It keeps the request armed when the user wants that and watches
 * for tethering that stops without EtherTether (the watchdog). Operations run one at a time.
 */
class TetherController(
    private val engine: EngineApi,
    private val readinessCheck: () -> EngineReadiness,
    private val profiles: ProfileStore,
    private val settings: SettingsStore,
    private val log: EventLog,
    private val foreground: ForegroundControl,
    private val alerts: Alerts,
    private val scope: CoroutineScope,
    private val rearmDelaysMs: List<Long> = listOf(2_000, 4_000, 8_000),
    private val boot: () -> BootMark? = { null },
    private val phoneNetworks: () -> List<Ipv4Subnet> = { emptyList() },
    private val limits: () -> TetherLimits = { TetherLimits() },
) {
    private val mutableState = MutableStateFlow(TetherState())
    private val mutex = Mutex()
    private var watching = false

    /** Changes with every start and stop by the user, so a running re-arm knows it is outdated. */
    @Volatile
    private var generation = 0

    /** The start in progress, so Stop can interrupt it instead of waiting for it. */
    @Volatile
    private var runningStart: Job? = null

    /** Start after restart's wait for Shizuku, so Stop can end it. */
    @Volatile
    private var bootWait: Job? = null

    /** Completes once the profile armed before the app ended was restored, or found nothing to restore. */
    private val restoreDone = CompletableDeferred<Unit>()

    /** Completes once the saved state was rebuilt (or not), before the restore resumes it. */
    private val restoreRebuilt = CompletableDeferred<Unit>()

    /** Android's latest broadcast of the tethered interfaces, read while Shizuku is away. */
    @Volatile
    private var system: SystemTethering? = null

    /** The Ethernet interface the engine reported last, to find it in [system]. */
    @Volatile
    private var lastInterface: String? = null

    /** [limits] at the last start, to tell whether Data Saver was switched on since. */
    @Volatile
    private var limitsAtStart: TetherLimits? = null

    /** The current state. */
    val state: StateFlow<TetherState> = mutableState.asStateFlow()

    init {
        scope.launch { engine.statusUpdates.collect(::onStatus) }
        // Taken now, not when the restore runs: a start or stop from the moment the app exists wins.
        val restoreToken = generation
        scope.launch {
            try {
                restoreArmed(restoreToken)
            } finally {
                restoreRebuilt.complete(Unit)
                restoreDone.complete(Unit)
            }
            rememberArmed()
        }
    }

    /** Waits until the profile armed before the app ended was restored (after an app update, for example). */
    suspend fun awaitRestore() = restoreDone.await()

    /**
     * Checks Shizuku and the [TetherLimits] again; returns Shizuku's readiness. Call when Shizuku's
     * binder came or went, or its permission may have changed. Shizuku can become ready without its
     * binder coming again, when the permission is granted after it returned, for example: if the
     * state still waits for Shizuku then (a stop to send, a profile to resume, a state to read),
     * [onShizukuBack] runs too.
     */
    fun refreshReadiness(): EngineReadiness = checkReadiness(followUp = true)

    private fun checkReadiness(followUp: Boolean): EngineReadiness {
        val readiness = readinessCheck()
        val now = limits()
        var back = false
        mutableState.update {
            back = readiness == EngineReadiness.Ready && it.readiness != EngineReadiness.Ready &&
                (it.statusUnknown || it.stopPending || it.resumeProfileId != null)
            it.copy(readiness = readiness, limits = now)
        }
        // Launched, not called: many callers hold the lock that onShizukuBack takes.
        if (back && followUp) scope.launch { onShizukuBack() }
        return readiness
    }

    /**
     * After a reboot Shizuku may need a while (or the user) to start: waits up to [waitMs] for it,
     * checking again on every change in [shizukuChanges] (no polling), then starts. False when
     * Shizuku did not become ready in time, or when the user started or stopped in the meantime
     * (Stop ends the wait at once).
     */
    suspend fun startAfterBoot(shizukuChanges: Flow<Int>, waitMs: Long): Boolean {
        log.info(TAG, "boot: waiting for Shizuku")
        val token = generation
        mutableState.update { it.copy(waitingForShizuku = true) }
        val ready = try {
            coroutineScope {
                val wait = async { withTimeoutOrNull(waitMs) { shizukuChanges.first { refreshReadiness() == EngineReadiness.Ready } } }
                bootWait = wait
                wait.await()
            }
        } catch (e: CancellationException) {
            // Ended by Stop: carry on unless the caller itself was cancelled.
            if (!currentCoroutineContext().isActive) throw e
            log.info(TAG, "boot: stopped while waiting for Shizuku; not starting")
            return false
        } finally {
            bootWait = null
            mutableState.update { it.copy(waitingForShizuku = false) }
        }
        if (token != generation) {
            log.info(TAG, "boot: started or stopped in the meantime; not starting")
            return false
        }
        if (ready == null) {
            log.warn(TAG, "boot: Shizuku did not become ready; not starting")
            mutableState.update { it.copy(event = WatchdogEvent.SHIZUKU_NOT_STARTED) }
            // Part of start after restart, which the user turned on, so not behind the switch for stop alerts.
            alerts.show(WatchdogEvent.SHIZUKU_NOT_STARTED, profiles.profiles.value.selected?.id)
            return false
        }
        log.info(TAG, "boot: Shizuku ready")
        start()
        return true
    }

    /** Starts the profile with [profileId], or the selected profile. */
    suspend fun start(profileId: String? = null) {
        val list = profiles.profiles.value
        val profile = profileId?.let(list::find) ?: list.selected ?: return
        mutex.withLock {
            generation++
            mutableState.update { it.copy(stopPending = false) }
            interruptibleStart(profile, reason = "start")
            // Only now: a profile waiting to be resumed keeps the service until the start has
            // taken over, and onShizukuBack, waiting for the lock, sees that the user started.
            mutableState.update { it.copy(resumeProfileId = null) }
        }
    }

    /**
     * Stops tethering and disarms. A start in progress, or start after restart's wait for Shizuku,
     * is ended first. In a new app process it acts on the saved state once rebuilt, so a stop that
     * cannot reach Android still waits for Shizuku instead of being lost.
     */
    suspend fun stop() {
        restoreRebuilt.await()
        generation++
        runningStart?.let {
            log.info(TAG, "stop: interrupting the start in progress")
            it.cancel()
        }
        bootWait?.let {
            log.info(TAG, "stop: ending the wait for Shizuku after the restart")
            it.cancel()
        }
        mutex.withLock {
            val before = state.value
            mutableState.update { it.copy(armed = false, resumeProfileId = null, stopPending = false, operation = Operation.STOPPING) }
            var report: EngineReport? = null
            var pending = false
            var ended = false
            try {
                report = call { engine.stop() }
                if (report == null && before.statusUnknown && refreshReadiness() == EngineReadiness.Ready) {
                    // Shizuku has just come back and may still be bringing the engine up: once more.
                    report = call { engine.stop() }
                }
                // Shizuku is away: Android's tethering, serving or waiting, goes on. The stop is
                // kept for Shizuku's return, and the service stays to send it, unless Android's
                // broadcast shows that the tethering ended meanwhile. With Shizuku running, a
                // failed stop is not kept: the state read next shows what still runs.
                val request = before.serving || before.armed || before.rearming || before.resumeProfileId != null || before.statusUnknown
                ended = report == null && endedPerBroadcast(before)
                pending = report == null && request && !ended && refreshReadiness() != EngineReadiness.Ready
            } finally {
                // One step, so the service never sees a moment with nothing to keep it running.
                // The user's stop wins, also over a re-arm that the loss of Shizuku kept meanwhile.
                mutableState.update { it.withPendingStop(pending, ended).copy(operation = null, lastReport = report ?: it.lastReport, resumeProfileId = null) }
            }
            log.info(TAG, "stop: ${report?.outcome ?: "engine unavailable"}")
            if (ended) log.info(TAG, "stop: Android reports Ethernet tethering stopped")
            if (pending) {
                log.warn(TAG, "stop: Shizuku is away; the stop is sent when it runs again")
                // A Stop from home may find no service, for tethering started elsewhere: the app
                // must stay to send it.
                foreground.ensureRunning()
                alerts.show(WatchdogEvent.STOP_PENDING, state.value.profileId)
            }
            readStatus(clearError = false)
        }
    }

    /** Shizuku's binder died: re-check it, and stop trusting a state that can no longer be read. */
    fun onShizukuLost() {
        refreshReadiness()
        markUnknown()
    }

    /**
     * Shizuku's binder came (back): reads the real state, which also ends an "unknown" state. A
     * profile that was armed when Shizuku stopped is watched again if Android still serves it. A
     * request that still waited for the adapter is sent again; tethering that served but stopped
     * in the meantime is reported instead. A stop that waited for Shizuku is sent first.
     */
    suspend fun onShizukuBack() = resumeWaiting(reason = "Shizuku back", whileAway = "Shizuku was away")

    /** [onShizukuBack], also for a new app process that found a saved state ([restoreArmed]). */
    private suspend fun resumeWaiting(reason: String, whileAway: String) {
        if (checkReadiness(followUp = false) != EngineReadiness.Ready) return
        // Under the lock, so a stop that is just deciding to wait for Shizuku is sent too.
        sendPendingStop(reason)
        val resumeId = state.value.resumeProfileId ?: return readStatus(clearError = true)
        val profile = profiles.stored().find(resumeId)
        mutex.withLock {
            // The user may have started or stopped in the meantime; then that wins.
            if (state.value.resumeProfileId != resumeId) return@withLock
            if (profile == null) {
                log.warn(TAG, "$reason: profile $resumeId is gone, not arming it again")
            } else {
                resumeLocked(profile, reason = reason, servedBefore = state.value.resumeServed, whileAway = whileAway)
            }
            if (profile == null || refreshReadiness() == EngineReadiness.Ready) {
                mutableState.update { it.copy(resumeProfileId = null) }
            } else if (state.value.resumeProfileId == resumeId) {
                // Shizuku stopped again during the resume: the profile waits for its next return,
                // unless Android's broadcast reported the end of tethering meanwhile and so ended
                // the wait (nothing else changes it while the lock is held).
                markUnknown(resume = resumeId)
            }
        }
        readStatus(clearError = true)
    }

    /**
     * Sends the stop the user asked for while Shizuku was away, unless a start or stop came since.
     * It is kept only when Shizuku is away again and Android's broadcast has not ended the
     * tethering meanwhile; with Shizuku running, a stop that still fails is dropped, and the state
     * read next shows what still runs.
     */
    private suspend fun sendPendingStop(reason: String) = mutex.withLock {
        val before = state.value
        if (!before.stopPending) return@withLock
        log.info(TAG, "$reason: sending the stop asked while Shizuku was away")
        var report = call { engine.stop() }
        if (report == null && refreshReadiness() == EngineReadiness.Ready) {
            // A Shizuku that just started may still be bringing the engine up: once more.
            report = call { engine.stop() }
        }
        log.info(TAG, "stop: ${report?.outcome ?: "engine unavailable"}")
        // A broadcast that ended the tethering during the send has also ended the wait.
        val ended = report == null && endedPerBroadcast(before)
        val keep = report == null && state.value.stopPending && !ended && refreshReadiness() != EngineReadiness.Ready
        if (ended) {
            log.info(TAG, "$reason: Android reports Ethernet tethering stopped")
        } else if (report == null && !keep) {
            log.warn(TAG, "$reason: the stop asked while Shizuku was away failed; it is not kept")
        }
        // The stop wins over a profile that a later loss of Shizuku kept for its return.
        mutableState.update { it.withPendingStop(keep, ended).copy(lastReport = report ?: it.lastReport, resumeProfileId = null) }
    }

    /**
     * True when tethering that served in [before] has ended by Android's latest broadcast, which
     * needs no Shizuku. Tethering that only waited for the adapter is not in the broadcast, so the
     * broadcast cannot tell that it ended.
     */
    private fun endedPerBroadcast(before: TetherState): Boolean {
        val served = before.serving || before.systemServing != null
        val latest = system ?: return false
        return served && latest.ethernetServing(lastInterface) == null
    }

    /**
     * This state with a stop that waits for Shizuku when [pending], or without one. A waiting stop
     * makes the state unknown, as Shizuku is away, so Android's broadcast can still end it. When
     * the broadcast has [ended] the tethering, the state is known again: nothing serves.
     */
    private fun TetherState.withPendingStop(pending: Boolean, ended: Boolean = false): TetherState = when {
        ended -> copy(stopPending = false, statusUnknown = false, systemServing = null)
        !pending -> copy(stopPending = false)
        statusUnknown -> copy(stopPending = true)
        else -> copy(stopPending = true, statusUnknown = true, status = null, systemServing = system?.ethernetServing(lastInterface))
    }

    /**
     * Android's broadcast of the tethered interfaces, which needs no Shizuku. While Shizuku is
     * away it shows whether Ethernet tethering still serves. When it reports the end of tethering
     * EtherTether had armed, the user is told, and the profile is not armed again when Shizuku
     * returns, keep armed included: EtherTether did not see why it stopped and cannot tell an
     * adapter removal from a turn-off.
     */
    fun onSystemTethering(update: SystemTethering) {
        system = update
        val before = mutableState.value
        if (!before.statusUnknown) return
        val serving = update.ethernetServing(lastInterface)
        if (serving == before.systemServing) return
        if (serving != null) {
            mutableState.update { it.copy(systemServing = serving, resumeServed = it.resumeServed || it.resumeProfileId != null) }
            log.info(TAG, "Android reports ${serving.first} serving (${serving.second}) while Shizuku is away")
            return
        }
        if (before.readiness == EngineReadiness.Ready) {
            // Shizuku is back and the engine's status follows at once; it decides.
            mutableState.update { it.copy(systemServing = null) }
            return
        }
        // Android reports that nothing serves: the state is known again, and the request ended
        // with it, so a stop asked meanwhile has nothing left to stop.
        var ended: String? = null
        mutableState.update {
            ended = it.resumeProfileId
            it.copy(statusUnknown = false, systemServing = null, resumeProfileId = null, stopPending = false)
        }
        val profileId = ended
        if (profileId == null) {
            log.info(TAG, "Android reports Ethernet tethering stopped while Shizuku is away")
        } else {
            log.info(TAG, "Android reports Ethernet tethering for $profileId stopped while Shizuku is away; not arming it again")
            raise(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU, profileId)
        }
    }

    /**
     * Starts when off, stops when serving or armed: the tile and widget action. A tap may start a
     * new app process, so it waits for [restoreArmed] and decides on the restored state.
     */
    suspend fun toggle() {
        restoreDone.await()
        if (state.value.active) stop() else start()
    }

    /** Reads the status once, for example when a screen opens. */
    suspend fun refreshStatus() = readStatus(clearError = true)

    /** Reads the status after the adapter may have changed, keeping a visible error. */
    suspend fun refreshAdapter() = readStatus(clearError = false)

    /** Reads the status; after a start or stop, [clearError] is false so its error stays visible. */
    private suspend fun readStatus(clearError: Boolean) {
        if (refreshReadiness() != EngineReadiness.Ready) return
        call(clearError) { engine.status() }?.let(::onStatus)
    }

    /** Forgets the last watchdog event, after the user saw it. */
    fun dismissEvent() = mutableState.update { it.copy(event = null) }

    /** [startLocked] in its own job, so [stop] can cancel it; false when it was interrupted. */
    private suspend fun interruptibleStart(profile: Profile, reason: String): Boolean = coroutineScope {
        val job = async { startLocked(profile, reason) }
        runningStart = job
        try {
            job.await()
        } catch (e: CancellationException) {
            // Interrupted by Stop: carry on unless the caller itself was cancelled.
            if (!isActive) throw e
            false
        } finally {
            runningStart = null
        }
    }

    /** Starts [profile]; true when Android accepted it (serving or waiting for the adapter). */
    private suspend fun startLocked(profile: Profile, reason: String): Boolean {
        if (refreshReadiness() != EngineReadiness.Ready) {
            log.warn(TAG, "$reason: Shizuku not ready (${state.value.readiness})")
            return false
        }
        val validation = profile.validate(phoneNetworks())
        if (validation !is ValidationResult.Valid) {
            log.warn(TAG, "$reason: profile ${profile.id} is not valid")
            return false
        }
        if (ValidationWarning.OVERLAPS_PHONE_NETWORK in validation.warnings) {
            // Only a warning: the user may mean it, for example on purpose in an isolated lab.
            log.warn(TAG, "$reason ${profile.id}: the address range overlaps a network the phone uses; devices there may become unreachable")
        }
        // Named in messages only; Android itself decides whether the start is allowed.
        val now = state.value.limits.also { limitsAtStart = it }
        if (now.restricted) log.warn(TAG, "$reason: a device policy does not allow tethering (DISALLOW_CONFIG_TETHERING)")
        if (now.dataSaver) log.info(TAG, "$reason: Data Saver is on")
        foreground.ensureRunning()
        mutableState.update { it.copy(operation = Operation.STARTING, event = null, profileId = profile.id) }
        var report: EngineReport? = null
        try {
            report = call { engine.start(profile.input) }
        } finally {
            // Whatever happened (an answer, an error, a time limit, an interruption), the app is
            // never left "starting". One update, so the service never sees an idle moment between.
            mutableState.update { it.copy(operation = null, armed = report.accepted(), lastReport = report ?: it.lastReport) }
        }
        val ok = report.accepted()
        log.add(if (ok) LogLevel.INFO else LogLevel.ERROR, TAG, "$reason ${profile.id}: ${report?.outcome ?: "engine unavailable"} ${report?.notes.orEmpty()}")
        report?.steps?.forEach { log.info(TAG_ENGINE, "${it.label}: ${it.detail}") }
        readStatus(clearError = false)
        return ok
    }

    private suspend fun <T> call(clearError: Boolean = true, block: suspend () -> T): T? = try {
        if (!watching) {
            engine.watch()
            watching = true
        }
        block().also { if (clearError) mutableState.update { it.copy(lastError = null) } }
    } catch (e: EngineUnavailable) {
        log.error(TAG, "engine unavailable: ${e.reason} ${e.detail}")
        mutableState.update { it.copy(lastError = e) }
        if (refreshReadiness() != EngineReadiness.Ready) markUnknown()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // Not expected; reported like a lost engine instead of ending the operation half way.
        log.error(TAG, "unexpected error: $e")
        mutableState.update { it.copy(lastError = EngineUnavailable(UnavailableReason.DIED, e.toString())) }
        null
    }

    /**
     * After Shizuku stopped, a serving or armed state can no longer be read or changed. An armed
     * profile, or [resume] when given, is kept in [TetherState.resumeProfileId] for [onShizukuBack].
     */
    private fun markUnknown(resume: String? = null) {
        val current = mutableState.value
        if (resume == null && !current.serving && !current.armed && !current.rearming && !current.statusUnknown) return
        log.warn(TAG, "Shizuku stopped: the tethering state is unknown until it runs again")
        generation++
        runningStart?.cancel()
        mutableState.update {
            val armedNow = it.armed || it.rearming
            val keep = if (armedNow) it.profileId else resume ?: it.resumeProfileId
            val serving = system?.ethernetServing(lastInterface)
            val served = when {
                armedNow -> it.serving || serving != null
                keep != null -> it.resumeServed
                else -> false
            }
            it.copy(status = null, armed = false, statusUnknown = true, resumeProfileId = keep, resumeServed = served, systemServing = serving)
        }
    }

    /** Applies a pushed or read status and runs the watchdog. */
    internal fun onStatus(status: EngineStatus) {
        val before = mutableState.value
        (status.serving?.first ?: status.available ?: status.error?.first ?: status.interfaces.firstOrNull()?.name)?.let { lastInterface = it }
        mutableState.update { it.copy(status = status, statusUnknown = false, systemServing = null) }
        val stopped = before.status?.serving != null && status.serving == null
        if (!before.armed || before.operation != null || !stopped) return
        if (status.adapterPresent) {
            // Android ends tethering when Data Saver is switched on, not while it stays on.
            val dataSaverSwitchedOn = limits().dataSaver && limitsAtStart?.dataSaver == false
            raise(if (dataSaverSwitchedOn) WatchdogEvent.DATA_SAVER else WatchdogEvent.STOPPED_OUTSIDE, before.profileId)
            mutableState.update { it.copy(armed = false) }
            return
        }
        if (settings.settings.value.keepArmed) {
            log.info(TAG, "adapter removed; keep armed is on, arming again")
            val token = generation
            scope.launch { rearm(before.profileId, token) }
        } else {
            raise(WatchdogEvent.ADAPTER_REMOVED, before.profileId)
            mutableState.update { it.copy(armed = false) }
        }
    }

    /**
     * Android may end the app process while tethering is armed, while a profile waits for Shizuku
     * or while a stop waits to be sent (vendor battery rules, a swipe from recent apps), and the
     * app starts again later: opened by the user, or by Shizuku itself when Shizuku starts. The
     * new process carries on from the saved state as the old one would have: until Shizuku is
     * ready the state is unknown, as after Shizuku stopped, and then a waiting stop is sent, a
     * profile that serves is watched again, a request that waited for the adapter is sent again,
     * and a profile that served but no longer does stopped meanwhile and is not armed again.
     * Nothing is restored after the phone restarted: Android ended all tethering then, and start
     * after restart decides alone. A start or stop by the user since [token] was taken, when the
     * controller was made, wins. What is not restored is forgotten: [rememberArmed], which runs
     * next, saves the current state.
     */
    private suspend fun restoreArmed(token: Int) {
        val saved = settings.settings.first { it.loaded }
        val savedId = saved.armedProfileId
        if (savedId == null && !saved.stopPending) return
        val savedBoot = saved.savedBoot
        val now = boot()
        if (savedBoot != null && now != null && !now.sameBootAs(savedBoot)) {
            log.info(TAG, "restore: the phone restarted since the state was saved, not restoring")
            return
        }
        val profile = savedId?.let { profiles.stored().find(it) }
        if (savedId != null && profile == null) log.warn(TAG, "restore: profile $savedId is gone, not restoring it")
        if (profile == null && !saved.stopPending) return
        var ended = false
        val rebuilt = mutex.withLock {
            if (token != generation) {
                log.info(TAG, "restore: started or stopped in the meantime, not restoring")
                return@withLock false
            }
            saved.armedInterface?.let { lastInterface = it }
            val latest = system
            // Android's broadcast, read without Shizuku, shows whether what served still does.
            ended = saved.armedServed && latest != null && latest.ethernetServing(lastInterface) == null
            if (ended) return@withLock false
            val serving = latest?.ethernetServing(lastInterface)
            mutableState.update {
                it.copy(
                    status = null, statusUnknown = true, systemServing = serving,
                    // Serving now counts as having served, as when the broadcast reports it while Shizuku is away.
                    resumeProfileId = profile?.id, resumeServed = profile != null && (saved.armedServed || serving != null),
                    stopPending = saved.stopPending,
                )
            }
            true
        }
        restoreRebuilt.complete(Unit)
        if (ended) {
            if (profile != null) {
                log.info(TAG, "restore: Android reports Ethernet tethering for ${profile.id} stopped while EtherTether was not running; not arming it again")
                raise(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU, profile.id)
            } else {
                log.info(TAG, "restore: Android reports Ethernet tethering stopped; the stop asked while Shizuku was away is not needed")
            }
            return
        }
        if (!rebuilt) return
        // At once, while Android allows it (Shizuku's start of the app allows it for a short
        // time only), and before the engine calls: the service keeps the app for the resume, also
        // when Shizuku stops again during it. It stops itself when nothing waits any more.
        foreground.ensureRunning()
        if (checkReadiness(followUp = false) == EngineReadiness.Ready) {
            resumeWaiting(reason = "restore", whileAway = "EtherTether was not running")
        } else {
            log.info(TAG, "restore: ${profile?.id ?: "a stop"} waits for Shizuku")
        }
    }

    /**
     * Watches [profile] again when Android still serves it; otherwise sends its request again.
     * When it served before ([servedBefore]) but no longer does, it stopped while EtherTether
     * could not watch: the user is told, and it is not armed again, keep armed included, since
     * EtherTether did not see why it stopped. When its status cannot be read, it is not armed
     * again either: a start could interrupt tethering that still serves.
     */
    private suspend fun resumeLocked(profile: Profile, reason: String, servedBefore: Boolean, whileAway: String) {
        var status = call { engine.status() }
        if (status == null && refreshReadiness() == EngineReadiness.Ready) {
            // A Shizuku that just started may still be bringing the engine up: read once more.
            status = call { engine.status() }
        }
        if (status == null && servedBefore) {
            log.warn(TAG, "$reason: the status of ${profile.id} cannot be read, not arming it again")
            return
        }
        if (status?.serving != null) {
            log.info(TAG, "$reason: ${profile.id} still serving, watching it again")
            // The baseline for telling whether Data Saver was switched on later, as at a start.
            limitsAtStart = state.value.limits
            onStatus(status)
            mutableState.update { it.copy(armed = true, profileId = profile.id) }
            foreground.ensureRunning()
        } else if (status != null && servedBefore) {
            log.info(TAG, "$reason: ${profile.id} stopped while $whileAway, not arming it again")
            onStatus(status)
            raise(WatchdogEvent.STOPPED_WITHOUT_SHIZUKU, profile.id)
        } else {
            log.info(TAG, "$reason: ${profile.id} was armed, arming again")
            generation++
            interruptibleStart(profile, reason = reason)
        }
    }

    /** What [rememberArmed] saves for [restoreArmed]. */
    private data class Saved(val profileId: String?, val served: Boolean, val iface: String?, val stopPending: Boolean)

    /**
     * Saves, whenever it changes, what a new app process needs to carry on ([restoreArmed]): the
     * armed profile or the one waiting for Shizuku, whether it served, its interface, a stop that
     * waits for Shizuku, and the phone's boot.
     */
    private suspend fun rememberArmed() {
        state.map { s ->
            val armedNow = s.armed || s.rearming
            val id = if (armedNow) s.profileId else s.resumeProfileId
            val served = when {
                id == null -> false
                armedNow -> s.serving
                else -> s.resumeServed
            } || (s.stopPending && s.systemServing != null)
            Saved(id, served, if (id != null || s.stopPending) lastInterface else null, s.stopPending)
        }
            .distinctUntilChanged()
            .collect { saved ->
                settings.update {
                    it.copy(
                        armedProfileId = saved.profileId, armedServed = saved.served, armedInterface = saved.iface,
                        stopPending = saved.stopPending, savedBoot = boot(),
                    )
                }
            }
    }

    /** Starts [profileId] again, with growing pauses, until it is accepted or [token] is outdated. */
    private suspend fun rearm(profileId: String?, token: Int) {
        val profile = profileId?.let(profiles.profiles.value::find)
        mutableState.update { it.copy(rearming = true) }
        try {
            rearmAttempts(profile, profileId, token)
        } finally {
            mutableState.update { it.copy(rearming = false) }
        }
    }

    private suspend fun rearmAttempts(profile: Profile?, profileId: String?, token: Int) {
        for (wait in rearmDelaysMs) {
            if (profile == null) break
            val accepted = mutex.withLock {
                if (token != generation) return
                interruptibleStart(profile, reason = "re-arm")
            }
            if (accepted) return
            delay(wait)
        }
        mutex.withLock {
            if (token != generation) return
            mutableState.update { it.copy(armed = false) }
        }
        raise(WatchdogEvent.REARM_FAILED, profileId)
    }

    private fun raise(event: WatchdogEvent, profileId: String?) {
        log.warn(TAG, "watchdog: $event")
        mutableState.update { it.copy(event = event) }
        if (settings.settings.value.alertOnExternalStop) alerts.show(event, profileId)
    }

    private companion object {
        const val TAG = "tether"
        const val TAG_ENGINE = "engine"
    }
}

/** True when the last report ended in [Outcome.Waiting] or [Outcome.Serving]. */
fun EngineReport?.accepted(): Boolean = this?.outcome is Outcome.Serving || this?.outcome == Outcome.Waiting
