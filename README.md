# Echo Dot Clock

A [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) plugin that lights the **Timer** and **Alarm** marks on the Echo Dot with Clock (5th gen)'s LED display from the kiosk's own timers and alarms. It can also count a timer down on the display.

It needs the Echo Dot with Clock (5th gen) (`cheesecake`) running the [LineageOS Kiosk Satellite Edition](https://github.com/meiser79/lineageos-echo-kiosk-satellite/blob/cheesecake/docs/echo-dot-with-clock.md). The image's clock daemon, `cheesecake-clockd`, draws the time, and its `ClockDisplayService` takes the marks and text in place of the time over Binder. This plugin follows Kiosk Satellite's `timers.state` and `alarm.state` and sends them there. On a device without that service it does nothing and says so on its page in the Plugin Manager.

## Settings

| Setting | Choices | Default |
| --- | --- | --- |
| **Timer mark** | While a timer runs, is paused or rings · While a timer runs or rings · Off | While a timer runs, is paused or rings |
| **Alarm mark** | When an alarm is set · While an alarm rings or is snoozed · Off | When an alarm is set |
| **Blink while ringing** | On · Off | On |
| **Show the timer on the display** | On · Off | Off |

The timers are the ones Kiosk Satellite shows: its own Voice Satellite timers and those other kiosks share with it. The alarms are the ones in **Settings > Alarms**. A mark blinks while its timer or alarm rings, and an alarm's mark also blinks during a sunrise. Turning the plugin off turns both marks off. The service drops what the plugin sent when the app behind it dies, so the marks and the countdown also go when Kiosk Satellite stops or crashes.

With **Show the timer on the display** on, the display counts down in place of the time while a timer runs: `4:05` below an hour, and `1:05:00` from an hour on, which scrolls because it does not fit. The seconds run on while it scrolls. Of several timers it shows the one that ends first, and `0:00` while one rings. The time returns when no timer runs or rings, also while the only timer is paused. The countdown does not depend on the **Timer mark** setting.

## Requirements

- Kiosk Satellite 2026.12.41 or later, the first release that gives a plugin an Android `Context` without a screen (`PluginHost.applicationContext()`).
- The Echo Dot with Clock (5th gen) image from 2026.12.1, which has `ClockDisplayService`.

The plugin runs inside Kiosk Satellite with the app's identity. The service only takes calls from the device owner, which the image makes Kiosk Satellite on first boot, so no other app can write on the display. If the plugin page reports **No connection to the clock display**, the text after it says why, such as `cheesecake-clockd` not running or Kiosk Satellite not being the device owner. The plugin tries again every 5 seconds and sends everything once it works.

## Build

Install Python 3, JDK 17 or newer and an Android SDK with a platform and build-tools, then:

```sh
python3 tools/test.py
python3 tools/build.py
```

`dist/` then has the package for **Plugin Manager > Developer Tools > Install from ZIP**. Published releases are built by `.github/workflows/build.yml`.

## License

[Apache-2.0](LICENSE). The SDK interfaces in `sdk/` and the build tools in `tools/` come from [kiosk-satellite-plugins](https://github.com/jxlarrea/kiosk-satellite-plugins) under the same license.
