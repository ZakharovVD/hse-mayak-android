"""Acoustic conversation fixtures shared with the Android pair test."""
import base64
import hashlib


MIXED_CHAT_CASES = ("chat-turnaround", "chat-recovery", "chat-boundaries")
ULTRA_CASES = ("ultra-contact", "ultra-long")
HIGH_CASES = ("ultra-high-contact", "ultra-high-long")
CHAT_CASES = MIXED_CHAT_CASES + ULTRA_CASES + HIGH_CASES


def turn(label, sender, content, profile, *, copies=1, compact=False, action="normal"):
    data = content.encode("utf-8") if isinstance(content, str) else content
    return {"label": label, "sender": sender, "profile": profile, "copies": copies,
            "compact": compact, "action": action, "kind": "TEXT" if isinstance(content, str) else "FILE",
            "data": base64.b64encode(data).decode("ascii")}


def turns(name, seed):
    if name in HIGH_CASES:
        return [dict(step, highBand=True) for step in turns(name.replace("ultra-high-", "ultra-"), seed)]
    tag = f"{seed:08x}"
    if name == "ultra-contact":
        return [turn("ultra-first", "tx", tag, "ULTRA", compact=True),
                turn("ultra-answer", "rx", "🙂" * 4, "ULTRA", compact=True),
                turn("ultra-repeat", "tx", "OK-" + tag, "ULTRA", copies=2, compact=True, action="reopen")]
    if name == "ultra-long":
        return [turn("ultra-fallback-frame", "tx", "🙂" * 4 + "!", "ULTRA", compact=True),
                turn("ultra-multiframe", "rx", ("я" * 36) + tag, "ULTRA", compact=True)]
    if name == "chat-turnaround":
        return [
            turn("first", "tx", "Да " + tag, "FAST"),
            turn("answer", "rx", "На связи", "QUIET", compact=True),
            turn("same-text-new-message", "tx", "Да " + tag, "FAST"),
            turn("answer-robust", "rx", "ОК " + tag, "ROBUST"),
        ]
    if name == "chat-recovery":
        return [
            turn("repeat-after-reopen", "tx", tag, "QUIET", copies=2, compact=True, action="reopen"),
            turn("send-after-interruption", "rx", "Снова " + tag, "FAST", action="interrupt"),
            turn("reply-after-interruption", "tx", "Принято", "QUIET", compact=True),
        ]
    if name == "chat-boundaries":
        return [
            turn("utf8-16", "tx", "🙂" * 4, "QUIET", compact=True),
            turn("utf8-17", "rx", "🙂" * 4 + "!", "QUIET", compact=True),
            turn("file-256", "tx", bytes((seed + 31*i) % 256 for i in range(256)), "FAST"),
            turn("text-256", "rx", "я" * 124 + tag, "FAST"),
        ]
    raise ValueError("Unknown chat scenario: " + name)


def verify_turn(spec, events, index):
    data = base64.b64decode(spec["data"])
    digest = hashlib.sha256(data).hexdigest()
    timing = {}
    for role in ("rx", "tx"):
        event = events.get((role, f"step_{index}"), {})
        if event.get("highBand", False) is not spec.get("highBand", False):
            raise ValueError(f"{role}: неверный диапазон частот для {spec['label']}")
        action = "played" if spec["sender"] == role else "received"
        if (event.get("action") != action or event.get("label") != spec["label"]
                or event.get("kind") != spec["kind"] or event.get("bytes") != len(data)
                or event.get("sha256") != digest or type(event.get("ms")) is not int or event["ms"] <= 0):
            raise ValueError(f"{role}: отсутствует подтверждение {action} для {spec['label']}")
        timing[action + "_ms"] = event["ms"]
        if spec["action"] == "reopen" and action == "received":
            delay = event.get("repeat_after_reopen_ms")
            if type(delay) is not int or delay < 5000:
                raise ValueError(f"{role}: нет второй декодированной копии после открытия микрофона")
            timing["repeat_after_reopen_ms"] = delay
        if spec["action"] == "interrupt" and action == "played":
            duration = event.get("interrupted_ms")
            if type(duration) is not int or duration < 5400:
                raise ValueError(f"{role}: прерывание отправки файла не подтверждено")
            timing["interrupted_ms"] = duration
    return {"label": spec["label"], "sender": "HONOR" if spec["sender"] == "tx" else "Samsung",
            "profile": spec["profile"], "copies": spec["copies"], "kind": spec["kind"], "bytes": len(data),
            "sha256": digest, "high_band": spec.get("highBand", False), **timing}
