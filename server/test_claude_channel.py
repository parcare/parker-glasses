"""The Claude Code channel's own checks, beyond PROTOCOL.md (test_protocol.py covers that).

    pip install -r requirements.txt pytest httpx
    pytest server/test_claude_channel.py
"""
import base64
import io
import json
import math
import os
import stat
import struct
import subprocess
import sys
import wave
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

HERE = Path(__file__).parent
sys.path.insert(0, str(HERE))
from claude_channel import bridge, speech  # noqa: E402
from claude_channel.testing import bridge_with_fake_claude  # noqa: E402

KEY, ACCOUNT = "k" * 43, "glasses"


def tone(seconds=1.0):
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(b"".join(struct.pack("<h", int(8000 * math.sin(i / 8))) for i in range(int(16000 * seconds))))
    return buf.getvalue()


def headers(**extra):
    return {"Authorization": "Bearer " + KEY, "X-Parker-Account": ACCOUNT, **extra}


@pytest.fixture
def stt(monkeypatch):
    monkeypatch.setenv("PARKER_STT_CMD", "unused")
    monkeypatch.setattr(speech, "transcribe", lambda wav: "what's on today")


def make(tmp_path, answer=None):
    app, hub, channel, sent = bridge_with_fake_claude(tmp_path, KEY, ACCOUNT, answer)
    return TestClient(app, base_url="http://test/parker/rokid/"), hub, channel, sent


def channel_messages(sent):
    return [m["params"] for m in sent if m.get("method") == "notifications/claude/channel"]


# ── MCP over stdio, as Claude Code starts it ──────────────────────────────

