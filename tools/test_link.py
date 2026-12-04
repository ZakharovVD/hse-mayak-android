"""Run Mayak's physical link tests on a wired HONOR and Samsung pair."""

from __future__ import annotations

import argparse
import base64
import csv
import hashlib
import json
import os
import queue
import secrets
import statistics
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass, replace
from pathlib import Path
from chat_trials import CHAT_CASES, HIGH_CASES, MIXED_CHAT_CASES, ULTRA_CASES, turns, verify_turn


PACKAGE = "app.mayak.transfer.linkqa" if os.environ.get("MAYAK_LINK_QA") == "1" else "app.mayak.transfer"
RUNNER = f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner"
TEST = "app.mayak.transfer.PhysicalLinkTest#link"
EVENT_PREFIX = "INSTRUMENTATION_STATUS: mayak="
ROOT = Path(__file__).resolve().parents[1]
SEED_LIMIT = 1_000_000_000
POSITION = {
    "QR": "Направьте заднюю камеру Samsung на экран HONOR. Выровняйте центр QR с рамкой.",
    "SOUND": "Расположите микрофон Samsung рядом с динамиком HONOR (около 15 см). Отключите наушники и зафиксируйте громкость.",
    "FLASH": "Направьте заднюю камеру Samsung на фонарик HONOR. Поместите свет в центр метки.",
    "HYBRID": "Направьте камеру Samsung на экран HONOR и оставьте микрофон рядом с динамиком.",
}


class RunError(RuntimeError):
    pass


@dataclass(frozen=True)
class Case:
    name: str
    channel: str
    kind: str
    value: int
    seconds: int
    profile: int = 1
    quiet: int = 0
    drop_qr_group: int | None = None
    sound_profile: str | None = None
    short_format: bool | None = None

    def payload(self, seed: int) -> bytes:
        if self.kind == "CHAT":
            return b"".join(base64.b64decode(step["data"]) for step in turns(self.name, seed))
        if self.kind == "CODE":
            return bytes([self.value])
        if self.kind == "TEXT":
            if self.short_format is not None:
                return "Привет".encode("utf-8")
            return f"Маяк {seed} • Привет 🌍\n".encode("utf-8")
        return bytes((seed + i * 31 + (i >> 8) * 17) % 256 for i in range(self.value))


CASES = (
    Case("qr-quiet", "QR", "CODE", 0xA5, 20, quiet=5),
    Case("qr-a5", "QR", "CODE", 0xA5, 25, 0),
    Case("qr-binary-1", "QR", "FILE", 1, 25),
    Case("qr-unicode", "QR", "TEXT", 0, 25),
    Case("qr-binary-4096", "QR", "FILE", 4096, 45, 0),
    Case("qr-binary-1024", "QR", "FILE", 1024, 40, 2),
    Case("qr-binary-16384", "QR", "FILE", 16384, 65, 2),
    Case("qr-binary-65536", "QR", "FILE", 65536, 115, 2),
    Case("sound-quiet", "SOUND", "CODE", 0xA5, 20, quiet=5),
    Case("sound-a5", "SOUND", "CODE", 0xA5, 30, 0),
    Case("sound-unicode", "SOUND", "TEXT", 0, 35, 0),
    Case("sound-profile-fast", "SOUND", "TEXT", 0, 90, 2, sound_profile="FAST"),
    Case("sound-profile-robust", "SOUND", "TEXT", 0, 90, 2, sound_profile="ROBUST"),
    Case("sound-profile-quiet", "SOUND", "TEXT", 0, 120, 2, sound_profile="QUIET"),
    Case("quiet-text-legacy", "SOUND", "TEXT", 0, 45, 2, sound_profile="QUIET", short_format=False),
    Case("quiet-text-short", "SOUND", "TEXT", 0, 45, 2, sound_profile="QUIET", short_format=True),
    Case("sound-binary-1", "SOUND", "FILE", 1, 30),
    Case("sound-binary-64", "SOUND", "FILE", 64, 40),
    Case("sound-binary-256", "SOUND", "FILE", 256, 45),
    Case("sound-binary-255", "SOUND", "FILE", 255, 45, 2),
    Case("flash-quiet", "FLASH", "CODE", 0xA5, 20, quiet=5),
    Case("flash-a5", "FLASH", "CODE", 0xA5, 35, 0),
    Case("flash-00", "FLASH", "CODE", 0x00, 35),
    Case("flash-ff", "FLASH", "CODE", 0xFF, 35),
    Case("flash-5a", "FLASH", "CODE", 0x5A, 35),
    Case("flash-01", "FLASH", "CODE", 0x01, 35, 2),
    Case("flash-80", "FLASH", "CODE", 0x80, 35, 2),
    Case("flash-55", "FLASH", "CODE", 0x55, 35, 2),
    Case("flash-aa", "FLASH", "CODE", 0xAA, 35, 2),
    Case("hybrid-quiet", "HYBRID", "CODE", 0xA5, 30, quiet=5),
    Case("hybrid-a5", "HYBRID", "CODE", 0xA5, 40, 0),
    Case("hybrid-unicode", "HYBRID", "TEXT", 0, 40),
    Case("hybrid-binary-4096", "HYBRID", "FILE", 4096, 55),
    Case("hybrid-binary-4096-qr-loss", "HYBRID", "FILE", 4096, 75, 2, drop_qr_group=0),
    Case("hybrid-binary-65536", "HYBRID", "FILE", 65536, 135, 2),
    *(Case(name, "SOUND", "CHAT", 0, 180, 2) for name in CHAT_CASES),
)

