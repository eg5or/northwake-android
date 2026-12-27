<p align="center">
  <img src=".github/assets/logo.png" width="104" alt="Northwake">
</p>

<h1 align="center">Northwake for Android & TV</h1>
<p align="center">
  <a href="README.ru.md">Русский</a> ·
  <a href="https://github.com/eg5or/northwake-macos">Mac</a> ·
  <a href="https://github.com/eg5or/northwake-ios">iPhone and iPad</a> ·
  <a href="https://github.com/eg5or/northwake-android/actions/workflows/ci.yml">Builds</a>
</p>

**[0.1.4 preview](https://github.com/eg5or/northwake-android/releases/tag/v0.1.4)** for phones, tablets and Android TV. Northwake is an independent fork of [Veil for Android](https://github.com/The-Veil-Foundation/veil-android/tree/ce04cee) 0.5.2. Bring your own provider subscription or server profile. The app does not include VPN service or accounts.

## Starting the VPN

Choose a server and grant the system VPN permission when prompted. On Android and TV the app hands a connection request to the VPN service in the same process. The start and reload intents carry only a one-time ID. The configuration, subscription URLs, app filters and chained exit stay out of these messages. This also avoids sending large configurations through Android’s intent buffer. Your imported profiles are still stored locally.

The service has 15 seconds to collect a start request. If the process ends or the request expires first, open the app and connect again. A new request replaces an earlier one that is still waiting for delivery. Stopping cancels the queued start. The widget and Quick Settings tile read your saved selection separately.

## Switching servers

With VPN active, choose a new server in the app or switch favorites from the widget. The app keeps the previous selection until the VPN service applies the change. To stop the VPN while the new profile is being prepared, use the close button on the connection card. If the VPN is paused, a server change updates the profile for your next resume and leaves the engine stopped.

If a live change fails, the service tries a fresh start with the new profile. If that fails too, it makes one attempt to restore the previous configuration. A pending recovery for the old server cannot take over a newer switch. A restart can interrupt traffic. A local success only means the service applied the configuration. Verify the actual route to a test destination you control. Do not rely on a kill switch.

**For developers.** [Switch tests](composeApp/src/desktopTest/kotlin/dev/local/veil/ui/ServerSwitchTest.kt) cover selection, group changes and cancellation. [Transaction tests](composeApp/src/desktopTest/kotlin/dev/local/veil/platform/TunnelTransactionsTest.kt) cover failure, rollback and a blocking native call. [Request tests](composeApp/src/desktopTest/kotlin/dev/local/veil/platform/ReloadTicketsTest.kt) check expiry, duplicate delivery and out-of-order replies. [Start tests](composeApp/src/desktopTest/kotlin/dev/local/veil/platform/StartTicketsTest.kt) cover a lost process, elapsed time during sleep and delivery races. [Permission tests](composeApp/src/desktopTest/kotlin/dev/local/veil/platform/VpnPermissionRequestTest.kt) exercise a cancelled attempt and a late system response.

[Reproduce 38 simulated service transitions](Scripts/service-tests/) with JDK 21. The tests use the production Android VPN service with simulated system and native calls.

## What changes in Northwake

- **Keep your choice on refresh.** The first import into an empty list selects the first supported server. Later connections use the saved ID. If that server disappears, choose a new one in the app before reconnecting. Auto-connect and the widget wait for your choice even if a different server has the same name. An existing connection can still be disconnected.

- **Recover after losing the network.** When Android restores a link with the same DNS, changes its addresses or routes, or validates internet access after a captive portal, the running tunnel receives a network refresh. Duplicate events and delayed callbacks from an old link are ignored. This uses Android callbacks without a polling timer, test URL or automatic app restart.
- **Install alongside Veil.** Northwake has its own package, Android pairing scheme, Quick Settings title and TV launcher artwork. Existing Veil profiles stay in their own app storage.
- **No APK updater.** The app does not query Veil's update service or request permission to install packages. The About screen links to both source projects.

[LinkRefresh](composeApp/src/commonMain/kotlin/dev/local/veil/core/LinkRefresh.kt) and its [tests](composeApp/src/commonTest/kotlin/dev/local/veil/core/LinkRefreshTest.kt) cover the recovery policy. Physical-device testing of Wi-Fi handoffs, sleep and TV controls is still needed.

## Use

1. Open **Add** and import a full subscription URL, paste a server configuration or scan a QR code. Treat subscription URLs as credentials.
2. Select a server, connect and approve Android's VPN prompt. Use the routing and split-tunnel settings to select which apps use the VPN.
3. On Android TV, choose **Receive from phone** and open the pairing page from a phone on the same trusted local network. The local transfer uses HTTP. Avoid shared or untrusted networks.

The inherited Kotlin/Compose client supports profiles including VLESS WebSocket and XHTTP, VMess, Trojan, Shadowsocks, Hysteria2, TUIC, AnyTLS, WireGuard, SOCKS and HTTP. Protocol support depends on the selected server and core version.

## When an update asks for another address

Starting in [0.1.2](https://github.com/eg5or/northwake-android/releases/tag/v0.1.2), Northwake pauses before sending a subscription link to a different HTTPS host or port. The new destination can receive the private key in that link during this and future updates. Verify the destination with your provider. Start with an HTTPS link because an initial HTTP request could already expose the key.

1. For a new import, check both addresses before choosing **Allow for this subscription**. On a TV the dialog starts on **Cancel**. Each source sent to the TV needs its own decision.
2. An automatic refresh waits for manual review without opening a dialog. The existing list stays available. Tap the redirect warning or open the subscription menu and choose **Review subscription redirect**.
3. To forget destinations, choose **Revoke redirect permissions** in the subscription menu. The next update will ask again. Removing a source also removes its saved permissions.

Permissions are stored locally with the matching subscription. They are saved only after a response yields a server list. Other paths on the same origin do not require individual approval. The client drops custom identity headers and switches to a generic user agent after an origin change. Some providers may require a direct link. Redirects to a different HTTP origin and links with embedded usernames or passwords are refused. Each attempt allows up to five redirects and reads up to 16 MiB. A declined redirect never triggers a retry with a different user agent. Community lists have no permission dialog and will stop on a change of origin.

Log display and copying filter common credentials, identifiers, addresses and cookies. Unusual secrets can still get through. Review the text before sharing. Intentionally copied subscription links and QR codes still contain private credentials.

The [flow tests](composeApp/src/desktopTest/kotlin/dev/local/veil/ui/SubscriptionFlowTest.kt) use an in-memory provider and store. A separate [loopback test](composeApp/src/desktopTest/kotlin/dev/local/veil/platform/SubscriptionLoopbackTest.kt) checks real HTTP redirects on the local machine. Neither test starts a VPN.

## Build and test

| Target | Requirements |
| --- | --- |
| Android and TV | Android 7.0 (API 24) or newer. ARM64, ARMv7 or x86_64 |
| Shared Kotlin tests | JDK 21, Gradle wrapper |
| APK | JDK 21, Android SDK platform 36, matching build tools |

```sh
git clone https://github.com/eg5or/northwake-android.git
cd northwake-android
./gradlew --no-configuration-cache :composeApp:desktopTest
./gradlew --no-configuration-cache :composeApp:assembleDebug
```

Find the APK under `composeApp/build/outputs/apk/debug/`. The debug application ID is `io.github.eg5or.northwake.android.debug`. CI checks the debug APK's package, installation permission and native libraries. Debug artifacts use development signing keys. No production-signed release is provided here.

The first Android build [fetches](Scripts/fetch-veil-core.sh) the upstream [veil-core 0.2.8](https://github.com/The-Veil-Foundation/veil-core/releases/tag/v0.2.8) JNI archive and checks its SHA-256. For per-ABI release builds use `./gradlew :composeApp:assembleRelease -PabiSplits`. Release builds are unsigned unless you supply `NORTHWAKE_KEYSTORE`, `NORTHWAKE_KEYSTORE_PASSWORD`, `NORTHWAKE_KEY_ALIAS` and `NORTHWAKE_KEY_PASSWORD` through your own signing environment.

## License and credits

Modified by Northwake contributors on 2026-12-27. The original Veil contributors retain their copyright. This fork is distributed under [GNU AGPL v3](LICENSE). See [change history](CHANGELOG.md). The [Rust engine](https://github.com/The-Veil-Foundation/veil-core/tree/v0.2.8) and other dependencies retain their respective licenses.
