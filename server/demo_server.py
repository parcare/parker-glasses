"""A demo server for Parker on Rokid Glasses: speaks PROTOCOL.md with demo figures.

    pip install -r requirements.txt
    PARKER_DEMO_KEY=change-me uvicorn demo_server:app --host 0.0.0.0 --port 8080

The app only talks HTTPS, so put this behind Caddy, a Cloudflare tunnel or
Tailscale Funnel, and set parker.url to https://<that host>/parker/rokid/voice.
Replace answer() with your own speech-to-text, model and voice.
"""
import base64
import hmac
import json
import os
import time

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse

app = FastAPI(title="Parker glasses demo server")
KEY = os.environ.get("PARKER_DEMO_KEY", "")
ACCOUNT = os.environ.get("PARKER_DEMO_ACCOUNT", "glasses")


def refused(request: Request):
    """The response that turns this caller away, or None."""
    if not KEY:
        return JSONResponse({"error": "set PARKER_DEMO_KEY"}, status_code=503)
    scheme, _, token = (request.headers.get("authorization") or "").partition(" ")
    if scheme.lower() != "bearer" or not hmac.compare_digest(token.strip(), KEY):
        return JSONResponse({"error": "unauthorised"}, status_code=401)
    if (request.headers.get("x-parker-account") or "").strip() != ACCOUNT:
        return JSONResponse({"error": "not paired"}, status_code=403)
    return None


def answer(wav: bytes, image: bytes, followup: bool) -> dict:
    """Your assistant goes here. This one only reports what it received."""
    seconds = max(0, len(wav) - 44) / 32000          # 16 kHz mono 16-bit
    if followup and seconds < 0.5:
        return {"status": "ignored", "heard": "", "say": "", "audio": None}
    said = "a photo and " if image else ""
    return {"status": "answered", "heard": "(demo: no speech-to-text)",
            "say": "Demo server. I got %s%.1f seconds of audio. Plug your own model into answer()." % (said, seconds),
            "audio": None}


@app.post("/parker/rokid/voice")
async def voice(request: Request):
    no = refused(request)
    if no:
        return no
    body = await request.body()
    wav, image = body, b""
    if (request.headers.get("content-type") or "").startswith("application/json"):
        try:
            j = json.loads(body or b"{}")
            wav = base64.b64decode(j.get("audio") or "")
            image = base64.b64decode(j.get("image") or "")
        except (ValueError, TypeError):
            return JSONResponse({"error": "bad body"}, status_code=400)
    return answer(wav, image, request.headers.get("x-parker-listen") == "followup")


@app.get("/parker/rokid/news")
async def news(request: Request):
    return refused(request) or {"status": "none", "count": 0, "say": "", "audio": None}


@app.get("/parker/rokid/home")
async def home(request: Request):
    return refused(request) or {"status": "board", "locked": False, "hq": 3, "ledger": 4, "gaps": 2,
                                "notes": 12, "next_at": int(time.time()) + 45 * 60, "next_who": "A.B."}
