package app.mayak.transfer;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

final class Journal extends SQLiteOpenHelper {
    record Attempt(long id, long date, Channel channel, String name, int bytes, long duration,
                   boolean success, String detail) {}

    Journal(Context context) { this(context, "transfers.db"); }

    Journal(Context context, String name) { super(context, name, null, 1); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE attempts (_id INTEGER PRIMARY KEY, date INTEGER NOT NULL, " +
                "channel TEXT NOT NULL, name TEXT NOT NULL, bytes INTEGER NOT NULL, " +
                "duration INTEGER NOT NULL, success INTEGER NOT NULL, detail TEXT NOT NULL)");
        db.execSQL("CREATE INDEX attempts_date ON attempts(date)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int from, int to) {}

    long add(Channel channel, String name, int bytes, long millis, boolean success, String detail) {
        ContentValues values = new ContentValues();
        values.put("date", System.currentTimeMillis());
        values.put("channel", channel.name());
        values.put("name", name);
        values.put("bytes", bytes);
        values.put("duration", millis);
        values.put("success", success ? 1 : 0);
        values.put("detail", detail);
        return getWritableDatabase().insertOrThrow("attempts", null, values);
    }

    void saved(long id) {
        ContentValues values = new ContentValues();
        values.put("detail", "Файл сохранён · SHA-256 совпал");
        getWritableDatabase().update("attempts", values, "_id = ?", new String[]{Long.toString(id)});
    }

    List<Attempt> list(int limit) {
        List<Attempt> rows = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,date,channel,name,bytes,duration,success,detail FROM attempts ORDER BY _id DESC"
                        + (limit > 0 ? " LIMIT " + limit : ""), null)) {
            while (c.moveToNext()) {
                rows.add(new Attempt(c.getLong(0), c.getLong(1), Channel.valueOf(c.getString(2)), c.getString(3),
                        c.getInt(4), c.getLong(5), c.getInt(6) != 0, c.getString(7)));
            }
        }
        return rows;
    }
}
