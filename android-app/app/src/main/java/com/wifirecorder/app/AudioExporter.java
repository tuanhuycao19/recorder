package com.wifirecorder.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/** Xuất bản mix / từng track ra WAV (không nén) hoặc M4A (AAC), lưu vào Music/WifiRecorder. */
final class AudioExporter {
    static final String FOLDER = "WifiRecorder";

    interface Progress {
        void onProgress(float fraction);
    }

    static final class Rendered {
        File file;
        float peak;           // > 1 nghĩa là bị vỡ tiếng (đã cắt ngọn)
        String displayName;
        String mime;
    }

    private AudioExporter() {}

    /** Kết xuất các track `src` trong khoảng [start, end) ra file tạm. */
    static Rendered render(List<StudioTrack> src, long start, long end, int rate, boolean m4a, File outDir,
                           String baseName, Progress progress) throws IOException {
        List<StudioTrack> tracks = StudioProject.audible(src);
        if (tracks.isEmpty()) tracks = src;     // xuất riêng 1 track đang tắt tiếng vẫn phải có tiếng
        int ch = StudioProject.channelsOf(tracks);
        Rendered r = new Rendered();
        r.displayName = baseName + (m4a ? ".m4a" : ".wav");
        r.mime = m4a ? "audio/mp4" : "audio/wav";
        r.file = new File(outDir, r.displayName);
        MixSource ms = new MixSource(tracks, start, end, ch);
        if (m4a) encodeAac(ms, rate, ch, r.file, progress);
        else writeWav(ms, rate, ch, r.file, progress);
        r.peak = ms.peak;
        return r;
    }

    /** Đọc tuần tự bản trộn thành PCM 16-bit. */
    static final class MixSource {
        final List<StudioTrack> tracks;
        final long start, end;
        final int ch;
        long pos;
        float peak;
        private final float[] mix = new float[StudioEngine.BLOCK * 2];

        MixSource(List<StudioTrack> tracks, long start, long end, int ch) {
            this.tracks = tracks;
            this.start = start;
            this.end = end;
            this.ch = ch;
            this.pos = start;
        }

        long total() {
            return end - start;
        }

        /** Điền tối đa maxFrames khung vào out (short xen kẽ); trả về số khung đã điền. */
        int read(short[] out, int maxFrames) {
            int done = 0;
            while (done < maxFrames && pos < end) {
                int n = (int) Math.min(Math.min(StudioEngine.BLOCK, maxFrames - done), end - pos);
                StudioProject.mix(tracks, pos, n, mix);
                for (int i = 0; i < n; i++) {
                    float l = mix[2 * i], rr = mix[2 * i + 1];
                    if (ch == 1) {
                        float m = (l + rr) * 0.5f;
                        peak = Math.max(peak, Math.abs(m));
                        out[done + i] = StudioMath.clip16(m);
                    } else {
                        peak = Math.max(peak, Math.max(Math.abs(l), Math.abs(rr)));
                        out[(done + i) * 2] = StudioMath.clip16(l);
                        out[(done + i) * 2 + 1] = StudioMath.clip16(rr);
                    }
                }
                done += n;
                pos += n;
            }
            return done;
        }
    }

    private static void writeWav(MixSource ms, int rate, int ch, File out, Progress p) throws IOException {
        WavWriter w = new WavWriter(out, rate, ch);
        short[] buf = new short[8192 * ch];
        byte[] bytes = new byte[buf.length * 2];
        int n;
        while ((n = ms.read(buf, 8192)) > 0) {
            int len = n * ch;
            for (int i = 0; i < len; i++) {
                bytes[2 * i] = (byte) buf[i];
                bytes[2 * i + 1] = (byte) (buf[i] >> 8);
            }
            w.write(bytes, 0, len * 2);
            if (p != null) p.onProgress((ms.pos - ms.start) / (float) Math.max(1, ms.total()));
        }
        w.close();
    }

    private static void encodeAac(MixSource ms, int rate, int ch, File out, Progress p) throws IOException {
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch);
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, ch == 2 ? 256000 : 160000);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192 * ch * 2);
        MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        MediaMuxer mux = null;
        try {
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            mux = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int trackIdx = -1;
            boolean muxStarted = false, inputDone = false;
            long fed = 0;
            short[] buf = new short[4096 * ch];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                if (!inputDone) {
                    int ii = enc.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer ib = enc.getInputBuffer(ii);
                        ib.clear();
                        ib.order(ByteOrder.LITTLE_ENDIAN);
                        int cap = Math.min(4096, ib.remaining() / (2 * ch));
                        int n = ms.read(buf, cap);
                        long pts = fed * 1_000_000L / rate;
                        if (n <= 0) {
                            enc.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            for (int i = 0; i < n * ch; i++) ib.putShort(buf[i]);
                            enc.queueInputBuffer(ii, 0, n * ch * 2, pts, 0);
                            fed += n;
                            if (p != null) p.onProgress(fed / (float) Math.max(1, ms.total()));
                        }
                    }
                }
                int oi = enc.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIdx = mux.addTrack(enc.getOutputFormat());
                    mux.start();
                    muxStarted = true;
                } else if (oi >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(oi);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0 && muxStarted && ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        mux.writeSampleData(trackIdx, ob, info);
                    }
                    enc.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Lỗi mã hoá AAC: " + e.getMessage(), e);
        } finally {
            try {
                enc.stop();
            } catch (Exception ignored) {
            }
            enc.release();
            if (mux != null) {
                try {
                    mux.stop();
                } catch (Exception ignored) {
                }
                mux.release();
            }
        }
    }

    /**
     * Chép file đã xuất vào Music/WifiRecorder để thấy trong app nghe nhạc / trình quản lý file.
     * Android 10+: qua MediaStore (không cần quyền). Android 7–9: thư mục công khai (cần quyền ghi bộ nhớ).
     */
    static String saveToMusic(Context ctx, Rendered r) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, r.displayName);
            v.put(MediaStore.MediaColumns.MIME_TYPE, r.mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/" + FOLDER);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            if (uri == null) throw new IOException("Không tạo được file trong thư mục Nhạc");
            try (OutputStream os = cr.openOutputStream(uri); InputStream in = new FileInputStream(r.file)) {
                if (os == null) throw new IOException("Không ghi được file");
                copy(in, os);
            }
            v.clear();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, v, null, null);
            return Environment.DIRECTORY_MUSIC + "/" + FOLDER + "/" + r.displayName;
        }
        @SuppressWarnings("deprecation")
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File dst = new File(dir, r.displayName);
        for (int k = 1; dst.exists(); k++) {
            String n = r.displayName;
            int dot = n.lastIndexOf('.');
            dst = new File(dir, n.substring(0, dot) + " (" + k + ")" + n.substring(dot));
        }
        try (InputStream in = new FileInputStream(r.file); OutputStream os = new FileOutputStream(dst)) {
            copy(in, os);
        }
        MediaScannerConnection.scanFile(ctx, new String[]{dst.getPath()}, new String[]{r.mime}, null);
        return dst.getPath();
    }

    private static void copy(InputStream in, OutputStream os) throws IOException {
        byte[] b = new byte[1 << 16];
        int n;
        while ((n = in.read(b)) > 0) os.write(b, 0, n);
    }

    static String safeName(String s) {
        String r = s.replaceAll("[\\\\/:*?\"<>|\\s]+", "_").replaceAll("_+", "_");
        r = r.replaceAll("^_|_$", "");
        return r.isEmpty() ? "ban_ghi" : (r.length() > 60 ? r.substring(0, 60) : r);
    }
}
