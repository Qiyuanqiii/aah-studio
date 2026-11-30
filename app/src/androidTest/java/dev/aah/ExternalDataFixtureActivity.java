package dev.aah;

import android.app.Activity;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Objects;

/** Started as the separate test APK, so the staged files belong to a different UID from AAH. */
public final class ExternalDataFixtureActivity extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            String run = Objects.requireNonNull(getIntent().getStringExtra("run"));
            if (!run.matches("aah-qa-[a-z0-9]{8,40}")) throw new IllegalArgumentException("Invalid fixture name");
            File files = new File(Objects.requireNonNull(getExternalFilesDir(null)), run);
            File cache = new File(Objects.requireNonNull(getExternalCacheDir()), run);
            if ("verify".equals(getIntent().getStringExtra("action"))) {
                for (File dir : new File[]{files, cache}) {
                    byte[] data = Files.readAllBytes(new File(dir, "from-aah.txt").toPath());
                    if (!new String(data, StandardCharsets.UTF_8).equals("AAH verified " + run + "\n"))
                        throw new IllegalStateException("Readback mismatch in " + dir.getName());
                    byte[] edited = Files.readAllBytes(new File(dir, "from-owner.txt").toPath());
                    if (!new String(edited, StandardCharsets.UTF_8).equals("edited by AAH " + run + "\n"))
                        throw new IllegalStateException("Owner file mismatch in " + dir.getName());
                    StructStat actual = Os.stat(new File(dir, "from-owner.txt").getPath());
                    if (!identity(actual).equals(new String(Files.readAllBytes(new File(dir, "identity.txt").toPath()), StandardCharsets.UTF_8)))
                        throw new IllegalStateException("Owner, inode or mode changed");
                }
            } else {
                Files.createDirectory(files.toPath());
                Files.createDirectory(cache.toPath());
                for (File dir : new File[]{files, cache}) {
                    File original = new File(dir, "from-owner.txt");
                    Files.write(original.toPath(), ("owner " + run + "\n").getBytes(StandardCharsets.UTF_8));
                    Files.write(new File(dir, "identity.txt").toPath(), identity(Os.stat(original.getPath())).getBytes(StandardCharsets.UTF_8));
                }
                File readOnly = new File(files, "readonly.txt");
                Files.write(readOnly.toPath(), "read only".getBytes(StandardCharsets.UTF_8));
                Os.chmod(readOnly.getPath(), 0440);
                Files.write(new File(files, "binary.bin").toPath(), new byte[]{0, -1, -2});
                File database = new File(files, "owner-only.sqlite");
                try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(database, null)) {
                    db.execSQL("CREATE TABLE fixture (label TEXT)");
                    db.execSQL("INSERT INTO fixture VALUES (?)", new Object[]{run});
                }
                byte[] dbBytes = Files.readAllBytes(database.toPath());
                Files.write(new File(files, "export.sqlite").toPath(), dbBytes);
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(dbBytes);
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
                Files.write(new File(files, "owner-sha256.txt").toPath(), hex.toString().getBytes(StandardCharsets.US_ASCII));
            }
            display("OK " + ("verify".equals(getIntent().getStringExtra("action")) ? "verify" : "prepare")
                + " " + getPackageName() + " uid=" + Process.myUid() + " " + run);
        } catch (Exception error) {
            display("FAILED " + error);
        }
    }
    private static String identity(StructStat stat) {
        return stat.st_dev + ":" + stat.st_ino + ":" + stat.st_uid + ":" + stat.st_gid + ":" + stat.st_mode;
    }
    private void display(String message) {
        Log.i("AAHFixture", message);
        TextView text = new TextView(this);
        text.setText(message);
        setContentView(text);
    }
}
