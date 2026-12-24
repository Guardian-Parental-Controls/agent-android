# Guardian Android Agent

Kotlin/Android port of the Guardian Rust Linux client. See the [Android agent documentation](https://guardian-parental-controls.github.io/docs/latest/platforms/android-agent/) (`docs/platforms/android-agent.md`) for architecture and deployment notes.

## Quick start

1. Copy `app/google-services.json.example` → `app/google-services.json` (Firebase console).
2. Set server `FCM_SERVER_KEY` or `FIREBASE_CREDENTIALS_JSON`.
3. Build: `python scripts/i18n/manage.py bundle --target android && ./gradlew assembleDebug`
4. Install the APK, scan the server Settings QR, approve in Admin → Devices.
5. Provision as **Device Owner** so capabilities are granted automatically:
   `adb dpm set-device-owner com.guardian.agent/com.guardian.agent.admin.GuardianDeviceAdminReceiver`
   (device must have no accounts; factory reset or new user profile). Without device owner, enable Device Admin, Usage Access, and VPN manually on the phone.

Connectivity uses **FCM + short WebSocket sessions**, not a 24/7 socket. See the [Android agent docs](https://guardian-parental-controls.github.io/docs/latest/platforms/android-agent/).

## Project layout

- `protocol/` — WebSocket JSON messages and ephemeral `AgentWebSocketClient`
- `push/` — FCM (`GuardianMessagingService`) and token registration
- `work/` — WorkManager periodic sync and pairing poll
- `service/` — `AgentSessionCoordinator` (schedules sync sessions)
- `policy/` — Time limits, domain blocklists, app rules
- `vpn/` — Domain filtering VPN tunnel
- `monitor/` — Usage stats and alert generation
- `admin/` — Device Admin receiver
- `ui/` — Pairing wizard, QR scanner, status screen

## License

Guardian is source-available under the [Noncommercial Source License 1.0
(NCSL-1.0)](LICENSE.md). See [LICENSING.md](LICENSING.md) for permitted uses and
obligations, and [COMMERCIAL-LICENSE.md](COMMERCIAL-LICENSE.md) for commercial
licensing. Releases published before this licence adoption remain available
under MIT.

The Gradle wrapper (`gradlew`, `gradlew.bat`) retains its Apache-2.0 licence.
