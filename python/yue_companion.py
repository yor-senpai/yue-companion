#!/usr/bin/env python3
"""Yue 2.2 Python Companion CLI & Optional Local Backend Bridge.

Runs using Python 3 standard library only (zero external dependencies).
Can act as:
1. Interactive CLI companion with Gemini REST + Rox-style intent/plan + persistent memory
2. Local HTTP companion server (/health, /plan, /history, /memory) compatible with
   Yue Android's "Optional External Backend URL" in Settings.
"""

from __future__ import annotations

import argparse
import json
import os
import urllib.error
import urllib.request
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from yue_engine import CommandHistoryStore, CommandPlanner, IntentAnalyzer, MemoryBrain

SYSTEM_PROMPT = (
    "You are Yue, a warm, witty, female AI companion. Always use feminine Hindi/Hinglish "
    "grammar in Roman script when replying in Hinglish, and English in English. Never call "
    "the user 'senpai'."
)


def call_gemini_text(api_key: str, prompt: str, system_prompt: str) -> str:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key={api_key}"
    payload = {
        "systemInstruction": {"parts": [{"text": system_prompt}]},
        "contents": [{"role": "user", "parts": [{"text": prompt}]}],
    }
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=25) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return (
        data.get("candidates", [{}])[0]
        .get("content", {})
        .get("parts", [{}])[0]
        .get("text", "Done.")
    )


class YueCompanionHandler(BaseHTTPRequestHandler):
    def __init__(self, *args: Any, data_dir: Path, **kwargs: Any) -> None:
        self.brain = MemoryBrain(data_dir)
        self.history = CommandHistoryStore(data_dir / "command_history.json")
        super().__init__(*args, **kwargs)

    def do_GET(self) -> None:
        if self.path == "/health":
            self._send_json(200, {"status": "ok", "service": "yue-python-companion", "version": "2.2"})
        elif self.path == "/history":
            self._send_json(200, {"records": [r.to_dict() for r in self.history.records]})
        elif self.path == "/memory":
            self._send_json(200, {"memories": [e.__dict__ for e in self.brain.entries]})
        else:
            self._send_json(404, {"error": "Not found"})

    def do_POST(self) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length).decode("utf-8") or "{}") if length else {}
        if self.path == "/plan":
            text = str(body.get("text", ""))
            self.brain.ingest_utterance(text, "http")
            action, args = IntentAnalyzer.classify(text, self.history)
            plan = CommandPlanner.build_plan(action, args)
            self.history.record(plan)
            self._send_json(200, {"action": action, "args": args, "plan": plan.to_dict()})
        else:
            self._send_json(404, {"error": "Not found"})

    def _send_json(self, code: int, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, format: str, *args: Any) -> None:
        pass


def run_cli(data_dir: Path) -> None:
    brain = MemoryBrain(data_dir)
    history = CommandHistoryStore(data_dir / "command_history.json")
    api_key = os.getenv("GEMINI_API_KEY", "").strip()
    print("=== Yue 2.2 Python Companion (type 'exit' to quit) ===")
    while True:
        try:
            user = input("You: ").strip()
        except (EOFError, KeyboardInterrupt):
            print("\nBye!")
            return
        if not user or user.lower() in {"exit", "quit"}:
            return
        saved = brain.ingest_utterance(user, "cli")
        for s in saved:
            print(f"[memory saved] {s.category}: {s.content}")
        action, args = IntentAnalyzer.classify(user, history)
        if action != "chat":
            plan = CommandPlanner.build_plan(action, args)
            history.record(plan)
            print(f"[command plan] {plan.intent} -> steps={[st.name for st in plan.steps]}")
        if api_key:
            ctx = f"{SYSTEM_PROMPT}\n\n[MEMORIES]\n{brain.to_markdown()}\n\n[RECENT COMMANDS]\n{history.build_context_block()}"
            try:
                reply = call_gemini_text(api_key, user, ctx)
            except urllib.error.URLError as exc:
                reply = f"(Offline/API error: {exc})"
        else:
            reply = f"Main samajh gayi! Action planned: {action} ({args}). Set GEMINI_API_KEY for full Gemini replies."
        brain.log_turn(user, reply)
        print(f"Yue: {reply}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Yue 2.2 Python Companion")
    parser.add_argument("--serve", action="store_true", help="Run local HTTP companion server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--data-dir", default=".yue_python_data")
    args = parser.parse_args()

    data_dir = Path(args.data_dir)
    if args.serve:
        handler = partial(YueCompanionHandler, data_dir=data_dir)
        server = ThreadingHTTPServer((args.host, args.port), handler)
        print(f"Yue Python Companion listening on http://{args.host}:{args.port}")
        server.serve_forever()
    else:
        run_cli(data_dir)


if __name__ == "__main__":
    main()