COMPARISON_CASES = frozenset(("qr-binary-4096", "hybrid-binary-4096", "hybrid-binary-4096-qr-loss"))
COMPARISON_SECONDS = 75


def adb(*arguments: str, serial: str | None = None, timeout: int = 12) -> str:
    target = ["-s", serial] if serial else []
    command = ["adb", *target, *map(str, arguments)]
    try:
        result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8",
                                errors="replace", timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise RunError(f"ADB: {error}") from error
    if result.returncode != 0:
        raise RunError(f"ADB ({serial or 'ПК'}): {(result.stdout + result.stderr).strip()}")
    return result.stdout.strip()


@dataclass(frozen=True)
class Device:
    serial: str
    maker: str
    model: str
    android: str


def connected_pairs(sender: str | None, receiver: str | None) -> tuple[Device, Device]:
    listing = adb("devices", "-l")
    devices = []
    for line in listing.splitlines()[1:]:
        cols = line.split()
        if len(cols) < 2 or cols[1] != "device" or cols[0].startswith("emulator-"):
            continue
        serial = cols[0]
        maker = adb("shell", "getprop", "ro.product.manufacturer", serial=serial)
        if maker.casefold() in {"honor", "samsung"}:
            devices.append(Device(
                serial, maker, adb("shell", "getprop", "ro.product.model", serial=serial),
                adb("shell", "getprop", "ro.build.version.release", serial=serial),
            ))

    def choose(maker: str, requested: str | None) -> Device:
        candidates = [d for d in devices if d.maker.casefold() == maker and
                      (requested is None or d.serial == requested)]
        if len(candidates) != 1:
            raise RunError(f"Нужен один доступный {maker.upper()} для этой роли. "
                           "Проверьте adb devices -l и параметры --sender / --receiver.")
        return candidates[0]

    return choose("honor", sender), choose("samsung", receiver)


def command(serial: str, role: str, case: Case, token: str, seed: int) -> list[str]:
    arguments = {"class": TEST, "role": role, "token": token, "channel": case.channel,
                 "kind": case.kind, "value": case.value, "seed": seed,
                 "seconds": case.seconds, "quiet": case.quiet}
    if role == "tx" and case.drop_qr_group is not None:
        arguments["drop_qr_group"] = case.drop_qr_group
    if role == "tx" and case.sound_profile is not None:
        arguments["sound_profile"] = case.sound_profile
    if case.short_format is not None:
        arguments["short_fixture"] = 1
        if role == "tx":
            arguments["short_format"] = int(case.short_format)
    if case.kind == "CHAT":
        arguments["class"] = "app.mayak.transfer.PhysicalChatTest#exchange"
        script = json.dumps(turns(case.name, seed), separators=(",", ":")).encode("utf-8")
        arguments["script"] = base64.urlsafe_b64encode(script).decode("ascii")
    return ["adb", "-s", serial, "shell", "am", "instrument", "-w", "-r",
            *(item for pair in arguments.items() for item in ("-e", pair[0], str(pair[1]))), RUNNER]


