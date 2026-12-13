"""Persistent Memory Brain & Conversation History store in Python with session isolation and relevance scoring."""

from __future__ import annotations

import json
import re
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path

STOP_WORDS = {
    "the", "and", "for", "with", "that", "this", "what", "when", "where", "how",
    "are", "you", "kya", "hai", "hain", "karo", "kholo", "batao", "mujhe", "main",
    "mera", "meri", "mere", "yue", "please", "aur", "ek", "nahi", "haan", "abhi",
}


@dataclass
class MemoryEntry:
    content: str
    category: str = "fact"
    source: str = "python"
    entry_id: str = field(default_factory=lambda: uuid.uuid4().hex[:8])
    updated_at_ms: int = field(default_factory=lambda: int(time.time() * 1000))
    session_id: str = ""
    expires_at_ms: int = 0


class MemoryBrain:
    """Extracts and persists personal facts, relationships (gf/friends/family), and session-isolated chat turns."""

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
        self.current_session_id = f"sess-{int(time.time() * 1000)}-{uuid.uuid4().hex[:4]}"
        self.entries: list[MemoryEntry] = []
        self.conversations: list[dict[str, object]] = []
        self._load()

    def start_new_session(self) -> str:
        self.current_session_id = f"sess-{int(time.time() * 1000)}-{uuid.uuid4().hex[:4]}"
        return self.current_session_id

    @staticmethod
    def tokenize(text: str) -> set[str]:
        tokens = re.findall(r"[a-z0-9]+", text.lower())
        return {t for t in tokens if len(t) >= 3 and t not in STOP_WORDS}

    @classmethod
    def score_relevance(cls, entry: MemoryEntry, query_tokens: set[str], now_ms: int | None = None) -> int:
        now = now_ms if now_ms is not None else int(time.time() * 1000)
        if 0 < entry.expires_at_ms <= now:
            return -1
        if not query_tokens:
            return 50 if entry.category in {"identity", "relationship"} else 5
        mem_tokens = cls.tokenize(entry.content)
        overlap = sum(1 for qt in query_tokens if any(qt in mt or mt in qt for mt in mem_tokens))
        return overlap * 35 + (10 if overlap > 0 and (now - entry.updated_at_ms) < 86_400_000 else 0)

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

    def add_or_update(
        self,
        category: str,
        content: str,
        source: str = "manual",
        ttl_ms: int = 0,
    ) -> MemoryEntry:
        clean = content.strip()
        now = int(time.time() * 1000)
        expires_at = now + ttl_ms if ttl_ms > 0 and category not in {"identity", "relationship"} else 0
        self.entries = [e for e in self.entries if not (0 < e.expires_at_ms <= now)]

        for existing in self.entries:
            if existing.content.lower() == clean.lower():
                existing.category = category
                existing.source = source
                existing.updated_at_ms = now
                existing.session_id = self.current_session_id
                if expires_at:
                    existing.expires_at_ms = expires_at
                self._save()
                return existing
        entry = MemoryEntry(
            content=clean,
            category=category,
            source=source,
            updated_at_ms=now,
            session_id=self.current_session_id,
            expires_at_ms=expires_at,
        )
        self.entries.insert(0, entry)
        self._save()
        return entry

    def get_relevant_context(self, current_query: str, max_topic_items: int = 6) -> tuple[list[MemoryEntry], list[MemoryEntry]]:
        now = int(time.time() * 1000)
        active = [e for e in self.entries if e.expires_at_ms == 0 or e.expires_at_ms > now]
        core = [e for e in active if e.category in {"identity", "relationship"}][:10]
        q_tokens = self.tokenize(current_query)
        topic_pool = [e for e in active if e.category not in {"identity", "relationship"}]
        if not q_tokens:
            relevant = [e for e in topic_pool if e.category == "preference"][:3]
        else:
            scored = [(e, self.score_relevance(e, q_tokens, now)) for e in topic_pool]
            scored = [(e, sc) for e, sc in scored if sc >= 20]
            scored.sort(key=lambda pair: pair[1], reverse=True)
            relevant = [e for e, _ in scored[:max_topic_items]]
        return core, relevant

    def log_turn(self, user_text: str, yue_text: str) -> None:
        self.conversations.append(
            {
                "user": user_text.strip(),
                "yue": yue_text.strip(),
                "ts": int(time.time() * 1000),
                "session_id": self.current_session_id,
            }
        )
        self.conversations = self.conversations[-40:]
        self.conversations_path.write_text(json.dumps(self.conversations, indent=2), encoding="utf-8")

    def get_active_session_turns(self, limit: int = 6) -> list[dict[str, object]]:
        now = int(time.time() * 1000)
        turns = [
            c
            for c in self.conversations
            if c.get("session_id") == self.current_session_id
            and (now - int(c.get("ts", 0))) <= 20 * 60 * 1000
        ]
        return turns[-limit:]

    def build_prompt_context(self, current_query: str) -> str:
        core, relevant = self.get_relevant_context(current_query)
        lines = [
            "[CURRENT TURN PRIORITY RULE]",
            "Answer the user's CURRENT message independently. Never drag unrelated past topics into a new question.",
            "",
            "[CORE PROFILE & RELATIONSHIPS]",
        ]
        for e in core:
            lines.append(f"- [{e.category}] {e.content}")
        if relevant:
            lines.append("\n[RELEVANT TOPIC MEMORIES]")
            for e in relevant:
                lines.append(f"- [{e.category}] {e.content}")
        turns = self.get_active_session_turns()
        if turns:
            lines.append(f"\n[ACTIVE SESSION ({self.current_session_id})]")
            for t in turns:
                lines.append(f"User: {t.get('user', '')}")
                lines.append(f"Yue: {t.get('yue', '')}")
        return "\n".join(lines)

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
