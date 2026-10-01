# Sync permission and VPN diagnosis

Tracked in issue #13 and PR #12.

## Missing hotspot permission after upgrade

The Pixel's already-paired live app reproduced `Allow nearby Wi-Fi access to receive notes from the device hotspot`.
Bluetooth and local-network permissions were granted, but the newly declared `NEARBY_WIFI_DEVICES` permission had no runtime grant.
The real-device regression failed before the fix:

```text
FAIL: Sync threw the nearby Wi-Fi error without requesting permission
```

Commit `0258f51` adds a shared foreground sync action for Device, Notes refresh and note-detail sync.
It requests missing connection permissions, resumes after approval, offers app settings after denial and does not gate sync on optional notifications.
Background transfers retain the repository's permission guard rather than attempting to show permission dialogs.
The fixed live APK was installed in place on the Pixel and contains the new permission-request implementation.
Its SHA256 is `9a7b8f5c13b10488f10264f7c19b7bfa5e23fb457236b33d8851ece06eb4b837`.

Live and demo builds, standalone Android lint and the JVM suite pass: 139 tests, zero failures, two optional model probes skipped.
By the post-update check, Android reported `NEARBY_WIFI_DEVICES: granted=true` with `USER_SET`.
The missing-permission regression then reported BLOCKED because the grant was already present; no permission was revoked to force a dialog.
Native approval/resume and denial/settings flows still need a fresh missing-permission device-state check.

## Subsequent socket-binding failure

With Wi-Fi, local-network and internet permissions granted, real Sync reached the device AP but failed with:

```text
java.net.SocketException: Binding socket to network 149 failed: EPERM (Operation not permitted)
```

Android logs showed the private Wi-Fi network connect and the app subsequently release its request during failure cleanup.
That ordering alone did not establish premature application cleanup as the cause.
The Pixel had an active Tailscale VPN, without always-on VPN lockdown.
The user reported that sync started working after turning Tailscale off.
This is a user-reported successful comparison, not independently inspected WAV/ACK or battery-cycle evidence.

Tailscale's supported Android workaround is app-based split tunneling: exclude Note Buddy while leaving Tailscale active for other apps.
In Tailscale, tap the avatar, open **App-based split tunneling**, check **Note Buddy**, then leave Settings to save.
This excludes all of Note Buddy's traffic and DNS from Tailscale, not just device-hotspot sockets.
Tailnet-only services will therefore be unavailable to Note Buddy while it is excluded.
No Tailscale setting was changed by the agent.

Source: https://tailscale.com/kb/1444/android-app-split-tunneling, fetched 2026-10-01.
