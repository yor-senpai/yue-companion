"""Unit tests for Yue 2.2 Python Companion & Rox-style Command Engine."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from yue_engine import (
    CommandHistoryStore,
    CommandPlanner,
    CommandStatus,
    IntentAnalyzer,
    MemoryBrain,
    PlaybackContext,
    ToolRegistry,
)


class YuePythonEngineTests(unittest.TestCase):
    def test_youtube_song_and_follow_ups(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            hist = CommandHistoryStore(Path(tmp) / "history.json")

            action, args = IntentAnalyzer.classify("YouTube kholo aur Criminal song lagao", hist)
            self.assertEqual("play_music", action)
            self.assertEqual("youtube", args["app_preference"])
            self.assertIn("criminal", args["query"].lower())

            plan = CommandPlanner.build_plan(action, args)
            plan.status = CommandStatus.FAILED
            plan.verification_status = "FAILED_NOT_FOREGROUND"
            hist.record(plan)
            hist.set_playback_context(PlaybackContext(query=args["query"], selected_index=0))

            # Follow-up 1: "abhi nahi khula"
            retry_act, _ = IntentAnalyzer.classify("Yue abhi nahi khula", hist)
            self.assertEqual("retry_last_command", retry_act)
            self.assertEqual("play_music", hist.latest_actionable().action_name)

            # Follow-up 2: "ye accha nahi lag raha dusra lagao"
            next_act, next_args = IntentAnalyzer.classify("ye accha nahi lag raha dusra lagao", hist)
            self.assertEqual("play_next_result", next_act)
            self.assertEqual(0, next_args["previous_index"])

    def test_memory_brain_persists_relationships_and_conversations(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp)
            brain = MemoryBrain(data_dir)
            saved = brain.ingest_utterance("Meri bandi Priya mujhse naraz hai", "voice")
            self.assertTrue(any(e.category == "relationship" and "Priya" in e.content for e in saved))
            brain.log_turn("Meri bandi Priya mujhse naraz hai", "Main samajh gayi yaar, baat karo usse pyaar se.")

            # Reload from disk to verify persistence across restarts
            reloaded = MemoryBrain(data_dir)
            self.assertTrue(any("Priya" in e.content for e in reloaded.entries))
            self.assertEqual(1, len(reloaded.conversations))
            self.assertIn("Priya", reloaded.to_markdown())

    def test_tool_registry_validation_and_sensitive_guards(self) -> None:
        ok, err = ToolRegistry.validate("open_app", {"app_name": "YouTube"})
        self.assertTrue(ok)
        self.assertIsNone(err)

        bad, bad_err = ToolRegistry.validate("open_app", {})
        self.assertFalse(bad)
        self.assertIn("app_name", bad_err or "")

        self.assertTrue(ToolRegistry.requires_confirmation("tap_screen_element", {"target": "Pay Now"}))
        self.assertFalse(ToolRegistry.requires_confirmation("tap_element", {"target": "Play Video"}))


if __name__ == "__main__":
    unittest.main()
