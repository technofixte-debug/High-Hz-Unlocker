# high Hz unlocker

[Русский](README.ru.md)

Sets a refresh rate for chosen apps on ColorOS, realmeUI and OxygenOS. It does not change the panel mode in settings. It asks two vendor services to treat the app as a game and to hold a rate id for it.

Version 2.2.0. The app only does something on phones that expose `oplusscreenmode` and `oplusoiface`. On other systems the switches stay, but the vote does not land.

## What it asks the system to do

Two services, both reached through Binder.

`oplusscreenmode` (`com.oplus.screenmode.IOplusScreenMode`) takes `requestGameRefreshRate(package, rateId)`. The rate id is not the number of hertz:

| Hz | id |
|---|---|
| 60 | 2 |
| 90 | 1 |
| 120 | 3 |
| 144 | 4 |
| 165 | 7 |
| 185 | 8 |

The transaction code is not hardcoded as the only option. The app reads it from the stub, then tries the known codes, then scans a short range, and if the direct call still fails it goes through the interface proxy. A successful vote is what actually holds the rate.

`oplusoiface` puts the package on the vendor game list, once per package (`registerGameOnce`). Without that, ColorOS often ignores a high rate for a normal app. The same service reports which game it thinks is in front (`currentGamePackage`). That package is voted last. The last vote wins, so the visible game keeps its rate when several apps are armed.

## How the rate is chosen

The list of rates the panel can do is built from `Display.getSupportedModes`, alternative rates, the hidden display info, a small list of known high-refresh models, and a probe of `oplusscreenmode` for 165 Hz when the panel already looks faster than 120. That detected maximum is what a newly enabled app gets. The picker always offers 185 Hz as well, but 185 is not selected by itself unless the panel maximum is 185 or the user taps it.

An explicit saved choice (60, 90, 120, 144, 165, 185) is kept even if it is above the detected maximum.

## What the interval does

Turning an app on sends the vote immediately. The same happens for ordinary apps: the rate changes when the app comes to the foreground, not after the timer.

The timer on the home screen (0.5 s, 1 s, 2 s, 4 s, default 1 s) is only a backup for games. ColorOS drops the rate on its own, for example when the game sidebar opens and the system stops seeing the game. The next tick sends the votes again. The open game is still voted last. A display listener does the same if the measured refresh rate falls below the rate chosen for an enabled app, without waiting for the full interval.

The system watcher cannot be switched off. The interval only puts the vote back after the system clears it.

## Other behavior

- Watchdog is a foreground service. With the master switch off, votes are cleared.
- The first time the app list is loaded, the Oplus, ColorOS or OnePlus screen recorder is enabled at the panel maximum, but only if its switch was never touched.
- The floating counter is a separate overlay and needs the draw-over permission.
- The quick settings tile toggles the master switch.
- After a reboot the app starts only if ColorOS autostart is allowed. The Watchdog tab says so. Background-activity text is not part of that reminder.
- The app list needs permission to see installed packages. System apps are hidden until that filter is on.

## Build

Open this folder in Android Studio, or from a terminal:

```
./gradlew assembleDebug
```

Needs JDK 17 and Android SDK 35. Android Studio writes `local.properties` itself. From a terminal, either set `ANDROID_HOME` or create `local.properties`:

```
sdk.dir=/path/to/Android/sdk
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk`.

The signing key is not in this repository, so a build from here will not update an already installed release until you sign it with the same key.
