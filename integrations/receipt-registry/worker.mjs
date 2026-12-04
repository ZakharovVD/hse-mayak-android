const RECEIPT_PATH = /^\/v1\/receipts\/([0-9a-f]{8}-[0-9a-f]{4}-[34][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})$/;
const CHANNELS = new Set(["QR", "SOUND", "FLASH", "HYBRID"]);
const FIELD_NAMES = ["channel", "size_bytes", "duration_ms", "received_at"];
const BODY_LIMIT = 1024;

function json(value, status = 200) {
    return Response.json(value, {
        status,
        headers: { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" },
    });
}

async function authorized(request, key) {
    const supplied = request.headers.get("Authorization");
    if (!key || !supplied || !supplied.startsWith("Bearer ") || supplied.length > 180) return false;
    const encoder = new TextEncoder();
    const digest = (value) => crypto.subtle.digest("SHA-256", encoder.encode(value));
    const [actual, expected] = await Promise.all([digest(supplied.slice(7)), digest(key)]);
    const left = new Uint8Array(actual);
    const right = new Uint8Array(expected);
    let mismatch = 0;
    for (let i = 0; i < left.length; i++) mismatch |= left[i] ^ right[i];
    return mismatch === 0;
}

async function parseReceipt(request) {
    if (!request.body || !/^application\/json(?:\s*;|$)/i.test(request.headers.get("Content-Type") ?? "")) {
        return null;
    }
    const bytes = new Uint8Array(BODY_LIMIT);
    const reader = request.body.getReader();
    let size = 0;
    try {
        for (;;) {
            const { value, done } = await reader.read();
            if (done) break;
            if (size + value.length > BODY_LIMIT) {
                await reader.cancel();
                return null;
            }
            bytes.set(value, size);
            size += value.length;
        }
        const value = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes.subarray(0, size)));
        if (!value || Object.keys(value).length !== FIELD_NAMES.length) return null;
        if (!CHANNELS.has(value.channel) || !Number.isSafeInteger(value.size_bytes) || value.size_bytes < 1
            || value.size_bytes > 65536 || !Number.isSafeInteger(value.duration_ms) || value.duration_ms < 0
            || value.duration_ms > 86400000 || !Number.isSafeInteger(value.received_at)
            || value.received_at < Date.UTC(2025, 0, 1) || value.received_at > Date.now() + 86400000) return null;
        return value;
    } catch {
        return null;
    } finally {
        reader.releaseLock();
    }
}

export default {
    async fetch(request, env) {
        const { pathname } = new URL(request.url);
        if (pathname === "/health" && request.method === "GET") return json({ service: "mayak-receipts", version: 1 });
        const match = RECEIPT_PATH.exec(pathname);
        if (!match) return json({ error: "not_found" }, 404);
        const id = match[1];
        try {
            const select = env.REGISTRY.prepare(
                "SELECT id, channel, size_bytes, duration_ms, received_at, synced_at FROM receipts WHERE id = ?",
            ).bind(id);
            if (request.method === "GET") {
                const row = await select.first();
                return row ? json({ receipt: row }) : json({ error: "not_found" }, 404);
            }
            if (request.method !== "PUT") return json({ error: "method_not_allowed" }, 405);
            if (!await authorized(request, env.WRITE_KEY)) return json({ error: "unauthorized" }, 401);
            const input = await parseReceipt(request);
            if (!input) return json({ error: "invalid_receipt" }, 422);
            const insert = env.REGISTRY.prepare(
                "INSERT INTO receipts (id, channel, size_bytes, duration_ms, received_at, synced_at) "
                + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(id) DO NOTHING",
            ).bind(id, input.channel, input.size_bytes, input.duration_ms, input.received_at, Date.now());
            const [write, read] = await env.REGISTRY.batch([insert, select]);
            const row = read.results[0];
            if (!row) return json({ error: "registry_unavailable" }, 503);
            if (FIELD_NAMES.some((field) => input[field] !== row[field])) return json({ error: "receipt_conflict" }, 409);

            const created = write.meta.changes === 1;
            console.log(JSON.stringify({ event: created ? "created" : "existing", receipt: id }));
            return json({ receipt: row, state: created ? "created" : "existing" }, created ? 201 : 200);
        } catch {
            console.error(JSON.stringify({ event: "registry_unavailable" }));
            return json({ error: "registry_unavailable" }, 503);
        }
    },
};
