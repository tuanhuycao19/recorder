package com.wifirecorder.app;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.List;

/**
 * Bộ máy phát / ghi của phòng thu.
 * - Phát: trộn các track theo thời gian thực qua AudioTrack.
 * - Ghi: AudioRecord (chọn nguồn micro / thiết bị), có thể phát kèm các track khác (overdub).
 * Vị trí bản ghi được tính từ mốc thời gian phần cứng của loa (AudioTrack.getTimestamp) và micro
 * (AudioRecord.getTimestamp) — cùng đồng hồ của máy nên khớp rất sát; phần lệch còn lại chỉnh bằng
 * "bù trễ" hoặc nút dịch track.
 */
final class StudioEngine {
    static final int BLOCK = 1024;

    interface Listener {
        void onPlaybackEnded();

        void onRecordingDone(File wav, long offset, boolean timed, String note);

        void onError(String message);
    }

    static final class RecordConfig {
        int source;                 // MediaRecorder.AudioSource.*
        AudioDeviceInfo device;     // null = mặc định
        int channels = 1;
        double latencyMs;           // bù trễ khi ghi kèm phát
        boolean overdub = true;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private StudioProject project;

    // ---- phát
    private volatile AudioTrack track;
    private volatile Thread playThread;
    private volatile boolean stopPlay;
    private volatile long playStartFrame;
    private volatile long tsFrame = -1, tsNano;      // mốc thời gian mới nhất của loa

    // ---- ghi
    private volatile Thread recThread;
    private volatile boolean stopRec;
    private volatile boolean recording;
    volatile long liveStart;                 // vị trí dự kiến của bản ghi (để vẽ khi đang ghi)
    volatile byte[] livePeaks = new byte[0];
    volatile int livePeakCount;
    volatile float level;

    StudioEngine(Listener listener) {
        this.listener = listener;
    }

    void setProject(StudioProject p) {
        stopAll();
        project = p;
    }

    boolean isPlaying() {
        return playThread != null;
    }

    boolean isRecording() {
        return recording;
    }

    /** Vị trí đang phát (khung dự án), hoặc -1 khi không phát. */
    long playPosition() {
        AudioTrack t = track;
        if (t == null || playThread == null) return -1;
        try {
            return playStartFrame + (t.getPlaybackHeadPosition() & 0xffffffffL);
        } catch (IllegalStateException e) {
            return -1;
        }
    }

    /** Độ dài đã ghi (khung). */
    long recordedFrames() {
        return (long) livePeakCount * StudioTrack.PEAK_BLOCK;
    }

    // ================================================================== phát
    boolean play(long from, List<StudioTrack> tracks) {
        stopPlayback();
        StudioProject p = project;
        if (p == null) return false;
        final List<StudioTrack> src = StudioProject.audible(tracks);
        long end = 0;
        for (StudioTrack t : src) end = Math.max(end, t.end());
        if (from >= end || src.isEmpty()) return false;
        final int rate = p.sampleRate;
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bufBytes = Math.max(min * 2, BLOCK * 4 * 4);
        AudioTrack at;
        try {
            AudioTrack.Builder b = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= 26) b.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            at = b.build();
        } catch (Exception e) {
            postError("Không mở được loa: " + e.getMessage());
            return false;
        }
        track = at;
        stopPlay = false;
        playStartFrame = from;
        tsFrame = -1;
        final long endFrame = end;
        Thread th = new Thread(() -> playLoop(at, src, from, endFrame), "studio-play");
        th.setPriority(Thread.MAX_PRIORITY);
        playThread = th;
        th.start();
        return true;
    }

    private void playLoop(AudioTrack at, List<StudioTrack> src, long from, long end) {
        float[] mix = new float[BLOCK * 2];
        short[] pcm = new short[BLOCK * 2];
        AudioTimestamp ts = new AudioTimestamp();
        long pos = from;
        long written = 0;
        boolean started = false;
        try {
            while (!stopPlay && pos < end) {
                int n = (int) Math.min(BLOCK, end - pos);
                StudioProject.mix(src, pos, n, mix);
                for (int i = 0; i < n * 2; i++) pcm[i] = StudioMath.clip16(mix[i]);
                int w = at.write(pcm, 0, n * 2);
                if (w < 0) throw new IllegalStateException("AudioTrack lỗi " + w);
                written += n;
                pos += n;
                if (!started) {
                    at.play();
                    started = true;
                }
                if (at.getTimestamp(ts) && ts.framePosition > 0) {
                    tsFrame = ts.framePosition;
                    tsNano = ts.nanoTime;
                }
            }
            // chờ phần cuối phát hết
            while (!stopPlay && started && (at.getPlaybackHeadPosition() & 0xffffffffL) < written) {
                if (at.getTimestamp(ts) && ts.framePosition > 0) {
                    tsFrame = ts.framePosition;
                    tsNano = ts.nanoTime;
                }
                Thread.sleep(10);
            }
        } catch (Exception e) {
            if (!stopPlay) postError("Lỗi phát: " + e.getMessage());
        } finally {
            try {
                at.pause();
                at.flush();
                at.stop();
            } catch (Exception ignored) {
            }
            at.release();
            boolean natural = !stopPlay;
            if (playThread == Thread.currentThread()) {
                playThread = null;
                track = null;
            }
            if (natural) main.post(listener::onPlaybackEnded);
        }
    }

