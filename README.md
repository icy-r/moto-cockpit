# Moto Cockpit

An unofficial Android app for Yamaha motorcycles with an SCCU2 Bluetooth unit. It connects straight to the bike, records your rides and keeps the data on your phone. No account needed.

![Home, live ride, ride history and ride detail, in demo mode](docs/screenshots.png)

*Screenshots are from demo mode. The rides are invented.*

## What it does

- **Records rides by itself**, with route, speed, engine data and fuel use
- **Live screen** with speed, revs, estimated gear, engine temperature and battery voltage, in portrait or landscape
- **Two ways to connect**: the app waits for the bike by itself, or (optional, new) Android wakes it when the bike is near, to save battery
- **Bike health**: fault codes, battery and temperature trends, service reminders by distance or date
- **Lifetime counters** from the bike's own memory: engine hours, starts, times switched on
- **On the bike's display**: messages, calls, music, Google Maps directions and optional weather
- **Your data stays yours**: spreadsheet and GPX export, one-file backup, and an import that adds what is missing without wiping anything

## Project status

This is an early version, developed on **one bike**: an FZ-S Hybrid (2027).

| | |
|---|---|
| Checked on real rides | Automatic recording, speed (within about 1% of GPS), distance, fuel use (matches the bike's own trip record), engine data, weather on the display |
| Checked while parked | Pairing from the QR code on a second phone, reconnecting, lifetime counters, messages and music on the display, volume from the handlebar |
| Estimated | Gear, from engine and road speed. Only on the FZ-S Hybrid (2027) so far |
| Not confirmed yet | Maps arrows, call buttons |
| Not sent by this bike | Gear, clutch, neutral, side stand, brakes |

Reports from other bikes are very welcome.

## What you need

- Android 13 or newer, on a 64-bit ARM phone. No root.
- A Yamaha with an SCCU2 unit. Its Bluetooth name starts with `YCCU_0008` or `YSCCU_0008`.
- Access to the bike's Bluetooth unit, for its QR code. On the FZ-S Hybrid it is under the seat.

Only one phone app can hold the bike's connection. Force stop Y-Connect first.

## Install

1. Download the `.apk` file from [Releases](https://github.com/icy-r/moto-cockpit/releases/latest) on your phone.
2. Open it. Android will ask you to allow installs from your browser or file manager.
3. Pair your bike, as described below.

## Build it yourself

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

You need JDK 17 or newer and the Android SDK.

## Pair your bike

Do this right next to the bike.

1. Find the bike's Bluetooth unit: a small black box marked `COMMUN.CONT.UNIT ASSY (BT Dongle)`, with a QR code on it. On the FZ-S Hybrid it is under the seat. On other models, look for "CCU" in the owner's manual. If you unplug it to reach the label, do that with the ignition off, and plug it back in.
2. Turn the ignition on, open the app, and allow Bluetooth and location.
3. Tap **Take a photo** and photograph the QR code. The app reads the bike ID and passkey from it, then finds that bike by itself.
4. When it says **Found your bike**, tap **Pair bike**.

You do this once. After that, the app connects to your bike by itself.

The QR code contains your passkey, so do not share pictures of it. The app reads the photo on the phone and does not keep it.

To record with the screen off, allow location **all the time**.

No bike nearby? Tap **Try demo mode first** on the pairing screen.

## Privacy

There is no account, tracking or server. The app goes online for two things only:

- Map tiles from [OpenFreeMap](https://openfreemap.org), when you open a ride's map
- Weather from [Open-Meteo](https://open-meteo.com), if you turn it on. It gets your position to about 1 km.

Backups and raw logs can contain your routes. Remove private details before attaching one to an issue, and never post your passkey.

## Safety

Try everything with the bike parked first, and do not use the phone while riding. The app reads data and sends display content and the pairing handshake. It does not control the engine or change the bike's software. You use it at your own risk.

## Contributing

Found a problem, or have an idea? [Open an issue](https://github.com/icy-r/moto-cockpit/issues/new/choose) and pick a form. You need a free GitHub account.

The most useful help is data from other SCCU2 bikes: pick **Tell us about your bike** and say what does or doesn't work. The message decoding is in [`Decoder.kt`](app/src/main/java/dev/fz/cockpit/link/Decoder.kt), with tests beside it.

If you send code, you agree that it can be used under this project's licence and in paid licences given by the project owner.

## Credits

- [OpenYConnect](https://github.com/maxcodl/OpenYConnect) and other rider projects, whose findings helped explain some values
- Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, drawn with [MapLibre](https://maplibre.org)
- [Saira](app/src/main/assets/saira-OFL.txt) typeface, SIL Open Font License
- [ZXing](https://github.com/zxing/zxing) reads the QR code (Apache License 2.0)

## Licence

The code is here for anyone to read, use and change, with two conditions:

- **Keep the credit.** Anyone you give the app or its code to must also get the licence and this line: `Required Notice: Copyright 2026 icy-r (https://github.com/icy-r/moto-cockpit)`
- **Not for commercial use.** To use it in a business, a paid product or a paid service, you need a paid licence. Open an issue titled "Commercial licence" to ask.

The full terms are the [PolyForm Noncommercial License 1.0.0](LICENSE). This is often called "source available", because open source licences do not limit commercial use. The font, map and other libraries keep their own licences.

Not affiliated with or endorsed by Yamaha Motor. Yamaha, FZ-S and Y-Connect are names of their owners and are used only to say what this app works with.
