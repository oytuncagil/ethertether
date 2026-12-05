// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.ui.log

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.oytuncagil.ethertether.backend.ShizukuApi
import io.github.oytuncagil.ethertether.data.LogEntry
import io.github.oytuncagil.ethertether.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** The facts at the top of an exported log. */
@RunWith(AndroidJUnit4::class)
class LogReportTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val sample = LogReport(
        app = "1.1.0 (10100) release",
        signing = "the official release key",
        android = "16 (API 36.0), build BP2A.250605.031, security patch 2026-11-05",
        phone = "Google Pixel 8",
        tethering = "com.google.android.tethering 361000000",
        shizuku = "app 13.6.0; server API 13 as shell, access granted",
        settings = "keep armed on",
    )

    @Test
    fun everyHeaderLineIsSkippedByTheLogReader() {
        val lines = sample.header().lines()
        assertEquals(8, lines.size)
        lines.forEach {
            assertTrue(it, it.startsWith("# "))
            assertNull(it, LogEntry.parse(it))
        }
        assertTrue(lines.contains("# Tethering module: com.google.android.tethering 361000000"))
    }

    @Test
    fun aFactWithTabsOrLineBreaksStaysOnOneLine() {
        val header = sample.copy(phone = "Maker\tModel\r\nX").header()
        assertEquals(8, header.lines().size)
        assertFalse(header.contains('\t'))
        assertTrue(header.lines().contains("# Phone: Maker Model X"))
    }

    @Test
    fun theTetheringModuleIsNamedWhenAndroidShowsIt() {
        val module = "com.google.android.tethering"
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = module
                longVersionCode = 361_000_000L
                applicationInfo = ApplicationInfo().apply { packageName = module }
            },
        )
        assertEquals("$module 361000000", tetheringModule(context.packageManager))
    }

    @Test
    fun withoutTheModuleTheReportSaysSo() {
        assertNull(tetheringModule(context.packageManager))
        assertEquals("not found", report(FakeShizuku()).tethering)
    }

    @Test
    fun aRunningShizukuIsDescribed() {
        assertEquals("app not installed; server API 13 as shell, access granted", report(FakeShizuku()).shizuku)
        assertEquals("app not installed; Sui API 13 as root, no access", report(FakeShizuku(sui = true, granted = false, uid = 0)).shizuku)
    }

    @Test
    fun aStoppedOrFailingShizukuDoesNotStopTheExport() {
        assertEquals("app not installed; not running", report(FakeShizuku(running = false)).shizuku)
        assertTrue(report(FakeShizuku(failing = true)).shizuku.startsWith("app not installed; not readable"))
    }

    @Test
    fun theSettingsThatChangeBehaviourAreListed() {
        val facts = report(FakeShizuku(), Settings(keepArmed = true, language = "de")).settings
        assertTrue(facts, facts.startsWith("keep armed on, start after restart off, alerts on, battery optimization "))
        assertTrue(facts, facts.endsWith("language de"))
        assertTrue(report(FakeShizuku()).settings.endsWith("language of the phone"))
    }

    @Test
    fun theAppLineNamesTheBuildType() {
        val facts = report(FakeShizuku())
        assertTrue(facts.app, facts.app.endsWith(" debug"))
        assertEquals("unknown", facts.signing)
    }

    private fun report(shizuku: ShizukuApi, settings: Settings = Settings()) = logReport(context, shizuku, settings, "debug", null)

    private class FakeShizuku(
        private val running: Boolean = true,
        private val sui: Boolean = false,
        private val granted: Boolean = true,
        private val uid: Int = 2000,
        private val failing: Boolean = false,
    ) : ShizukuApi {
        override fun pingBinder() = running

        override fun isSui() = sui

        override fun isPreV11() = false

        override fun version(): Int = if (failing) throw IllegalStateException("binder died") else 13

        override fun isPermissionGranted() = granted

        override fun isPermissionDeniedForGood() = false

        override fun requestPermission(onResult: (Boolean) -> Unit) = onResult(granted)

        override fun uid() = uid
    }
}
