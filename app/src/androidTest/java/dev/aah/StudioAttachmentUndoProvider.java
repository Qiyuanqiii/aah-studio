package dev.aah;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Test APK only: a single immutable synthetic source. All other paths and writes are refused. */
public final class StudioAttachmentUndoProvider extends ContentProvider {
    static final Uri SOURCE = Uri.parse("content://dev.aah.test.studio-attachment-undo/source");
    static final String NAME = "真实原件.md";
    static final byte[] BYTES = "仅用于附件恢复回归。\nOriginal source.\n".getBytes(StandardCharsets.UTF_8);
    private int queries;
    private int reads;
    private String lastUri = "";

    @Override public boolean onCreate() { return true; }

    private void requireSource(Uri uri) {
        if (!SOURCE.equals(uri)) throw new IllegalArgumentException("Unknown synthetic source");
    }

    @Override public synchronized Cursor query(Uri uri, String[] projection, String selection,
            String[] selectionArgs, String sortOrder) {
        requireSource(uri);
        ++queries;
        lastUri = uri.toString();
        String[] columns = projection == null
                ? new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE } : projection;
        MatrixCursor result = new MatrixCursor(columns);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = NAME;
            if (OpenableColumns.SIZE.equals(columns[i])) row[i] = BYTES.length;
        }
        result.addRow(row);
        return result;
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        if (!"observations".equals(method)) throw new UnsupportedOperationException();
        Bundle result = new Bundle();
        result.putInt("queries", queries);
        result.putInt("reads", reads);
        result.putString("uri", lastUri);
        return result;
    }

    @Override public String getType(Uri uri) {
        requireSource(uri);
        return "text/markdown";
    }

    @Override public synchronized ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        requireSource(uri);
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        try {
            var pipe = ParcelFileDescriptor.createPipe();
            ++reads;
            new Thread(() -> {
                try (var stream = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    stream.write(BYTES);
                } catch (IOException ignored) { }
            }, "synthetic-source").start();
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException("Synthetic pipe unavailable");
        }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
