# Firing Order in the car (Android)

An Android app around `firing-order.cpp`. The phone plays the engine, and a Bluetooth
OBD adapter (ELM327 type, Bluetooth Classic) tells it how fast the real car is going and
how far the pedal is down. Written for a Hyundai Ioniq 5 N; other cars fall back to the
standard OBD speed reading.

## Get the APK

Every push to `main` that touches this folder builds the app on GitHub. Download
`firing-order-car.apk` from the **car-latest** release on the phone and open it.

## Use it

1. Pair the OBD adapter in Android's Bluetooth settings (once).
2. Connect the phone's sound to the car (Bluetooth, USB or Android Auto).
3. Open the app, pick an engine, tap **Start engine**. The test throttle slider revs it.
4. With the car switched on, tap **Connect to car** and choose the adapter.

The engine follows the car's speed through a simulated gearbox that shifts by itself.
The pedal sets how hard the engine works.

## How it reads the car

- Ioniq 5 family: `22 E004` from the drive controller (`7E2`), which holds the pedal and
  the speed. The decoding is checked against the recordings in the OBDb project.
- Anything else: standard `01 0D` speed; the pedal is guessed from the acceleration.
- **Record what the car says** writes every answer to a text file in Downloads and asks
  the car a few extra read-only questions, to help find more signals (the N e-Shift gear).

## Code

- `app/src/main/cpp/bridge.cpp`: sound output (AAudio) and the calls from Java.
- `app/src/main/java/.../Obd.java`: decodes adapter answers. `Elm327.java`: the adapter.
- `DriveService.java`: keeps it running in the background. `MainActivity.java`: the screen.
- Follow mode itself (`setFollow`, `CarFollower`) is in `firing-order.cpp`;
  `firing-order --follow 4 drive.wav` writes a test drive without a car.

`sideload.keystore` is a throwaway signing key, public on purpose, so that a new build
installs over the old one. Do not use it for anything you publish to a store.
