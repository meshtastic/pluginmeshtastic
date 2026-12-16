# pluginmeshtastic

ATAK plugin that talks to Meshtastic devices directly over BLE / USB.
No standalone Meshtastic Android app required.

## How this differs from the other Meshtastic ATAK plugin

| | this plugin | atak-plugin (legacy) |
|---|---|---|
| Talks to radio via | BLE/USB GATT, in-process | IMeshService AIDL on the Meshtastic Android app |
| Meshtastic Android app required | no | yes |
| Process boundary | runs inside ATAK | bridges across two apps |
| Provisioning | self-contained | through the Meshtastic app |
| Lockdown firmware (nRF52 builds) | supported | not yet |

## Features

- Direct BLE / USB-Serial PhoneAPI client (no IMeshService dependency)
- Automatic TAK device config on connect: role TAK, rebroadcast LOCAL_ONLY, US region,
  SHORT_FAST preset, hop limit 6, MQTT and telemetry broadcasts off
- PSK channel setup from a password (primary channel "TAK", key = SHA-256 of the password)
- TAK traffic as TAKPacketV2 on port 78 (firmware 2.8+), converted and zstd-compressed by
  [TAKPacket-SDK](https://github.com/meshtastic/TAKPacket-SDK); oversize events go out as a fragment burst
- Legacy fallback for firmware 2.7 and older: TAKPacket on port 72 + chunked GZIP on port 257
  (both are still received on any firmware)
- Auto-reconnect and queue-aware sending
- Optional TAK Server relay (Settings tab): mesh CoT to connected TAK Servers, and server CoT onto the mesh
- Lockdown (firmware built with `-DMESHTASTIC_ENABLE_LOCKDOWN=1`): turn it on or off from the
  Settings tab, unlock with auto-replay on reconnect, per-session time limit, Lock Now

## Architecture

The plugin embeds its own PhoneAPI client: GATT writes go to the ToRadio
characteristic and FromRadio packets come back through GATT notifications,
all inside the ATAK process. This avoids the two-app handoff (and its
lifecycle quirks) that the IMeshService-based plugin inherits from the
Meshtastic Android app.

## Quick start

1. Install the APK, enable the plugin in ATAK.
2. Connection tab → Scan → pick your device.
3. Settings tab → set channel password.
4. Plugin auto-applies TAK config; the device reboots once or twice and comes back ready.

Every radio that should talk to each other needs the same channel password.
The first connection to a radio asks for its Bluetooth pairing PIN.

## Build

Requires the ATAK CIV SDK (5.9), JDK 17 and the Android SDK (platform 35).

```
cp template.local.properties local.properties   # fill sdk.dir, takdev.plugin and sdk.path (ATAK SDK folder)
./gradlew :app:assembleCivDebug
./gradlew :app:testCivDebugUnitTest
```

To pick up newer Meshtastic protobufs: `scripts/sync-protos.sh /path/to/protobufs`.

## Troubleshooting

- Stuck on "Connecting…": confirm the radio is on and not paired to the Meshtastic Android app or another client (BLE allows only one).
- Region or preset wrong after auto-config: the plugin always sets US / SHORT_FAST. To change them, edit the
  LoRa section in `MeshtasticConfigManager.kt` (the check in `analyzeTakConfigurationNeeds` and the values sent).
- Lockdown device wants a passphrase: the dialog appears the first time; the plugin caches it (encrypted) per BLE MAC after that.
  If you set a session length, the plugin asks again when it runs out instead of replaying the cached passphrase.
- Nothing sends while "Status: locked": a locked device drops everything except the passphrase.

## Dependencies

- ATAK-CIV 5.9.0+, Android 7.0+ (API 24), Bluetooth LE
- org.meshtastic:takpacket-sdk, no.nordicsemi.android:ble, usb-serial-for-android, protobuf-javalite, kotlinx-coroutines

## License

GPL-3.0
