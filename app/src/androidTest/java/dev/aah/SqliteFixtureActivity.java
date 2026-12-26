package dev.aah;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.provider.DocumentsContract;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;

/** Creates an independent app-private SQLite database and exports one file through Android's picker. */
public final class SqliteFixtureActivity extends Activity {
    private static final String DATABASE = "aah-inventory-fixture.sqlite";
    private static final int EXPORT = 1;

    private TextView status;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(24, 48, 24, 24);
        status = new TextView(this);
        status.setText("SQLite fixture database ready");
        layout.addView(status);
        Button export = new Button(this);
        export.setText("Export SQLite fixture");
        export.setOnClickListener(view -> exportFixture());
        layout.addView(export);
        setContentView(layout);

        try (SQLiteDatabase database = openOrCreateDatabase(DATABASE, MODE_PRIVATE, null)) {
            database.disableWriteAheadLogging();
            database.beginTransaction();
            try {
                database.execSQL("CREATE TABLE IF NOT EXISTS inventory (id INTEGER PRIMARY KEY, " +
                    "item TEXT NOT NULL, quantity INTEGER NOT NULL)");
                database.execSQL("CREATE TABLE IF NOT EXISTS locations (id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
                database.execSQL("INSERT OR REPLACE INTO inventory VALUES (1, 'Copper wire', 7), " +
                    "(2, 'Hex driver', 3), (3, 'Silk tape', 0)");
                database.execSQL("INSERT OR REPLACE INTO locations VALUES (1, 'Shelf B')");
                database.setTransactionSuccessful();
            } finally {
                database.endTransaction();
            }
        }
    }

    private void exportFixture() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/vnd.sqlite3")
            .putExtra(Intent.EXTRA_TITLE, DATABASE);
        startActivityForResult(intent, EXPORT);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != EXPORT || resultCode != RESULT_OK || data == null) return;
        Uri destination = exportDocument(this, data.getData());
        if (destination == null) {
            status.setText("Export failed: select a writable document");
            return;
        }
        File source = getDatabasePath(DATABASE);
        try (OutputStream output = getContentResolver().openOutputStream(destination, "wt")) {
            if (output == null) throw new IOException("Android did not open the selected destination");
            Files.copy(source.toPath(), output);
            status.setText("Exported " + DATABASE);
        } catch (IOException | SecurityException failure) {
            status.setText("Export failed: " + failure.getMessage());
        }
    }

    static Uri exportDocument(Context context, Uri uri) {
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                || uri.getAuthority() == null || !DocumentsContract.isDocumentUri(context, uri)) return null;
        // ACTION_CREATE_DOCUMENT grants a single document. Never accept a tree or extra URI options.
        String id = DocumentsContract.getDocumentId(uri);
        if (id.isEmpty()) return null;
        Uri document = DocumentsContract.buildDocumentUri(uri.getAuthority(), id);
        if (!document.equals(uri)) return null;
        return context.checkUriPermission(document, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED ? document : null;
    }
}