    void stopPlayback() {
        Thread th = playThread;
        stopPlay = true;
        if (th != null) {
            try {
                th.join(1500);
            } catch (InterruptedException ignored) {
            }
        }
        playThread = null;
        track = null;
    }

    // ================================================================== ghi
    boolean startRecording(RecordConfig cfg, long cursor, List<StudioTrack> backing) {
        if (recording || project == null) return false;
        stopPlayback();
        final StudioProject p = project;
        AudioRecord rec = openRecord(cfg.source, cfg.device, p.sampleRate, cfg.channels);
        if (rec == null) {
            postError("Không mở được micro (kiểm tra quyền ghi âm, hoặc micro đang bị app khác dùng)");
            return false;
        }
        final File wav = p.newTrackFile();
        final WavWriter writer;
        try {
            writer = new WavWriter(wav, rec.getSampleRate(), rec.getChannelCount());
        } catch (IOException e) {
            rec.release();
            postError("Không tạo được file ghi âm: " + e.getMessage());
            return false;
        }
        livePeaks = new byte[4096];
        livePeakCount = 0;
        liveStart = cursor;
        level = 0;
        stopRec = false;
        recording = true;
        boolean overdub = cfg.overdub && play(cursor, backing);
        Thread th = new Thread(() -> recordLoop(rec, writer, wav, cfg, cursor, overdub), "studio-rec");
        th.setPriority(Thread.MAX_PRIORITY);
        recThread = th;
        th.start();
        return true;
    }

    void stopRecording() {
        stopRec = true;
    }

