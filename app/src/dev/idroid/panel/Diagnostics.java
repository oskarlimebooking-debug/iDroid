// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The logs as one text, for a report made from the phone alone (the settings' "copy
 * diagnostics", SettingsActivity): pasted into a chat, or shared as a .txt file through
 * LogProvider. Where the zip of LogShare holds whole logs, this holds what tells whether and
 * how the GPU draws: the device, the GPU's options and the driver the last host took, the
 * app's processes and what they cost, the heads and tails of the GPU host's logs and of
 * ikernel's, ikernel's lines about the GPU, frames and failures, and this app's own log lines.
 * Compact (for the clipboard, which carries a few hundred kilobytes at most) each part is
 * smaller.
 */
final class Diagnostics {
    private static final Pattern NOTABLE = Pattern.compile(
            "(?i)gpu|metal|vulkan|turnip|adreno|frames|swap|fps|watchdog|abort|crash|fatal|panic|refus|fail|error|timed? ?out|jetsam");
    /** gpu-host.log's lines that say what the host does: per second, per client, and what it refused. */
    private static final Pattern HOST = Pattern.compile(
            "calls:|the GPU:|the display|client \\d+ (opened|closed)|refused|error|fail|SIG|lost|reset|out of memory|-> 0x");
    /** ikernel's trace lines (kevents, knotes, a stack's frames), which say little here. */
    private static final Pattern NOISE = Pattern.compile("^\\s*(kev |knote |kq \\d|frame +\\d+ 0x)");

    /** The clipboard's text at most: a clip goes through a binder transaction, of 1 MB at most. */
    private static final int CLIP_MAX = 150_000;

    private Diagnostics() {}

    /** The text: compact for the clipboard. Reads megabytes: not on the main thread. */
    static String collect(Context c, boolean compact) {
        int k = compact ? 1 : 4;  // how much more of each part the file holds
        File home = Kernel.home(c);
        StringBuilder s = new StringBuilder();
        s.append("iDroid diagnostics, ").append(new Date()).append(compact ? " (compact)" : "").append("\n\n");

        section(s, "device");
        s.append(SettingsActivity.device(c));
        s.append("- Board/hardware: ").append(android.os.Build.BOARD).append(" / ").append(android.os.Build.HARDWARE).append('\n');

        section(s, "GPU setup");
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        s.append("package carries the GPU host: ").append(new File(libs, Gpu.HOST).exists())
                .append(", Turnip: ").append(new File(libs, Gpu.TURNIP).exists())
                .append("; files/no-gpu: ").append(new File(home, "no-gpu").exists())
                .append(", gpu-camera-off: ").append(new File(home, Gpu.CAMERA_OFF).exists())
                .append("; Metal bundle in root: ")
                .append(new File(home, "root/System/Library/Extensions/reims-graphics.bundle").isDirectory()).append('\n');
        s.append("files/gpu-driver: ").append(String.join(" | ", Kernel.lines(new File(home, "gpu-driver")))).append('\n');
        s.append("files/gpu-host.args: ").append(String.join(" ", Kernel.lines(new File(home, "gpu-host.args")))).append('\n');
        s.append("files/ikernel.args: ").append(String.join(" ", Kernel.lines(new File(home, "ikernel.args")))).append('\n');
        s.append("files/ikernel.run: ").append(String.join(" ", Kernel.lines(new File(home, "ikernel.run")))).append('\n');
        if (!compact) {
            s.append("Vulkan/GL features declared by the system:\n");
            FeatureInfo[] features = c.getPackageManager().getSystemAvailableFeatures();
            if (features != null)
                for (FeatureInfo f : features) {
                    if (f.name != null && f.name.contains("vulkan"))
                        s.append("  ").append(f.name).append(" = 0x").append(Integer.toHexString(f.version)).append('\n');
                    else if (f.name == null && f.reqGlEsVersion != 0)
                        s.append("  OpenGL ES ").append(f.getGlEsVersion()).append('\n');
                }
        }

        // First what tells how iOS draws now: a paste that is cut short still holds it.
        File hostLog = new File(home, "gpu-host.log");
        section(s, "frames to the app per second (gpu-host.log, its last 120 seconds)");
        s.append(frames(hostLog, 120));
        section(s, "gpu-host.log, what the host does (last of those lines)");
        s.append(grepTail(hostLog, 32L << 20, HOST, compact ? 24 : 240, compact ? 360 : 700));

        section(s, "the app's processes, busiest first (name from /proc: iOS's own)");
        s.append(processes(compact ? 16 : 1000));
        section(s, "the GPU host's threads (ps -T)");
        s.append(hostThreads(compact));

        File ikernel = new File(home, "ikernel.log");
        section(s, "ikernel.log, lines about the GPU, frames and failures (last of them, from its last 32 MB)");
        s.append(grepTail(ikernel, 32L << 20, NOTABLE, compact ? 40 : 480, compact ? 240 : 400));
        section(s, "ikernel.log, tail without its trace lines");
        s.append(grepTail(ikernel, 4L << 20, null, compact ? 30 : 320, compact ? 240 : 400));

        section(s, "logcat (this app's lines)");
        s.append(logcat(compact ? 40 : 600));

        if (!compact || !new File(home, "gpu-driver").exists()) {
            section(s, "gpu-probe.log (setup's GPU check), tail");
            s.append(tail(new File(home, "gpu-probe.log"), compact ? 6L << 10 : 24L << 10));
        }
        if (!compact) {
            section(s, "gpu-host.log, head");
            s.append(head(hostLog, 24L << 10));
            section(s, "gpu-host.log, tail");
            s.append(tail(hostLog, 64L << 10));
            section(s, "ikernel.log, head");
            s.append(head(ikernel, 16L << 10));
        }

        section(s, "files/");
        File[] files = home.listFiles();
        if (files != null) {
            Arrays.sort(files);
            for (File f : files)
                s.append("  ").append(f.getName()).append(f.isDirectory() ? "/" : "  " + f.length() + " bytes").append('\n');
        }
        return s.toString();
    }

