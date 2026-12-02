package com.tabula.fixturepublisher;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.MediaStore;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Debug fixture publisher, invoked only on the disposable test emulator. */
public final class PublishReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        JSONObject result = new JSONObject();
        File receipt = new File(context.getFilesDir(), "result.json");
        long bytes = 0;
        try {
            String name = intent.getStringExtra("name");
            if (name == null || !name.matches("tabula-gallery-[0-9]{4}\\.jpg")) {
                throw new IllegalArgumentException("bad name");
            }
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/TabulaBenchA/");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (uri == null) throw new IOException("insert failed");
            result.put("uri", uri.toString()).put("name", name)
                    .put("owner", context.getPackageName()).put("uid", android.os.Process.myUid());
            try (InputStream in = new FileInputStream(new File(context.getFilesDir(), "sentinel.jpg"));
                 OutputStream out = resolver.openOutputStream(uri, "w")) {
                if (out == null) throw new IOException("open failed");
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                    bytes += count;
                }
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            int count = resolver.update(uri, values, null, null);
            result.put("updateCount", count);
            if (count != 1) throw new IOException("publish affected " + count);
            result.put("ok", true);
        } catch (Exception error) {
            try { result.put("error", error.toString()); } catch (Exception ignored) { }
        }
        try {
            result.put("bytesWritten", bytes);
            try (FileOutputStream output = new FileOutputStream(receipt)) {
                output.write(result.toString().getBytes("UTF-8"));
            }
        } catch (Exception ignored) { }
    }
}