    private AudioRecord openRecord(int source, AudioDeviceInfo device, int rate, int channels) {
        int[] sources = {source, android.media.MediaRecorder.AudioSource.MIC};
        int[] rates = {rate, 48000, 44100};
        int[] chans = {channels, 1};
        for (int src : sources) {
            for (int sr : rates) {
                for (int ch : chans) {
                    int mask = ch == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                    int min = AudioRecord.getMinBufferSize(sr, mask, AudioFormat.ENCODING_PCM_16BIT);
                    if (min <= 0) continue;
                    AudioRecord r = null;
                    try {
                        r = new AudioRecord(src, sr, mask, AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 4, sr * ch));
                        if (r.getState() == AudioRecord.STATE_INITIALIZED) {
                            if (device != null) r.setPreferredDevice(device);
                            return r;
                        }
                    } catch (SecurityException e) {
                        return null;
                    } catch (Exception ignored) {
                    }
                    if (r != null) r.release();
                }
            }
        }
        return null;
    }

    private void recordLoop(AudioRecord rec, WavWriter writer, File wav, RecordConfig cfg, long cursor,
                            boolean overdub) {
        int rate = rec.getSampleRate(), ch = rec.getChannelCount();
        byte[] buf = new byte[rate * ch * 2 / 50];   // 20 ms
        AudioTimestamp ats = new AudioTimestamp();
        long t0 = 0;
        boolean t0Exact = false;
        long framesRead = 0;
        int blockFill = 0, blockMax = 0;
        String error = null;
        try {
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("Micro đang bị ứng dụng khác sử dụng");
            }
            while (!stopRec) {
                int n = rec.read(buf, 0, buf.length);
                if (n < 0) throw new IOException("Lỗi đọc micro (" + n + ")");
                if (n == 0) continue;
                int frames = n / (2 * ch);
                if (framesRead == 0) t0 = System.nanoTime() - (long) frames * 1_000_000_000L / rate;
                framesRead += frames;
                if (!t0Exact && rec.getTimestamp(ats, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    t0 = ats.nanoTime - ats.framePosition * 1_000_000_000L / rate;
                    t0Exact = true;
                }
                writer.write(buf, 0, n);
                // mức âm + đỉnh để vẽ trực tiếp
                int peak = 0;
                for (int i = 0, si = 0; i + 1 < n; i += 2, si++) {
                    int v = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
                    if (v < 0) v = -v;
                    if (v > peak) peak = v;
                    if (v > blockMax) blockMax = v;
                    if (si % ch == ch - 1 && ++blockFill == StudioTrack.PEAK_BLOCK) {
                        pushPeak(blockMax);
                        blockFill = 0;
                        blockMax = 0;
                    }
                }
                level = Math.max(peak / 32768f, level * 0.8f);
            }
        } catch (Exception e) {
            error = e.getMessage();
        } finally {
            try {
                rec.stop();
            } catch (Exception ignored) {
            }
            rec.release();
            try {
                writer.close();
            } catch (IOException e) {
                if (error == null) error = e.getMessage();
            }
        }
        long tsF = tsFrame, tsN = tsNano;
        if (overdub) stopPlayback();
        recording = false;
        recThread = null;
        if (error != null && framesRead == 0) {
            //noinspection ResultOfMethodCallIgnored
            wav.delete();
            postError(error);
            return;
        }
        File out = wav;
        String note = error != null ? "Ghi bị dừng: " + error : "";
        if (rate != project.sampleRate) {   // máy không hỗ trợ tần số của dự án → đổi lại
            try {
                out = resampleWav(wav, project.sampleRate, project.newTrackFile());
                //noinspection ResultOfMethodCallIgnored
                wav.delete();
            } catch (IOException e) {
                postError("Lỗi đổi tần số mẫu: " + e.getMessage());
                return;
            }
        }
        int prate = project.sampleRate;
        long offset;
        boolean timed = false;
        if (overdub && tsF > 0 && t0 != 0) {
            offset = StudioMath.overdubOffset(cursor, tsF, tsN, t0, prate, cfg.latencyMs);
            timed = true;
            if (Math.abs(offset - cursor) > prate * 3L) {   // mốc thời gian vô lý → dùng vị trí con trỏ
                offset = cursor - StudioMath.msToFrames(cfg.latencyMs, prate);
                timed = false;
            }
        } else {
            offset = overdub ? cursor - StudioMath.msToFrames(cfg.latencyMs, prate) : cursor;
        }
        if (overdub && !t0Exact) note = (note.isEmpty() ? "" : note + ". ")
                + "Máy không báo mốc thời gian micro chính xác — hãy nghe lại và chỉnh bằng nút ◀ ▶";
        final File fOut = out;
        final long fOff = offset;
        final boolean fTimed = timed;
        final String fNote = note;
        main.post(() -> listener.onRecordingDone(fOut, fOff, fTimed, fNote));
    }

    private void pushPeak(int v) {
        byte[] p = livePeaks;
        int n = livePeakCount;
        if (n == p.length) {
            byte[] np = new byte[p.length * 2];
            System.arraycopy(p, 0, np, 0, n);
            p = np;
        }
        p[n] = (byte) Math.min(127, (v * 127 + 16383) / 32767);
        livePeaks = p;
        livePeakCount = n + 1;
    }

    /** Đổi tần số mẫu của file WAV 16-bit (nội suy tuyến tính). */
    static File resampleWav(File in, int outRate, File out) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            StudioTrack.WavInfo w = StudioTrack.WavInfo.read(raf);
            WavWriter ww = new WavWriter(out, outRate, w.channels);
            StudioMath.LinearResampler rs = new StudioMath.LinearResampler(w.sampleRate, outRate, w.channels);
            FileChannel fc = raf.getChannel();
            ByteBuffer bb = ByteBuffer.allocate(65536 * w.channels).order(ByteOrder.LITTLE_ENDIAN);
            long pos = w.dataOffset, end = w.dataOffset + w.dataBytes;
            while (pos < end) {
                bb.clear();
                bb.limit((int) Math.min(bb.capacity(), end - pos) / (2 * w.channels) * 2 * w.channels);
                int r = fc.read(bb, pos);
                if (r <= 0) break;
                pos += r;
                bb.flip();
                short[] s = new short[r / 2];
                bb.asShortBuffer().get(s);
                short[] o = rs.process(s, s.length / w.channels);
                writeShorts(ww, o);
            }
            ww.close();
        }
        return out;
    }

    static void writeShorts(WavWriter w, short[] s) throws IOException {
        byte[] b = new byte[s.length * 2];
        for (int i = 0; i < s.length; i++) {
            b[2 * i] = (byte) s[i];
            b[2 * i + 1] = (byte) (s[i] >> 8);
        }
        w.write(b, 0, b.length);
    }

    void stopAll() {
        stopRec = true;
        Thread r = recThread;
        if (r != null) {
            try {
                r.join(2000);
            } catch (InterruptedException ignored) {
            }
        }
        stopPlayback();
    }

    private void postError(String msg) {
        main.post(() -> listener.onError(msg));
    }
}