class Instrument:
    def __init__(self, device: Device, role: str, case: Case, token: str, seed: int,
                 mailbox: queue.Queue, folder: Path):
        self.device = device
        self.role = role
        self.marker = f"cache/link-{token}.stop"
        self.ready_marker = f"cache/link-{token}.ready"
        self.process = subprocess.Popen(command(device.serial, role, case, token, seed),
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, encoding="utf-8", errors="replace", bufsize=1)
        self.reader = threading.Thread(target=self.read, args=(mailbox, folder / f"{role}.log"), daemon=True)
        self.reader.start()

    def read(self, mailbox: queue.Queue, log: Path) -> None:
        ok = False
        try:
            with log.open("w", encoding="utf-8") as output, self.process.stdout as stream:
                for line in stream:
                    output.write(line)
                    if line.startswith(EVENT_PREFIX):
                        mailbox.put((self.role, json.loads(line[len(EVENT_PREFIX):])))
                    if line.strip() == "OK (1 test)":
                        ok = True
        except (OSError, ValueError) as error:
            mailbox.put((self.role, {"event": "failure", "message": f"Журнал инструментации: {error}"}))
        finally:
            code = self.process.wait()
            mailbox.put((self.role, {"event": "exit", "ok": ok and code == 0, "code": code}))

    def acknowledge(self) -> None:
        adb("shell", "run-as", PACKAGE, "touch", self.marker, serial=self.device.serial, timeout=5)

    def ready(self) -> bool:
        try:
            adb("shell", "run-as", PACKAGE, "ls", self.ready_marker, serial=self.device.serial, timeout=5)
            return True
        except RunError:
            return False

    def close(self) -> str | None:
        try:
            if self.process.poll() is None:
                try:
                    self.acknowledge()
                    self.process.wait(timeout=5)
                except (RunError, subprocess.TimeoutExpired):
                    adb("shell", "am", "force-stop", PACKAGE, serial=self.device.serial, timeout=5)
                    self.process.wait(timeout=5)
            # A stop marker written concurrently with process shutdown may outlive its trial.
            adb("shell", "run-as", PACKAGE, "rm", "-f", self.marker, self.ready_marker,
                serial=self.device.serial, timeout=5)
            return None
        except (RunError, subprocess.TimeoutExpired) as error:
            if self.process.poll() is None:
                self.process.kill()
                self.process.wait(timeout=3)
            return str(error)
        finally:
            self.reader.join(timeout=1)


class TrialEvents:
    def __init__(self, token: str):
        self.token = token
        self.mailbox = queue.Queue()
        self.seen: dict[tuple[str, str], dict] = {}

    def receive_event(self, seconds: float) -> None:
        role, message = self.mailbox.get(timeout=seconds)
        name = message.get("event")
        if "token" in message and message["token"] != self.token:
            raise RunError(f"{role}: событие чужого прогона")
        if isinstance(name, str) and name.startswith("step_") and (role, name) in self.seen:
            raise RunError(f"{role}: повторное подтверждение {name}")
        self.seen[role, name] = message
        if name == "failure":
            raise RunError(f"{role}: {message.get('message')}")
        if name == "exit" and not message["ok"]:
            raise RunError(f"{role}: Android-тест завершился с ошибкой. См. журнал прогона.")

    def wait_ready(self, device: Instrument, seconds: float) -> None:
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            # Some Android builds buffer the instrumentation output until the test exits.
            if (device.role, "ready") in self.seen:
                return
            if (device.role, "exit") in self.seen:
                raise RunError(f"{device.role}: тест завершился до готовности")
            if device.ready():
                return
            try:
                self.receive_event(seconds=min(0.3, max(0, deadline - time.monotonic())))
            except queue.Empty:
                continue
        raise RunError(f"{device.role}: устройство не подтвердило готовность датчика или сигнала")

    def wait_for(self, role: str, event: str, seconds: float) -> dict:
        deadline = time.monotonic() + seconds
        while (role, event) not in self.seen:
            if (role, "exit") in self.seen:
                raise RunError(f"{role}: тест завершился без события {event}")
            try:
                self.receive_event(seconds=max(0, deadline - time.monotonic()))
            except queue.Empty as error:
                raise RunError(f"{role}: истекло ожидание события {event}") from error
        return self.seen[role, event]


