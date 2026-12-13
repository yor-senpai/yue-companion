"""Rox-style modular command engine, intent understanding, verification & history in Python."""

from __future__ import annotations

import json
import re
import time
import uuid
from dataclasses import asdict, dataclass, field
from enum import Enum
from pathlib import Path
from typing import Any


class CommandStatus(str, Enum):
    PENDING = "PENDING"
    RUNNING = "RUNNING"
    WAITING_FOR_UI = "WAITING_FOR_UI"
    VERIFYING = "VERIFYING"
    SUCCESS = "SUCCESS"
    FAILED = "FAILED"
    NEEDS_PERMISSION = "NEEDS_PERMISSION"
    NEEDS_CONFIRMATION = "NEEDS_CONFIRMATION"


@dataclass
class CommandStep:
    name: str
    detail: str = ""
    status: CommandStatus = CommandStatus.PENDING


@dataclass
class CommandRecord:
    intent: str
    action_name: str
    target_app: str = ""
    target_package: str = ""
    query: str = ""
    command_id: str = field(default_factory=lambda: f"cmd-{uuid.uuid4().hex[:8]}")
    steps: list[CommandStep] = field(default_factory=list)
    current_step: str = ""
    status: CommandStatus = CommandStatus.PENDING
    result: str = ""
    verification_status: str = "UNVERIFIED"
    created_at_ms: int = field(default_factory=lambda: int(time.time() * 1000))
    updated_at_ms: int = field(default_factory=lambda: int(time.time() * 1000))

    def to_dict(self) -> dict[str, Any]:
        data = asdict(self)
        data["status"] = self.status.value
        data["steps"] = [
            {"name": s.name, "detail": s.detail, "status": s.status.value}
            for s in self.steps
        ]
        return data

    @classmethod
    def from_dict(cls, raw: dict[str, Any]) -> "CommandRecord":
        steps = [
            CommandStep(
                name=str(s.get("name", "")),
                detail=str(s.get("detail", "")),
                status=CommandStatus(s.get("status", CommandStatus.PENDING.value)),
            )
            for s in raw.get("steps", [])
        ]
        return cls(
            command_id=str(raw.get("command_id", f"cmd-{uuid.uuid4().hex[:8]}")),
            intent=str(raw.get("intent", "")),
            action_name=str(raw.get("action_name", "")),
            target_app=str(raw.get("target_app", "")),
            target_package=str(raw.get("target_package", "")),
            query=str(raw.get("query", "")),
            steps=steps,
            current_step=str(raw.get("current_step", "")),
            status=CommandStatus(raw.get("status", CommandStatus.PENDING.value)),
            result=str(raw.get("result", "")),
            verification_status=str(raw.get("verification_status", "UNVERIFIED")),
            created_at_ms=int(raw.get("created_at_ms", 0)),
            updated_at_ms=int(raw.get("updated_at_ms", 0)),
        )


@dataclass
class PlaybackContext:
    query: str
    target_app: str = "YouTube"
    target_package: str = "com.google.android.youtube"
    selected_index: int = 0
    clicked_labels: list[str] = field(default_factory=list)


class ToolRegistry:
    """Validated structured definitions matching Yue Android's CommandEngine."""

    REQUIRED_PARAMS: dict[str, list[str]] = {
        "open_app": ["app_name"],
        "search_screen": ["query"],
        "tap_element": ["target"],
        "type_text": ["text"],
        "scroll_screen": ["direction"],
        "press_back": [],
        "read_screen": [],
        "capture_screen_context": [],
        "media_play": [],
        "media_pause": [],
        "media_next": [],
        "media_previous": [],
        "check_app_status": [],
        "play_music": ["query"],
        "play_next_result": [],
        "retry_last_command": [],
        "search_files": ["query"],
        "list_files": [],
        "rename_file": ["target_name", "new_name"],
        "move_file": ["target_name", "destination_folder"],
        "delete_file": ["target_name"],
        "save_memory": ["fact"],
        "forget_memory": ["query"],
    }

    ALIASES: dict[str, str] = {
        "tap_screen_element": "tap_element",
        "type_text_on_screen": "type_text",
        "press_system_button": "press_back",
        "analyze_screen_vision": "capture_screen_context",
    }

    SENSITIVE_KEYWORDS = ("send", "pay", "purchase", "buy", "delete", "transfer", "confirm")

    @classmethod
    def canonical(cls, name: str) -> str:
        clean = name.strip()
        return cls.ALIASES.get(clean, clean)

    @classmethod
    def validate(cls, name: str, args: dict[str, Any]) -> tuple[bool, str | None]:
        canon = cls.canonical(name)
        if canon not in cls.REQUIRED_PARAMS:
            return False, f"Unknown tool '{name}'"
        for key in cls.REQUIRED_PARAMS[canon]:
            val = args.get(key)
            if val is None or (isinstance(val, str) and not val.strip()):
                return False, f"Missing required argument '{key}' for '{canon}'"
        return True, None

    @classmethod
    def requires_confirmation(cls, name: str, args: dict[str, Any]) -> bool:
        canon = cls.canonical(name)
        if canon in {"send_email", "delete_file"}:
            return True
        if canon == "tap_element":
            target = str(args.get("target", "")).lower()
            return any(k in target for k in cls.SENSITIVE_KEYWORDS)
        return False


