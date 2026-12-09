package com.sg.v2.streamservice;

import android.media.MediaCodec;
import android.media.MediaFormat;

import com.pedro.rtsp.rtsp.RtspClient;
import com.sg.v2.common.util.L;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OPUS 音频编码器 —— 参考旧项目 screenrecord/AudioEncoder.java。
 *
 * 数据链路：Pico ToBService.pbsStartRecordAudio -> PCM 回调 -> 本类 MediaCodec(OPUS)
 *          -> RtspClient.sendAudio() -> RTSP 推流。
 *
 * 相对旧代码的修正：
 *  1. 旧 stopEncoding() 先把 mIsEncoding 置 false 再 join()，而线程正阻塞在 take() 上，
 *     会一直卡住；这里用超时 poll + 唤醒哨兵，join 有上限。
 *  2. 旧 encode() 用 BlockingQueue.put()，队列满会阻塞 ToB 的 Binder 回调线程；
 *     这里改 offer()，满帧直接丢弃并计数，音频卡顿不会拖死采集回调。
 *  3. 旧 init() 重连时重复创建 MediaCodec，release() 未中断线程；这里 init 先 release，
 *     stop/release 全部幂等，并重连代次切换时不会写回旧 RtspClient。
 */
final class AudioEncoder {

    private static final String TAG = "StreamAudioEncoder";
    private static final String MIME_TYPE = MediaFormat.MIMETYPE_AUDIO_OPUS;

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_COUNT = 1;       // 单声道
    private static final int BIT_RATE = 96000;
    private static final int FRAME_SIZE = 1024;       // 每帧样本数（仅用于 MAX_INPUT_SIZE）
    private static final int QUEUE_CAPACITY = 10;
    private static final long BUFFER_TIMEOUT_US = 10_000L;

    private static final byte[] END_MARKER = new byte[0];

    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicLong droppedFrames = new AtomicLong(0);

    private volatile boolean encoding = false;
    private volatile MediaCodec codec;
    private volatile RtspClient client;
    private volatile Thread encodeThread;
    private volatile long presentationTimeUs = 0;

    /** 参考旧实现：重连前先彻底释放上一轮编码器，避免重复 init 泄漏 MediaCodec。 */
    synchronized boolean init(RtspClient client) {
        release();
        try {
            MediaFormat format = MediaFormat.createAudioFormat(MIME_TYPE, SAMPLE_RATE, CHANNEL_COUNT);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SIZE * 4); // 16bit PCM

            MediaCodec mediaCodec = MediaCodec.createEncoderByType(MIME_TYPE);
            mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            this.codec = mediaCodec;
            this.client = client;
            this.presentationTimeUs = 0;
            L.i(TAG, "OPUS 编码器初始化完成 " + SAMPLE_RATE + "Hz/" + CHANNEL_COUNT + "ch");
            return true;
        } catch (Exception e) {
            L.e(TAG, "OPUS 编码器初始化失败", e);
            release();
            return false;
        }
    }

    synchronized void startEncoding() {
        MediaCodec mediaCodec = codec;
        if (encoding || mediaCodec == null) return;
        try {
            mediaCodec.start();
            encoding = true;
            presentationTimeUs = 0;
            encodeThread = new Thread(this::encodeLoop, "rtsp-audio-encoder");
            encodeThread.start();
            L.i(TAG, "音频编码线程已启动");
        } catch (Exception e) {
            encoding = false;
            L.e(TAG, "启动音频编码失败", e);
        }
    }

    /** 来自 ToBService Binder 回调，不允许阻塞。 */
    void encode(byte[] pcm) {
        if (!encoding || pcm == null || pcm.length == 0) return;
        if (!queue.offer(pcm)) {
            long dropped = droppedFrames.incrementAndGet();
            if (dropped == 1 || dropped % 100 == 0) {
                L.w(TAG, "音频队列已满，累计丢弃 " + dropped + " 帧");
            }
        }
    }

    synchronized void stopEncoding() {
        if (!encoding && encodeThread == null) return;
        encoding = false;
        queue.clear();
        // 唤醒可能阻塞在 poll() 上的线程
        queue.offer(END_MARKER);

        Thread thread = encodeThread;
        if (thread != null) {
            try {
                thread.join(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) thread.interrupt();
            encodeThread = null;
        }

        MediaCodec mediaCodec = codec;
        if (mediaCodec != null) {
            try {
                mediaCodec.stop();
            } catch (Exception ignored) {
            }
        }
        L.i(TAG, "音频编码已停止，丢帧 " + droppedFrames.get());
    }

    synchronized void release() {
        stopEncoding();
        MediaCodec mediaCodec = codec;
        if (mediaCodec != null) {
            try {
                mediaCodec.release();
            } catch (Exception ignored) {
            }
            codec = null;
        }
        queue.clear();
        droppedFrames.set(0);
        presentationTimeUs = 0;
        client = null;
    }

    boolean isEncoding() {
        return encoding;
    }

    private void encodeLoop() {
        MediaCodec mediaCodec = codec;
        if (mediaCodec == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        while (encoding) {
            try {
                byte[] pcm;
                try {
                    pcm = queue.poll(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (pcm == null) continue;
                if (pcm.length == 0) break; // 结束哨兵

                int inputIndex = mediaCodec.dequeueInputBuffer(BUFFER_TIMEOUT_US);
                if (inputIndex < 0) continue;
                ByteBuffer input = mediaCodec.getInputBuffer(inputIndex);
                if (input == null) continue;
                input.clear();
                input.put(pcm);

                // 16bit 单声道：每样本 2 字节，按实际数据长度算时长，比旧代码固定
                // FRAME_SIZE 递增更准确，避免回调帧长变化时音画不同步。
                long frameDurationUs = (long) (pcm.length / 2.0 * 1_000_000.0 / SAMPLE_RATE);
                mediaCodec.queueInputBuffer(inputIndex, 0, pcm.length, presentationTimeUs, 0);
                presentationTimeUs += Math.max(1L, frameDurationUs);

                int outputIndex;
                do {
                    outputIndex = mediaCodec.dequeueOutputBuffer(info, BUFFER_TIMEOUT_US);
                    if (outputIndex >= 0) {
                        ByteBuffer output = mediaCodec.getOutputBuffer(outputIndex);
                        RtspClient currentClient = client;
                        if (output != null && currentClient != null && info.size > 0) {
                            currentClient.sendAudio(output, info);
                        }
                        mediaCodec.releaseOutputBuffer(outputIndex, false);
                    }
                } while (outputIndex >= 0 && encoding);
            } catch (Exception e) {
                if (encoding) L.e(TAG, "音频编码线程异常", e);
                break;
            }
        }
        L.i(TAG, "音频编码线程退出");
    }
}