def verify_transfer(received: dict, sent: dict, case: Case, payload: bytes) -> None:
    expected_hash = hashlib.sha256(payload).hexdigest()
    for side, event in (("Samsung", received), ("HONOR", sent)):
        if event.get("sha256") != expected_hash or event.get("bytes") != len(payload):
            raise RunError(f"{side}: SHA-256 или размер отличаются от тестового набора")
    if not received.get("journal_verified"):
        raise RunError("Samsung: проверка повторного открытия журнала отсутствует")
    if not isinstance(received.get("ms"), int) or received["ms"] <= 0:
        raise RunError("Samsung: не получено положительное время приёма")
    if case.kind == "FILE" and not received.get("file_verified"):
        raise RunError("Samsung: проверка сохранённого файла отсутствует")
    if case.channel == "FLASH" and not sent.get("completed"):
        raise RunError("HONOR: передача световых импульсов не завершилась")
    if case.channel == "HYBRID":
        if not all(event.get("qr_ready") and event.get("audio_ready") for event in (received, sent)):
            raise RunError("Обе стороны должны подтвердить QR и звук")
        qr = received.get("qr_blocks")
        sound = received.get("sound_blocks")
        total = received.get("total")
        parity = received.get("parity_blocks", 0)
        if (any(type(count) is not int for count in (qr, sound, total, parity))
                or min(qr, sound, parity) < 0 or total <= 0 or qr + sound != total or parity > sound):
            raise RunError("Samsung: нет полной разбивки принятых блоков по двум каналам")
        if case.drop_qr_group is not None:
            suppressed = sent.get("qr_frames_suppressed")
            dropped = sent.get("drop_qr_group")
            if (type(dropped) is not int or dropped != case.drop_qr_group
                    or type(suppressed) is not int or suppressed <= 0):
                raise RunError("HONOR: пропуск заданной группы QR не подтверждён")
            if qr == 0 or parity == 0:
                raise RunError("Samsung: нужны данные от QR и восстановление звуковой избыточностью")


def run_case(case: Case, attempt: int, sender: Device, receiver: Device, folder: Path, *, seed: int) -> dict:
    token = uuid.uuid4().hex
    payload = case.payload(seed)
    folder.mkdir(parents=True)
    events = TrialEvents(token)
    processes = []
    started = time.monotonic()
    report = {"case": case.name, "channel": case.channel, "attempt": attempt, "token": token,
              "seed": seed, "quiet": bool(case.quiet), "expected_bytes": len(payload),
              "expected_sha256": hashlib.sha256(payload).hexdigest(), "logs": folder.name,
              "phase": "receiver_ready", "status": "failed"}
    if case.drop_qr_group is not None:
        report["drop_qr_group"] = case.drop_qr_group
    if case.sound_profile is not None:
        report["sound_profile"] = case.sound_profile
    if case.short_format is not None:
        report["short_format"] = case.short_format
    try:
        destination = Instrument(receiver, "rx", case, token, seed, events.mailbox, folder)
        processes.append(destination)
        events.wait_ready(destination, min(30, case.seconds))
        report["phase"] = "receive"
        if case.quiet:
            observed = events.wait_for("rx", "quiet", case.quiet + 5)
            if observed.get("quiet_ms", 0) < case.quiet * 1000:
                raise RunError("Samsung: контроль тишины завершился раньше срока")
        else:
            report["phase"] = "sender_signal"
            source = Instrument(sender, "tx", case, token, seed, events.mailbox, folder)
            processes.append(source)
            events.wait_ready(source, min(40, case.seconds))
            report["phase"] = "receive"
            if case.kind == "CHAT":
                report["turns"] = []
                for index, spec in enumerate(turns(case.name, seed)):
                    report["phase"] = spec["label"]
                    for role in ("rx", "tx"):
                        events.wait_for(role, f"step_{index}", case.seconds + 6)
                    try:
                        report["turns"].append(verify_turn(spec, events.seen, index))
                    except ValueError as invalid:
                        raise RunError(str(invalid)) from invalid
                for role in ("rx", "tx"):
                    events.wait_for(role, "dialog_done", 12)
                observed = {"ms": sum(t["received_ms"] for t in report["turns"]), "bytes": len(payload)}
            else:
                observed = events.wait_for("rx", "received", case.seconds + 6)
                report["phase"] = "sender_finish"
                if case.channel != "FLASH":
                    source.acknowledge()
                sent = events.wait_for("tx", "sent", 8)
                events.wait_for("tx", "signal", 4)
                verify_transfer(observed, sent, case, payload)
            events.wait_for("tx", "exit", 8)
        events.wait_for("rx", "exit", 8)
        report.update(status="passed", phase="complete", rx_ms=observed.get("ms"),
                      bytes=observed.get("bytes", 0))
    except (RunError, OSError) as error:
        report["error"] = str(error)
    except KeyboardInterrupt:
        report.update(status="interrupted", error="Остановлено с клавиатуры")
    finally:
        failures = [error for process in reversed(processes) if (error := process.close())]
        if failures:
            report.update(status="failed", cleanup_errors=failures)
        report["elapsed_ms"] = round((time.monotonic() - started) * 1000)
        report["events"] = {f"{role}_{event}": data for (role, event), data in events.seen.items()}
        received = events.seen.get(("rx", "received"), {})
        for metric in ("qr_blocks", "sound_blocks", "parity_blocks"):
            if metric in received:
                report[metric] = received[metric]
        sent = events.seen.get(("tx", "sent"), {})
        if "qr_frames_suppressed" in sent:
            report["qr_frames_suppressed"] = sent["qr_frames_suppressed"]
    return report


