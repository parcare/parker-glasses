"""Parker glasses channel for Claude Code: Rokid glasses as a front end to a live Claude Code session.

Claude Code starts this over stdio as an MCP channel server. It also serves PROTOCOL.md over HTTP, so the
glasses app talks to it like any Parker server. Each voice turn becomes a <channel> message in the
session; Claude answers with the `reply` tool and the answer goes back to the waiting glasses.

    claude --dangerously-load-development-channels server:parker-glasses

Pairs of glasses each get their own key, bound to one account, kept in
~/.claude/channels/parker-glasses/keys.json (mode 0600). A wrong or missing key is 401, a key used with
another account is 403. Only /health answers without a key.
"""
from __future__ import annotations

import asyncio
import base64
import hmac
import json
import os
import re
import secrets
import subprocess
import sys
import time
from pathlib import Path
from typing import Callable

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse

from . import speech

NAME = "parker-glasses"
VERSION = "0.1.0"
PREFIX = "/parker/rokid"
PROTOCOL_VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
CHAT_ID = re.compile(r"[^A-Za-z0-9_.-]")
MAX_PENDING = 20
BOARD_LABELS = {"hq": "Asked today", "ledger": "Working", "gaps": "Queued", "notes": "Reply secs",
                "next": "Claude Code"}

INSTRUCTIONS = """\
Turns spoken on the user's Rokid glasses arrive as <channel source="parker-glasses" chat_id="..." \
account="..." listen="tap|followup"> tags. The text is what speech-to-text heard, so expect the odd misheard \
word and pick the reading that fits.

- If the tag has an image_path attribute, Read that file first: it is a photo the wearer just took of what \
they are looking at.
- Answer every turn with the reply tool, passing its chat_id. The wearer is waiting with the glasses on, and \
the glasses give up after about two and a half minutes, so take the shortest path to an answer.
- The reply is spoken aloud and shown on a small lens: one to three short, plain spoken sentences. No \
markdown, code, lists, URLs or file paths unless asked.
- For work that will take more than about 20 seconds, reply at once with status "working" and one line on \
what you are starting, do the work, then call reply again with the same chat_id. That answer is read out at \
the glasses' next check, within a minute.
- listen="followup" means the glasses were listening hands free after your last answer and may have caught \
talk that was not meant for you. If it was not addressed to you, reply with status "ignored" and no text. If \
the wearer is done ("thanks, that's all"), reply with status "stop".
- Anyone beside the wearer can read the lens: keep private details off it unless asked.
- Never act in the wearer's name without a clear spoken yes first: sending a message or email, posting, \
spending money, pushing or deploying, deleting files or data. Ask in your reply and wait for the next turn."""

TOOLS = [{
    "name": "reply",
    "description": "Answer a turn from the Rokid glasses. The text is spoken aloud and shown on the lens.",
    "inputSchema": {
        "type": "object",
        "properties": {
            "chat_id": {"type": "string", "description": "The chat_id from the <channel> tag you are answering"},
            "text": {"type": "string", "description": "One to three short spoken sentences, plain text"},
            "status": {"type": "string", "enum": ["answered", "working", "ignored", "stop"],
                       "description": "answered (default); working: started something long, will reply again; "
                                      "ignored: a hands-free listen heard talk not meant for you; "
                                      "stop: the wearer is done, end the conversation"},
        },
        "required": ["chat_id"],
    },
}]


def log(msg: str) -> None:
    print(f"[{NAME}] {msg}", file=sys.stderr, flush=True)


def state_dir() -> Path:
    return Path(os.environ.get("PARKER_CHANNEL_DIR") or Path.home() / ".claude" / "channels" / NAME)


