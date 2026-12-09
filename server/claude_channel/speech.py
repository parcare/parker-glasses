"""Speech-to-text and voice for the Claude Code bridge. Both are optional.

Without speech-to-text the bridge can still send photos, but it can't hear questions. Without a voice
the bridge answers with text only (`audio: null`) and the glasses speak with their own voice.

Pick one of each with environment variables (in the MCP server's `env`, or in
~/.claude/channels/parker-glasses/.env):

    PARKER_STT_URL   an OpenAI-compatible /v1/audio/transcriptions endpoint (OpenAI, Groq, a local
                     whisper.cpp or faster-whisper server); PARKER_STT_KEY, PARKER_STT_MODEL (whisper-1)
    PARKER_STT_CMD   a command run with the WAV file's path added at the end; it prints the words
                     (for example `whisper-cli -nt -np -m ggml-base.en.bin -f`)

    PARKER_TTS_URL   an OpenAI-compatible /v1/audio/speech endpoint that returns MP3;
                     PARKER_TTS_KEY, PARKER_TTS_MODEL (tts-1), PARKER_TTS_VOICE (alloy)
    PARKER_TTS_CMD   a command that reads the text on stdin and writes MP3 to stdout

Or replace transcribe() and speak() below with your own.
"""
from __future__ import annotations

import array
import io
import json
import os
import shlex
import subprocess
import sys
import tempfile
import urllib.request
import uuid
import wave

TIMEOUT_S = 60


def has_sound(wav: bytes, floor: int = 120) -> bool:
    """True when the WAV holds more than silence (RMS above `floor` on a 16-bit scale)."""
    if len(wav) <= 44:
        return False
    try:
        with wave.open(io.BytesIO(wav)) as w:
            frames = w.readframes(w.getnframes())
    except (wave.Error, EOFError):
        frames = wav[44:]
    samples = array.array("h", frames[: len(frames) // 2 * 2])
    if sys.byteorder == "big":
        samples.byteswap()
    if not samples:
        return False
    return (sum(s * s for s in samples) / len(samples)) ** 0.5 > floor


def stt_configured() -> bool:
    return bool(os.environ.get("PARKER_STT_URL") or os.environ.get("PARKER_STT_CMD"))


def transcribe(wav: bytes) -> str:
    """The words in a 16 kHz mono WAV, or "" when no speech-to-text is set up."""
    url, cmd = os.environ.get("PARKER_STT_URL"), os.environ.get("PARKER_STT_CMD")
    if url:
        fields = {"model": os.environ.get("PARKER_STT_MODEL") or "whisper-1", "response_format": "json"}
        body, ctype = _multipart(fields, "file", "turn.wav", "audio/wav", wav)
        req = urllib.request.Request(url, data=body, headers={"Content-Type": ctype, **_bearer("PARKER_STT_KEY")})
        with urllib.request.urlopen(req, timeout=TIMEOUT_S) as r:
            return (json.load(r).get("text") or "").strip()
    if cmd:
        with tempfile.NamedTemporaryFile(suffix=".wav") as f:
            f.write(wav)
            f.flush()
            out = subprocess.run(shlex.split(cmd) + [f.name], capture_output=True, timeout=TIMEOUT_S, check=True)
        return out.stdout.decode("utf-8", "replace").strip()
    return ""


def speak(text: str) -> bytes | None:
    """MP3 of `text`, or None so the glasses use their own voice."""
    url, cmd = os.environ.get("PARKER_TTS_URL"), os.environ.get("PARKER_TTS_CMD")
    if not text or not (url or cmd):
        return None
    if url:
        payload = {"model": os.environ.get("PARKER_TTS_MODEL") or "tts-1", "input": text[:4000],
                   "voice": os.environ.get("PARKER_TTS_VOICE") or "alloy", "response_format": "mp3"}
        req = urllib.request.Request(url, data=json.dumps(payload).encode(),
                                     headers={"Content-Type": "application/json", **_bearer("PARKER_TTS_KEY")})
        with urllib.request.urlopen(req, timeout=TIMEOUT_S) as r:
            return r.read() or None
    out = subprocess.run(shlex.split(cmd), input=text.encode(), capture_output=True, timeout=TIMEOUT_S, check=True)
    return out.stdout or None


def _bearer(env: str) -> dict:
    key = os.environ.get(env)
    return {"Authorization": "Bearer " + key} if key else {}


def _multipart(fields: dict, name: str, filename: str, ctype: str, data: bytes) -> tuple[bytes, str]:
    boundary = uuid.uuid4().hex
    parts = [b"--%s\r\nContent-Disposition: form-data; name=\"%s\"\r\n\r\n%s\r\n" % (boundary.encode(), k.encode(), v.encode())
             for k, v in fields.items()]
    parts.append(b"--%s\r\nContent-Disposition: form-data; name=\"%s\"; filename=\"%s\"\r\nContent-Type: %s\r\n\r\n"
                 % (boundary.encode(), name.encode(), filename.encode(), ctype.encode()) + data + b"\r\n")
    parts.append(b"--%s--\r\n" % boundary.encode())
    return b"".join(parts), "multipart/form-data; boundary=" + boundary
