"""Persistent Memory Brain & Conversation History store in Python."""

from __future__ import annotations

import json
import re
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path


@dataclass
class MemoryEntry:
    content: str
    category: str = "fact"
    source: str = "python"
    entry_id: str = field(default_factory=lambda: uuid.uuid4().hex[:8])
    updated_at_ms: int = field(default_factory=lambda: int(time.time() * 1000))


class MemoryBrain:
    """Extracts and persists personal facts, relationships (gf/friends/family), and chat turns."""

    NAME_RE = re.compile(r"\b(?:my name is|call me|mera naam)\s+([A-Za-z][A-Za-z0-9 _-]{1,28})", re.I)
    REL_RE = re.compile(
        r"\b((?:meri|my|mere)\s+(?:bandi|gf|girlfriend|bf|boyfriend|partner|crush|best\s*friend|dost)\b.{2,160})",
        re.I,
    )
    REMEMBER_RE = re.compile(r"(?:remember that|yaad rakhna|note that)[:\s]+(.{5,180})", re.I)

    def __init__(self, data_dir: Path) -> None:
        self.data_dir = data_dir
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.memories_path = self.data_dir / "yue_memories.json"
        self.markdown_path = self.data_dir / "yue_memory.md"
        self.conversations_path = self.data_dir / "yue_conversations.json"
        self.entries: list[MemoryEntry] = []
        self.conversations: list[dict[str, str]] = []
        self._load()

    def ingest_utterance(self, text: str, source: str = "chat") -> list[MemoryEntry]:
        clean = text.strip()
        if len(clean) < 5:
            return []
        saved: list[MemoryEntry] = []
        if m := self.NAME_RE.search(clean):
            saved.append(self.add_or_update("identity", f"User's name is {m.group(1).strip()}", source))
        if m := self.REL_RE.search(clean):
            saved.append(self.add_or_update("relationship", f"User shared: {m.group(1).strip()}", source))
        if m := self.REMEMBER_RE.search(clean):
            saved.append(self.add_or_update("fact", m.group(1).strip(), source))
        return saved

    def add_or_update(self, category: str, content: str, source: str = "manual") -> MemoryEntry:
        clean = content.strip()
        for existing in self.entries:
            if existing.content.lower() == clean.lower():
                existing.category = category
                existing.source = source
                existing.updated_at_ms = int(time.time() * 1000)
                self._save()
                return existing
        entry = MemoryEntry(content=clean, category=category, source=source)
        self.entries.insert(0, entry)
        self._save()
        return entry

    def log_turn(self, user_text: str, yue_text: str) -> None:
        self.conversations.append({"user": user_text.strip(), "yue": yue_text.strip()})
        self.conversations = self.conversations[-40:]
        self.conversations_path.write_text(json.dumps(self.conversations, indent=2), encoding="utf-8")

    def to_markdown(self) -> str:
        sections = [
            ("identity", "## Identity"),
            ("relationship", "## Relationships & Important People"),
            ("work", "## Work & Projects"),
            ("preference", "## Preferences"),
            ("fact", "## General Facts"),
        ]
        lines = ["# Yue Companion Memory Brain", ""]
        for cat, heading in sections:
            items = [e for e in self.entries if e.category == cat]
            if items:
                lines.append(heading)
                for item in items:
                    lines.append(f"- [{item.entry_id}] {item.content}")
                lines.append("")
        return "\n".join(lines)

    def _load(self) -> None:
        if self.memories_path.exists():
            try:
                raw = json.loads(self.memories_path.read_text(encoding="utf-8"))
                self.entries = [MemoryEntry(**x) for x in raw]
            except Exception:
                self.entries = []
        if self.conversations_path.exists():
            try:
                self.conversations = json.loads(self.conversations_path.read_text(encoding="utf-8"))
            except Exception:
                self.conversations = []

    def _save(self) -> None:
        self.memories_path.write_text(
            json.dumps([e.__dict__ for e in self.entries], indent=2), encoding="utf-8"
        )
        self.markdown_path.write_text(self.to_markdown(), encoding="utf-8")