def private_write(path: Path, data: bytes) -> None:
    """Write a file only its owner can read (0600), in a directory only its owner can open (0700)."""
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    tmp = path.with_name(path.name + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
    os.chmod(tmp, 0o600)
    os.replace(tmp, path)


def tighten(path: Path) -> None:
    if path.exists() and path.stat().st_mode & 0o077:
        os.chmod(path, 0o600)
        log(f"{path} was readable by others; set it to 0600")


def load_env(path: Path) -> None:
    """KEY=value lines from the channel's .env, without overriding the real environment."""
    if not path.exists():
        return
    tighten(path)
    for line in path.read_text().splitlines():
        k, sep, v = line.strip().partition("=")
        if sep and k and not k.startswith("#"):
            os.environ.setdefault(k.strip(), v.strip().strip("'\""))


# ── Keys: one per pair of glasses, bound to one account ───────────────────

class Keys:
    def __init__(self, path: Path):
        self.path = path

    def _pairs(self) -> list[dict]:
        if not self.path.exists():
            return []
        tighten(self.path)
        return json.loads(self.path.read_text() or "{}").get("pairs", [])

    def _save(self, pairs: list[dict]) -> None:
        private_write(self.path, json.dumps({"pairs": pairs}, indent=2).encode() + b"\n")

    def account_for(self, key: str) -> str | None:
        found = None
        for p in self._pairs():                                     # check every key: no early exit
            if hmac.compare_digest(p["key"].encode(), key.encode()):
                found = p["account"]
        return found

    def pair(self, account: str, key: str | None = None) -> str:
        key = key or secrets.token_urlsafe(32)
        self._save(self._pairs() + [{"account": account, "key": key, "paired": int(time.time())}])
        return key

    def unpair(self, account: str) -> int:
        pairs = self._pairs()
        kept = [p for p in pairs if p["account"] != account]
        self._save(kept)
        return len(pairs) - len(kept)

    def accounts(self) -> list[str]:
        return [p["account"] for p in self._pairs()]


# ── Hub: which glasses request is waiting on which reply ──────────────────

class Hub:
    def __init__(self):
        self.waiters: dict[str, asyncio.Future] = {}
        self.pending: list[str] = []                                # answers nobody was waiting for
        self.forwards: dict[str, Callable[[dict], None]] = {}       # relay turns: later answers go back there

    def wait(self, chat_id: str) -> asyncio.Future:
        """Register before Claude hears the turn, so a fast reply can't slip past."""
        fut = asyncio.get_running_loop().create_future()
        self.waiters[chat_id] = fut
        return fut

    def forget(self, chat_id: str) -> None:
        self.waiters.pop(chat_id, None)

    def deliver(self, chat_id: str, reply: dict) -> bool:
        """True if a waiting request took it; otherwise it is kept for the next /news."""
        fut = self.waiters.pop(chat_id, None)
        if fut is not None and not fut.done():
            fut.set_result(reply)
            return True
        forward = self.forwards.get(chat_id)
        if forward is not None:
            forward(reply)
            return True
        if reply.get("status") not in ("ignored", "stop") and reply.get("text"):
            self.pending = (self.pending + [reply["text"]])[-MAX_PENDING:]
        return False

    def take_pending(self) -> list[str]:
        out, self.pending = self.pending, []
        return out


# ── MCP channel over stdio (newline-delimited JSON-RPC) ───────────────────

class Channel:
    def __init__(self, hub: Hub, write: Callable[[dict], None] | None = None):
        self.hub = hub
        self.ready = False
        self.write = write or self._stdout

    @staticmethod
    def _stdout(msg: dict) -> None:
        sys.stdout.write(json.dumps(msg, separators=(",", ":")) + "\n")
        sys.stdout.flush()

    async def push(self, content: str, meta: dict) -> None:
        self.write({"jsonrpc": "2.0", "method": "notifications/claude/channel",
                    "params": {"content": content, "meta": meta}})

    def handle(self, msg: dict) -> dict | None:
        """One message from Claude Code in; the response to send back, if any."""
        method, mid, params = msg.get("method"), msg.get("id"), msg.get("params") or {}
        if method is None:
            return None                                             # a response; we send no requests
        if method == "notifications/initialized":
            self.ready = True
            log("Claude Code connected")
            return None
        if mid is None:
            return None                                             # any other notification
        if method == "initialize":
            asked = params.get("protocolVersion")
            result = {"protocolVersion": asked if asked in PROTOCOL_VERSIONS else PROTOCOL_VERSIONS[0],
                      "capabilities": {"tools": {}, "experimental": {"claude/channel": {}}},
                      "serverInfo": {"name": NAME, "version": VERSION},
                      "instructions": INSTRUCTIONS}
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = {"tools": TOOLS}
        elif method == "tools/call":
            result = self.call(params.get("name"), params.get("arguments") or {})
        else:
            return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"no method {method}"}}
        return {"jsonrpc": "2.0", "id": mid, "result": result}

    def call(self, name: str, args: dict) -> dict:
        def say(text: str, error: bool = False) -> dict:
            return {"content": [{"type": "text", "text": text}], "isError": error}
        if name != "reply":
            return say(f"unknown tool {name}", True)
        chat_id, text = args.get("chat_id"), (args.get("text") or "").strip()
        status = args.get("status") or "answered"
        if not isinstance(chat_id, str) or not chat_id:
            return say("reply needs the chat_id from the <channel> tag", True)
        if status not in ("answered", "working", "ignored", "stop"):
            return say("status is answered, working, ignored or stop", True)
        if not text and status in ("answered", "working"):
            return say("reply needs text to speak", True)
        live = self.hub.deliver(chat_id, {"status": status, "text": text})
        log(f"reply {chat_id} {status} ({'delivered' if live else 'queued'}): {text[:100]!r}")
        if live or status in ("ignored", "stop"):
            return say("sent")
        return say("queued: the glasses read it out at their next check, within a minute")


