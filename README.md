# Parker for Rokid Glasses

**Turn Rokid Glasses into a heads-up ops screen and a hands-free line to your own AI assistant.**
Open source, by [Parkways](https://parkways.com.au).

<p align="center"><img src="docs/board.png" alt="The Parker Ops board on the glasses: four counts, the next meeting, the time and battery" width="360"></p>

## What is this?

Parker is the AI assistant Parkways built to run a disability support business day to day: rosters, notes,
invoices, compliance, the inbox. This repository is the part that lives on a pair of **Rokid Glasses**.

Put the glasses on and, instead of Rokid's own home screen, you see Parker's **Ops board**: the handful of
numbers that need you right now (alerts, open items, roster gaps, missing notes) and your next meeting. Tap the
side of the glasses and talk: Parker answers out loud and the words stay on the lens. Hold the side and Parker
looks through the camera and answers about what you're looking at.

The glasses do no thinking themselves. They send what you said (and any photo) to **your own server**, and your
server decides the answer with whatever speech-to-text, AI model and voice you choose. That keeps your data on
your infrastructure and lets you swap any piece without touching the glasses.

## How it works

```mermaid
flowchart LR
  G["Rokid Glasses<br/>(this app)"] -- "your voice, a photo<br/>HTTPS + this pair's key" --> S["Your Parker server<br/>(PROTOCOL.md)"]
  S -- "the answer: words + voice" --> G
  S -- "every minute: board counts, alerts" --> G
  S --- A["Your speech-to-text,<br/>AI model and voice"]
```

1. **Talk:** a tap records you until you stop, then `POST .../voice` sends the clip. The server replies with what
   it heard, what to say and (optionally) the audio in its own voice.
2. **Glance:** once a minute the app asks `GET .../home` for the board and `GET .../news` for anything new.
3. **Stay in control:** every request carries a key that belongs to that one pair of glasses; the server decides
   what each pair may see or do.

## Try it in four steps

1. Run the demo server (`server/demo_server.py`) behind HTTPS, or point at your own server.
2. Copy `parker.properties.example` to `parker.properties` and fill in your server, key and account.
3. `./gradlew assembleDebug`, then install the APK from the Hi Rokid app (Glasses app management > Install a new app).
4. Open Parker on the glasses once and accept "set as home". From then on the glasses wake to the board.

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