def summarize(rows: list[dict]) -> dict:
    accepted = [row for row in rows if row["status"] == "passed"]
    timing = [row["rx_ms"] for row in accepted]
    return {
        "attempts": len(rows), "successful": len(accepted),
        "success_rate": len(accepted) / len(rows) if rows else None,
        "median_ms": statistics.median(timing) if timing else None,
        "bytes_per_second": sum(row["bytes"] for row in accepted) * 1000 / sum(timing) if timing else None,
        "with_sound_blocks": sum(row.get("sound_blocks", 0) > 0 for row in accepted),
        "with_parity_recovery": sum(row.get("parity_blocks", 0) > 0 for row in accepted),
    }


def listener_observation() -> str:
    answers = {"1": "unheard", "2": "heard", "3": "uncertain"}
    while True:
        value = input("Во время диалога был слышен тон или щелчок? 1 — нет, 2 — да, 3 — затрудняюсь: ").strip()
        if value in answers:
            return answers[value]


def save_report(folder: Path, header: dict, rows: list[dict]) -> None:
    chat = [row for row in rows if row["case"] in CHAT_CASES]
    transfers = [row for row in rows if not row["quiet"] and row["case"] not in CHAT_CASES]
    summary = {channel: summarize([row for row in transfers if row["channel"] == channel])
               for channel in POSITION}
    cases = dict.fromkeys(row["case"] for row in transfers)
    summary_by_case = {name: summarize([row for row in transfers if row["case"] == name])
                       for name in cases}
    payload = {**header, "summary": summary, "summary_by_case": summary_by_case, "runs": rows}
    if chat:
        by_sender = {}
        for role, maker in (("tx", "HONOR"), ("rx", "Samsung")):
            planned = sum(step["sender"] == role for row in chat for step in turns(row["case"], row["seed"]))
            verified = [step for row in chat for step in row.get("turns", []) if step["sender"] == maker]
            by_sender[maker] = {"planned_in_started_dialogs": planned, "verified": len(verified),
                                "median_playback_ms": statistics.median(s["played_ms"] for s in verified) if verified else None,
                                "median_receiver_wait_ms": statistics.median(s["received_ms"] for s in verified) if verified else None}
        payload["chat_summary"] = {"dialogs": len(chat), "passed": sum(r["status"] == "passed" for r in chat),
                                   "by_sender": by_sender}
        ultra = [r for r in chat if r["case"] in ULTRA_CASES + HIGH_CASES]
        if ultra:
            payload["ultra_listening"] = {
                result: sum(r.get("listener", "unobserved") == result for r in ultra)
                for result in ("unheard", "heard", "uncertain", "unobserved")
            }
    temp = folder / "report.tmp"
    temp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    temp.replace(folder / "report.json")
    fields = ("case", "channel", "attempt", "status", "phase", "quiet", "rx_ms", "bytes", "seed",
              "expected_sha256", "qr_blocks", "sound_blocks", "parity_blocks", "drop_qr_group",
              "qr_frames_suppressed", "elapsed_ms", "listener", "error", "logs")
    temp = folder / "report.csv.tmp"
    with temp.open("w", encoding="utf-8-sig", newline="") as output:
        table = csv.DictWriter(output, fields, extrasaction="ignore")
        table.writeheader()
        table.writerows(rows)
    temp.replace(folder / "report.csv")
    if chat:
        temp = folder / "chat-turns.csv.tmp"
        with temp.open("w", encoding="utf-8-sig", newline="") as output:
            table = csv.DictWriter(output, ("case", "attempt", "label", "sender", "profile", "copies",
                                            "kind", "bytes", "sha256", "high_band", "played_ms", "received_ms",
                                            "repeat_after_reopen_ms", "interrupted_ms"))
            table.writeheader()
            for row in rows:
                for step in row.get("turns", []):
                    table.writerow({"case": row["case"], "attempt": row["attempt"], **step})
        temp.replace(folder / "chat-turns.csv")


