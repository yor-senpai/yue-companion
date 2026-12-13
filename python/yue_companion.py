#!/usr/bin/env python3
"""Yue 2.2 Python Companion CLI & Optional Local Backend Bridge.

Runs using Python 3 standard library only (zero external dependencies):
1. Dynamically discovers available Gemini models via GET /v1beta/models
   (separating generateContent text models like gemini-3.5-flash-lite from
   bidiGenerateContent Live audio models).
2. Runs interactive CLI companion with Rox-style command planning + session-isolated
   relevance-scored memory + latency timing metrics.
3. Runs local HTTP companion server (/health, /plan, /history, /memory, /models).
"""

from __future__ import annotations

import argparse
import json
import os
import time
import urllib.error
import urllib.request
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from yue_engine import CommandHistoryStore, CommandPlanner, IntentAnalyzer, MemoryBrain

DEFAULT_TEXT_MODEL = "models/gemini-3.5-flash-lite"
TEXT_MODEL_FALLBACKS = (
    "models/gemini-3.5-flash-lite",
    "models/gemini-3.5-flash",
    "models/gemini-3.0-flash",
    "models/gemini-2.5-flash-lite",
    "models/gemini-2.5-flash",
)

SYSTEM_PROMPT = (
    "You are Yue, a warm, witty, playful female AI companion. Always use feminine Hindi/Hinglish "
    "grammar in Roman script when replying in Hinglish, and English in English. Never call "
    "the user 'senpai', and never bring up unrelated past topics on a new question."
)


def parse_gemini_models(raw_json: str) -> dict[str, list[str]]:
    data = json.loads(raw_json)
    text_models: list[str] = []
    live_models: list[str] = []
    for m in data.get("models", []):
        name = str(m.get("name", ""))
        methods = set(m.get("supportedGenerationMethods", []))
        if "generateContent" in methods and "native-audio" not in name:
            text_models.append(name)
        if "bidiGenerateContent" in methods and any(k in name for k in ("native-audio", "-live")):
            live_models.append(name)
    return {"text": text_models, "live": live_models}


def discover_text_models(api_key: str) -> list[str]:
    url = f"https://generativelanguage.googleapis.com/v1beta/models?pageSize=100&key={api_key}"
    try:
        with urllib.request.urlopen(url, timeout=10) as resp:
            parsed = parse_gemini_models(resp.read().decode("utf-8"))
        available = set(parsed["text"])
        ordered = [m for m in TEXT_MODEL_FALLBACKS if m in available]
        for m in parsed["text"]:
            if "flash" in m and m not in ordered:
                ordered.append(m)
        return ordered or list(TEXT_MODEL_FALLBACKS)
    except Exception:
        return list(TEXT_MODEL_FALLBACKS)


def call_gemini_text(api_key: str, prompt: str, system_prompt: str) -> tuple[str, int]:
    start_ms = int(time.time() * 1000)
    candidates = discover_text_models(api_key)
    payload = {
        "systemInstruction": {"parts": [{"text": system_prompt}]},
        "contents": [{"role": "user", "parts": [{"text": prompt}]}],
    }

    last_err = "Unknown Gemini error"
    for model_name in candidates:
        clean_model = model_name.removeprefix("models/")
        url = f"https://generativelanguage.googleapis.com/v1beta/models/{clean_model}:generateContent?key={api_key}"
        req = urllib.request.Request(
            url,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=25) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            text = (
                data.get("candidates", [{}])[0]
                .get("content", {})
                .get("parts", [{}])[0]
                .get("text", "Done.")
            )
            elapsed = max(0, int(time.time() * 1000) - start_ms)
            return text, elapsed
        except urllib.error.HTTPError as exc:
            last_err = f"HTTP {exc.code}: {exc.reason}"
            if exc.code == 404:
                continue
            if exc.code in {429, 500, 503}:
                time.sleep(0.8)
                continue
            raise
    raise RuntimeError(last_err)


class YueCompanionHandler(BaseHTTPRequestHandler):
    def __init__(self, *args: Any, data_dir: Path, **kwargs: Any) -> None:
        self.brain = MemoryBrain(data_dir)
        self.history = CommandHistoryStore(data_dir / "command_history.json")
        super().__init__(*args, **kwargs)

    def do_GET(self) -> None:
        if self.path == "/health":
            self._send_json(
                200,
                {
                    "status": "ok",
                    "service": "yue-python-companion",
                    "version": "2.2-v5.3.0",
                    "defaultTextModel": DEFAULT_TEXT_MODEL,
                },
            )
        elif self.path == "/history":
            self._send_json(200, {"records": [r.to_dict() for r in self.history.records]})
        elif self.path == "/memory":
            self._send_json(200, {"memories": [e.__dict__ for e in self.brain.entries]})
        elif self.path == "/models":
            key = os.getenv("GEMINI_API_KEY", "").strip()
            models = discover_text_models(key) if key else list(TEXT_MODEL_FALLBACKS)
            self._send_json(200, {"textModels": models})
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
    print("=== Yue 2.2 (v5.3.0) Python Companion (type 'exit' to quit) ===")
    while True:
        try:
            user = input("You: ").strip()
        except (EOFError, KeyboardInterrupt):
            print("\nBye!")
            return
        if not user or user.lower() in {"exit", "quit"}:
            return
        if user.lower() == "/new":
            sid = brain.start_new_session()
            print(f"[session] Started isolated session {sid}")
            continue

        saved = brain.ingest_utterance(user, "cli")
        for s in saved:
            print(f"[memory saved] {s.category}: {s.content}")
        action, args = IntentAnalyzer.classify(user, history)
        if action != "chat":
            plan = CommandPlanner.build_plan(action, args)
            history.record(plan)
            print(f"[command plan] {plan.intent} -> steps={[st.name for st in plan.steps]}")
        if api_key:
            ctx = f"{SYSTEM_PROMPT}\n\n{brain.build_prompt_context(user)}\n\n[RECENT COMMANDS]\n{history.build_context_block()}"
            try:
                reply, elapsed_ms = call_gemini_text(api_key, user, ctx)
                reply = f"{reply} [{elapsed_ms}ms]"
            except Exception as exc:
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
