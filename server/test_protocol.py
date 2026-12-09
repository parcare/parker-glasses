"""PROTOCOL.md conformance: does a server speak what the glasses expect?

    pip install -r requirements.txt pytest httpx
    pytest server/test_protocol.py                         # against demo_server.py, in-process
    PARKER_TEST_SERVER=bridge pytest server/test_protocol.py   # against the Claude Code channel, in-process

    # against your own server (HTTPS), with a real pair's key and account:
    PARKER_TEST_URL=https://parker.example.com/parker/rokid \
    PARKER_TEST_KEY=... PARKER_TEST_ACCOUNT=glasses pytest server/test_protocol.py

The voice checks send one second of silence, so a live run asks your model nothing it has to answer.
"""
import base64
import io
import os
import struct
import sys
import wave

import pytest

LIVE = os.environ.get("PARKER_TEST_URL", "").rstrip("/")
KEY = os.environ.get("PARKER_TEST_KEY") or "demo-key-for-tests"
ACCOUNT = os.environ.get("PARKER_TEST_ACCOUNT") or "glasses"
SERVER = os.environ.get("PARKER_TEST_SERVER") or "demo"            # in-process: demo or bridge
VOICE_STATUSES = {"answered", "gate", "working", "ignored", "stop"}
NEWS_STATUSES = {"none", "news", "locked", "pairing", "sealed"}


@pytest.fixture(scope="module")
def client(tmp_path_factory):
    if LIVE:
        import httpx
        assert LIVE.startswith("https://"), "the glasses only talk HTTPS"
        with httpx.Client(base_url=LIVE + "/", timeout=180) as c:
            yield c
        return
    sys.path.insert(0, os.path.dirname(__file__))
    from fastapi.testclient import TestClient
    if SERVER == "bridge":
        from claude_channel.testing import bridge_with_fake_claude
        app = bridge_with_fake_claude(tmp_path_factory.mktemp("channel"), KEY, ACCOUNT)[0]
    else:
        os.environ["PARKER_DEMO_KEY"] = KEY
        os.environ["PARKER_DEMO_ACCOUNT"] = ACCOUNT
        import demo_server
        demo_server.KEY, demo_server.ACCOUNT = KEY, ACCOUNT
        app = demo_server.app
    with TestClient(app, base_url="http://test/parker/rokid/") as c:
        yield c


def headers(key=KEY, account=ACCOUNT, **extra):
    h = {"X-Parker-Account": account, "X-Parker-App": "0.0.0 (0) conformance"}
    if key is not None:
        h["Authorization"] = "Bearer " + key
    h.update(extra)
    return h


def silence(seconds=1.0):
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(struct.pack("<h", 0) * int(16000 * seconds))
    return buf.getvalue()


def voice(client, body, ctype="audio/wav", **h):
    kw = {"json": body} if ctype == "application/json" else {"content": body}
    return client.post("voice", headers=headers(**h) | {"Content-Type": ctype}, **kw)


def path(name):
    return name                                                    # relative to .../parker/rokid/


# ── Every request ──────────────────────────────────────────────────────

@pytest.mark.parametrize("name", ["news", "home"])
def test_no_key_is_401(client, name):
    assert client.get(path(name), headers=headers(key=None)).status_code == 401


@pytest.mark.parametrize("name", ["news", "home"])
def test_wrong_key_is_401(client, name):
    assert client.get(path(name), headers=headers(key="not-the-key")).status_code == 401


@pytest.mark.parametrize("name", ["news", "home"])
def test_unpaired_account_is_403(client, name):
    assert client.get(path(name), headers=headers(account="someone-elses-glasses")).status_code == 403


# ── POST .../voice ─────────────────────────────────────────────────────

def check_voice_reply(r):
    assert r.status_code == 200
    j = r.json()
    assert isinstance(j.get("status"), str)
    assert isinstance(j.get("say", ""), str)
    audio = j.get("audio")
    if audio:
        base64.b64decode(audio, validate=True)
    return j


def test_voice_wav(client):
    j = check_voice_reply(voice(client, silence(), **{"X-Parker-Message": "conf-1"}))
    assert j["status"] in VOICE_STATUSES or j.get("say")


def test_voice_json_with_photo(client):
    photo = base64.b64encode(b"\xff\xd8\xff\xd9").decode()          # smallest JPEG markers
    body = {"audio": base64.b64encode(silence(0.5)).decode(), "image": photo}
    check_voice_reply(voice(client, body, ctype="application/json", **{"X-Parker-Message": "conf-2"}))


def test_followup_silence_is_not_answered(client):
    j = check_voice_reply(voice(client, silence(0.2), **{"X-Parker-Message": "conf-3", "X-Parker-Listen": "followup"}))
    assert j["status"] in ("ignored", "stop"), "a hands-free listen that heard nothing must not get an answer"


def test_voice_without_key_is_401(client):
    assert voice(client, silence(), key=None).status_code == 401


# ── GET .../news ───────────────────────────────────────────────────────

def test_news_shape(client):
    r = client.get(path("news"), headers=headers())
    assert r.status_code == 200
    j = r.json()
    assert j["status"] in NEWS_STATUSES
    if j["status"] == "news":
        assert isinstance(j.get("count"), int) and j.get("say")


# ── GET .../home ───────────────────────────────────────────────────────

def test_home_board_shape(client):
    r = client.get(path("home"), headers=headers())
    assert r.status_code == 200
    j = r.json()
    if j.get("status") != "board":
        return                                                     # any other status blanks the board
    for k in ("hq", "ledger", "gaps", "notes"):
        assert j.get(k) is None or isinstance(j[k], int), k
    assert isinstance(j.get("next_at", 0), int)
    who = j.get("next_who") or ""
    assert len(who) <= 12 and " " not in who.strip(".").replace(". ", "."), \
        "next_who is initials only: the lens is readable by anyone beside you"
    assert len(j.get("next_text") or "") <= 22, "next_text fits the wide tile"
    labels = j.get("labels") or {}
    assert isinstance(labels, dict) and set(labels) <= {"hq", "ledger", "gaps", "notes", "next"}
    assert all(isinstance(v, str) and len(v) <= 14 for v in labels.values()), "a label fits its tile"
