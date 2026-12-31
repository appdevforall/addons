# Phyphox Watch Sensors

A Wear OS app that serves a watch's sensors over Bluetooth LE, and two
[phyphox](https://phyphox.org) experiments that read them on a phone.

- **Heart rate** as a standard heart rate sensor (Heart Rate Service, `0x180D`).
- **Acceleration** on a custom service, `90a67d1a-24db-4cfe-b0d8-e1c50d2bcc5c`. Each
  notification on characteristic `90a67d1b-...` is 16 bytes: four float32
  little-endian values, t (seconds, from the watch's sensor clock), then x, y, z
  in m/s², gravity included.

| Path | Role |
|---|---|
| `app/` | The watch app. Platform APIs only, no libraries, so it builds offline |
| `phyphox/watch-heart-rate.phyphox` | Heart rate value and graph |
| `phyphox/watch-acceleration.phyphox` | x, y and z graphs |

The experiments find the watch by service UUID, not by app name, so renaming the
app does not break them.

## Build

Build the project in Code on the Go as usual. The app targets a watch: it needs
a heart rate sensor and Bluetooth LE advertising, which a phone does not offer.

## Install on the watch

1. On the watch, turn on developer options (Settings > About watch > Software,
   tap "Software version" seven times), then Developer options > ADB debugging
   and Wireless debugging.
2. In Code on the Go, use **Export** to save the debug APK.
3. Copy the APK to a computer on the same Wi-Fi as the watch, then:

```bash
adb pair <watch-ip>:<pairing-port>     # code shown on the watch
adb connect <watch-ip>:<port>
adb -s <watch-ip>:<port> install app-debug.apk
```

## Use

1. On the watch, open the app, tap **Start** and allow the sensor and
   nearby-devices permissions. It shows the rate and "Waiting for phyphox".
2. On the phone, open one of the files in `phyphox/` with phyphox. A file
   manager finds them in this project's folder under `CodeOnTheGoProjects`.
3. Press start in phyphox and pick the watch in the Bluetooth device list.
   The watch shows "Sending to phyphox" and "1 connected".

## Limits

- **Keep the app's screen open on the watch.** It keeps the screen on, but
  stops when you leave it; there is no background service.
- **Heart rate: about one reading a second.** The sensor updates no faster.
- **Acceleration: sampled at 50 Hz, and some samples may be dropped.** Android
  sends one notification at a time per connection; when the Bluetooth link is
  slower than the sensor, the newest sample replaces the waiting one. Each sample
  carries the watch's own time, so the graph stays correct, just sparser.
- `minSdk` is 30 (Wear OS 3, Galaxy Watch4 and later). `targetSdk` stays at 35:
  targeting 36 requires the Health permissions instead of `BODY_SENSORS`.
