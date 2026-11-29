# Parker for Rokid Glasses

**An open-source home screen and voice assistant for Rokid Glasses, by [Parkways](https://parkways.com.au).**

Parker replaces the glasses' stock launcher with an ops board you can read at a glance, and a voice assistant that
answers hands free. Everything the glasses show comes from a server you run, over HTTPS, with a key bound to one
pair of glasses.

```
 ◐ PARKER                    09:12 · 84%
 ● READY
 ╭──────────────╮ ╭──────────────╮
 │ HQ ALERTS    │ │ LEDGER       │
 │ 3            │ │ 4            │
 ╰──────────────╯ ╰──────────────╯
 ╭──────────────╮ ╭──────────────╮
 │ ROSTER GAPS  │ │ NOTES MISSING│
 │ 2            │ │ 12           │
 ╰──────────────╯ ╰──────────────╯
 ╭───────────────────────────────╮
 │ NEXT                          │
 │ 9:30 A.B.                     │
 ╰───────────────────────────────╯
 PARKWAYS · tap to talk · hold for camera
```

## What it does

- **Home screen.** Parker declares itself a HOME app and keeps asking (each new build's first open, then every six
  hours) until it is the glasses' home screen: Android's role prompt first, then Android's own Home app picker.
  A double tap still opens Rokid's launcher, so every stock app stays one gesture away.
- **Ops board.** At rest the display shows the clock, battery and Parker's state, then five figures from your
  server once a minute (`GET .../home`): four counts as stat tiles and the next meeting with initials only.
- **Voice.** Tap the temple to talk. Parker listens until you stop, posts the clip to your server
  (`POST .../voice`) and plays the answer in the server's voice while the words sit on the display. After an
  answer it keeps listening hands free for two minutes; "stop" ends it, and the server can drop speech that
  isn't meant for Parker.
- **Camera.** A long press takes a photo and asks about it; the photo goes to your server for that one answer.
- **Alerts.** Once a minute at rest the app asks your server for anything new (`GET .../news`) and says it.
- **Made for the waveguide.** Black is clear on the Rokid display, so the screen is black with one green,
  480x640 portrait. The Rokid 8-channel microphone array's DSP-cleaned channel is used for speech, and the app
  switches the glasses' Wi-Fi back on when Rokid's power saving turns it off (why `targetSdk` is 28).

## Build

Needs JDK 17 or later and the Android SDK (platform 34).

```bash
cp parker.properties.example parker.properties   # your server, this pair's key, its account
./gradlew test assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`. Install it from the Hi Rokid app on your phone
(Glasses app management, then Install a new app), or with `adb install` if your glasses have ADB.

## Your server

[PROTOCOL.md](PROTOCOL.md) is the whole contract: three endpoints, JSON in and out. `server/demo_server.py` is
a small FastAPI server that speaks it with demo figures, so the board and the voice loop can be tried before you
wire in your own speech-to-text, model and voice. The app only talks HTTPS, so put the server behind one
(Caddy, a Cloudflare tunnel or Tailscale Funnel all work).

## Security

- Give each pair of glasses its own key and bind it to that pair's account on the server; refuse a key on any
  other account. The key is compiled into the APK, so treat a built APK like the key itself.
- Show counts and initials on the lens, not names or details: anyone beside you can read a HUD.
- If any request reaches your server through a third party's cloud, make that route read-only.

## Licence and trade marks

The code is released under the [MIT licence](LICENSE). The bundled Outfit typeface is under the
[SIL Open Font License 1.1](app/src/main/assets/fonts/OFL.txt).

Parker and Parkways are trade marks, and the Parkways mark in `res/drawable` is the Parkways logo. The MIT
licence covers the code, not the names or the logo: a fork that ships to other people should use its own name
and mark. Rokid is a trade mark of its owner; this project is not affiliated with or endorsed by Rokid.
