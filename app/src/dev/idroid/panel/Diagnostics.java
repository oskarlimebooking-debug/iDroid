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

        section(s, "the app's processes, busiest over the last second (name from /proc: iOS's own)");
        s.append(processes(compact ? 16 : 1000));
        section(s, "CPU clocks and temperatures (is the phone holding back?)");
        s.append(heat(compact));

        File ikernel = new File(home, "ikernel.log");
        section(s, "iOS processes that crashed (ikernel.log's last 32 MB), most first");
        s.append(crashes(ikernel, compact ? 12 : 100));
        section(s, "camera");
        s.append(camera(c, home, hostLog, compact));
        section(s, "the GPU host's threads (ps -T)");
        s.append(hostThreads(compact));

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
     * The app's processes, busiest first, at most `count`: the CPU each used over the last second
     * (two readings of /proc/PID/stat a second apart; ps's %CPU is the average since the process
     * began, which says little of now), memory and mappings (from /proc: an app sees its own). The
     * name is /proc's, which for ikernel's processes is iOS's program. First, how long iOS has run:
     * at the start of a boot the daemons warm up (cameracaptured makes thousands of pipelines).
     */
    private static String processes(int count) {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return "(cannot list /proc)\n";
        int uid = android.os.Process.myUid();
        java.util.List<File> own = new java.util.ArrayList<>();
        java.util.Map<File, Long> before = new java.util.HashMap<>();
        long ikernelStart = Long.MAX_VALUE;
        for (File e : entries) {
            if (!e.getName().matches("\\d+")) continue;
            String status = readSmall(new File(e, "status"));
            if (status == null || !status.matches("(?s).*\\nUid:\\s+" + uid + "\\s.*")) continue;
            own.add(e);
            long[] t = ticks(e);
            if (t == null) continue;
            before.put(e, t[0]);
            String cmd = readSmall(new File(e, "cmdline"));
            if (cmd != null && cmd.split("\0")[0].endsWith("/libikernel.so")) ikernelStart = Math.min(ikernelStart, t[1]);
        }
        long from = android.os.SystemClock.elapsedRealtime();
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        double seconds = (android.os.SystemClock.elapsedRealtime() - from) / 1000.0;
        long hz = android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK);
        if (hz <= 0) hz = 100;
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        double total = 0;
        for (File e : own) {
            String status = readSmall(new File(e, "status"));
            long[] t = ticks(e);
            Long b = before.get(e);
            if (status == null || t == null || b == null) continue;
            double pct = (t[0] - b) * 100.0 / hz / seconds;
            total += pct;
            rows.add(new String[] {String.format(Locale.ROOT, "%.1f", pct), e.getName(), field(status, "Name"),
                    field(status, "VmRSS"), field(status, "VmSwap"), field(status, "Threads"), lineCount(new File(e, "maps"))});
        }
        rows.sort((a, b) -> Double.compare(Double.parseDouble(b[0]), Double.parseDouble(a[0])));
        StringBuilder s = new StringBuilder();
        if (ikernelStart != Long.MAX_VALUE)
            s.append("iOS has run for ").append(from / 1000 - ikernelStart / hz).append(" s (its first ikernel's age)\n");
        s.append("%CPU pid name: RSS swap threads mappings\n");
        for (int i = 0; i < Math.min(count, rows.size()); i++) {
            String[] r = rows.get(i);
            s.append(r[0]).append(' ').append(r[1]).append(' ').append(r[2]).append(": ")
                    .append(r[3]).append(' ').append(r[4]).append(' ').append(r[5]).append(' ').append(r[6]).append('\n');
        }
        if (rows.size() > count) s.append("[and ").append(rows.size() - count).append(" more]\n");
        s.append(rows.size()).append(" processes, ").append(Math.round(total)).append("% CPU in all (100% is one core)\n");
        return s.toString();
    }

    /** A process's CPU time (utime + stime) and its start, in clock ticks since boot; null if gone. */
    private static long[] ticks(File proc) {
        String stat = readSmall(new File(proc, "stat"));
        if (stat == null) return null;
        int close = stat.lastIndexOf(')');  // the name, in parentheses, may hold spaces
        if (close < 0) return null;
        String[] f = stat.substring(close + 2).trim().split("\\s+");
        // f[0] is field 3 (state): utime is field 14, stime 15, starttime 22.
        try {
            return new long[] {Long.parseLong(f[11]) + Long.parseLong(f[12]), Long.parseLong(f[19])};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Each core's clock against its most, and the hottest thermal zones: a phone that heats up
     * lowers its clocks, and iOS's frames slow with them. What the system does not let an app
     * read is said so.
     */
    private static String heat(boolean compact) {
        StringBuilder s = new StringBuilder("cores (MHz now/most):");
        boolean any = false;
        for (int i = 0; i < 16; i++) {
            File d = new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq");
            if (!new File("/sys/devices/system/cpu/cpu" + i).isDirectory()) break;
            String now = readSmall(new File(d, "scaling_cur_freq")), most = readSmall(new File(d, "cpuinfo_max_freq"));
            String cap = readSmall(new File(d, "scaling_max_freq"));
            s.append(' ').append(i).append(':').append(mhz(now)).append('/').append(mhz(most));
            if (cap != null && most != null && !cap.trim().equals(most.trim())) s.append(" (held to ").append(mhz(cap)).append(')');
            any |= now != null;
        }
        s.append(any ? "\n" : " (not readable)\n");
        File[] zones = new File("/sys/class/thermal").listFiles((d, n) -> n.startsWith("thermal_zone"));
        java.util.List<String[]> hot = new java.util.ArrayList<>();
        if (zones != null)
            for (File z : zones) {
                String type = readSmall(new File(z, "type")), temp = readSmall(new File(z, "temp"));
                if (type == null || temp == null) continue;
                try {
                    long t = Long.parseLong(temp.trim());
                    if (t > 1000) t /= 1000;  // millidegrees
                    if (t > 0 && t < 150) hot.add(new String[] {String.valueOf(t), type.trim()});
                } catch (NumberFormatException e) {
                    // not a number
                }
            }
        hot.sort((a, b) -> Integer.parseInt(b[0]) - Integer.parseInt(a[0]));
        if (hot.isEmpty()) return s.append("temperatures: not readable\n").toString();
        s.append("hottest zones (°C):");
        for (int i = 0; i < Math.min(compact ? 8 : 40, hot.size()); i++)
            s.append(' ').append(hot.get(i)[1]).append('=').append(hot.get(i)[0]);
        return s.append('\n').toString();
    }

    private static String mhz(String khz) {
        if (khz == null) return "?";
        try {
            return String.valueOf(Long.parseLong(khz.trim()) / 1000);
        } catch (NumberFormatException e) {
            return "?";
        }
    }

    /** ikernel's lines that say a guest process ends, and the messages they carry. */
    private static final Pattern CRASH = Pattern.compile(
            "^ikernel: (?:guest (.+?) \\((/\\S+) pid (\\d+)\\)|(\\w+_with_payload) \\(pid (\\d+) (\\S+)\\))");
    private static final Pattern MESSAGE = Pattern.compile("^\\s+(\\S+)'s message: (.*)$");

    /**
     * The guest processes that crashed, by program: how often, in how many processes, how, and the
     * message the last one left (an exception's reason, an assertion). A daemon that crashes again
     * and again costs launchd, logd and the crash reporter each time.
     */
    private static String crashes(File log, int count) {
        if (!log.isFile()) return "(no " + log.getName() + ")\n";
        final class Seen {
            int times;
            java.util.Set<String> pids = new java.util.HashSet<>();
            java.util.Map<String, Integer> how = new java.util.TreeMap<>();
            String message = "";
        }
        java.util.Map<String, Seen> by = new java.util.HashMap<>();
        java.util.Map<String, Integer> messages = new java.util.HashMap<>();
        Seen last = null;
        boolean fresh = false;
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            long len = r.length(), from = Math.max(0, len - (32L << 20));
            r.seek(from);
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(r.getFD()), StandardCharsets.UTF_8), 64 << 10);
            if (from > 0) in.readLine();
            for (String line; (line = in.readLine()) != null; ) {
                java.util.regex.Matcher m = CRASH.matcher(line);
                if (m.find()) {
                    String path = m.group(2) != null ? m.group(2) : m.group(6);
                    String pid = m.group(3) != null ? m.group(3) : m.group(5);
                    String how = m.group(1) != null ? m.group(1).trim() : m.group(4);
                    String name = path.substring(path.lastIndexOf('/') + 1);
                    last = by.computeIfAbsent(name, k -> new Seen());
                    last.times++;
                    last.pids.add(pid);
                    last.how.merge(how, 1, Integer::sum);
                    fresh = true;
                    continue;
                }
                java.util.regex.Matcher msg = MESSAGE.matcher(line);
                if (msg.find()) {
                    String text = msg.group(2).length() > 140 ? msg.group(2).substring(0, 140) + "..." : msg.group(2);
                    messages.merge(text, 1, Integer::sum);
                    // The crash's first message is its reason; abort's own says nothing more.
                    if (last != null && fresh && !text.startsWith("abort() called")) {
                        last.message = text;
                        fresh = false;
                    }
                } else if (!line.startsWith("  ")) {
                    last = null;
                }
            }
        } catch (IOException e) {
            return "(cannot read " + log.getName() + ": " + e + ")\n";
        }
        if (by.isEmpty()) return "(none)\n";
        java.util.List<java.util.Map.Entry<String, Seen>> all = new java.util.ArrayList<>(by.entrySet());
        all.sort((a, b) -> b.getValue().times - a.getValue().times);
        StringBuilder s = new StringBuilder("times processes program: how; the last one's reason\n");
        for (int i = 0; i < Math.min(count, all.size()); i++) {
            Seen v = all.get(i).getValue();
            s.append(v.times).append(' ').append(v.pids.size()).append(' ').append(all.get(i).getKey()).append(": ")
                    .append(v.how).append(v.message.isEmpty() ? "" : "; " + v.message).append('\n');
        }
        if (all.size() > count) s.append("[and ").append(all.size() - count).append(" more programs]\n");
        java.util.List<java.util.Map.Entry<String, Integer>> often = new java.util.ArrayList<>(messages.entrySet());
        often.sort((a, b) -> b.getValue() - a.getValue());
        s.append("messages, most often first:\n");
        for (int i = 0; i < Math.min(6, often.size()); i++)
            s.append("  ").append(often.get(i).getValue()).append("x ").append(often.get(i).getKey()).append('\n');
        return s.toString();
    }

    /** gpu-host.log's and the GPU library's lines about the camera's process, and what the translator refused. */
    private static final Pattern CAMERA_HOST = Pattern.compile("cameracaptured|refused it|not built|rt-refused");

    /**
     * What the iOS camera has: Android's permission, the lenses the app offered iOS, whether the
     * daemon may use the GPU, and what the GPU's host did for it and refused it (a pipeline the
     * translator does not make leaves the camera's picture blank, or the daemon fails).
     */
    private static String camera(Context c, File home, File hostLog, boolean compact) {
        StringBuilder s = new StringBuilder();
        s.append("Android camera permission: ")
                .append(c.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        ? "granted" : "not granted").append('\n');
        s.append("camera provider in root: ")
                .append(new File(home, "root/System/Library/MediaCapture/ISP.mediacapture").isFile())
                .append("; cameracaptured on the GPU: ").append(!new File(home, Gpu.CAMERA_OFF).exists()).append('\n');
        String caps = readSmall(new File(home, "camera-capabilities.json"));
        s.append("camera-capabilities.json: ").append(caps == null ? "(none)" : caps.trim()).append('\n');
        s.append("gpu-host.log about it:\n");
        s.append(grepTail(hostLog, 32L << 20, CAMERA_HOST, compact ? 30 : 300, compact ? 420 : 900));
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