def test_stdio_handshake(tmp_path):
    env = dict(os.environ, PARKER_CHANNEL_DIR=str(tmp_path), PARKER_CHANNEL_LISTEN="never")
    p = subprocess.Popen([sys.executable, str(HERE / "claude_channel")], env=env,
                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    msgs = [{"jsonrpc": "2.0", "id": 1, "method": "initialize",
             "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "0"}}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "reply", "arguments": {"chat_id": "x"}}}]
    out, err = p.communicate("".join(json.dumps(m) + "\n" for m in msgs).encode(), timeout=30)
    assert p.returncode == 0, err.decode()
    init, tools, call = (json.loads(line) for line in out.decode().splitlines())
    assert init["result"]["capabilities"]["experimental"] == {"claude/channel": {}}
    assert init["result"]["serverInfo"]["name"] == "parker-glasses"
    assert "reply tool" in init["result"]["instructions"]
    assert [t["name"] for t in tools["result"]["tools"]] == ["reply"]
    assert call["result"]["isError"], "a reply with no text is refused"


# ── Keys ──────────────────────────────────────────────────────────────────

def test_keys_file_is_private(tmp_path):
    keys = bridge.Keys(tmp_path / "channel" / "keys.json")
    key = keys.pair("glasses")
    assert stat.S_IMODE(keys.path.stat().st_mode) == 0o600
    assert stat.S_IMODE(keys.path.parent.stat().st_mode) == 0o700
    assert keys.account_for(key) == "glasses" and keys.account_for("nope") is None
    os.chmod(keys.path, 0o644)
    keys.accounts()
    assert stat.S_IMODE(keys.path.stat().st_mode) == 0o600, "a loosened key file is tightened on read"


def test_each_key_is_bound_to_its_account(tmp_path):
    client, *_ = make(tmp_path)
    other = bridge.Keys(tmp_path / "keys.json").pair("second-pair")
    ok = client.get("home", headers={"Authorization": "Bearer " + other, "X-Parker-Account": "second-pair"})
    assert ok.status_code == 200
    swapped = client.get("home", headers={"Authorization": "Bearer " + other, "X-Parker-Account": ACCOUNT})
    assert swapped.status_code == 403


def test_health_is_public_and_says_nothing_else(tmp_path):
    client, *_ = make(tmp_path)
    r = client.get("health")
    assert r.status_code == 200 and r.json() == {"status": "ok", "claude": True}


# ── Voice turns through Claude Code ───────────────────────────────────────

def test_turn_reaches_claude_and_reply_comes_back(tmp_path, stt):
    client, hub, channel, sent = make(tmp_path)
    r = client.post("voice", content=tone(), headers=headers(**{"X-Parker-Message": "apk-1", "Content-Type": "audio/wav"}))
    assert r.json() == {"status": "answered", "heard": "what's on today", "say": "You said: what's on today", "audio": None}
    (msg,) = channel_messages(sent)
    assert msg["content"] == "what's on today"
    assert msg["meta"] == {"chat_id": "apk-1", "account": ACCOUNT, "listen": "tap"}
    assert not hub.waiters


def test_photo_is_saved_privately_and_named_in_the_tag(tmp_path):
    client, hub, channel, sent = make(tmp_path)
    body = {"audio": "", "image": base64.b64encode(b"\xff\xd8\xff\xd9").decode()}
    r = client.post("voice", json=body, headers=headers(**{"X-Parker-Message": "apk-2"}))
    assert r.json()["status"] == "answered"
    (msg,) = channel_messages(sent)
    photo = Path(msg["meta"]["image_path"])
    assert photo.read_bytes() == b"\xff\xd8\xff\xd9"
    assert stat.S_IMODE(photo.stat().st_mode) == 0o600


def test_followup_not_for_claude_is_ignored(tmp_path, stt):
    client, hub, channel, sent = make(tmp_path, answer=lambda c, m: {"status": "ignored"})
    r = client.post("voice", content=tone(), headers=headers(**{"X-Parker-Listen": "followup", "Content-Type": "audio/wav"}))
    assert r.json()["status"] == "ignored" and r.json()["say"] == ""
    assert channel_messages(sent)[0]["meta"]["listen"] == "followup"


def test_late_reply_is_read_out_by_news(tmp_path, stt, monkeypatch):
    monkeypatch.setenv("PARKER_CHANNEL_WAIT", "0.05")
    client, hub, channel, sent = make(tmp_path, answer=lambda c, m: {})   # an empty reply: not in time
    r = client.post("voice", content=tone(), headers=headers(**{"X-Parker-Message": "apk-3", "Content-Type": "audio/wav"}))
    assert r.json()["status"] == "working" and r.json()["say"]
    done = channel.handle({"jsonrpc": "2.0", "id": 9, "method": "tools/call",
                           "params": {"name": "reply", "arguments": {"chat_id": "apk-3", "text": "Tests pass."}}})
    assert "queued" in done["result"]["content"][0]["text"]
    news = client.get("news", headers=headers()).json()
    assert news["status"] == "news" and news["count"] == 1 and news["say"] == "Tests pass."
    assert client.get("news", headers=headers()).json()["status"] == "none"


def test_no_speech_to_text_says_so(tmp_path, monkeypatch):
    for k in ("PARKER_STT_URL", "PARKER_STT_CMD"):
        monkeypatch.delenv(k, raising=False)
    client, hub, channel, sent = make(tmp_path)
    r = client.post("voice", content=tone(), headers=headers(**{"Content-Type": "audio/wav"}))
    assert r.json()["status"] == "setup" and not channel_messages(sent)


def test_offline_when_claude_code_is_not_connected(tmp_path):
    app, hub, channel, keys = bridge.build(tmp_path, write=lambda m: None)
    keys.pair(ACCOUNT, KEY)
    r = TestClient(app, base_url="http://test/parker/rokid/").post(
        "voice", content=tone(), headers=headers(**{"Content-Type": "audio/wav"}))
    assert r.json()["status"] == "offline"


def test_voice_from_tts_is_base64_mp3(tmp_path, stt, monkeypatch):
    monkeypatch.setattr(speech, "speak", lambda text: b"ID3fake-mp3")
    client, *_ = make(tmp_path)
    r = client.post("voice", content=tone(), headers=headers(**{"Content-Type": "audio/wav"}))
    assert base64.b64decode(r.json()["audio"]) == b"ID3fake-mp3"


def test_silence_has_no_sound():
    silent = io.BytesIO()
    with wave.open(silent, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(b"\0\0" * 16000)
    assert not speech.has_sound(silent.getvalue()) and speech.has_sound(tone())


def test_board_is_claude_code_status(tmp_path, stt):
    client, hub, channel, sent = make(tmp_path)
    client.post("voice", content=tone(), headers=headers(**{"Content-Type": "audio/wav"}))
    j = client.get("home", headers=headers()).json()
    assert j["status"] == "board" and j["next_text"] == "Ready"
    assert (j["hq"], j["ledger"], j["gaps"]) == (1, 0, 0) and isinstance(j["notes"], int)
    assert j["labels"]["hq"] == "Asked today" and j["labels"]["next"] == "Claude Code"
    channel.ready = False
    assert client.get("home", headers=headers()).json()["next_text"] == "Offline"


def test_relay_takes_a_turn_from_the_server_and_posts_the_answer(tmp_path, monkeypatch):
    """Relay mode: the bridge long-polls a Parker server for turns instead of the glasses calling in."""
    import asyncio
    import base64
    from claude_channel import relay

    app, hub, channel, sent = bridge_with_fake_claude(tmp_path, KEY, ACCOUNT)
    turns = [{"turn": {"id": "apk-1", "text": "what's on today", "listen": "tap", "account": "nic",
                       "image": base64.b64encode(b"\xff\xd8jpeg").decode()}}]
    posted, keys_seen = [], set()

    def fake_call(method, url, key, body=None, timeout=20.0):
        keys_seen.add(key)
        if method == "GET":
            assert url == "https://parker.example/relay/next"
            return turns.pop(0) if turns else {"turn": None}
        assert url == "https://parker.example/relay/reply"
        posted.append(body)
        return {"ok": True}

    monkeypatch.setattr(relay, "_call", fake_call)

    async def run():
        task = asyncio.create_task(relay.run_relay("https://parker.example/relay/", "relay-key",
                                                   app.state.ask, hub, channel))
        for _ in range(100):
            if posted:
                break
            await asyncio.sleep(0.02)
        task.cancel()

    asyncio.run(run())
    assert posted == [{"id": "apk-1", "status": "answered", "text": "You said: what's on today"}]
    assert keys_seen == {"relay-key"}
    meta = channel_messages(sent)[0]["meta"]
    assert meta["chat_id"] == "relay-apk-1" and meta["account"] == "nic"
    assert Path(meta["image_path"]).read_bytes() == b"\xff\xd8jpeg"


def test_relay_sends_a_later_answer_back_too(tmp_path, monkeypatch):
    """Claude says "working" first, then answers: both go back to the server."""
    import asyncio
    from claude_channel import relay

    app, hub, channel, sent = bridge_with_fake_claude(
        tmp_path, KEY, ACCOUNT, answer=lambda content, meta: {"text": "On it.", "status": "working"})
    posted = []
    monkeypatch.setattr(relay, "_call", lambda m, u, k, body=None, timeout=20.0:
                        posted.append(body) or {"ok": True} if m == "POST" else {"turn": None})

    async def run():
        await relay.handle({"id": "apk-2", "text": "summarise my inbox"}, "https://x/relay", "k", app.state.ask, hub)
        assert hub.deliver("relay-apk-2", {"status": "answered", "text": "Three emails need you."})
        await asyncio.sleep(0.05)

    asyncio.run(run())
    assert [p["status"] for p in posted] == ["working", "answered"]
    assert posted[1]["text"] == "Three emails need you." and hub.pending == []
