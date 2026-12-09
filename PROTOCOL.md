# Parker glasses protocol

The app talks to one server over HTTPS. `parker.url` in `parker.properties` is the voice address
(for example `https://parker.example.com/parker/rokid/voice`); `news` and `home` sit beside it
(`.../news`, `.../home`).

## Every request

| Header | Value |
|---|---|
| `Authorization` | `Bearer <key>`: this pair of glasses' key |
| `X-Parker-Account` | this pair's account id |
| `X-Parker-App` | the app build, e.g. `0.2.8 (19)` |

Answer `401` for a missing or wrong key and `403` for an account that isn't paired or a key that belongs to
another account. The app shows a plain line for each.

## POST .../voice

One question. The body is either:

- `audio/wav`: 16 kHz, mono, 16-bit PCM; or
- `application/json`: `{"audio": "<base64 WAV, may be empty>", "image": "<base64 JPEG>"}` when a photo was taken
  (long press).

Extra headers: `X-Parker-Message` (a unique id for the turn) and, on a hands-free listen after an answer,
`X-Parker-Listen: followup`. On a follow-up, answer only speech meant for Parker and return `ignored`
for anything else.

Reply `200` with JSON:

```json
{"status": "answered", "heard": "what's on today", "say": "Two things today...", "audio": "<base64 MP3 or null>"}
```

| `status` | The app |
|---|---|
| `answered`, `gate`, `working` | speaks `say` (plays `audio` when present, otherwise the glasses' own voice), then listens again hands free for two minutes |
| `ignored` | says nothing; keeps listening if the hands-free window is still open |
| `stop` | says nothing and ends the conversation |
| anything else | speaks `say` once |

The app waits up to 175 seconds for an answer.

## GET .../news

Asked once a minute while the app is open and at rest.

```json
{"status": "news", "count": 2, "say": "Two new alerts...", "audio": "<base64 MP3 or null>"}
```

`status` is `none` (nothing new), `news` (say it), `locked` (say `say` once per new count, e.g. a count with a
prompt to unlock), `pairing` or `sealed` (say nothing).

## GET .../home

The Ops board, asked once a minute while the app is open.

```json
{"status": "board", "locked": false, "hq": 3, "ledger": 4, "gaps": 2, "notes": 12,
 "next_at": 1764459000, "next_who": "A.B."}
```

| Field | Tile |
|---|---|
| `hq` | HQ alerts |
| `ledger` | Ledger |
| `gaps` | Roster gaps |
| `notes` | Notes missing |
| `next_at`, `next_who` | Next: the meeting's start as unix seconds (shown in the glasses' own time zone) and up to a few initials; `0` for none |

Optional: `labels` names the tiles, e.g. `{"hq": "Asked today", "next": "Claude Code"}` (keys `hq`, `ledger`,
`gaps`, `notes`, `next`; up to 14 characters each), and `next_text` puts up to 22 characters in the wide tile in
place of the meeting. Without them the app shows its own captions and the next meeting.

A count that is `null` shows as a dash. Any `status` other than `board` blanks the board. Send counts and
initials only: the lens is readable by anyone beside you.

## Test your server

`server/test_protocol.py` checks a server against this protocol: in-process against the demo server with
`pytest server/test_protocol.py`, or against yours with `PARKER_TEST_URL=https://<host>/parker/rokid`,
`PARKER_TEST_KEY` and `PARKER_TEST_ACCOUNT` set. The voice checks send silence only.
`PARKER_TEST_SERVER=bridge` runs the in-process checks against the Claude Code channel (`server/claude_channel/`)
instead of the demo server.