class CommandHistoryStore:
    """Tracks multi-turn commands & playback state cleanly on disk."""

    def __init__(self, path: Path | None = None, max_records: int = 20) -> None:
        self.path = path
        self.max_records = max_records
        self.records: list[CommandRecord] = []
        self.playback_context: PlaybackContext | None = None
        if self.path and self.path.exists():
            self._load()

    def record(self, rec: CommandRecord) -> None:
        rec.updated_at_ms = int(time.time() * 1000)
        self.records = [r for r in self.records if r.command_id != rec.command_id]
        self.records.insert(0, rec)
        self.records = self.records[: self.max_records]
        self._save()

    def latest_actionable(self) -> CommandRecord | None:
        for r in self.records:
            if r.action_name not in {"check_app_status", "read_screen", "retry_last_command"}:
                return r
        return self.records[0] if self.records else None

    def set_playback_context(self, ctx: PlaybackContext) -> None:
        self.playback_context = ctx
        self._save()

    def build_context_block(self) -> str:
        lines: list[str] = []
        if self.playback_context:
            c = self.playback_context
            lines.append(
                f"Active Media: query='{c.query}', app={c.target_app} ({c.target_package}), index={c.selected_index}"
            )
        for r in self.records[:5]:
            lines.append(
                f"- [{r.status.value}] {r.action_name}({r.target_app or r.query}) verify={r.verification_status}"
            )
        return "\n".join(lines)

    def _load(self) -> None:
        assert self.path is not None
        try:
            payload = json.loads(self.path.read_text(encoding="utf-8"))
            self.records = [CommandRecord.from_dict(x) for x in payload.get("records", [])]
            pb = payload.get("playback_context")
            if pb:
                self.playback_context = PlaybackContext(**pb)
        except Exception:
            self.records = []

    def _save(self) -> None:
        if not self.path:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "records": [r.to_dict() for r in self.records],
            "playback_context": asdict(self.playback_context) if self.playback_context else None,
        }
        self.path.write_text(json.dumps(payload, indent=2), encoding="utf-8")


class IntentAnalyzer:
    """Understands English & Roman-Hinglish multi-turn commands & wake triggers."""

    RETRY_PATTERNS = (
        "abhi nahi khula",
        "nahi khula",
        "abhi tak nahi khula",
        "didn't open",
        "did not open",
        "not opened",
        "nahi chala",
        "not playing",
        "try again",
        "dobara try",
    )
    NEXT_ALT_PATTERNS = (
        "ye accha nahi lag raha",
        "accha nahi lag raha",
        "ye pasand nahi",
        "dusra lagao",
        "doosra lagao",
        "next song",
        "play another",
        "change song",
        "dusra bajao",
    )
    YT_PLAY_RE = re.compile(
        r"(?:youtube|yt)\s*(?:pe|par|kholo|khol\s*ke|open\s*(?:and|karo)?|chalu\s*kar(?:o|ke)?)\s*(?:aur\s+)?(.+?)\s*(?:song\s*)?(?:lagao|bajao|chalu\s*karo|play\s*karo|play)?$",
        re.IGNORECASE,
    )

    @classmethod
    def classify(cls, utterance: str, history: CommandHistoryStore) -> tuple[str, dict[str, Any]]:
        clean = " ".join(utterance.strip().split())
        low = clean.lower()

        if any(p in low for p in cls.RETRY_PATTERNS):
            return "retry_last_command", {"reason": clean}

        if any(p in low for p in cls.NEXT_ALT_PATTERNS):
            ctx = history.playback_context
            return "play_next_result", {
                "new_query": "" if ctx else clean,
                "previous_index": ctx.selected_index if ctx else 0,
            }

        m = cls.YT_PLAY_RE.search(clean)
        if m and m.group(1).strip():
            song = re.sub(r"\b(lagao|bajao|chalu karo|play karo)\b", "", m.group(1), flags=re.I).strip()
            if song:
                return "play_music", {"query": song, "app_preference": "youtube"}

        if low.startswith("open ") or "kholo" in low:
            target = re.sub(r"\b(open|kholo|karo|app|yue)\b", "", clean, flags=re.I).strip()
            if target:
                return "open_app", {"app_name": target}

        return "chat", {"message": clean}


class CommandPlanner:
    """Builds multi-step verified execution plans for Android commands."""

    @staticmethod
    def build_plan(action_name: str, args: dict[str, Any]) -> CommandRecord:
        canon = ToolRegistry.canonical(action_name)
        if canon == "play_music":
            app = str(args.get("app_preference") or "Music App")
            q = str(args.get("query", ""))
            steps = [
                CommandStep("Resolve target app & query", f"{app}: {q}"),
                CommandStep("Open app & submit search", app),
                CommandStep("Wait for visible results", "WAITING_FOR_UI"),
                CommandStep("Select matching result", q),
                CommandStep("Verify active audio / MediaSession", "VERIFYING"),
            ]
            return CommandRecord(
                intent=f"Open {app} and play '{q}'",
                action_name=canon,
                target_app=app,
                query=q,
                steps=steps,
                current_step=steps[0].name,
            )

        if canon == "open_app":
            app = str(args.get("app_name", ""))
            steps = [
                CommandStep("Resolve installed package", app),
                CommandStep("Launch Android Activity", app),
                CommandStep("Verify app foregrounded", app),
            ]
            return CommandRecord(
                intent=f"Open {app}",
                action_name=canon,
                target_app=app,
                steps=steps,
                current_step=steps[0].name,
            )

        return CommandRecord(
            intent=f"Execute {canon}",
            action_name=canon,
            query=str(args.get("query", args.get("target", ""))),
            steps=[CommandStep(f"Execute {canon}", json.dumps(args))],
            current_step=f"Execute {canon}",
        )
