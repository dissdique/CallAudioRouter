# Call Audio Router

Forces phone call audio onto whichever paired Bluetooth accessory you
designate as "dominant" - e.g. your Meta glasses instead of your Hyundai -
and **holds** that route for the entire call, even through mid-call
Bluetooth reconnects (like a brief USB blip while driving). Doesn't touch
wired Android Auto - media/navigation keep working exactly as before.

## How it holds the line

- While a call is active, the service re-asserts your chosen device as
  the call's audio route every second, for the whole call - not just a
  handful of tries at the start.
- It also listens directly for Bluetooth device connect/disconnect events
  and immediately re-grabs the route the moment anything changes (e.g.
  the car's Bluetooth reconnecting after a USB hiccup drops it briefly).
- Together, this means even if the car briefly wins the race, the app
  pulls the route back within about a second.

## Setup

1. Open this folder in Android Studio (File → Open → select `CallAudioRouter`).
2. Let Gradle sync (downloads dependencies automatically).
3. Build & run onto your Pixel via USB debugging, or build an APK
   (Build → Build Bundle(s)/APK(s) → Build APK(s)) and install it manually.
4. Open the app:
   - Tap **Grant Permissions** and allow phone state, Bluetooth, and
     notifications.
   - Make sure your glasses are already paired to your phone, then tap
     **Refresh** to list paired devices.
   - Tap the device you want to always win for calls.
   - Flip **Enable override** on.

## Turning it off / resetting

- Flip **Enable override** off any time to stop immediately.
- Uninstalling reverts everything to default - no system Bluetooth or
  audio settings are changed persistently.

## Known limitations

- Still can't stop the car from *attempting* to grab the route first, so
  there can be a brief moment (under a second, sometimes a couple) where
  audio starts on the car before switching back.
- If you notice a specific pattern of flapping (e.g. every time you hit
  a bump, or only on hills-up sections with weak Bluetooth range), share
  that and the retry/holding timing can be tuned further.

## v3 changes
- Fixed crash when re-enabling (foreground service type is now `connectedDevice`; start is wrapped so errors show on screen instead of crashing).
- Stricter hold: reacts instantly when Android changes the call device, debounces, rate-limits, 2s backstop check, releases the route when the call ends.
- Strictest option (Android can't block the car otherwise): Settings > Connected devices > Hyundai gear icon > turn OFF "Phone calls". Android Auto music/nav keep working.

## v4 changes
- Main screen now shows which device the call audio is on right now (updates every second) and marks whether it's your device.
- New "Switch back to my device now" button = the manual "tap Phone, then tap the Bluetooth device" fix, in one tap.
- The notification also shows the current call audio device.

## v5 changes
- Once a device is chosen the app locks to it: the paired-device list is hidden and no more paired-device scanning happens (tap "Change" to pick another). The service also ignores every other device connecting/disconnecting.
- "Call audio is on" now reads the real output route (not just what the app last requested), and a small on-screen log shows what the app did.
- If Android ignores the first switch, the app does the manual fix automatically: phone first, then your device (with back-off so it can't fight in a loop).
- GitHub Actions builds the APK: see .github/workflows/build-apk.yml. After each push, download CallAudioRouter.apk from the repo's Releases page ("Latest build") on your phone.

## v6: auto-tap helper
Android only offers the car as a call device to apps, so an app can't switch to the glasses itself. The helper (an accessibility service, only watching the Google Phone app) does your manual fix: when the call screen's audio button shows the wrong device, it taps it and picks your chosen device. Turn it on: app > Set up. On Android 13+ you first need App info > 3 dots > "Allow restricted settings" (sideloaded apps).
