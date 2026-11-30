package dev.aah.kotlincprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import android.widget.TextView;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class ProbeActivity extends Activity {
    final static String TAG = "AahKotlinApkProbe";
    TextView status;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        status = new TextView(this);
        status.setText("Compiling Kotlin on the device");
        setContentView(status);
        new Thread(this::probe, "kotlin-probe").start();
    }

    void probe() {
        try {
            String domain = new String(Files.readAllBytes(new File("/proc/self/attr/current").toPath()),
                StandardCharsets.UTF_8).trim();
            Log.i(TAG, "Activity uid=" + Process.myUid() + " targetSdk=" +
                getApplicationInfo().targetSdkVersion + " SELinux=" + domain);
            File work = Files.createTempDirectory(getFilesDir().toPath(), "probe-").toFile();
            File jre = new File(work, "jre");
            File tool = new File(work, "tool");
            File tmp = new File(work, "tmp");
            File out = new File(work, "out");
            tmp.mkdirs(); out.mkdirs();
            try (ZipInputStream zip = new ZipInputStream(getAssets().open("toolchain.zip"))) {
                byte[] data = new byte[256 * 1024];
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    File target = new File(work, entry.getName());
                    if (!target.getCanonicalPath().startsWith(work.getCanonicalPath() + "/"))
                        throw new IOException("invalid asset path");
                    target.getParentFile().mkdirs();
                    try (OutputStream stream = new FileOutputStream(target)) {
                        for (int read; (read = zip.read(data)) != -1;) stream.write(data, 0, read);
                    }
                    if (!target.setReadOnly()) throw new IOException("could not mark asset read-only");
                }
            }
            File nativeLib = new File(getApplicationInfo().nativeLibraryDir);
            File jreLib = new File(jre, "lib");
            File jreServer = new File(jreLib, "server");
            Files.createDirectories(jreServer.toPath());
            File originalJvm = new File(nativeLib, "libjvm.so");
            File installedJvm = new File(jreServer, "libjvm.so");
            try (OutputStream stream = Files.newOutputStream(installedJvm.toPath(),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                if (!installedJvm.setReadOnly() || (Os.stat(installedJvm.getAbsolutePath()).st_mode & 0222) != 0) {
                    throw new IOException("could not create read-only libjvm");
                }
                try (InputStream input = new FileInputStream(originalJvm)) {
                    input.transferTo(stream);
                }
            }
            if (originalJvm.length() == 0 || installedJvm.length() != originalJvm.length()) {
                throw new IOException("installed libjvm length mismatch");
            }
            Log.i(TAG, "LAYOUT copied installed libjvm to lib/server; bytes=" + installedJvm.length() +
                " mode=" + Integer.toOctalString(Os.stat(installedJvm.getAbsolutePath()).st_mode & 0777));
            for (File nativeFile : nativeLib.listFiles()) {
                String name = nativeFile.getName();
                if (name.endsWith(".so") && !name.equals("libjvm.so") && !name.equals("libinvoke_kotlin.so")) {
                    Os.symlink(nativeFile.getAbsolutePath(), new File(jreLib, name).getAbsolutePath());
                }
            }
            List<String> jars = new ArrayList<>();
            for (File file : tool.listFiles()) {
                if (file.getName().endsWith(".jar") && !file.getName().equals("java-api.jar")) {
                    jars.add(file.getAbsolutePath());
                }
            }
            String path = String.join(":", jars);
            File stdlib = new File(tool, "kotlin-stdlib-2.3.21.jar");
            File javaApi = new File(tool, "java-api.jar");
            String compileClasspath = javaApi.getAbsolutePath() + ":" + stdlib.getAbsolutePath();
            File fixture = new File(tool, "Invoice.kt");

            long start = android.os.SystemClock.elapsedRealtime();
            run(nativeLib, jre, tmp, work, path, "org/jetbrains/kotlin/cli/jvm/K2JVMCompiler",
                "-no-jdk", "-no-stdlib", "-no-reflect", "-classpath", compileClasspath,
                "-jvm-target", "1.8", "-d", out.getAbsolutePath(), fixture.getAbsolutePath());
            File compiled = new File(out, "probe/InvoiceKt.class");
            try (DataInputStream input = new DataInputStream(new FileInputStream(compiled))) {
                if (input.readInt() != 0xcafebabe) throw new IOException("invalid class");
            }
            Log.i(TAG, "APP_COMPILE_OK bytes=" + compiled.length() +
                " elapsed_ms=" + (android.os.SystemClock.elapsedRealtime()-start));
            run(nativeLib, jre, tmp, work, out.getAbsolutePath() + ":" + stdlib.getAbsolutePath(), "probe/InvoiceKt");
            runOnUiThread(() -> status.setText("On-device Kotlin compile and execution passed"));
        } catch (Throwable error) {
            Log.e(TAG, "APP_COMPILE_FAILED", error);
            runOnUiThread(() -> status.setText("On-device Kotlin compile failed"));
        }
    }

    void run(File nativeLib, File jre, File tmp, File work, String cp, String klass, String... args)
            throws IOException, InterruptedException {
        ArrayList<String> command = new ArrayList<>(Arrays.asList(
            new File(nativeLib, "libinvoke_kotlin.so").getAbsolutePath(),
            "-Djava.class.path=" + cp, "-Xmx640m", "-Djava.awt.headless=true",
            "-Djava.io.tmpdir=" + tmp.getAbsolutePath(), klass));
        command.addAll(Arrays.asList(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(work).redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", jre.getAbsolutePath());
        builder.environment().put("HOME", work.getAbsolutePath());
        builder.environment().put("TMPDIR", tmp.getAbsolutePath());
        builder.environment().put("LD_LIBRARY_PATH", String.join(":",
            new File(jre, "lib/server").getAbsolutePath(), nativeLib.getAbsolutePath(),
            new File(jre, "lib").getAbsolutePath()));
        java.lang.Process child = builder.start();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
            for (String line; (line = reader.readLine()) != null; ) Log.i(TAG, "child: " + line);
        }
        int exit = child.waitFor();
        if (exit != 0) throw new IOException("Native Java process returned " + exit);
    }
}
