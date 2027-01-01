package com.wifirecorder.app;

/** Các phép tính thuần (không phụ thuộc Android) của phòng thu — có unit test. */
final class StudioMath {
    private StudioMath() {}

    /**
     * Vị trí (khung, theo dự án) của mẫu đầu tiên trong bản ghi kèm phát.
     *
     * @param playStartFrame vị trí dự án khi bắt đầu phát
     * @param tsFrame        AudioTrack.getTimestamp: số khung đã phát ra loa tính từ lúc bắt đầu phát
     * @param tsNano         thời điểm (System.nanoTime) của tsFrame
     * @param micT0Nano      thời điểm micro thu mẫu đầu tiên (AudioRecord.getTimestamp)
     * @param latencyMs      bù trễ người dùng (dương = kéo bản ghi sớm lên)
     */
    static long overdubOffset(long playStartFrame, long tsFrame, long tsNano, long micT0Nano, int rate,
                              double latencyMs) {
        double playFrameAtMic = tsFrame + (micT0Nano - tsNano) * (double) rate / 1e9;
        return Math.round(playStartFrame + playFrameAtMic - latencyMs * rate / 1000.0);
    }

    static long msToFrames(double ms, int rate) {
        return Math.round(ms * rate / 1000.0);
    }

    static double framesToMs(long frames, int rate) {
        return frames * 1000.0 / rate;
    }

    static float dbToGain(float db) {
        return (float) Math.pow(10.0, db / 20.0);
    }

    static short clip16(float v) {
        int s = Math.round(v * 32767f);
        if (s > 32767) return 32767;
        if (s < -32768) return -32768;
        return (short) s;
    }

    static String formatTime(long frames, int rate, boolean millis) {
        if (frames < 0) frames = 0;
        long totalMs = frames * 1000L / rate;
        long h = totalMs / 3600000, m = totalMs / 60000 % 60, s = totalMs / 1000 % 60, ms = totalMs % 1000;
        if (millis) return String.format(java.util.Locale.US, "%02d:%02d:%02d.%03d", h, m, s, ms);
        return h > 0 ? String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.US, "%d:%02d", m, s);
    }

    /** Đổi tần số mẫu kiểu nội suy tuyến tính, chạy theo từng đoạn (giữ trạng thái giữa các đoạn). */
    static final class LinearResampler {
        private final double step;
        private final int channels;
        private double pos;
        private final short[] prev;
        private boolean hasPrev;

        LinearResampler(int inRate, int outRate, int channels) {
            this.step = inRate / (double) outRate;
            this.channels = channels;
            this.prev = new short[channels];
        }

        /** in: mẫu xen kẽ (frames*channels). Trả về mẫu đầu ra xen kẽ. */
        short[] process(short[] in, int frames) {
            int ext = (hasPrev ? 1 : 0) + frames;
            if (ext < 2) {
                if (frames == 1) {
                    System.arraycopy(in, 0, prev, 0, channels);
                    hasPrev = true;
                }
                return new short[0];
            }
            int maxOut = (int) Math.ceil((ext - 1 - pos) / step) + 1;
            short[] out = new short[Math.max(0, maxOut) * channels];
            int o = 0;
            while (pos < ext - 1) {
                int i = (int) pos;
                double frac = pos - i;
                for (int c = 0; c < channels; c++) {
                    double a = sample(in, i, c), b = sample(in, i + 1, c);
                    out[o++] = (short) Math.round(a + (b - a) * frac);
                }
                pos += step;
            }
            pos -= (ext - 1);
            for (int c = 0; c < channels; c++) prev[c] = (short) sample(in, ext - 1, c);
            hasPrev = true;
            if (o == out.length) return out;
            short[] trimmed = new short[o];
            System.arraycopy(out, 0, trimmed, 0, o);
            return trimmed;
        }

        private int sample(short[] in, int extIndex, int c) {
            if (hasPrev) {
                if (extIndex == 0) return prev[c];
                return in[(extIndex - 1) * channels + c];
            }
            return in[extIndex * channels + c];
        }
    }
}
