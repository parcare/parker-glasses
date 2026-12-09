"""Relay mode: the bridge dials out to a Parker server instead of the glasses dialling in.

Use it when the glasses can't reach your computer (another network, no tunnel, an app you
can't change): the glasses keep talking to their usual Parker server, which turns speech
into words, and hands Claude Code's turns to this bridge over a long poll. Nothing on your
computer is open to the network.

    PARKER_RELAY_URL=https://your-parker-server/parker/rokid/relay
    PARKER_RELAY_KEY=the relay key that server bound to your glasses

The server side is two routes, both with `Authorization: Bearer <relay key>`:

    GET  {PARKER_RELAY_URL}/next   -> {"turn": null} after a long poll, or
                                      {"turn": {"id", "text", "listen", "account", "image": base64 JPEG or ""}}
    POST {PARKER_RELAY_URL}/reply  <- {"id", "status": answered|working|ignored|stop, "text"}

Claude can take its time: a reply that comes after the server stopped waiting is still
posted, and the server passes it on (Parker reads it out at the glasses' next check).
"""
from __future__ import annotations

import asyncio
import base64
import json
import re
import urllib.error
import urllib.request
from typing import Awaitable, Callable

LONG_WAIT = 900.0        # how long Claude may take before a turn is dropped here
POLL_TIMEOUT = 40.0      # one long poll (the server answers within ~25 s)
BACKOFF = (2, 5, 10, 30)
_ID = re.compile(r"[^A-Za-z0-9_.-]")


def _log(msg: str) -> None:
    from claude_channel.bridge import log
    log("relay: " + msg)


def _call(method: str, url: str, key: str, body: dict | None = None, timeout: float = 20.0) -> dict:
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={
        "Authorization": "Bearer " + key, "Content-Type": "application/json",
        "User-Agent": "parker-glasses-claude-channel"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read() or b"{}")


async def post_reply(base: str, key: str, tid: str, reply: dict) -> None:
    body = {"id": tid, "status": reply.get("status") or "answered", "text": reply.get("text") or ""}
    for wait in (0, 2, 5):
        await asyncio.sleep(wait)
        try:
            await asyncio.to_thread(_call, "POST", base + "/reply", key, body)
            return
        except (OSError, ValueError) as e:
            _log(f"reply {tid} not sent yet: {e}")
    _log(f"reply {tid} dropped after three tries")


async def handle(turn: dict, base: str, key: str, ask: Callable[..., Awaitable[dict | None]], hub) -> None:
    tid = str(turn.get("id") or "")[:60]
    chat_id = "relay-" + (_ID.sub("", tid)[:56] or "turn")
    loop = asyncio.get_running_loop()
    # A second answer to the same turn (after "working") goes straight back to the server.
    hub.forwards[chat_id] = lambda r: loop.create_task(post_reply(base, key, tid, r))
    if len(hub.forwards) > 50:
        for old in list(hub.forwards)[:-50]:
            hub.forwards.pop(old, None)
    try:
        image = base64.b64decode(turn.get("image") or "")
    except (ValueError, TypeError):
        image = b""
    reply = await ask((turn.get("text") or "").strip(), image, str(turn.get("account") or "glasses"),
                      "followup" if turn.get("listen") in ("followup", "wake") else "tap", chat_id, LONG_WAIT)
    if reply is not None:
        await post_reply(base, key, tid, reply)


async def run_relay(base: str, key: str, ask, hub, channel) -> None:
    """Poll for turns while Claude Code is connected; each turn runs on its own."""
    base = base.rstrip("/")
    failures = 0
    _log(f"polling {base}")
    while True:
        if not channel.ready:
            await asyncio.sleep(1)
            continue
        try:
            got = await asyncio.to_thread(_call, "GET", base + "/next", key, None, POLL_TIMEOUT)
        except urllib.error.HTTPError as e:
            failures += 1
            if e.code in (401, 403, 404):
                _log(f"the server refused the relay key ({e.code}); trying again in 5 minutes")
                await asyncio.sleep(300)
                continue
            await asyncio.sleep(BACKOFF[min(failures, len(BACKOFF)) - 1])
            continue
        except (OSError, ValueError) as e:
            failures += 1
            if failures in (1, 10):
                _log(f"can't reach the server: {e}")
            await asyncio.sleep(BACKOFF[min(failures, len(BACKOFF)) - 1])
            continue
        if failures:
            _log("connected again")
        failures = 0
        turn = got.get("turn")
        if turn:
            asyncio.get_running_loop().create_task(handle(turn, base, key, ask, hub))