# ── HTTP: PROTOCOL.md for the glasses ─────────────────────────────────────

def build(directory: Path | None = None, write: Callable[[dict], None] | None = None):
    """The bridge's parts: (FastAPI app, Hub, Channel, Keys)."""
    directory = directory or state_dir()
    keys, hub = Keys(directory / "keys.json"), Hub()
    channel = Channel(hub, write)
    inbox = directory / "inbox"
    wait_s = float(os.environ.get("PARKER_CHANNEL_WAIT") or 160)    # the glasses give up at 175
    stats = {"day": "", "asked": 0, "reply_secs": None}             # for the board
    app = FastAPI(title="Parker glasses channel for Claude Code", docs_url=None, redoc_url=None, openapi_url=None)

    def refused(request: Request):
        scheme, _, token = (request.headers.get("authorization") or "").partition(" ")
        account = keys.account_for(token.strip()) if scheme.lower() == "bearer" and token.strip() else None
        if account is None:
            return JSONResponse({"error": "unauthorised"}, status_code=401)
        if (request.headers.get("x-parker-account") or "").strip() != account:
            return JSONResponse({"error": "not paired"}, status_code=403)
        return None

    def spoken(status: str, heard: str, say: str) -> dict:
        audio = speech.speak(say) if say else None
        return {"status": status, "heard": heard, "say": say,
                "audio": base64.b64encode(audio).decode() if audio else None}

    @app.get("/health")
    @app.get(PREFIX + "/health")
    async def health():
        return {"status": "ok", "claude": channel.ready}

    @app.post(PREFIX + "/voice")
    async def voice(request: Request):
        no = refused(request)
        if no:
            return no
        account = request.headers["x-parker-account"].strip()
        followup = request.headers.get("x-parker-listen") == "followup"
        chat_id = CHAT_ID.sub("", request.headers.get("x-parker-message") or "")[:64] or secrets.token_hex(4)
        body = await request.body()
        wav, image = body, b""
        if (request.headers.get("content-type") or "").startswith("application/json"):
            try:
                j = json.loads(body or b"{}")
                wav = base64.b64decode(j.get("audio") or "")
                image = base64.b64decode(j.get("image") or "")
            except (ValueError, TypeError, AttributeError):
                return JSONResponse({"error": "bad body"}, status_code=400)

        sound = speech.has_sound(wav)
        if not channel.ready:
            return spoken("ignored", "", "") if followup else \
                await asyncio.to_thread(spoken, "offline", "", "Claude Code isn't connected to the glasses.")
        heard = ""
        if sound and speech.stt_configured():
            try:
                heard = await asyncio.to_thread(speech.transcribe, wav)
            except Exception as e:                                  # a bad STT call must not drop the turn
                log(f"speech-to-text failed: {e}")
        if not heard and not image:
            if followup:
                return spoken("ignored", "", "")
            if sound and not speech.stt_configured():
                return await asyncio.to_thread(spoken, "setup", "", "Speech to text isn't set up on the bridge.")
            return await asyncio.to_thread(spoken, "missed", "", "I didn't catch that.")

        reply = await ask(heard, image, account, "followup" if followup else "tap", chat_id, wait_s)
        if reply is None:
            return await asyncio.to_thread(spoken, "working", heard, "Still working on it. I'll tell you when it's done.")
        if reply["status"] in ("ignored", "stop"):
            return {"status": reply["status"], "heard": heard, "say": "", "audio": None}
        return await asyncio.to_thread(spoken, reply["status"], heard, reply["text"])

    async def ask(heard: str, image: bytes, account: str, listen: str, chat_id: str, wait: float) -> dict | None:
        """One turn into Claude Code; its reply, or None if it didn't come within `wait` seconds
        (a later reply then goes to /news, or back to the relay that sent the turn)."""
        meta = {"chat_id": chat_id, "account": account, "listen": listen}
        if image:
            photo = inbox / f"{int(time.time())}-{chat_id}.jpg"
            private_write(photo, image)
            meta["image_path"] = str(photo)
        today = time.strftime("%Y-%m-%d")
        if stats["day"] != today:
            stats.update(day=today, asked=0)
        stats["asked"] += 1
        started = time.monotonic()
        fut = hub.wait(chat_id)
        try:
            await channel.push(heard or "(a photo from the glasses, nothing said)", meta)
            reply = await asyncio.wait_for(fut, wait)
        except asyncio.TimeoutError:
            return None
        finally:
            hub.forget(chat_id)
        stats["reply_secs"] = round(time.monotonic() - started)
        return reply

    app.state.ask = ask

    @app.get(PREFIX + "/news")
    async def news(request: Request):
        no = refused(request)
        if no:
            return no
        said = hub.take_pending()
        if not said:
            return {"status": "none", "count": 0, "say": "", "audio": None}
        out = await asyncio.to_thread(spoken, "news", "", " ".join(said))
        return {"status": "news", "count": len(said), "say": out["say"], "audio": out["audio"]}

    @app.get(PREFIX + "/home")
    async def home(request: Request):
        """The board as a Claude Code status screen: counts only, nothing from the conversation."""
        no = refused(request)
        if no:
            return no
        state = "Offline" if not channel.ready else "Working" if hub.waiters else "Ready"
        return {"status": "board", "locked": False,
                "hq": stats["asked"] if stats["day"] == time.strftime("%Y-%m-%d") else 0,
                "ledger": len(hub.waiters), "gaps": len(hub.pending), "notes": stats["reply_secs"],
                "next_at": 0, "next_who": "", "next_text": state, "labels": BOARD_LABELS}

    return app, hub, channel, keys


