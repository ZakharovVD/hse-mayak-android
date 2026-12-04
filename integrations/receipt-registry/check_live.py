"""Verify a deployed Mayak registry using synthetic receipts. Set MAYAK_REGISTRY_WRITE_KEY."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import os
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


def run(base, key):
    receipt = str(uuid4())
    race = str(uuid4())
    now = datetime.now(timezone.utc)
    data = {"channel": "QR", "size_bytes": 4096, "duration_ms": 1370,
            "received_at": int(now.timestamp() * 1000)}
    report = {"verified_at_utc": now.isoformat(), "fixture": data,
              "receipt_url": f"{base}/v1/receipts/{receipt}", "checks": []}

    def request(method, id_, payload=None, credential=None):
        headers = {"Content-Type": "application/json", "User-Agent": "MayakRegistryCheck/1.0"}
        if credential:
            headers["Authorization"] = "Bearer " + credential
        body = json.dumps(payload).encode() if payload is not None else None
        outgoing = Request(f"{base}/v1/receipts/{id_}", data=body, method=method, headers=headers)
        try:
            with urlopen(outgoing, timeout=15) as response:
                return response.status, json.load(response)
        except HTTPError as error:
            with error:
                raw = error.read(4096)
            if error.headers.get_content_type() != "application/json":
                raise RuntimeError(f"Registry HTTP {error.code}: {raw[:200]!r}") from None
            return error.code, json.loads(raw)

    def check(name, expected, method, payload=None, credential=None):
        status, result = request(method, receipt, payload, credential)
        report["checks"].append({"case": name, "http_status": status, "response": result})
        assert status == expected, (name, status, result)
        return result

    check("Неверный код записи", 401, "PUT", data, "invalid-test-key")
    check("Запись отсутствует после ошибки", 404, "GET")
    check("Лишнее поле отклоняется", 422, "PUT", {**data, "name": "EXAMPLE"}, key)
    created = check("Первая запись", 201, "PUT", data, key)
    again = check("Повтор с тем же ID", 200, "PUT", data, key)
    check("Тот же ID с другим размером", 409, "PUT", {**data, "size_bytes": 4095}, key)
    opened = check("Чтение по ссылке", 200, "GET")
    assert created["receipt"] == again["receipt"] == opened["receipt"]
    assert all(opened["receipt"][field] == value for field, value in data.items())
    with ThreadPoolExecutor(max_workers=4) as pool:
        parallel = list(pool.map(lambda _: request("PUT", race, data, key), range(4)))
    statuses = sorted(status for status, _ in parallel)
    assert statuses == [200, 200, 200, 201], parallel
    assert len({body["receipt"]["synced_at"] for _, body in parallel}) == 1
    report["checks"].append({"case": "Четыре одновременных запроса", "http_statuses": statuses,
                             "receipt_id": race, "same_synced_at": True})
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", help="HTTPS base URL of the registry")
    parser.add_argument("output", type=Path, help="JSON report path")
    args = parser.parse_args()
    if not args.base.startswith("https://"):
        parser.error("Use an HTTPS endpoint")
    key = os.environ.get("MAYAK_REGISTRY_WRITE_KEY")
    if not key:
        parser.error("Set MAYAK_REGISTRY_WRITE_KEY in the process environment")
    text = json.dumps(run(args.base.rstrip("/"), key), indent=2, ensure_ascii=False)
    args.output.write_text(text + "\n", encoding="utf-8")
    print(args.output)