def select_cases(args: argparse.Namespace) -> list[Case]:
    profiles = {"smoke": 0, "standard": 1, "full": 2}
    chat_profiles = {"chat": MIXED_CHAT_CASES, "ultra": ULTRA_CASES, "ultra-high": HIGH_CASES}
    if args.case:
        candidates = [case for case in CASES if case.name in args.case]
    elif args.profile == "compare":
        candidates = [replace(case, seconds=COMPARISON_SECONDS) for case in CASES
                      if case.name in COMPARISON_CASES]
    elif args.profile in chat_profiles:
        names = chat_profiles[args.profile]
        candidates = [case for case in CASES if case.name in names]
    else:
        candidates = [case for case in CASES if case.profile <= profiles[args.profile]]
    selected = [case for case in candidates if args.channel in ("all", case.channel.lower())]
    if args.profile in ("ultra", "ultra-high") and any(case.name not in chat_profiles[args.profile] for case in selected):
        raise RunError("Выберите сценарий соответствующего ультразвукового диапазона")
    if not selected:
        raise RunError("Нет сценариев для заданного профиля и канала")
    return selected


def install(sender: Device, receiver: Device, apk_dir: Path, selected: list[Case]) -> dict:
    app = apk_dir / "app-debug.apk"
    chat_qa_app = apk_dir / "Mayak-chat-QA.apk"
    if PACKAGE.endswith(".linkqa") and not app.is_file() and chat_qa_app.is_file():
        app = chat_qa_app
    apks = [app, apk_dir / "app-debug-androidTest.apk"]
    for path in apks:
        if not path.is_file():
            raise RunError(f"Не найден {path}. Соберите или укажите каталог двух APK.")
    for device in (sender, receiver):
        for path in apks:
            adb("install", "-r", path, serial=device.serial, timeout=120)
        adb("shell", "run-as", PACKAGE, "id", serial=device.serial)
    channels = {case.channel for case in selected}
    permissions = []
    if channels & {"QR", "FLASH", "HYBRID"}:
        permissions.append((receiver, "CAMERA"))
    if channels & {"SOUND", "HYBRID"}:
        permissions.append((receiver, "RECORD_AUDIO"))
    if any(case.kind == "CHAT" for case in selected):
        permissions.append((sender, "RECORD_AUDIO"))
    if any(case.channel == "FLASH" and not case.quiet for case in selected):
        permissions.append((sender, "CAMERA"))
    for device, permission in permissions:
        adb("shell", "pm", "grant", PACKAGE, f"android.permission.{permission}", serial=device.serial)
    return {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in apks}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("list", "check", "run"))
    parser.add_argument("--sender", help="ADB serial of the HONOR")
    parser.add_argument("--receiver", help="ADB serial of the Samsung")
    parser.add_argument("--apk-dir", type=Path, default=ROOT / "artifacts" / "link-test")
    parser.add_argument("--out", type=Path, default=ROOT / "artifacts" / "link-results")
    parser.add_argument("--channel", choices=("all", "qr", "sound", "flash", "hybrid"), default="all")
    parser.add_argument("--profile", choices=("smoke", "standard", "full", "compare", "chat", "ultra", "ultra-high"), default="standard")
    parser.add_argument("--case", choices=tuple(case.name for case in CASES), action="append", default=[])
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--seed", type=int, help="Starting fixture seed shared by the scenarios in each repetition")
    parser.add_argument("--condition", default="не указаны", help="Record distance, light, noise and volume")
    parser.add_argument("--positioned", action="store_true", help="Skip positioning with compatible device orientations")
    parser.add_argument("--listen-check", action="store_true", help="Record a human listening observation after each ultrasonic dialog")
    args = parser.parse_args()
    if args.repeat not in range(1, 11):
        parser.error("--repeat должен быть от 1 до 10")
    if args.seed is not None and args.seed not in range(SEED_LIMIT):
        parser.error("--seed должен быть от 0 до 999999999")
    try:
        selected = select_cases(args)
        if args.listen_check and any(case.name not in ULTRA_CASES + HIGH_CASES for case in selected):
            parser.error("--listen-check применяется только к ультразвуковым диалогам")
        channels = {case.channel for case in selected}
        if args.positioned and len(channels) > 1 and not channels <= {"QR", "HYBRID"}:
            parser.error("--positioned требует одного канала или совместимой пары QR и QR + звук")
        if args.action == "list":
            for case in selected:
                details = 'тишина 5 с' if case.quiet else f"{len(case.payload(0))} Б"
                if case.drop_qr_group is not None:
                    details += f", пропуск QR-группы {case.drop_qr_group}"
                print(f"{case.name:<26} {case.channel:<6} {case.kind:<5} {details}")
                if case.kind == "CHAT":
                    for step in turns(case.name, args.seed or 0):
                        direction = "HONOR → Samsung" if step["sender"] == "tx" else "Samsung → HONOR"
                        size = len(base64.b64decode(step["data"]))
                        profile = "22,13–22,83 кГц" if step.get("highBand") else step["profile"]
                        print(f"  {direction:<16} {profile:<7} {size:>3} Б  {step['label']}")
            print(f"Сценариев: {len(selected)}")
            return 0
        sender, receiver = connected_pairs(args.sender, args.receiver)
        arrow = "↔" if any(case.kind == "CHAT" for case in selected) else "→"
        print(f"HONOR {sender.model} (Android {sender.android}) {arrow} Samsung {receiver.model} (Android {receiver.android})")
        if args.action == "check":
            return 0
        seed = args.seed if args.seed is not None else secrets.randbelow(SEED_LIMIT)
        header = {"sender": sender.__dict__, "receiver": receiver.__dict__, "condition": args.condition,
                  "profile": args.profile, "seed": seed, "planned": len(selected) * args.repeat,
                  "listen_check": args.listen_check}
        header["apk_sha256"] = install(sender, receiver, args.apk_dir, selected)
        folder = args.out / (time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6])
        folder.mkdir(parents=True)
        rows = []
        save_report(folder, header, rows)
        print(f"Отчёт: {folder}", flush=True)
        if channels == {"QR", "HYBRID"}:
            groups = [(POSITION["HYBRID"], selected)]
        else:
            groups = [(hint, [case for case in selected if case.channel == channel])
                      for channel, hint in POSITION.items() if channel in channels]
        for hint, group in groups:
            if not args.positioned:
                if any(case.kind == "CHAT" for case in group):
                    hint = "Расположите телефоны рядом, чтобы оба микрофона слышали динамик второго телефона. Зафиксируйте громкость мультимедиа на обоих."
                input(hint + "\nРазблокируйте оба телефона, затем нажмите Enter. ")
            for repetition in range(1, args.repeat + 1):
                for case in group:
                    report = run_case(case, repetition, sender, receiver,
                                      folder / f"{len(rows) + 1:03d}-{case.name}",
                                      seed=(seed + repetition - 1) % SEED_LIMIT)
                    rows.append(report)
                    save_report(folder, header, rows)
                    print(f"{case.name} · {repetition}: {report['status']} · "
                          f"{report.get('rx_ms') or report.get('error', 'контроль')} ", flush=True)
                    if report["status"] == "interrupted" or report.get("cleanup_errors"):
                        return 1
                    if args.listen_check:
                        report["listener"] = listener_observation()
                        save_report(folder, header, rows)
        return 0 if all(row["status"] == "passed" and
                        (not args.listen_check or row.get("listener") == "unheard") for row in rows) else 1
    except (RunError, EOFError, OSError) as error:
        print(error, file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
