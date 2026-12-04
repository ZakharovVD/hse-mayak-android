package app.mayak.transfer;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import javax.net.ssl.HttpsURLConnection;

import org.json.JSONException;
import org.json.JSONObject;

final class ReceiptRegistry {
    private static final String ENDPOINT = "https://mayak-hw3-receipts.pcel628.workers.dev/v1/receipts/";
    private static final int LIMIT = 4096;

    record Reply(int code, String link) {
        boolean saved() {
            return link != null;
        }

        String message() {
            return switch (code) {
                case 201 -> "Квитанция сохранена";
                case 200 -> "Квитанция уже в реестре";
                case 401, 403 -> "Код записи не принят. Проверьте его и повторите.";
                case 409 -> "Этот ID уже занят квитанцией с другими данными.";
                case 422 -> "Реестр отклонил данные. Проверьте время на телефоне.";
                default -> "Нет подтверждения от реестра. Проверьте интернет и повторите.";
            };
        }
    }

    static String receiptId(Context context, Journal.Attempt attempt) {
        var settings = context.getSharedPreferences("registry.identity", Context.MODE_PRIVATE);
        String installation = settings.getString("receipt_installation", null);
        if (installation == null) {
            installation = UUID.randomUUID().toString();
            settings.edit().putString("receipt_installation", installation).apply();
        }
        String seed = installation + "\n" + attempt.id() + "\n" + attempt.date();
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static Reply publish(String id, Journal.Attempt attempt, String accessKey) {
        try {
            return write(id, attempt, accessKey);
        } catch (IOException | JSONException ignored) {
            return new Reply(0, null);
        }
    }

    private static Reply write(String id, Journal.Attempt attempt, String accessKey) throws IOException, JSONException {
        String link = ENDPOINT + id;
        HttpsURLConnection request = (HttpsURLConnection) new URL(link).openConnection();
        try {
            request.setInstanceFollowRedirects(false);
            request.setRequestMethod("PUT");
            request.setConnectTimeout(8000);
            request.setReadTimeout(8000);
            request.setRequestProperty("Content-Type", "application/json");
            request.setRequestProperty("Authorization", "Bearer " + accessKey);
            request.setDoOutput(true);
            byte[] body = new JSONObject()
                    .put("channel", attempt.channel().name())
                    .put("size_bytes", attempt.bytes())
                    .put("duration_ms", attempt.duration())
                    .put("received_at", attempt.date())
                    .toString().getBytes(StandardCharsets.UTF_8);
            request.setFixedLengthStreamingMode(body.length);
            try (var output = request.getOutputStream()) {
                output.write(body);
            }
            int code = request.getResponseCode();
            if (code != 200 && code != 201) return new Reply(code, null);
            try (var input = request.getInputStream()) {
                var receipt = new JSONObject(readBody(input)).getJSONObject("receipt");
                if (!id.equals(receipt.getString("id"))
                        || !attempt.channel().name().equals(receipt.getString("channel"))
                        || attempt.bytes() != receipt.getInt("size_bytes")
                        || attempt.duration() != receipt.getLong("duration_ms")
                        || attempt.date() != receipt.getLong("received_at")) return new Reply(0, null);
                return new Reply(code, link);
            }
        } finally {
            request.disconnect();
        }
    }

    private static String readBody(InputStream input) throws IOException {
        var buffer = new byte[512];
        var result = new ByteArrayOutputStream();
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (result.size() + count > LIMIT) throw new IOException("Receipt response is too large");
            result.write(buffer, 0, count);
        }
        return result.toString(StandardCharsets.UTF_8.name());
    }

    private ReceiptRegistry() {}
}