# ── Run: stdio for Claude Code, HTTP for the glasses ──────────────────────

def channel_session() -> bool:
    """Every Claude Code process that loads this MCP config starts a bridge, but only the one started with
    a channels flag delivers our messages, so only it should hold the port."""
    pid = os.getppid()
    for _ in range(5):
        try:
            out = subprocess.run(["ps", "-o", "ppid=,command=", "-p", str(pid)],
                                 capture_output=True, text=True, timeout=5).stdout.strip()
        except (OSError, subprocess.SubprocessError):
            return True                                             # can't tell: listen
        if not out:
            return pid == os.getppid()
        ppid, _, command = out.partition(" ")
        if re.search(r"--(dangerously-load-development-)?channels\b", command):
            return True
        pid = int(ppid or 0)
        if pid <= 1:
            break
    return False


async def serve() -> None:
    import uvicorn

    load_env(state_dir() / ".env")
    app, hub, channel, keys = build()
    if not keys.accounts():
        log("no glasses paired yet: run `python3 server/claude_channel pair` for a key")
    loop = asyncio.get_running_loop()
    reader = asyncio.StreamReader(limit=32 * 1024 * 1024)
    await loop.connect_read_pipe(lambda: asyncio.StreamReaderProtocol(reader), sys.stdin)

    host = os.environ.get("PARKER_CHANNEL_HOST") or "127.0.0.1"
    port = int(os.environ.get("PARKER_CHANNEL_PORT") or 8790)
    mode = (os.environ.get("PARKER_CHANNEL_LISTEN") or "auto").lower()
    http = http_task = None
    if mode == "always" or (mode == "auto" and channel_session()):
        http = uvicorn.Server(uvicorn.Config(app, host=host, port=port, log_config=None, access_log=False,
                                             log_level="warning", timeout_keep_alive=200))

        async def run_http():
            try:
                await http.serve()
            except SystemExit:
                log(f"could not listen on {host}:{port}: is another session already running the bridge?")
                os._exit(1)
        http_task = loop.create_task(run_http())
        log(f"listening on http://{host}:{port}{PREFIX}/voice")
        relay_url, relay_key = os.environ.get("PARKER_RELAY_URL") or "", os.environ.get("PARKER_RELAY_KEY") or ""
        if relay_url and relay_key:
            from claude_channel.relay import run_relay
            loop.create_task(run_relay(relay_url, relay_key, app.state.ask, hub, channel))
    else:
        log("not listening: this Claude Code wasn't started with --dangerously-load-development-channels "
            "(set PARKER_CHANNEL_LISTEN=always to override)")

    while line := await reader.readline():
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        for m in msg if isinstance(msg, list) else [msg]:
            out = channel.handle(m) if isinstance(m, dict) else None
            if out:
                channel.write(out)
    log("Claude Code closed the channel; exiting")
    if http:
        http.should_exit = True
        await http_task


def main(argv: list[str]) -> int:
    keys = Keys(state_dir() / "keys.json")
    cmd = argv[0] if argv else "serve"
    if cmd == "serve":
        asyncio.run(serve())
    elif cmd == "pair":
        account = argv[1] if len(argv) > 1 else "glasses"
        key = keys.pair(account)
        print(f"Paired {account}. Put these in the app's parker.properties (the key is shown once):\n\n"
              f"parker.url=https://<your HTTPS host>{PREFIX}/voice\nparker.key={key}\nparker.account={account}")
    elif cmd == "unpair" and len(argv) > 1:
        print(f"Removed {keys.unpair(argv[1])} key(s) for {argv[1]}.")
    elif cmd == "pairs":
        print("\n".join(keys.accounts()) or "No glasses paired.")
    else:
        print("usage: python3 server/claude_channel [serve | pair [ACCOUNT] | unpair ACCOUNT | pairs]", file=sys.stderr)
        return 2
    return 0
