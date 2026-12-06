<!--
SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later
-->

# Changelog

All notable changes are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added

- When Shizuku comes back after it stopped, or its permission is granted after it came back, a profile that was armed is watched again if Android still serves it, or its request is sent again if it still waited for the adapter. Until then the notification says "Waiting for Shizuku" and keeps EtherTether running, with Stop.
- While Shizuku is away, Android's own tethering broadcast shows whether Ethernet tethering still serves (state "On" with the interface and scope). When tethering EtherTether armed ends meanwhile, an alert says so, and the profile is not armed again when Shizuku returns. A Stop while Shizuku is away says that it could not reach Android yet, points to Android's tethering settings, and is sent when Shizuku runs again; until then the notification stays and says so.
- After an update of EtherTether while a profile was armed, the profile is watched or armed again without opening the app.
- While start after restart waits for Shizuku, the notification says so, and its Stop ends the wait. If Shizuku is not ready within five minutes, an alert says that the profile was not armed, and home offers Start once Shizuku runs.
- Settings point to Android's battery optimization page when keep armed or start after restart is on and the system may still stop EtherTether.
- An exported log starts with the EtherTether, Android, tethering module and Shizuku versions, the phone model and the automation, alert and language settings, for bug reports. A new issue form collects compatibility reports.
- A long press on the Quick Settings tile opens the app.
- When tethering stops right after Data Saver was switched on, the message and alert name Data Saver. When a device policy does not allow tethering, home says so instead of showing the general error 3. Neither ever blocks a start.
- Every start, also from the tile, the widget, keep armed and start after restart, warns in the log when the profile's address range overlaps a network the phone uses.

### Fixed

- When Android ended EtherTether while tethering was armed (some phones do, HyperOS in its default battery settings among them) and Shizuku started it again, tethering that had stopped meanwhile was turned on again. EtherTether now saves whether tethering served, a stop that waits for Shizuku and the phone's start, so the new app carries on as the old one would have: tethering that stopped is reported and not started again, a waiting stop is still sent, and nothing is restored after a phone restart. Until Shizuku is ready the notification says "Waiting for Shizuku"; opening the app also brings back a notification Android removed. The log names how the app last ended.
- The notification could stay at "Starting" or "Waiting for Shizuku" without its service after a start from the tile or the widget, or after an update, because the service stopped itself as it started; it now waits for the command that started it, and stops once nothing needs it.
- The tile and the widget do the Start or Stop they show, also when Android had ended the app meanwhile; before, a tap on a widget still showing "On" could start tethering that had already stopped.
- Granting Shizuku access while Shizuku stops, or a foreground service refused after a restart or an update, no longer ends the app.
- A link that no browser could open showed the wrong address in its error message; every failed launch now has its own message.
- Exporting the log no longer writes the file on the main thread, and a failed write says so instead of ending the app.

### Changed

- Updated Jetpack Compose to 1.13 with Material 3 1.5.0, kotlinx-serialization-json to 1.13.0 and AndroidX DataStore to 1.3.0.
- The overlap check, in the profile editor too, covers every network of the phone (Wi-Fi, mobile data, VPN), not only the default one.
- When Shizuku access was denied, the hint names the empty authorized-apps list of Shizuku 13.6.0 on Android 17 and points to the README. Settings says Shizuku starts by itself after a restart on Android 13 to 16, not on later versions.

## [1.0.0] - 2026-10-28

First public release.

### Added

- Start and stop Android's Ethernet tethering through Shizuku, with a fixed IPv4 address (phone address, one client address, prefix 16 to 30) or with Android's normal DHCP sharing, local only or sharing the internet connection. Every start is confirmed through Android's tethering state.
- Profiles: three ready-made ones and your own, checked before anything is sent, with suggestions for the client address and prefix, duplicate, delete, and import and export as a small JSON file.
- Home screen with the live state (profile, interface, phone address, connected device, adapter and cable), one Start/Stop button and a message with the next step whenever something is missing.
- Keep armed: after the adapter is removed, EtherTether asks Android again, so the next adapter is served by itself. Start after restart arms the selected profile once Shizuku runs after a reboot.
- A notification with Stop, a Quick Settings tile and a home-screen widget.
- Alerts when tethering is stopped outside EtherTether or the adapter is removed.
- After the app was ended by Android while armed, the profile is watched or armed again on the next start; when the adapter comes back, home offers Start; a second adapter is named as not used.
- When Shizuku stops while tethering runs, the state is shown as unknown, with a way to turn tethering off in Android's settings.
- Every request has a time limit, Stop works while a start is in progress, and a start never stays stuck.
- The status follows the adapter being plugged in or out, also while tethering is off.
- Illustrated introduction and a guided Shizuku setup (wireless debugging on the phone alone).
- Log screen with filter, search, copy, export through the share sheet and clear. The log stays on the phone.
- Settings for automation, notifications, theme, wallpaper colours and language, with the state of Shizuku and a hint when Android may remove the app's permissions after months without use.
- About screen with version, license, open-source libraries, source code link, and whether the installed copy is signed with the official release key.
- English, Turkish and German.
- Engine debug screen behind a developer switch, running the engine step by step with every raw result.
- Signed release APKs built by GitHub Actions, with checksums and reproducible builds anyone can verify.
- Store descriptions, screenshots, feature graphic and icon in English, Turkish and German.

### Security

- No INTERNET permission; the build fails if any library adds it.
- The Stop action in the notification needs the phone unlocked (Android 12 and later).
- The engine only answers EtherTether and Shizuku (Shizuku 13 and later).
- Profile names cannot contain characters that reorder the surrounding text.
- Shared log files are removed when the app starts.
- Android's settings pages are opened only from system apps.
