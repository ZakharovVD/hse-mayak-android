import base64
import csv
import hashlib
import json
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import Mock, patch

import test_link as link
from chat_trials import HIGH_CASES, MIXED_CHAT_CASES, ULTRA_CASES, turns, verify_turn


class ChatTrialTest(unittest.TestCase):
    def setUp(self):
        self.case = next(c for c in link.CASES if c.name == "chat-boundaries")
        self.honor = link.Device("a", "HONOR", "Honor", "16")
        self.samsung = link.Device("b", "Samsung", "Galaxy", "15")
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.folder = Path(self.tmp.name)

    def test_profile_and_boundary_sizes(self):
        selected = link.select_cases(Namespace(case=[], profile="chat", channel="all"))
        self.assertEqual(tuple(c.name for c in selected), MIXED_CHAT_CASES)
        steps = turns(self.case.name, 1729)
        self.assertEqual([len(base64.b64decode(s["data"])) for s in steps], [16, 17, 256, 256])
        for case in selected:
            script = turns(case.name, 1729)
            self.assertEqual([s["sender"] for s in script], ["tx", "rx", "tx", "rx"][:len(script)])
            for role in ("tx", "rx"):
                command = link.command("device", role, case, "a" * 32, 1729)
                self.assertEqual(command[command.index("class") + 1], "app.mayak.transfer.PhysicalChatTest#exchange")
                self.assertEqual(json.loads(base64.urlsafe_b64decode(command[command.index("script") + 1])), script)
        self.assertNotEqual(steps[2]["data"], turns(self.case.name, 1730)[2]["data"])

    @staticmethod
    def proof(step, role, index):
        data = base64.b64decode(step["data"])
        return {"event": f"step_{index}", "action": "played" if step["sender"] == role else "received",
                "label": step["label"], "kind": step["kind"], "bytes": len(data),
                "sha256": hashlib.sha256(data).hexdigest(), "ms": 150}

    def test_ultra_profile_sends_only_ultrasound_in_both_directions(self):
        selected = link.select_cases(Namespace(profile="ultra", case=[], channel="all"))
        self.assertEqual(tuple(c.name for c in selected), ULTRA_CASES)
        for case in selected:
            script = turns(case.name, 42)
            self.assertEqual({s["sender"] for s in script}, {"tx", "rx"})
            self.assertTrue(all(s["profile"] == "ULTRA" and s["action"] != "interrupt" for s in script))
        with self.assertRaises(link.RunError):
            link.select_cases(Namespace(profile="ultra", case=["sound-profile-fast"], channel="all"))

    def test_upper_band_can_be_compared_with_same_data_and_needs_band_confirmation(self):
        selected = link.select_cases(Namespace(profile="ultra-high", case=[], channel="sound"))
        self.assertEqual(tuple(c.name for c in selected), HIGH_CASES)
        for high, normal in zip(HIGH_CASES, ULTRA_CASES):
            for step, baseline in zip(turns(high, 19), turns(normal, 19)):
                self.assertEqual(step, {**baseline, "highBand": True})
                events = {(role, "step_0"): self.proof(step, role, 0) for role in ("tx", "rx")}
                with self.assertRaisesRegex(ValueError, "диапазон"):
                    verify_turn(step, events, 0)
                for event in events.values():
                    event.update(highBand=True, repeat_after_reopen_ms=6260)
                self.assertTrue(verify_turn(step, events, 0)["high_band"])
        with self.assertRaises(link.RunError):
            link.select_cases(Namespace(profile="ultra-high", case=["ultra-contact"], channel="all"))

    def test_both_roles_and_exact_proof_are_required(self):
        step = turns(self.case.name, 42)[0]
        valid = {(role, "step_0"): self.proof(step, role, 0) for role in ("tx", "rx")}
        self.assertEqual(verify_turn(step, valid, 0)["bytes"], 16)
        with self.assertRaises(ValueError):
            verify_turn(step, {("tx", "step_0"): valid["tx", "step_0"]}, 0)
        for key, value in (("action", "played"), ("label", "?"), ("bytes", 17), ("kind", "FILE"),
                           ("sha256", "bad"), ("ms", 0), ("ms", True)):
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify_turn(step, {**valid, ("rx", "step_0"): {**valid["rx", "step_0"], key: value}}, 0)

    def simulate(self, *, bad_step=None, omit_done=False):
        test = self
        actions = []

        class Instrument:
            def __init__(self, device, role, case, token, seed, mailbox, folder):
                self.role = role
                actions.append(("start", device.serial))
                mailbox.put((role, {"event": "ready", "token": token}))
                for i, s in enumerate(turns(case.name, seed)):
                    event = test.proof(s, role, i)
                    if role == "rx" and i == bad_step:
                        event["sha256"] = "broken"
                    mailbox.put((role, {**event, "token": token}))
                if not (role == "rx" and omit_done):
                    mailbox.put((role, {"event": "dialog_done", "token": token}))
                mailbox.put((role, {"event": "exit", "ok": True}))

            def ready(self):
                return False

            def close(self):
                actions.append(("close", self.role))

        with patch.object(link, "Instrument", Instrument):
            row = link.run_case(self.case, 1, self.honor, self.samsung, self.folder / "trial", seed=1729)
        self.assertEqual(actions, [("start", "b"), ("start", "a"), ("close", "tx"), ("close", "rx")])
        return row

    def test_buffered_events_generate_one_csv_row_per_delivery(self):
        row = self.simulate()
        self.assertEqual(row["status"], "passed", row)
        link.save_report(self.folder, {}, [row])
        with (self.folder / "chat-turns.csv").open(encoding="utf-8-sig") as f:
            records = list(csv.DictReader(f))
        self.assertEqual([r["sender"] for r in records], ["HONOR", "Samsung"] * 2)
        self.assertEqual([int(r["bytes"]) for r in records], [16, 17, 256, 256])
        summary = json.loads((self.folder / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(summary["chat_summary"]["by_sender"]["Samsung"]["verified"], 2)
        self.assertEqual(summary["summary"]["SOUND"]["attempts"], 0)

    def test_failure_keeps_preceding_confirmed_turns(self):
        row = self.simulate(bad_step=2)
        self.assertEqual(row["status"], "failed")
        self.assertEqual(row["phase"], "file-256")
        self.assertEqual(len(row["turns"]), 2)
        link.save_report(self.folder, {}, [row])
        report = json.loads((self.folder / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(report["runs"][0], row)
        self.assertEqual(report["chat_summary"]["by_sender"]["HONOR"]["verified"], 1)

    def test_ultrasound_needs_a_listener_independent_of_delivery(self):
        rows = [dict(case="ultra-contact", quiet=False, seed=3, channel="SOUND", status="passed",
                     **({"listener": value} if value else {})) for value in ("unheard", "heard", "uncertain", None)]
        link.save_report(self.folder, {}, rows)
        saved = json.loads((self.folder / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(saved["ultra_listening"], dict(unheard=1, heard=1, uncertain=1, unobserved=1))
        self.assertEqual(saved["chat_summary"]["passed"], 4)
        with patch("builtins.input", side_effect=["", "no", "3", "2", "1"]):
            self.assertEqual([link.listener_observation() for _ in range(3)], ["uncertain", "heard", "unheard"])

    def test_clean_exit_without_end_marker_fails(self):
        row = self.simulate(omit_done=True)
        self.assertEqual(row["status"], "failed")
        self.assertIn("dialog_done", row["error"])

    def test_duplicate_observation_is_not_another_success(self):
        events = link.TrialEvents("session")
        for _ in range(2):
            events.mailbox.put(("rx", {"event": "step_0", "token": "session"}))
        events.receive_event(.1)
        with self.assertRaises(link.RunError):
            events.receive_event(.1)

    def test_recovery_needs_observed_second_wave_and_an_actual_cancellation(self):
        for i, field, value in ((0, "repeat_after_reopen_ms", 6260), (1, "interrupted_ms", 5400)):
            spec = turns("chat-recovery", 17)[i]
            events = {(role, f"step_{i}"): self.proof(spec, role, i) for role in ("tx", "rx")}
            with self.assertRaises(ValueError):
                verify_turn(spec, events, i)
            events["rx", f"step_{i}"][field] = value
            self.assertEqual(verify_turn(spec, events, i)[field], value)

    def test_early_exit_ends_readiness_wait(self):
        events = link.TrialEvents("session")
        device = Mock(role="rx")
        device.ready.return_value = False
        events.mailbox.put(("rx", {"event": "exit", "ok": True}))
        with self.assertRaisesRegex(link.RunError, "до готовности"):
            events.wait_ready(device, 5)

    def test_chat_install_grants_both_microphones(self):
        for name in ("app-debug.apk", "app-debug-androidTest.apk"):
            (self.folder / name).write_bytes(b"fixture")
        with patch.object(link, "adb") as adb:
            link.install(self.honor, self.samsung, self.folder, [self.case])
        grants = [c for c in adb.call_args_list if "grant" in c.args]
        self.assertEqual({g.kwargs["serial"] for g in grants}, {"a", "b"})
        self.assertTrue(all(g.args[-1] == "android.permission.RECORD_AUDIO" for g in grants))
