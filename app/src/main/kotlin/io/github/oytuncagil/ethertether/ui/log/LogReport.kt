// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.ui.log

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import io.github.oytuncagil.ethertether.backend.SHIZUKU_PACKAGE
import io.github.oytuncagil.ethertether.backend.ShizukuApi
import io.github.oytuncagil.ethertether.data.Settings
import io.github.oytuncagil.ethertether.ui.about.SigningStatus
import io.github.oytuncagil.ethertether.ui.about.aboutInfo
import io.github.oytuncagil.ethertether.ui.about.signingStatus

/**
 * What a bug report needs besides the log: written as "# " lines above the entries of an exported
 * log (the log reader skips such lines). Nothing that identifies the phone or its owner: no serial
 * numbers, hardware addresses, accounts or IP addresses.
 */
data class LogReport(
    val app: String,
    val signing: String,
    val android: String,
    val phone: String,
    val tethering: String,
    val shizuku: String,
    val settings: String,
) {
    /** The header, one "# " line per fact. */
    fun header(): String = listOf(
        "EtherTether log",
        "App: $app",
        "Signed with: $signing",
        "Android: $android",
        "Phone: $phone",
        "Tethering module: $tethering",
        "Shizuku: $shizuku",
        "Settings: $settings",
    ).joinToString("\n") { "# " + it.replace('\t', ' ').replace('\n', ' ').replace("\r", "") }
}

/** The packages of the tethering Mainline module (an APEX), Google's build first. */
val TETHERING_MODULES = listOf("com.google.android.tethering", "com.android.tethering")

/**
 * Reads the [LogReport] of this phone. It asks the package manager and Shizuku, so it runs off
 * the main thread.
 */
fun logReport(context: Context, shizuku: ShizukuApi, settings: Settings, buildType: String, officialSha256: String?): LogReport {
    val about = aboutInfo(context, buildType, officialSha256)
    val signing = when (signingStatus(about)) {
        SigningStatus.OFFICIAL -> "the official release key"
        SigningStatus.OTHER -> "another key"
        SigningStatus.NOT_PUBLISHED, SigningStatus.UNKNOWN -> "unknown"
    }
    val power = context.getSystemService(PowerManager::class.java)
    val batteryOptimized = power?.isIgnoringBatteryOptimizations(context.packageName) == false
    return LogReport(
        app = "${about.versionName} (${about.versionCode}) ${about.buildType}",
        signing = signing,
        android = androidVersion(),
        phone = "${Build.MANUFACTURER} ${Build.MODEL}",
        tethering = tetheringModule(context.packageManager) ?: "not found",
        shizuku = shizukuFacts(context.packageManager, shizuku),
        settings = listOf(
            "keep armed ${onOff(settings.keepArmed)}",
            "start after restart ${onOff(settings.startAtBoot)}",
            "alerts ${onOff(settings.alertOnExternalStop)}",
            "battery optimization ${onOff(batteryOptimized)}",
            "language ${settings.language.ifEmpty { "of the phone" }}",
        ).joinToString(", "),
    )
}

/** The name and version code of the tethering module, or null when no package is visible. */
fun tetheringModule(packages: PackageManager): String? = TETHERING_MODULES.firstNotNullOfOrNull { name ->
    try {
        "$name ${packages.getPackageInfo(name, PackageManager.MATCH_APEX).longVersionCode}"
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}

/** Release, API level (with the minor level from Android 16 on), build and security patch. */
private fun androidVersion(): String {
    val api = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        val full = Build.VERSION.SDK_INT_FULL
        "${Build.getMajorSdkVersion(full)}.${Build.getMinorSdkVersion(full)}"
    } else {
        Build.VERSION.SDK_INT.toString()
    }
    return "${Build.VERSION.RELEASE_OR_CODENAME} (API $api), build ${Build.ID}, security patch ${Build.VERSION.SECURITY_PATCH}"
}

/** The Shizuku app's version and, when it runs, the server's API level, identity and EtherTether's access. */
private fun shizukuFacts(packages: PackageManager, shizuku: ShizukuApi): String {
    val app = try {
        "app ${packages.getPackageInfo(SHIZUKU_PACKAGE, 0).versionName ?: "of unknown version"}"
    } catch (_: PackageManager.NameNotFoundException) {
        "app not installed"
    }
    // The server can stop between two calls; the report then says so instead of failing.
    val server = runCatching {
        if (!shizuku.pingBinder()) {
            "not running"
        } else {
            val kind = if (shizuku.isSui()) "Sui" else "server"
            val access = if (shizuku.isPermissionGranted()) "access granted" else "no access"
            "$kind API ${shizuku.version()} as ${uidName(shizuku.uid())}, $access"
        }
    }.getOrElse { "not readable (${it.javaClass.simpleName})" }
    return "$app; $server"
}

private fun uidName(uid: Int) = when (uid) {
    0 -> "root"
    SHELL_UID -> "shell"
    else -> "uid $uid"
}

private fun onOff(value: Boolean) = if (value) "on" else "off"

private const val SHELL_UID = 2000
