package com.wifirecorder.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Giải mã file nhạc (MP3, M4A/AAC, WAV, FLAC, OGG, âm thanh trong video...) → WAV 16-bit. */
final class AudioDecoder {
    interface Progress {
        void onProgress(float fraction);
    }

    static final class Result {
        int sampleRate, channels;
        long frames;
    }

    private AudioDecoder() {}

    /**
     * @param targetRate tần số mẫu đầu ra; 0 = giữ tần số gốc của file
     */
    static Result decodeToWav(Context ctx, Uri uri, File out, int targetRate, Progress progress) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        WavWriter writer = null;
        try {
            ex.setDataSource(ctx, uri, null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    fmt = f;
                    break;
                }
            }
            if (track < 0) throw new IOException("File không có âm thanh");
            ex.selectTrack(track);
            long durUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            dec.configure(fmt, null, null, 0);
            dec.start();

            int srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int srcCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            Result res = new Result();
            StudioMath.LinearResampler rs = null;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            while (true) {
                if (!inputDone) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int sz = ex.readSampleData(ib, 0);
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                } else if (oi >= 0) {
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    if (info.size > 0 && ob != null) {
                        if (writer == null) {   // tạo file khi đã biết định dạng thật của bộ giải mã
                            res.sampleRate = targetRate > 0 ? targetRate : srcRate;
                            res.channels = Math.min(2, srcCh);
                            writer = new WavWriter(out, res.sampleRate, res.channels);
                            if (res.sampleRate != srcRate) {
                                rs = new StudioMath.LinearResampler(srcRate, res.sampleRate, res.channels);
                            }
                        }
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        short[] pcm = toShorts(ob.slice().order(ByteOrder.nativeOrder()), encoding, srcCh, res.channels);
                        if (rs != null) pcm = rs.process(pcm, pcm.length / res.channels);
                        StudioEngine.writeShorts(writer, pcm);
                        res.frames += pcm.length / res.channels;
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if (progress != null && durUs > 0) progress.onProgress(Math.min(1f, info.presentationTimeUs / (float) durUs));
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            if (writer == null) throw new IOException("Không giải mã được âm thanh");
            writer.close();
            writer = null;
            return res;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Không đọc được file: " + e.getMessage(), e);
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
            }
            if (dec != null) {
                try {
                    dec.stop();
                } catch (Exception ignored) {
                }
                dec.release();
            }
            ex.release();
        }
    }

    /** PCM của bộ giải mã (16-bit hoặc float, n kênh) → short xen kẽ outCh kênh. */
    private static short[] toShorts(ByteBuffer b, int encoding, int inCh, int outCh) {
        boolean isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT;
        int bytes = isFloat ? 4 : 2;
        int frames = b.remaining() / (bytes * inCh);
        short[] out = new short[frames * outCh];
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < outCh; c++) {
                int idx = (f * inCh + c) * bytes;
                short v = isFloat ? StudioMath.clip16(b.getFloat(idx)) : b.getShort(idx);
                out[f * outCh + c] = v;
            }
        }
        return out;
    }
}
