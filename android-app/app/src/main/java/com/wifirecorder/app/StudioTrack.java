package com.wifirecorder.app;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;

/**
 * Một track của phòng thu: file WAV 16-bit trên máy + vị trí (offset) trên dòng thời gian.
 * Dữ liệu được ánh xạ bộ nhớ (memory-mapped) nên nhiều track dài không tốn RAM của app.
 */
final class StudioTrack {
    static final int PEAK_BLOCK = 256;   // mỗi giá trị đỉnh (để vẽ sóng âm) đại diện 256 khung

    final String id;
    String name;
    final File file;
    long offset;                 // khung (theo tần số dự án) nơi track bắt đầu; có thể âm
    float gainDb;
    boolean mute, solo;
    long recOffset = Long.MIN_VALUE;   // offset lúc vừa ghi xong (để "ghi nhớ" độ lệch đã chỉnh tay)

    int channels = 1;
    int sampleRate;
    long frames;
    private RandomAccessFile raf;
    private volatile ShortBuffer data;
    volatile byte[] peaks = new byte[0];   // 0..127

    StudioTrack(String id, String name, File file) {
        this.id = id;
        this.name = name;
        this.file = file;
    }

    // ------------------------------------------------------------------ WAV
    static final class WavInfo {
        int channels, sampleRate, bits;
        long dataOffset, dataBytes;

        static WavInfo read(RandomAccessFile f) throws IOException {
            byte[] h = new byte[12];
            f.seek(0);
            f.readFully(h);
            if (!"RIFF".equals(new String(h, 0, 4, "US-ASCII")) || !"WAVE".equals(new String(h, 8, 4, "US-ASCII"))) {
                throw new IOException("Không phải file WAV");
            }
            WavInfo w = new WavInfo();
            long pos = 12, len = f.length();
            byte[] ch = new byte[8];
            boolean fmt = false;
            while (pos + 8 <= len) {
                f.seek(pos);
                f.readFully(ch);
                String id = new String(ch, 0, 4, "US-ASCII");
                long size = le32(ch, 4);
                long body = pos + 8;
                if ("fmt ".equals(id)) {
                    byte[] b = new byte[16];
                    f.readFully(b);
                    int format = le16(b, 0);
                    w.channels = le16(b, 2);
                    w.sampleRate = (int) le32(b, 4);
                    w.bits = le16(b, 14);
                    if ((format != 1 && format != 0xFFFE) || w.bits != 16) {
                        throw new IOException("Chỉ hỗ trợ WAV PCM 16-bit");
                    }
                    fmt = true;
                } else if ("data".equals(id)) {
                    if (!fmt) throw new IOException("WAV thiếu phần định dạng");
                    w.dataOffset = body;
                    w.dataBytes = (size == 0 || body + size > len) ? len - body : size;   // file ghi dở
                    return w;
                }
                pos = body + size + (size & 1);
            }
            throw new IOException("WAV không có dữ liệu");
        }

        private static int le16(byte[] b, int o) {
            return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8;
        }

        private static long le32(byte[] b, int o) {
            return (b[o] & 0xffL) | (b[o + 1] & 0xffL) << 8 | (b[o + 2] & 0xffL) << 16 | (b[o + 3] & 0xffL) << 24;
        }
    }

    void load() throws IOException {
        close();
        raf = new RandomAccessFile(file, "r");
        WavInfo w = WavInfo.read(raf);
        if (w.channels < 1 || w.channels > 2) throw new IOException("Chỉ hỗ trợ mono hoặc stereo");
        channels = w.channels;
        sampleRate = w.sampleRate;
        frames = w.dataBytes / (2L * channels);
        if (frames * 2L * channels > Integer.MAX_VALUE) throw new IOException("File quá lớn (tối đa ~2 GB)");
        if (frames == 0) {
            data = ShortBuffer.allocate(0);
        } else {
            MappedByteBuffer mb = raf.getChannel().map(FileChannel.MapMode.READ_ONLY, w.dataOffset,
                    frames * 2L * channels);
            mb.order(ByteOrder.LITTLE_ENDIAN);
            data = mb.asShortBuffer();
        }
    }

    void close() {
        data = null;
        if (raf != null) {
            try {
                raf.close();
            } catch (IOException ignored) {
            }
            raf = null;
        }
    }

    long end() {
        return offset + frames;
    }

    float gain() {
        return StudioMath.dbToGain(gainDb);
    }

    /** Cộng tín hiệu của track vào out (stereo xen kẽ L,R) cho các khung dự án [start, start+n). */
    void mixInto(float[] out, long start, int n, float gl, float gr) {
        ShortBuffer d = data;
        if (d == null) return;
        long a = Math.max(start, offset), b = Math.min(start + n, offset + frames);
        if (b <= a) return;
        final float k = 1f / 32768f;
        if (channels == 2) {
            for (long f = a; f < b; f++) {
                int o = (int) (f - start) * 2;
                int idx = (int) (f - offset) * 2;
                out[o] += d.get(idx) * k * gl;
                out[o + 1] += d.get(idx + 1) * k * gr;
            }
        } else {
            for (long f = a; f < b; f++) {
                int o = (int) (f - start) * 2;
                float v = d.get((int) (f - offset)) * k;
                out[o] += v * gl;
                out[o + 1] += v * gr;
            }
        }
    }

    /** Tính đỉnh theo khối để vẽ sóng âm (gọi ở luồng nền). */
    void computePeaks() {
        ShortBuffer d = data;
        if (d == null) return;
        int nBlocks = (int) ((frames + PEAK_BLOCK - 1) / PEAK_BLOCK);
        byte[] p = new byte[nBlocks];
        int ch = channels;
        long total = frames * ch;
        for (int bI = 0; bI < nBlocks; bI++) {
            int s0 = (int) ((long) bI * PEAK_BLOCK * ch);
            int s1 = (int) Math.min(total, (long) (bI + 1) * PEAK_BLOCK * ch);
            int mx = 0;
            for (int i = s0; i < s1; i++) {
                int v = d.get(i);
                if (v < 0) v = -v;
                if (v > mx) mx = v;
            }
            p[bI] = (byte) Math.min(127, (mx * 127 + 16383) / 32767);
        }
        peaks = p;
    }

    /** Đỉnh lớn nhất (0..1) trong đoạn khung của track [f0, f1) — dùng khi vẽ. */
    float peakBetween(long f0, long f1) {
        byte[] p = peaks;
        if (p.length == 0) return 0f;
        int b0 = (int) Math.max(0, Math.floorDiv(f0, PEAK_BLOCK));
        int b1 = (int) Math.min(p.length, Math.max(b0 + 1, (f1 + PEAK_BLOCK - 1) / PEAK_BLOCK));
        int mx = 0;
        for (int i = b0; i < b1; i++) if (p[i] > mx) mx = p[i];
        return mx / 127f;
    }
}
