# Android development setup

Laptop-side environment for developing the Ouroboros Android app. The
Samsung phone is required for BLE testing and full Gemma inference;
everything else can be developed and tested in the emulator.

## Required tools

| Tool                   | Source                                          | Purpose                                  |
|------------------------|-------------------------------------------------|------------------------------------------|
| Android Studio         | https://developer.android.com/studio            | IDE, SDK, AVD Manager                    |
| Android SDK API 34+    | via Android Studio SDK Manager                  | Target Android 14+ (matches the Samsung) |
| WHPX                   | Windows Features -> Windows Hypervisor Platform | Hardware acceleration for AVD            |
| JDK                    | bundled with Android Studio                     | Build toolchain                          |

## AVD setup checklist

1. Android Studio -> Device Manager -> Create Device.
2. Hardware profile: choose one close to the Samsung (Pixel 7 Pro or
   Galaxy S22 are reasonable).
3. System image: API 34+ (Android 14+), x86_64.
4. Hardware acceleration: WHPX (Windows Hypervisor Platform). On a modern
   i5/i7 with virtualization enabled in BIOS this works out of the box.
5. RAM: 4 GB minimum, 8 GB if intending to load Gemma in the emulator
   (slow; see below).
6. Internal storage: 8 GB+ (system + app + SQLite mirror + Gemma model
   file if loaded locally).

## The BLE constraint

The Android emulator does not support real Bluetooth. As of late 2025
this has no workaround on Windows. This is the single most important
constraint on our dev workflow.

| Concern                         | Emulator           | Physical phone |
|---------------------------------|--------------------|----------------|
| UI, navigation                  | yes                | yes            |
| Local SQLite (Room)             | yes                | yes            |
| Sync to GPU server (REST)       | yes (over network) | yes            |
| Anomaly detection logic         | yes                | yes            |
| Agent prompt assembly           | yes                | yes            |
| Notifications                   | yes (limited)      | yes (full)     |
| BLE collection from real ring   | NO                 | yes            |
| Real Gemma inference            | slow / no NPU      | yes            |
| Calendar / OS integration       | partial            | yes            |

The DEV-PLAN.md Slice 1 design point that mitigates this: a `BleSource`
interface with `RealBleSource` (phone-only) and `RecordedBleSource`
(replays a captured trace -- works anywhere). Once Slice 1 ships, 90% of
the code can iterate on the emulator.

## Gemma 4 on the emulator vs. the phone

Google AI Edge expects modern on-device acceleration (NPU/GPU). In the
emulator, Gemma 4 can be loaded but inference is slow and may not use the
host GPU efficiently. For dev iteration on prompts and agent logic, use
a stubbed `GemmaSource` that returns canned responses keyed by prompt
template name. Save real-Gemma testing for the physical Samsung.

## Capturing a BLE trace from the phone

To produce a fixture for `RecordedBleSource` (used after Slice 1):

1. On the Samsung, enable Developer Options.
2. Developer Options -> Enable Bluetooth HCI Snoop Log.
3. Run the Ouroboros app's sync flow against a paired ring.
4. Pull the snoop log: `adb pull /sdcard/btsnoop_hci.log`.
5. Strip / sanitize, bundle as `dev/fixtures/hr_session_<date>.btsnoop`.
6. Wire it into `RecordedBleSource` via a fixture loader.

## Connecting the phone to dev work

- USB debugging: Developer Options -> USB debugging.
- ADB over WiFi (preferred once enrolled): `adb tcpip 5555 ; adb connect <phone_ip>:5555`.
- Tailscale on the phone: install the Tailscale app, sign in. The phone
  joins the tailnet and reaches the GPU server's `100.108.175.102`
  directly. Same Postgres URL as the laptop.

## A short pre-Slice 1 reading list

- DataUnpack cases 2/4/6/8/9/30 in
  `decompiled/com/yucheng/ycbtsdk/core/DataUnpack.java` -- canonical
  record layouts.
- `ring_collector.py` -- working reference for the GATT handshake, CRC,
  and multi-chunk response pattern. Ports cleanly to Kotlin once we
  pick a BLE library.
- This doc + DEV-PLAN.md.
