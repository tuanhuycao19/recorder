package com.wifirecorder.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Kiểm tra phần lõi của phòng thu (chạy trên máy tính, không cần điện thoại). */
public class StudioCoreTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File wav(String name, int rate, int ch, short[] samples) throws Exception {
        File f = tmp.newFile(name);
        WavWriter w = new WavWriter(f, rate, ch);
        StudioEngine.writeShorts(w, samples);
        w.close();
        return f;
    }

    private static short[] constant(int frames, int ch, int v) {
        short[] s = new short[frames * ch];
        Arrays.fill(s, (short) v);
        return s;
    }

    @Test
    public void wavRoundTripAndMapping() throws Exception {
        short[] s = {1, -2, 300, -400, 32767, -32768};
        StudioTrack t = new StudioTrack("a", "A", wav("a.wav", 48000, 2, s));
        t.load();
        assertEquals(2, t.channels);
        assertEquals(48000, t.sampleRate);
        assertEquals(3, t.frames);
        float[] out = new float[6];
        t.mixInto(out, 0, 3, 1f, 1f);
        assertEquals(300 / 32768f, out[2], 1e-6);
        assertEquals(-1f, out[5], 1e-6);
        t.close();
    }

    @Test
    public void mixRespectsOffsetsGainMuteSolo() throws Exception {
        StudioTrack a = new StudioTrack("a", "A", wav("a.wav", 48000, 1, constant(100, 1, 8192)));
        StudioTrack b = new StudioTrack("b", "B", wav("b.wav", 48000, 1, constant(100, 1, 8192)));
        a.load();
        b.load();
        b.offset = 50;                       // B bắt đầu muộn 50 khung
        float[] out = new float[400];
        StudioProject.mix(Arrays.asList(a, b), 0, 200, out);
        assertEquals(0.25f, out[2 * 10], 1e-4);       // chỉ A
        assertEquals(0.5f, out[2 * 60], 1e-4);        // A + B
        assertEquals(0.25f, out[2 * 120 + 1], 1e-4);  // chỉ B (kênh phải)
        assertEquals(0f, out[2 * 160], 1e-6);         // hết cả hai
        b.gainDb = -6.0206f;
        StudioProject.mix(Arrays.asList(a, b), 0, 200, out);
        assertEquals(0.375f, out[2 * 60], 1e-3);
        b.mute = true;
        assertEquals(1, StudioProject.audible(Arrays.asList(a, b)).size());
        b.mute = false;
        b.solo = true;
        List<StudioTrack> aud = StudioProject.audible(Arrays.asList(a, b));
        assertEquals(Collections.singletonList(b), aud);
        // offset âm: phần trước 0:00 không phát
        a.offset = -30;
        StudioProject.mix(Collections.singletonList(a), 0, 100, out);
        assertEquals(0.25f, out[0], 1e-4);
        assertEquals(0f, out[2 * 70], 1e-6);
    }

    @Test
    public void projectSaveLoad() throws Exception {
        File dir = tmp.newFolder("p");
        StudioProject p = new StudioProject(dir, "Bài 1");
        p.sampleRate = 44100;
        File f = new File(dir, "t1.wav");
        WavWriter w = new WavWriter(f, 44100, 1);
        StudioEngine.writeShorts(w, constant(10, 1, 5));
        w.close();
        StudioTrack t = p.addTrack(f, "Giọng", 1234);
        t.gainDb = -3;
        t.solo = true;
        t.recOffset = 1200;
        p.save();
        StudioProject q = StudioProject.load(dir);
        assertEquals("Bài 1", q.name);
        assertEquals(44100, q.sampleRate);
        StudioTrack u = q.snapshot().get(0);
        assertEquals("Giọng", u.name);
        assertEquals(1234, u.offset);
        assertEquals(1200, u.recOffset);
        assertEquals(-3f, u.gainDb, 1e-6);
        assertTrue(u.solo);
        assertEquals(10, u.frames);
        assertEquals(1234 + 10, q.length());
    }

    @Test(expected = java.io.IOException.class)
    public void rejectsTrackWithDifferentRate() throws Exception {
        File dir = tmp.newFolder("p2");
        StudioProject p = new StudioProject(dir, "x");
        p.sampleRate = 48000;
        p.addTrack(wav("r.wav", 44100, 1, constant(10, 1, 1)), "r", 0);
    }

    @Test
    public void resamplerLengthAndContinuity() {
        StudioMath.LinearResampler rs = new StudioMath.LinearResampler(44100, 48000, 1);
        int total = 0;
        short[] ramp = new short[44100];
        for (int i = 0; i < ramp.length; i++) ramp[i] = (short) (i % 20000);
        short[] all = new short[0];
        for (int k = 0; k < 44100; k += 1000) {   // xử lý theo từng đoạn như khi giải mã
            int n = Math.min(1000, 44100 - k);
            short[] chunk = Arrays.copyOfRange(ramp, k, k + n);
            short[] o = rs.process(chunk, n);
            short[] merged = Arrays.copyOf(all, all.length + o.length);
            System.arraycopy(o, 0, merged, all.length, o.length);
            all = merged;
            total += o.length;
        }
        assertTrue(Math.abs(total - 48000) <= 2);
        // dốc tăng đều → mẫu ra cũng tăng đều, không bị giật ở ranh giới đoạn
        for (int i = 1; i < 18000; i++) {
            int d = all[i] - all[i - 1];
            assertTrue("bước " + i + " = " + d, d >= 0 && d <= 1);
        }
        StudioMath.LinearResampler st = new StudioMath.LinearResampler(48000, 48000, 2);
        short[] in = {1, 2, 3, 4, 5, 6};
        short[] a = st.process(in, 3);
        short[] b = st.process(new short[]{7, 8}, 1);
        assertArrayEquals(new short[]{1, 2, 3, 4}, a);
        assertArrayEquals(new short[]{5, 6}, b);
    }

    @Test
    public void overdubOffsetMath() {
        int rate = 48000;
        long tsNano = 5_000_000_000L;
        // loa đã phát 4800 khung (100 ms) tại tsNano; micro thu mẫu đầu 250 ms sau tsNano; phát từ 96000
        long off = StudioMath.overdubOffset(96000, 4800, tsNano, tsNano + 250_000_000L, rate, 0);
        assertEquals(96000 + 4800 + 12000, off);
        // bù trễ 20 ms → sớm hơn 960 khung
        assertEquals(off - 960, StudioMath.overdubOffset(96000, 4800, tsNano, tsNano + 250_000_000L, rate, 20));
        // micro bắt đầu trước mốc của loa
        assertEquals(96000 + 4800 - 2400, StudioMath.overdubOffset(96000, 4800, tsNano, tsNano - 50_000_000L, rate, 0));
    }

    @Test
    public void exportMixSourceMonoAndPeak() throws Exception {
        StudioTrack a = new StudioTrack("a", "A", wav("a.wav", 48000, 2, constant(100, 2, 30000)));
        StudioTrack b = new StudioTrack("b", "B", wav("b.wav", 48000, 1, constant(100, 1, 30000)));
        a.load();
        b.load();
        AudioExporter.MixSource ms = new AudioExporter.MixSource(Arrays.asList(a, b), 0, 150, 2);
        short[] out = new short[300];
        assertEquals(150, ms.read(out, 150));
        assertEquals(32767, out[0]);          // 2 track to → bị cắt ngọn
        assertTrue(ms.peak > 1.0f);
        assertEquals(0, out[2 * 120]);
        AudioExporter.MixSource mono = new AudioExporter.MixSource(Collections.singletonList(b), 0, 100, 1);
        short[] m = new short[100];
        assertEquals(100, mono.read(m, 100));
        assertEquals(30000, m[5], 1);
    }

    @Test
    public void formatting() {
        assertEquals("00:01:01.500", StudioMath.formatTime(48000 * 61 + 24000, 48000, true));
        assertEquals("1:01", StudioMath.formatTime(48000 * 61, 48000, false));
        assertEquals("ban_ghi", AudioExporter.safeName("  /:*  "));
        assertEquals("Bai_hat_moi", AudioExporter.safeName("Bai hat moi"));
    }
}
