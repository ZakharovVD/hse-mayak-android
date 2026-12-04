package app.mayak.transfer;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

final class Documents {
    static Protocol.Payload read(ContentResolver resolver, Uri uri) throws IOException {
        return read(resolver, uri, Protocol.MAX_FILE, "Размер файла превышает 64 КиБ.");
    }

    static Protocol.Payload readSoundAttachment(ContentResolver resolver, Uri uri) throws IOException {
        return read(resolver, uri, Protocol.MAX_SOUND,
                "Для звукового чата выберите файл до " + Protocol.MAX_SOUND + " байт.");
    }

    private static Protocol.Payload read(ContentResolver resolver, Uri uri, int limit, String tooLarge)
            throws IOException {
        String name = "файл";
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        }
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) throw new IOException("Файл недоступен");
            byte[] buffer = new byte[Math.min(4096, limit + 1)];
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > limit) {
                    throw new IllegalArgumentException(tooLarge);
                }
                bytes.write(buffer, 0, count);
            }
            if (bytes.size() == 0) throw new IllegalArgumentException("Файл пуст. Выберите файл с данными.");
            return new Protocol.Payload(Protocol.Kind.FILE, name, bytes.toByteArray());
        }
    }

    static void write(ContentResolver resolver, Uri uri, Protocol.Payload payload) throws IOException {
        try (OutputStream output = resolver.openOutputStream(uri, "wt")) {
            if (output == null) throw new IOException("Запись недоступна");
            output.write(payload.bytes);
            output.flush();
        }
    }

    static String mime(Protocol.Payload payload) {
        int dot = payload.name.lastIndexOf('.');
        if (dot > 0) {
            String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                    payload.name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (type != null) return type;
        }
        return "application/octet-stream";
    }

    private Documents() {}
}