    /** Puts the text on the clipboard. */
    static void copy(Activity a, String text) {
        if (text.length() > CLIP_MAX) text = text.substring(0, CLIP_MAX) + "\n[cut at " + CLIP_MAX + " characters]\n";
        a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("iDroid diagnostics", text));
    }

    /** Writes the text to a .txt file beside the logs' archives and opens the share sheet. */
    static void share(Activity a, String text) throws IOException {
        File dir = LogProvider.dir(a);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no " + dir);
        File[] old = dir.listFiles((d, n) -> n.endsWith(".txt"));
        if (old != null) for (File f : old) f.delete();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        File f = new File(dir, "idroid-diagnostics-" + stamp + ".txt");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        android.net.Uri uri = LogProvider.uri(f);
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, f.getName())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(f.getName(), uri));
        a.startActivity(Intent.createChooser(send, a.getString(R.string.settings_diagnostics)));
    }

    // ---- the pieces ----

    private static void section(StringBuilder s, String name) {
        s.append("\n===== ").append(name).append(" =====\n");
    }

    private static String head(File f, long max) {
        if (!f.isFile()) return "(no " + f.getName() + ")\n";
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            byte[] b = new byte[(int) Math.min(max, r.length())];
            r.readFully(b);
            String t = new String(b, StandardCharsets.UTF_8);
            return t + (r.length() > max ? "\n[... " + (r.length() - max) + " more bytes]\n" : "\n");
        } catch (IOException e) {
            return "(cannot read " + f.getName() + ": " + e + ")\n";
        }
    }

    private static String tail(File f, long max) {
        if (!f.isFile()) return "(no " + f.getName() + ")\n";
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - max);
            byte[] b = new byte[(int) (len - from)];
            r.seek(from);
            r.readFully(b);
            String t = new String(b, StandardCharsets.UTF_8);
            if (from > 0) {
                int nl = t.indexOf('\n');
                if (nl >= 0) t = t.substring(nl + 1);
                t = "[the first " + from + " of " + len + " bytes left out]\n" + t;
            }
            return t.endsWith("\n") ? t : t + "\n";
        } catch (IOException e) {
            return "(cannot read " + f.getName() + ": " + e + ")\n";
        }
    }

    /** The last `count` lines matching `p` in the file's last `window` bytes, each cut at `width`. */
    private static String grepTail(File f, long window, Pattern p, int count, int width) {
        if (!f.isFile()) return "(no " + f.getName() + ")\n";
        ArrayDeque<String> kept = new ArrayDeque<>();
        long matched = 0;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), from = Math.max(0, len - window);
            r.seek(from);
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(r.getFD()), StandardCharsets.UTF_8), 64 << 10);
            if (from > 0) in.readLine();  // from a line's start
            for (String line; (line = in.readLine()) != null; ) {
                if (p == null ? NOISE.matcher(line).find() : !p.matcher(line).find() || NOISE.matcher(line).find()) continue;
                matched++;
                kept.addLast(line.length() > width ? line.substring(0, width) + " [...]" : line);
                if (kept.size() > count) kept.removeFirst();
            }
        } catch (IOException e) {
            return "(cannot read " + f.getName() + ": " + e + ")\n";
        }
        StringBuilder s = new StringBuilder();
        if (matched > kept.size()) s.append("[").append(matched - kept.size()).append(" earlier matching lines left out]\n");
        for (String l : kept) s.append(l).append('\n');
        return s.length() > 0 ? s.toString() : "(none)\n";
    }

    private static final Pattern DISPLAY = Pattern.compile("the display: (\\d+) frames to the app in ([0-9.]+) s");

    /**
     * The frames the host gave the app each second ("the display: N frames to the app in T s",
     * one line a second or so while iOS draws), the last `count` of them as numbers, with their
     * spread: what "laggy" is in figures.
     */
    private static String frames(File log, int count) {
        if (!log.isFile()) return "(no " + log.getName() + ")\n";
        ArrayDeque<Double> fps = new ArrayDeque<>();
        try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(log), StandardCharsets.UTF_8), 64 << 10)) {
            for (String line; (line = in.readLine()) != null; ) {
                java.util.regex.Matcher m = DISPLAY.matcher(line);
                if (!m.find()) continue;
                double t = Double.parseDouble(m.group(2));
                if (t <= 0) continue;
                fps.addLast(Integer.parseInt(m.group(1)) / t);
                if (fps.size() > count) fps.removeFirst();
            }
        } catch (IOException | NumberFormatException e) {
            return "(cannot read " + log.getName() + ": " + e + ")\n";
        }
        if (fps.isEmpty()) return "(none: the host gave the app no frames, or logs no such lines)\n";
        double[] v = new double[fps.size()];
        int i = 0;
        StringBuilder all = new StringBuilder();
        for (double f : fps) {
            v[i++] = f;
            all.append(all.length() > 0 ? " " : "").append(Math.round(f));
        }
        double[] sorted = v.clone();
        Arrays.sort(sorted);
        java.util.function.IntFunction<Long> q = pct -> Math.round(sorted[Math.min(sorted.length - 1, sorted.length * pct / 100)]);
        int under30 = 0;
        for (double f : v) if (f < 30) under30++;
        return v.length + " seconds: min " + Math.round(sorted[0]) + ", 10% " + q.apply(10) + ", median " + q.apply(50)
                + ", 90% " + q.apply(90) + ", max " + Math.round(sorted[sorted.length - 1]) + "; under 30: " + under30 + "\n"
                + "each second, oldest first: " + all + "\n";
    }

    /**
     * The app's processes, busiest first, at most `count`: CPU (ps), memory and mappings (from
     * /proc: an app sees its own). The name is /proc's, which for ikernel's processes is iOS's
     * program. The GPU's host ended once with "mprotect failed ... Out of memory", which a process
     * meets at the kernel's limit of mappings as well as when memory runs out.
     */
    private static String processes(int count) {
        java.util.Map<String, Double> cpu = new java.util.HashMap<>();
        for (String line : run(256 << 10, "ps", "-A", "-o", "PID,PCPU").split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 2) continue;
            try {
                cpu.put(f[0], Double.parseDouble(f[1]));
            } catch (NumberFormatException e) {
                // the header
            }
        }
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return "(cannot list /proc)\n";
        int uid = android.os.Process.myUid();
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        for (File e : entries) {
            if (!e.getName().matches("\\d+")) continue;
            String status = readSmall(new File(e, "status"));
            if (status == null || !status.matches("(?s).*\\nUid:\\s+" + uid + "\\s.*")) continue;
            Double c = cpu.get(e.getName());
            rows.add(new String[] {String.valueOf(c == null ? 0 : c), e.getName(), field(status, "Name"),
                    field(status, "VmRSS"), field(status, "VmSwap"), field(status, "Threads"), lineCount(new File(e, "maps"))});
        }
        rows.sort((a, b) -> Double.compare(Double.parseDouble(b[0]), Double.parseDouble(a[0])));
        StringBuilder s = new StringBuilder("%CPU pid name: RSS swap threads mappings\n");
        double total = 0;
        for (String[] r : rows) total += Double.parseDouble(r[0]);
        for (int i = 0; i < Math.min(count, rows.size()); i++) {
            String[] r = rows.get(i);
            s.append(r[0]).append(' ').append(r[1]).append(' ').append(r[2]).append(": ")
                    .append(r[3]).append(' ').append(r[4]).append(' ').append(r[5]).append(' ').append(r[6]).append('\n');
        }
        if (rows.size() > count) s.append("[and ").append(rows.size() - count).append(" more]\n");
        s.append(rows.size()).append(" processes, ").append(Math.round(total)).append("% CPU in all\n");
        return s.toString();
    }

    /** The GPU host's threads by CPU: which of its parts is busy. */
    private static String hostThreads(boolean compact) {
        File[] entries = new File("/proc").listFiles();
        if (entries != null)
            for (File e : entries) {
                String cmd = e.getName().matches("\\d+") ? readSmall(new File(e, "cmdline")) : null;
                if (cmd == null || !cmd.split("\0")[0].endsWith("/libgpuhost.so")) continue;
                String out = run(16 << 10, "ps", "-T", "-o", "TID,PCPU,S,CMD", "-p", e.getName());
                if (!compact) return out;
                StringBuilder s = new StringBuilder();
                int idle = 0;
                for (String line : out.split("\n")) {
                    String[] f = line.trim().split("\\s+");
                    double c;
                    try {
                        c = Double.parseDouble(f.length > 1 ? f[1] : "");
                    } catch (NumberFormatException x) {
                        s.append(line).append('\n');  // the header
                        continue;
                    }
                    if (c >= 1.0) s.append(line).append('\n'); else idle++;
                }
                return s.append("[and ").append(idle).append(" threads under 1%]\n").toString();
            }
        return "(no GPU host running)\n";
    }

    private static String field(String status, String name) {
        java.util.regex.Matcher m = Pattern.compile("(?m)^" + name + ":\\s*(.*)$").matcher(status);
        return m.find() ? m.group(1).trim().replace(" kB", "k") : "-";
    }

    private static String readSmall(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0 && out.size() < 64 << 10; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return null;
        }
    }

    private static String lineCount(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            long n = 0;
            byte[] buf = new byte[64 << 10];
            for (int r; (r = in.read(buf)) > 0; ) for (int i = 0; i < r; i++) if (buf[i] == '\n') n++;
            return String.valueOf(n);
        } catch (IOException e) {
            return "-";
        }
    }

    /** A command's output, its first `max` bytes. */
    private static String run(int max, String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8 << 10];
                for (int n; (n = in.read(buf)) > 0; ) if (out.size() < max) out.write(buf, 0, Math.min(n, max - out.size()));
            } finally {
                p.destroy();
            }
            return out.toString("UTF-8") + (out.size() >= max ? "\n[cut]\n" : "");
        } catch (IOException e) {
            return "(" + cmd[0] + " did not run: " + e + ")\n";
        }
    }

    /** The last `count` of this app's log lines that are iDroid's or a crash's. */
    private static String logcat(int count) {
        ArrayDeque<String> kept = new ArrayDeque<>();
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "5000").redirectErrorStream(true).start();
            try (java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (!(line.contains(" iDroid") || line.contains("AndroidRuntime") || line.contains(" DEBUG ")
                            || NOTABLE.matcher(line).find())) continue;
                    kept.addLast(line.length() > 400 ? line.substring(0, 400) + " [...]" : line);
                    if (kept.size() > count) kept.removeFirst();
                }
            } finally {
                p.destroy();
            }
        } catch (IOException e) {
            return "(logcat did not run: " + e + ")\n";
        }
        StringBuilder s = new StringBuilder();
        for (String l : kept) s.append(l).append('\n');
        return s.length() > 0 ? s.toString() : "(none)\n";
    }
}
