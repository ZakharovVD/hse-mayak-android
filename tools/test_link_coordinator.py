import csv
import hashlib
import json
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import call, patch

import test_link as link


HONOR = link.Device("honor-serial", "HONOR", "Test Honor", "16")
SAMSUNG = link.Device("samsung-serial", "samsung", "Test Samsung", "15")


class CoordinatorTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)

    def test_profiles_cover_the_physical_payload_limits(self):
        cases = link.select_cases(Namespace(channel="all", profile="full", case=[]))
        self.assertEqual(len(cases), 42)
        self.assertEqual(len({case.name for case in cases}), len(cases))
        for channel, maximum in (("QR", 65536), ("SOUND", 256), ("FLASH", 1), ("HYBRID", 65536)):
            channel_cases = [case for case in cases if case.channel == channel]
            self.assertEqual(max(len(case.payload(64)) for case in channel_cases if case.kind != "CHAT"), maximum)
            self.assertEqual(sum(bool(case.quiet) for case in channel_cases), 1)
        self.assertEqual(link.CASES[1].payload(0), b"\xa5")

    def test_audio_profiles_send_same_fixture_to_auto_receiver(self):
        tuned = [case for case in link.CASES if case.sound_profile and case.short_format is None]
        self.assertEqual([case.sound_profile for case in tuned], ["FAST", "ROBUST", "QUIET"])
        self.assertEqual(len({case.payload(1729) for case in tuned}), 1)
        for case in tuned:
            flags = link.command(HONOR.serial, "tx", case, "trial", 1729)
            self.assertEqual(flags[flags.index("sound_profile") + 1], case.sound_profile)
            self.assertNotIn("sound_profile", link.command(SAMSUNG.serial, "rx", case, "trial", 1729))

    def test_quiet_comparison_controls_format_and_receiver_stays_automatic(self):
        cases = [case for case in link.CASES if case.short_format is not None]
        self.assertEqual([case.short_format for case in cases], [False, True])
        for case in cases:
            self.assertEqual(case.payload(1729).decode(), "Привет")
            tx = link.command(HONOR.serial, "tx", case, "trial", 1729)
            rx = link.command(SAMSUNG.serial, "rx", case, "trial", 1729)
            self.assertEqual(tx[tx.index("short_format") + 1], str(int(case.short_format)))
            self.assertIn("short_fixture", rx)
            self.assertNotIn("short_format", rx)

    def test_byte_fixtures_have_stable_cross_language_hash(self):
        case = next(case for case in link.CASES if case.name == "qr-binary-4096")
        self.assertEqual(hashlib.sha256(case.payload(1729)).hexdigest(),
                         "625b8317fe87fc0d72021eecf54f98756d2263a6148e90bc52962aa031aa765c")

    def test_comparison_uses_one_fixture_and_loss_applies_only_to_transmitter(self):
        cases = link.select_cases(Namespace(channel="all", profile="compare", case=[]))
        self.assertEqual([case.name for case in cases], [
            "qr-binary-4096", "hybrid-binary-4096", "hybrid-binary-4096-qr-loss",
        ])
        self.assertEqual(len({case.payload(1729) for case in cases}), 1)
        self.assertEqual({case.seconds for case in cases}, {link.COMPARISON_SECONDS})
        control, normal, loss = cases
        flags = link.command(HONOR.serial, "tx", loss, "trial", 1729)
        option = flags.index("drop_qr_group")
        self.assertEqual(flags[option - 1:option + 2], ["-e", "drop_qr_group", "0"])
        self.assertNotIn("drop_qr_group", link.command(SAMSUNG.serial, "rx", loss, "trial", 1729))
        for case in (control, normal):
            self.assertNotIn("drop_qr_group", link.command(HONOR.serial, "tx", case, "trial", 1729))

    def test_comparison_interleaves_matched_attempts_in_one_position(self):
        seeds = []

        def run(case, attempt, sender, receiver, folder, *, seed):
            seeds.append((case.name, attempt, seed))
            return {"case": case.name, "channel": case.channel, "attempt": attempt,
                    "quiet": False, "status": "passed", "rx_ms": 100, "bytes": len(case.payload(seed))}

        arguments = ["test_link.py", "run", "--profile", "compare", "--repeat", "2",
                     "--seed", "1729", "--out", str(self.directory)]
        with (patch("sys.argv", arguments),
              patch.object(link, "connected_pairs", return_value=(HONOR, SAMSUNG)),
              patch.object(link, "install", return_value={}),
              patch.object(link, "run_case", side_effect=run),
              patch("builtins.input") as reposition,
              patch("builtins.print")):
            self.assertEqual(link.main(), 0)
        self.assertEqual(reposition.call_args_list, [
            call(link.POSITION["HYBRID"] + "\nРазблокируйте оба телефона, затем нажмите Enter. "),
        ])
        self.assertEqual(seeds, [
            ("qr-binary-4096", 1, 1729), ("hybrid-binary-4096", 1, 1729),
            ("hybrid-binary-4096-qr-loss", 1, 1729),
            ("qr-binary-4096", 2, 1730), ("hybrid-binary-4096", 2, 1730),
            ("hybrid-binary-4096-qr-loss", 2, 1730),
        ])

    def test_checked_roles_do_not_select_emulator_or_unauthorized_device(self):
        def read(*args, serial=None):
            if args == ("devices", "-l"):
                return ("List of devices attached\n"
                        "emulator-5580 device\nunused unauthorized\n"
                        "samsung-serial device\nhonor-serial device\n")
            devices = {HONOR.serial: HONOR, SAMSUNG.serial: SAMSUNG}
            return {
                "ro.product.manufacturer": devices[serial].maker,
                "ro.product.model": devices[serial].model,
                "ro.build.version.release": devices[serial].android,
            }[args[-1]]

        with patch.object(link, "adb", side_effect=read):
            self.assertEqual(link.connected_pairs(None, None), (HONOR, SAMSUNG))
            with self.assertRaisesRegex(link.RunError, "HONOR"):
                link.connected_pairs(SAMSUNG.serial, HONOR.serial)

    def test_missing_samsung_stops_before_deployment(self):
        with patch.object(link, "adb", side_effect=["List of devices attached\nhonor-serial device",
                                                      HONOR.maker, HONOR.model, HONOR.android]):
            with self.assertRaisesRegex(link.RunError, "SAMSUNG"):
                link.connected_pairs(None, None)

    def simulate(self, case_name, *, bad_hash=False, bad_receiver=False, flash_done=True,
                 qr_frames_suppressed=1, parity_blocks=3):
        case = next(case for case in link.CASES if case.name == case_name)
        actions = []

        class FakeInstrument:
            def __init__(self, device, role, case, token, seed, mailbox, folder):
                self.role = role
                self.mailbox = mailbox
                self.token = token
                data = case.payload(seed)
                self.proof = {"sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data)}
                actions.append(("start", role, device.serial))
                if role == "rx":
                    if bad_receiver:
                        self.emit("failure", message="sensor not ready")
                        return
                    self.emit("ready")
                    if case.quiet:
                        self.emit("quiet", quiet_ms=case.quiet * 1000)
                        self.emit("exit", ok=True)
                else:
                    acquired = {"event": "received", "token": token, "ms": 300,
                                "journal_verified": True, "file_verified": True, **self.proof}
                    if case.channel == "HYBRID":
                        self.proof.update(qr_ready=True, audio_ready=True)
                        acquired.update(qr_ready=True, audio_ready=True, qr_blocks=49,
                                        sound_blocks=3, parity_blocks=parity_blocks, total=52)
                    if case.drop_qr_group is not None:
                        self.proof.update(drop_qr_group=case.drop_qr_group,
                                          qr_frames_suppressed=qr_frames_suppressed)
                    if bad_hash:
                        acquired["sha256"] = "wrong"
                    self.emit("ready")
                    self.emit("signal")
                    mailbox.put(("rx", acquired))
                    mailbox.put(("rx", {"event": "exit", "ok": True}))
                    if case.channel == "FLASH":
                        self.emit("sent", completed=flash_done, **self.proof)
                        self.emit("exit", ok=True)

            def emit(self, event, **payload):
                self.mailbox.put((self.role, {"event": event, "token": self.token, **payload}))

            def acknowledge(self):
                actions.append(("acknowledge", self.role))
                self.emit("sent", completed=False, **self.proof)
                self.emit("exit", ok=True)

            def ready(self):
                return False

            def close(self):
                actions.append(("close", self.role))

        with patch.object(link, "Instrument", FakeInstrument):
            row = link.run_case(case, 1, HONOR, SAMSUNG, self.directory / case.name, seed=1729)
        return row, actions

    def test_qr_starts_receiver_first_and_stops_sender_after_receive(self):
        row, actions = self.simulate("qr-binary-4096")
        self.assertEqual(row["status"], "passed", row)
        self.assertEqual(actions, [("start", "rx", SAMSUNG.serial), ("start", "tx", HONOR.serial),
                                   ("acknowledge", "tx"), ("close", "tx"), ("close", "rx")])
        self.assertEqual(row["events"]["rx_received"]["bytes"], 4096)

    def test_sensor_failure_does_not_start_transmitter(self):
        row, actions = self.simulate("flash-a5", bad_receiver=True)
        self.assertEqual(row["status"], "failed")
        self.assertIn("sensor not ready", row["error"])
        self.assertEqual(actions, [("start", "rx", SAMSUNG.serial), ("close", "rx")])

    def test_quiet_control_never_starts_transmitter(self):
        row, actions = self.simulate("sound-quiet")
        self.assertEqual(row["status"], "passed")
        self.assertEqual(actions, [("start", "rx", SAMSUNG.serial), ("close", "rx")])

    def test_flash_needs_sender_to_finish_naturally(self):
        row, actions = self.simulate("flash-ff", flash_done=False)
        self.assertEqual(row["status"], "failed")
        self.assertNotIn(("acknowledge", "tx"), actions)

    def test_hash_mismatch_is_a_failure(self):
        row, _ = self.simulate("sound-a5", bad_hash=True)
        self.assertEqual(row["status"], "failed")
        self.assertIn("SHA-256", row["error"])

    def test_hybrid_checks_both_devices_and_the_block_breakdown(self):
        case = next(case for case in link.CASES if case.name == "hybrid-binary-4096")
        payload = case.payload(17)
        proof = {"sha256": hashlib.sha256(payload).hexdigest(), "bytes": len(payload),
                 "qr_ready": True, "audio_ready": True}
        received = {**proof, "ms": 8000, "journal_verified": True, "file_verified": True,
                    "qr_blocks": 50, "sound_blocks": 2, "total": 52}
        link.verify_transfer(received, proof, case, payload)
        with self.assertRaisesRegex(link.RunError, "QR и звук"):
            link.verify_transfer(received, {**proof, "audio_ready": False}, case, payload)
        with self.assertRaisesRegex(link.RunError, "блоков"):
            link.verify_transfer({**received, "sound_blocks": 1}, proof, case, payload)
        with self.assertRaisesRegex(link.RunError, "блоков"):
            link.verify_transfer({**received, "parity_blocks": 3}, proof, case, payload)
        with self.assertRaisesRegex(link.RunError, "блоков"):
            link.verify_transfer({**received, "qr_blocks": None}, proof, case, payload)

    def test_loss_run_proves_qr_suppression_and_live_parity_recovery(self):
        row, _ = self.simulate("hybrid-binary-4096-qr-loss")
        self.assertEqual(row["status"], "passed", row)
        self.assertEqual(row["drop_qr_group"], 0)
        self.assertEqual(row["qr_frames_suppressed"], 1)
        self.assertEqual(row["parity_blocks"], 3)
        self.assertEqual(row["qr_blocks"], 49)
        self.assertEqual(row["seed"], 1729)

    def test_loss_run_fails_when_no_qr_frame_was_suppressed(self):
        row, _ = self.simulate("hybrid-binary-4096-qr-loss", qr_frames_suppressed=0)
        self.assertEqual(row["status"], "failed")
        self.assertIn("пропуск заданной группы", row["error"])

    def test_loss_run_fails_when_hash_is_correct_but_parity_was_unused(self):
        row, _ = self.simulate("hybrid-binary-4096-qr-loss", parity_blocks=0)
        self.assertEqual(row["status"], "failed")
        self.assertIn("восстановление звуковой избыточностью", row["error"])

    def test_stale_event_is_rejected(self):
        events = link.TrialEvents("expected")
        events.mailbox.put(("rx", {"event": "ready", "token": "stale"}))
        with self.assertRaisesRegex(link.RunError, "чужого прогона"):
            events.wait_for("rx", "ready", 1)

    def test_ready_marker_works_without_live_stdout(self):
        events = link.TrialEvents("trial")
        class Marker:
            role = "rx"

            def ready(self):
                return True
        events.wait_ready(Marker(), 1)

    def test_empty_event_stream_times_out(self):
        events = link.TrialEvents("expected")
        with self.assertRaisesRegex(link.RunError, "ожидание"):
            events.wait_for("rx", "ready", 0)

    def test_report_excludes_controls_from_useful_speed(self):
        rows = [
            {"case": "qr-test", "channel": "QR", "quiet": False, "status": "passed", "rx_ms": 200, "bytes": 100},
            {"case": "qr-test", "channel": "QR", "quiet": False, "status": "passed", "rx_ms": 400, "bytes": 100},
            {"case": "qr-quiet", "channel": "QR", "quiet": True, "status": "passed", "rx_ms": None, "bytes": 0},
            {"case": "qr-test", "channel": "QR", "quiet": False, "status": "failed"},
            {"case": "hybrid-loss", "channel": "HYBRID", "quiet": False, "status": "passed",
             "rx_ms": 600, "bytes": 100, "qr_blocks": 3, "sound_blocks": 2, "parity_blocks": 1,
             "drop_qr_group": 0, "qr_frames_suppressed": 2},
        ]
        link.save_report(self.directory, {"condition": "baseline"}, rows)
        report = json.loads((self.directory / "report.json").read_text(encoding="utf-8"))
        qr = report["summary"]["QR"]
        self.assertEqual((qr["attempts"], qr["successful"], qr["median_ms"]), (3, 2, 300))
        self.assertAlmostEqual(qr["bytes_per_second"], 200 / 0.6)
        self.assertAlmostEqual(qr["success_rate"], 2 / 3)
        self.assertEqual(report["summary_by_case"]["qr-test"], qr)
        self.assertNotIn("qr-quiet", report["summary_by_case"])
        self.assertEqual(report["summary_by_case"]["hybrid-loss"]["with_parity_recovery"], 1)
        with (self.directory / "report.csv").open(encoding="utf-8-sig", newline="") as source:
            loss = list(csv.DictReader(source))[-1]
        self.assertEqual((loss["parity_blocks"], loss["qr_frames_suppressed"], loss["drop_qr_group"]),
                         ("1", "2", "0"))


if __name__ == "__main__":
    unittest.main()
