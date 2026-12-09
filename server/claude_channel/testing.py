"""The bridge wired to a stand-in for Claude Code, for tests: it answers every turn through the real
MCP `reply` tool, the way a live session would."""
from __future__ import annotations

import asyncio
import itertools
from pathlib import Path

from .bridge import build


def bridge_with_fake_claude(directory: Path, key: str, account: str, answer=None):
    """(app, hub, channel, sent): `sent` collects every message the bridge sent to Claude Code."""
    sent: list[dict] = []
    ids = itertools.count(1)
    answer = answer or (lambda content, meta: {"text": "You said: " + content})

    def write(msg: dict) -> None:
        sent.append(msg)
        if msg.get("method") != "notifications/claude/channel":
            return
        params = msg["params"]
        args = {"chat_id": params["meta"]["chat_id"], **answer(params["content"], params["meta"])}
        call = {"jsonrpc": "2.0", "id": next(ids), "method": "tools/call", "params": {"name": "reply", "arguments": args}}
        asyncio.get_running_loop().call_soon(lambda: sent.append(channel.handle(call)))

    app, hub, channel, keys = build(Path(directory), write)
    keys.pair(account, key)
    channel.handle({"jsonrpc": "2.0", "id": 0, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}})
    channel.handle({"jsonrpc": "2.0", "method": "notifications/initialized"})
    return app, hub, channel, sent
