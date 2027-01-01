package com.wifirecorder.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Dự án phòng thu: thư mục chứa project.json + các file WAV của track. */
final class StudioProject {
    static final String META = "project.json";

    final File dir;
    String name;
    int sampleRate = 48000;
    final List<StudioTrack> tracks = Collections.synchronizedList(new ArrayList<>());

    StudioProject(File dir, String name) {
        this.dir = dir;
        this.name = name;
    }

    static File rootDir(Context ctx) {
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        File d = new File(base, "studio");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static StudioProject create(File root, String name) throws IOException {
        File d = new File(root, "p_" + System.currentTimeMillis());
        if (!d.mkdirs()) throw new IOException("Không tạo được thư mục dự án");
        StudioProject p = new StudioProject(d, name);
        p.save();
        return p;
    }

    /** Danh sách dự án, mới sửa gần nhất lên đầu. */
    static List<File> list(File root) {
        File[] ds = root.listFiles(f -> f.isDirectory() && new File(f, META).exists());
        List<File> out = new ArrayList<>(ds == null ? Collections.emptyList() : Arrays.asList(ds));
        out.sort((a, b) -> Long.compare(new File(b, META).lastModified(), new File(a, META).lastModified()));
        return out;
    }

    static String readName(File projectDir) {
        try {
            return new JSONObject(readText(new File(projectDir, META))).optString("name", projectDir.getName());
        } catch (Exception e) {
            return projectDir.getName();
        }
    }

    static StudioProject load(File dir) throws IOException, JSONException {
        JSONObject j = new JSONObject(readText(new File(dir, META)));
        StudioProject p = new StudioProject(dir, j.optString("name", dir.getName()));
        p.sampleRate = j.optInt("rate", 48000);
        JSONArray arr = j.optJSONArray("tracks");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject t = arr.getJSONObject(i);
                File f = new File(dir, t.getString("file"));
                if (!f.exists()) continue;
                StudioTrack tr = new StudioTrack(t.optString("id", f.getName()), t.optString("name", f.getName()), f);
                tr.offset = t.optLong("offset", 0);
                tr.gainDb = (float) t.optDouble("gain_db", 0);
                tr.mute = t.optBoolean("mute", false);
                tr.solo = t.optBoolean("solo", false);
                tr.recOffset = t.has("rec_offset") ? t.getLong("rec_offset") : Long.MIN_VALUE;
                try {
                    tr.load();
                    p.tracks.add(tr);
                } catch (IOException ignored) {
                    // file hỏng → bỏ qua track này
                }
            }
        }
        return p;
    }

    synchronized void save() throws IOException {
        try {
            JSONObject j = new JSONObject();
            j.put("version", 1);
            j.put("name", name);
            j.put("rate", sampleRate);
            JSONArray arr = new JSONArray();
            for (StudioTrack t : snapshot()) {
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("name", t.name);
                o.put("file", t.file.getName());
                o.put("offset", t.offset);
                o.put("gain_db", t.gainDb);
                o.put("mute", t.mute);
                o.put("solo", t.solo);
                if (t.recOffset != Long.MIN_VALUE) o.put("rec_offset", t.recOffset);
                arr.put(o);
            }
            j.put("tracks", arr);
            File tmp = new File(dir, META + ".part");
            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(j.toString(1).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(new File(dir, META))) throw new IOException("Không lưu được dự án");
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    File newTrackFile() {
        return new File(dir, "t_" + System.currentTimeMillis() + "_" + (int) (Math.random() * 10000) + ".wav");
    }

    StudioTrack addTrack(File wav, String trackName, long offset) throws IOException {
        StudioTrack t = new StudioTrack(wav.getName(), trackName, wav);
        t.offset = offset;
        t.load();
        if (t.sampleRate != sampleRate) {
            t.close();
            throw new IOException("Tần số mẫu của track (" + t.sampleRate + ") khác dự án (" + sampleRate + ")");
        }
        tracks.add(t);
        save();
        return t;
    }

    void removeTrack(StudioTrack t) throws IOException {
        tracks.remove(t);
        t.close();
        //noinspection ResultOfMethodCallIgnored
        t.file.delete();
        save();
    }

    List<StudioTrack> snapshot() {
        synchronized (tracks) {
            return new ArrayList<>(tracks);
        }
    }

    long length() {
        long m = 0;
        for (StudioTrack t : snapshot()) m = Math.max(m, t.end());
        return m;
    }

    /** Track nghe thấy được: bỏ track tắt tiếng; nếu có track Solo thì chỉ các track Solo. */
    static List<StudioTrack> audible(List<StudioTrack> src) {
        boolean anySolo = false;
        for (StudioTrack t : src) anySolo |= t.solo;
        List<StudioTrack> out = new ArrayList<>();
        for (StudioTrack t : src) if (!t.mute && (!anySolo || t.solo)) out.add(t);
        return out;
    }

    static int channelsOf(List<StudioTrack> src) {
        for (StudioTrack t : src) if (t.channels == 2) return 2;
        return 1;
    }

    /** Trộn các track (đã lọc) vào out (stereo xen kẽ, n khung) — out được xoá trước. */
    static void mix(List<StudioTrack> src, long start, int n, float[] out) {
        Arrays.fill(out, 0, n * 2, 0f);
        for (StudioTrack t : src) {
            float g = t.gain();
            t.mixInto(out, start, n, g, g);
        }
    }

    void close() {
        for (StudioTrack t : snapshot()) t.close();
    }

    void deleteAll() {
        close();
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) //noinspection ResultOfMethodCallIgnored
            f.delete();
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }

    static String readText(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r < 0) break;
                n += r;
            }
            return new String(b, 0, n, StandardCharsets.UTF_8);
        }
    }
}
