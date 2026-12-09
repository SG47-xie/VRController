package com.sg.v2.streamservice;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteCallbackList;
import android.view.Surface;

import androidx.core.app.NotificationCompat;

import com.pedro.common.AudioCodec;
import com.pedro.common.ConnectChecker;
import com.pedro.common.VideoCodec;
import com.pedro.rtsp.rtsp.Protocol;
import com.pedro.rtsp.rtsp.RtspClient;
import com.sg.v2.common.aidl.IStreamCallback;
import com.sg.v2.common.aidl.IStreamService;
import com.sg.v2.common.config.AppConfig;
import com.sg.v2.common.device.DeviceController;
import com.sg.v2.common.device.DeviceControllerFactory;
import com.sg.v2.common.util.L;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 推流服务 —— 参考旧项目 ScreenRecordScreenService 的实现形式：
 *  - Pedro RtspClient（rtsp-release.aar / common-release.aar）
 *  - MediaCodec H264 Surface 输入，SPS/PPS 经 INFO_OUTPUT_FORMAT_CHANGED 下发
 *  - 屏幕采集走 Pico ToBService.pbsStartRecordScreenBySurface
 *  - 全屏模式音频走 pbsStartRecordAudio -> AudioEncoder(OPUS) -> RtspClient.sendAudio
 *  - 连接代次 + 退避重连 + 统一资源释放（比旧代码严谨）
 *
 * 用 Java 实现：RTSP aar 由 Kotlin 1.8 编译，Kotlin 1.4 无法读取其元数据；
 * Java 调用不受影响，且与旧项目代码形态一致。
 */
public class StreamForegroundService extends Service {

    private static final String TAG = "StreamService";
    private static final String CHANNEL_ID = "stream_service_channel";
    private static final int NOTIFY_ID = 2002;

    public static final String ACTION_START = "com.sg.v2.streamservice.ACTION_START";
    public static final String ACTION_STOP = "com.sg.v2.streamservice.ACTION_STOP";
    public static final String EXTRA_MODE = "mode";

    public static final int STATE_IDLE = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_STREAMING = 2;
    public static final int STATE_ERROR = 3;

    /** 推流模式：0=低码率 1920x1080 仅视频；1=全屏 1920x1080 带音频；2=小分辨率 640x360 不带音频 */
    public static final int MODE_LOW = 0;
    public static final int MODE_FULL = 1;
    /** 设备控制 Cmd=5「刷新」时使用：小分辨率重启（640x360 仅视频） */
    public static final int MODE_SMALL = 2;

    /**
     * 小分辨率尺寸，对齐旧版 ScreenRecordScreenService.InitScreenRecordScreen(false)：
     * 640x360、码率 640*360*2、**不带音频**。
     */
    private static final int SMALL_WIDTH = 640;
    private static final int SMALL_HEIGHT = 360;

    private static final long[] RETRY_DELAYS = {1000, 2000, 4000, 8000, 16000, 30000};
    private static final int MAX_RETRY = 8;
    /** RTSP 连接超时：超时未成功即判定失败并重试，防止 connect() 挂死导致重试链中断 */
    private static final long CONNECT_TIMEOUT_MS = 10_000L;
    private static final int SAMPLE_RATE = 48000;

    /**
     * 通用 Handler：连接看门狗、ToBService 回调等一次性任务。
     * 注意：清理时**不要**用 removeCallbacksAndMessages(null) 把重试任务一起清掉。
     */
    private final Handler handler = new Handler();
    /** 重试专用 Handler：与 handler 隔离，任何全局清理都不会误伤重试链。 */
    private final Handler retryHandler = new Handler();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicInteger generation = new AtomicInteger(0);
    private final RemoteCallbackList<IStreamCallback> callbacks = new RemoteCallbackList<>();

    private int retryCount = 0;
    private int mode = 0;

    /** 当前待执行的重试任务引用，用于精确取消（不能用全局 removeCallbacksAndMessages）。 */
    private volatile Runnable pendingRetry;

    /** 最近一次失败原因，用于 ToBService 绑定成功后判断是否需要立即重试。 */
    private volatile String lastFailReason = "";
    private volatile int state = STATE_IDLE;
    private volatile String streamUrlOverride = "";

    private volatile MediaCodec encoder;
    private volatile RtspClient rtspClient;

    /** SPS/PPS 就绪信号：编码线程拿到 csd-0/csd-1 后 countDown，主流程据此再 connect。 */
    private volatile java.util.concurrent.CountDownLatch codecReady;
    private volatile Thread encodeThread;
    private volatile AudioEncoder audioEncoder;
    private volatile Surface surface;

    private final IBinder binder = new IStreamService.Stub() {
        @Override
        public void registerCallback(IStreamCallback cb) {
            if (cb != null) callbacks.register(cb);
        }

        @Override
        public void unregisterCallback(IStreamCallback cb) {
            if (cb != null) callbacks.unregister(cb);
        }

        @Override
        public int getState() {
            return state;
        }

        @Override
        public boolean start(int mode) {
            return StreamForegroundService.this.start(mode);
        }

        @Override
        public boolean restart(int mode) {
            return StreamForegroundService.this.restart(mode);
        }

        @Override
        public void stop() {
            StreamForegroundService.this.stop();
        }

        @Override
        public void setStreamUrl(String url) {
            streamUrlOverride = url;
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        L.i(TAG, "onCreate");
        stopped.set(false);
        startForegroundCompat();
        // bind 的回调类型是 Kotlin 的 Function1<Boolean, Unit>，Java 侧需要显式实现
        DeviceControllerFactory.INSTANCE.get().bind(getApplicationContext(),
                new kotlin.jvm.functions.Function1<Boolean, kotlin.Unit>() {
                    @Override
                    public kotlin.Unit invoke(Boolean ok) {
                        L.i(TAG, "ToBService 绑定回调: " + ok);
                        if (Boolean.TRUE.equals(ok)) handler.post(() -> retryIfWaitingForBind());
                        return kotlin.Unit.INSTANCE;
                    }
                });
    }

    /** 如果上次失败原因是 ToBService 未绑定，绑定成功后立刻重试推流。 */
    private void retryIfWaitingForBind() {
        if (stopped.get()) return;
        if (!"tobservice_not_bound".equals(lastFailReason)) return;
        // 绑定回调可能正好在 waitForTobService 的等待循环还没退出时到达，
        // 此时流水线正在正常往下走。若无条件再 start 一次，会递增代次把
        // 正在初始化的流水线打断，白白多绕一轮。只有确实处于空闲/错误态才补一次。
        if (state == STATE_CONNECTING || state == STATE_STREAMING) return;
        L.i(TAG, "ToBService 已绑定，重试推流");
        start(mode);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            if (ACTION_START.equals(intent.getAction())) {
                start(intent.getIntExtra(EXTRA_MODE, 0));
            } else if (ACTION_STOP.equals(intent.getAction())) {
                stop();
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        stopped.set(true);
        cancelPendingRetry();
        handler.removeCallbacksAndMessages(null);
        retryHandler.removeCallbacksAndMessages(null);
        releasePipeline();
        // 停掉流水线线程：daemon 线程虽会随进程退出，但主动收尾更干净
        try {
            pipelineExecutor.shutdownNow();
        } catch (Exception ignored) {
        }
        callbacks.kill();
        DeviceControllerFactory.INSTANCE.get().unbind(getApplicationContext());
        super.onDestroy();
    }

    private void startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "推流服务",
                    NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Notification n = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("播控推流服务")
                .setContentText("屏幕推送中")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .build();
        startForeground(NOTIFY_ID, n);
    }

    /**
     * 流水线专用线程池（单线程，保证 initPipeline 串行执行）。
     *
     * **为什么必须离开主线程**：initPipeline 里有两处长时间阻塞——
     *  1) waitForTobService() 最多等 30 秒（while + Thread.sleep(200)）
     *  2) ready.await(8s) 等编码器吐 SPS/PPS
     * 而 ToBServiceHelper.bindTobService 的回调是投递到主线程执行的。
     * 一旦在主线程里跑 initPipeline，主线程被 sleep 卡死 → 绑定回调永远排不上队
     * → bound 永远是 false → 30 秒超时 → ANR（实测系统直接把进程杀掉）。
     * 现象是主进程和 wsservice 都打印了「ToBService 绑定结果: true」，
     * 只有推流进程一行都没有，最后 "Timeout executing service"。
     */
    private final java.util.concurrent.ExecutorService pipelineExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "stream-pipeline");
                t.setDaemon(true);
                return t;
            });

    private boolean start(int requestedMode) {
        // 幂等保护：ServiceConnector 的 ACTION_START 与 WS 连上后的 ensureStreamStarted
        // 几乎同时触发，第二次启动会把刚建好的流水线拆掉重建，
        // 实测多浪费一次编码器初始化和 RTSP 连接（日志里「推流启动」连打两条）。
        // 同模式且已在连接/推流中直接忽略；需要强制重建（Cmd=5 刷新）的走 restart()。
        if (requestedMode == mode && (state == STATE_CONNECTING || state == STATE_STREAMING)) {
            L.i(TAG, "已在推流中(mode=" + mode + ", state=" + state + ")，忽略重复启动");
            return true;
        }
        return startInternal(requestedMode);
    }

    /** 强制重建：不管当前状态，先拆后建。用于设备控制 Cmd=5「刷新」。 */
    private boolean restart(int requestedMode) {
        L.i(TAG, "强制重建推流 mode=" + requestedMode);
        return startInternal(requestedMode);
    }

    private boolean startInternal(int requestedMode) {
        mode = requestedMode;
        // 先清掉可能还挂着的重试任务，避免它在新一轮启动后又把流水线拆了
        cancelPendingRetry();
        final int gen = generation.incrementAndGet();
        retryCount = 0;
        releasePipeline();
        stopped.set(false);
        // 同步置为「连接中」：让紧随其后的重复 start() 能被上面的幂等保护拦住，
        // 不必等后台线程跑起来才有状态。真正的状态回调由 initPipeline 发出。
        state = STATE_CONNECTING;
        // 关键：initPipeline 必须丢到后台线程，主线程要留给 ToBService 绑定回调
        submitInit(gen);
        return true;
    }

    /** 在流水线线程上执行 initPipeline，保证与主线程解耦且串行。 */
    private void submitInit(final int gen) {
        pipelineExecutor.execute(() -> {
            try {
                initPipeline(gen);
            } catch (Exception e) {
                L.e(TAG, "initPipeline 异常", e);
                scheduleRetry(gen, "init_exception: " + e.getMessage());
            }
        });
    }

    /** 精确取消待执行的重试任务（不影响 handler 上的其它任务）。 */
    private void cancelPendingRetry() {
        Runnable r = pendingRetry;
        pendingRetry = null;
        if (r != null) retryHandler.removeCallbacks(r);
    }

    private void stop() {
        stopped.set(true);
        cancelPendingRetry();
        generation.incrementAndGet();
        handler.removeCallbacksAndMessages(null);
        retryHandler.removeCallbacksAndMessages(null);
        releasePipeline();
        updateState(STATE_IDLE, "已停止");
        stopSelf();
    }

    private boolean initPipeline(final int gen) {
        if (!isCurrent(gen)) return false;

        // ToBService 是异步绑定的，若在绑定完成前就调 startScreenCapture，
        // service 为 null 会导致采集根本没启动（编码器一帧都收不到，
        // 表现为等待 SPS/PPS 超时 + sps or pps is null）。
        if (!waitForTobService(gen)) return false;

        updateState(STATE_CONNECTING, "初始化编码器");
        try {
            final int width, height, bitrate;
            if (mode == MODE_SMALL) {
                // 小分辨率模式（设备控制 Cmd=5「刷新」专用）：
                // 完全对齐旧版 ScreenRecordScreenService.InitScreenRecordScreen(false)
                // ——640x360、码率 640*360*2、不带音频。
                width = SMALL_WIDTH;
                height = SMALL_HEIGHT;
                bitrate = SMALL_WIDTH * SMALL_HEIGHT * 2;
            } else if (mode == MODE_FULL) {
                width = 1920;
                height = 1080;
                bitrate = 1920 * 1080 * 3;
            } else {
                // 低码率模式：仍用 1920x1080，仅降低码率
                width = 1920;
                height = 1080;
                bitrate = 1920 * 1080 * 2;
            }

            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            // 关键帧间隔 1 秒：既降低首帧等待，也让接收端更快恢复花屏
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface inputSurface = codec.createInputSurface();
            encoder = codec;
            surface = inputSurface;

            String url = streamUrlOverride;
            if (url == null || url.trim().isEmpty()) {
                url = AppConfig.INSTANCE.getConfig(getApplicationContext()).getVideoUrl().trim();
                while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
                url = url + "/" + DeviceControllerFactory.INSTANCE.get().getDeviceSn();
            }
            url = normalizeRtspUrl(url);
            final String streamUrl = url;

            RtspClient client = new RtspClient(new ConnectChecker() {
                @Override
                public void onConnectionStarted(String url) {
                    if (!isCurrent(gen)) return;
                    L.i(TAG, "RTSP 开始连接: " + url);
                    updateState(STATE_CONNECTING, "连接中");
                }

                @Override
                public void onConnectionSuccess() {
                    if (!isCurrent(gen)) return;
                    retryCount = 0;
                    L.i(TAG, "RTSP 连接成功");
                    updateState(STATE_STREAMING, "推流中 " + streamUrl);
                }

                @Override
                public void onConnectionFailed(String reason) {
                    if (!isCurrent(gen)) return;
                    L.w(TAG, "RTSP 连接失败: " + reason);
                    scheduleRetry(gen, "connect_failed: " + reason);
                }

                @Override
                public void onNewBitrate(long bitrate) {
                }

                @Override
                public void onDisconnect() {
                    if (!isCurrent(gen)) return;
                    L.w(TAG, "RTSP 连接断开");
                    scheduleRetry(gen, "disconnected");
                }

                @Override
                public void onAuthError() {
                    L.w(TAG, "RTSP 鉴权失败");
                }

                @Override
                public void onAuthSuccess() {
                }
            });
            client.setVideoCodec(VideoCodec.H264);
            client.setCheckServerAlive(true);
            client.setProtocol(Protocol.TCP);
            client.setLogs(false);
            // 只有全屏模式（MODE_FULL）带音频；小分辨率模式对齐旧版「不带音频」
            if (mode == MODE_FULL) {
                client.setAudioInfo(SAMPLE_RATE, true);
                client.setAudioCodec(AudioCodec.OPUS);
                // 参考旧项目：先 init 编码器，连接成功后 startEncoding
                AudioEncoder encoder = new AudioEncoder();
                if (encoder.init(client)) {
                    audioEncoder = encoder;
                } else {
                    audioEncoder = null;
                    L.w(TAG, "OPUS 编码器不可用，本轮仅推视频");
                }
            } else {
                client.setOnlyVideo(true);
            }
            rtspClient = client;

            DeviceControllerFactory.INSTANCE.get().startScreenCapture(inputSurface, width, height, 30);
            codec.start();
            // 重置 SPS/PPS 就绪信号，再起编码线程（编码线程会在拿到 csd-0/csd-1 后置位）
            codecReady = new java.util.concurrent.CountDownLatch(1);
            startEncodeThread(gen, codec, client);

            if (audioEncoder != null) {
                AudioFormat audioFormat = new AudioFormat.Builder()
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .build();
                // 先开编码线程再开采集，避免早期 PCM 回调被丢弃
                audioEncoder.startEncoding();
                DeviceControllerFactory.INSTANCE.get().startAudioCapture(audioFormat,
                        new DeviceController.AudioCallback() {
                            @Override
                            public void onData(byte[] bytes, int length) {
                                if (bytes == null || length <= 0) return;
                                byte[] pcm = bytes.length == length ? bytes : Arrays.copyOf(bytes, length);
                                AudioEncoder current = audioEncoder;
                                if (current != null) current.encode(pcm);
                            }
                        });
                L.i(TAG, "音频采集与 OPUS 编码已启动");
            }

            // connect 之前必须已 setVideoInfo，否则 RtspClient 直接回调 sps or pps is null。
            // 等待编码线程把 SPS/PPS 提交上来，最多 3 秒（30fps 下一个关键帧远小于此值）。
            java.util.concurrent.CountDownLatch ready = codecReady;
            if (ready != null) {
                // 主动请求一个关键帧：编码器只有产生 I 帧后才会回调 INFO_OUTPUT_FORMAT_CHANGED
                // （csd-0/csd-1）。屏幕静止时可能长时间不出帧，被动等待容易超时。
                requestKeyFrame(codec);
                try {
                    if (!ready.await(8, java.util.concurrent.TimeUnit.SECONDS)) {
                        L.w(TAG, "等待 SPS/PPS 超时，仍尝试连接");
                        // 再补一次请求，然后继续走连接，让失败回调统一触发重连
                        requestKeyFrame(codec);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            client.connect(streamUrl, false);
            L.i(TAG, "推流启动 " + width + "x" + height + " mode=" + mode);
            // 连接看门狗：Pedro 的 connect() 是非阻塞的，弱网下可能既收不到
            // onConnectionSuccess 也收不到 onConnectionFailed，重试链就此卡死
            // （现象：编码器还在出帧，但永远没有「第 N 次重连」日志）。
            // 超过 CONNECT_TIMEOUT_MS 仍未成功，就主动判定失败，交给 scheduleRetry。
            final int watchGen = gen;
            handler.postDelayed(() -> {
                if (!isCurrent(watchGen)) return;
                if (state == STATE_STREAMING) return;
                L.w(TAG, "RTSP 连接超时（" + CONNECT_TIMEOUT_MS + "ms 未成功），主动重试");
                scheduleRetry(watchGen, "connect_timeout");
            }, CONNECT_TIMEOUT_MS);
            return true;
        } catch (Exception e) {
            L.e(TAG, "初始化推流失败", e);
            scheduleRetry(gen, "init_exception: " + e.getMessage());
            return false;
        }
    }

    /**
     * 等待 ToBService 绑定完成，最多 30 秒。
     *
     * onCreate 里 bind() 是异步的，实测首次启动到绑定成功需 10 秒以上，
     * 抢在绑定前调用采集接口会静默失效（service 为 null）。
     */
    private boolean waitForTobService(int gen) {
        com.sg.v2.common.device.DeviceController dc = DeviceControllerFactory.INSTANCE.get();
        long deadline = System.currentTimeMillis() + 30_000L;
        int waited = 0;
        while (!dc.isBound()) {
            if (stopped.get() || !isCurrent(gen)) return false;
            if (System.currentTimeMillis() > deadline) {
                L.e(TAG, "等待 ToBService 绑定超时");
                scheduleRetry(gen, "tobservice_not_bound");
                return false;
            }
            try {
                Thread.sleep(200);
                waited += 200;
                if (waited % 5000 == 0) L.i(TAG, "等待 ToBService 绑定... " + waited + "ms");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        if (waited > 0) L.i(TAG, "ToBService 已就绪，等待耗时 " + waited + "ms");
        return true;
    }

    /**
     * 清理 RTSP 地址，**只去空白，不补任何路径段**。
     *
     * 历史上这里曾把单段地址补成 "live/&lt;SN&gt;"，理由是「Pedro 强制要求
     * rtsp://ip:port/appname/streamname 两段」。这个理由是错的：
     * Pedro 的校验正则末段允许为空（详见 RtspClient 里的 Pattern 常量），
     * 所以 rtsp://ip:8554/&lt;SN&gt; 这种单段地址本来就合法。
     *
     * 更关键的是补 "/live/" 会造成实际故障：服务端 WebRTC 代理按
     * {MediaMTXUrl}/{DeviceSN}/whep 拼地址，期望 MediaMTX 上的 path 就是裸 SN。
     * 一旦推成 live/<SN>，服务端返回 "no stream is available on path '<SN>'"，
     * 网页端 WebRTC 握手失败、画面全黑。
     * 旧项目 HttpUtil.videoUrl = "rtsp://ip:8554/" 直接拼 SN，从没补过 live。
     */
    private String normalizeRtspUrl(String url) {
        return url == null ? "" : url.trim();
    }

    /**
     * 启动编码线程。
     *
     * 关键时序：RtspClient.connect() 内部会检查 SPS/PPS 是否已经设置，
     * 为空会直接回调 onConnectionFailed("sps or pps is null")。
     * 而 SPS/PPS 要等 MediaCodec 输出 INFO_OUTPUT_FORMAT_CHANGED 才能拿到，
     * 所以必须先起编码线程、等首个 format 到达并 setVideoInfo，再调用 connect。
     *
     * @param onCodecReady SPS/PPS 已提交给 RtspClient 时回调，用于触发 connect
     */
    /** 通知主流程 SPS/PPS 已提交给 RtspClient。 */
    private void signalCodecReady() {
        java.util.concurrent.CountDownLatch latch = codecReady;
        if (latch != null) latch.countDown();
    }

    /** 主动请求 H264 编码器立即产出关键帧（伴随 csd-0/csd-1 输出）。 */
    private void requestKeyFrame(MediaCodec codec) {
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(params);
            L.i(TAG, "已请求关键帧");
        } catch (Exception e) {
            L.w(TAG, "请求关键帧失败: " + e.getMessage());
        }
    }

    private void startEncodeThread(final int gen, final MediaCodec codec, final RtspClient client) {
        encodeThread = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            // 诊断用：记录编码器输出统计，便于定位「一直拿不到 format / 帧」的问题
            long startAt = System.currentTimeMillis();
            long lastLogAt = startAt;
            int outFrames = 0;
            int formatChanged = 0;
            while (!stopped.get() && isCurrent(gen)) {
                try {
                    int idx = codec.dequeueOutputBuffer(info, 100);
                    // 每 3 秒打印一次编码器输出状态，避免刷屏
                    long now = System.currentTimeMillis();
                    if (now - lastLogAt > 3000) {
                        lastLogAt = now;
                        L.i(TAG, "编码器输出统计: 帧=" + outFrames + " format变更=" + formatChanged
                                + " 分辨率=" + info.size + "B");
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        formatChanged++;
                        MediaFormat fmt = codec.getOutputFormat();
                        ByteBuffer sps = fmt.getByteBuffer("csd-0");
                        ByteBuffer pps = fmt.getByteBuffer("csd-1");
                        L.i(TAG, "收到 format 变更 csd-0=" + (sps == null ? "null" : sps.remaining())
                                + "B csd-1=" + (pps == null ? "null" : pps.remaining()) + "B");
                        if (sps != null && pps != null) {
                            client.setVideoInfo(sps.slice(), pps.slice(), null);
                            L.i(TAG, "SPS/PPS 已就绪");
                            signalCodecReady();
                        }
                        continue;
                    }
                    if (idx < 0) continue;
                    outFrames++;
                    ByteBuffer buf = codec.getOutputBuffer(idx);
                    if (buf == null) continue;
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    ByteBuffer copy = ByteBuffer.allocateDirect(info.size);
                    copy.put(buf);
                    copy.flip();
                    client.sendVideo(copy, info);
                    codec.releaseOutputBuffer(idx, false);
                } catch (Exception e) {
                    if (!stopped.get() && isCurrent(gen)) L.e(TAG, "编码线程异常", e);
                    break;
                }
            }
        }, "rtsp-encoder");
        encodeThread.start();
    }

    private void scheduleRetry(final int gen, String reason) {
        if (stopped.get() || !isCurrent(gen)) return;
        lastFailReason = reason;
        retryCount++;
        // 旧版行为：推流断了就一直重试，直到重新推上去。
        // 原来 retryCount > MAX_RETRY 就 stopSelf()，服务进程直接消失，
        // 之后 WS 重连也没人能拉起推流（界面只会一直显示「异常」）。
        // 现在改成无限重试：超过 MAX_RETRY 后固定用最长间隔，永不放弃。
        long delay = RETRY_DELAYS[Math.min(Math.max(retryCount - 1, 0), RETRY_DELAYS.length - 1)];
        if (retryCount > MAX_RETRY) {
            updateState(STATE_ERROR, "重连中(" + retryCount + "): " + reason);
            L.w(TAG, "第 " + retryCount + " 次重连（已超上限，继续以 " + delay + "ms 间隔重试），原因: " + reason);
        } else {
            L.w(TAG, "第 " + retryCount + " 次重连，" + delay + "ms 后，原因: " + reason);
        }

        // 递增代次：releasePipeline() 里 client.disconnect() 会再触发一次
        // onConnectionFailed/onDisconnect，旧 client 的回调必须立即失效，
        // 否则会在同一毫秒内连续 scheduleRetry，重试退避被完全跳过。
        final int retryGen = generation.incrementAndGet();

        // 只取消「上一次还没执行的重试任务」，不能碰 handler / retryHandler 上的其它任务。
        //
        // 这里曾有严重 bug：用 handler.removeCallbacksAndMessages(null) 做清理，
        // 结果把刚 postDelayed 的重试任务、连接看门狗一起清掉，
        // 日志上表现为「第 1 次重连」「第 2 次重连」相隔 65ms（应为 1000ms），
        // 之后「执行第 N 次重试重建」一次都不打印 —— 重试链彻底断掉。
        // 现在用 retryHandler + 保存 Runnable 引用精确取消。
        Runnable stale = pendingRetry;
        if (stale != null) retryHandler.removeCallbacks(stale);

        final Runnable task = new Runnable() {
            @Override
            public void run() {
                pendingRetry = null;
                // 只比代次，不判 stopped：releasePipeline 会把 stopped 置 true，
                // 若连 stopped 一起判，重试永远进不来。
                int cur = generation.get();
                if (cur != retryGen) {
                    L.w(TAG, "重试任务被新代次取消 gen=" + retryGen + " 当前=" + cur);
                    return;
                }
                L.i(TAG, "执行第 " + retryCount + " 次重试重建 gen=" + retryGen);
                releasePipeline();
                // releasePipeline() 会把 stopped 置 true（单次流水线的「停止」标记），
                // 重试前必须复位，否则 initPipeline 里的 isCurrent() 直接返回 false。
                stopped.set(false);
                // 同样不能在主线程跑 initPipeline（会阻塞 ToBService 绑定回调）
                submitInit(retryGen);
            }
        };
        pendingRetry = task;
        retryHandler.postDelayed(task, delay);
        L.i(TAG, "重试任务已排入队列 gen=" + retryGen + " delay=" + delay + "ms");
    }

    private boolean isCurrent(int gen) {
        return generation.get() == gen && !stopped.get();
    }

    private void releasePipeline() {
        stopped.set(true);
        try {
            DeviceControllerFactory.INSTANCE.get().stopScreenCapture();
        } catch (Exception ignored) {
        }
        try {
            DeviceControllerFactory.INSTANCE.get().stopAudioCapture();
        } catch (Exception ignored) {
        }
        // 先停采集再释放编码器，避免 ToB 回调继续往已释放的 MediaCodec 写数据
        AudioEncoder audio = audioEncoder;
        audioEncoder = null;
        if (audio != null) {
            try {
                audio.release();
            } catch (Exception ignored) {
            }
        }

        Thread thread = encodeThread;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        encodeThread = null;

        MediaCodec codec = encoder;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            try {
                codec.release();
            } catch (Exception ignored) {
            }
        }
        encoder = null;

        Surface s = surface;
        if (s != null) {
            try {
                s.release();
            } catch (Exception ignored) {
            }
        }
        surface = null;

        RtspClient client = rtspClient;
        if (client != null) {
            try {
                client.disconnect();
            } catch (Exception ignored) {
            }
            try {
                client.clearCache();
            } catch (Exception ignored) {
            }
        }
        rtspClient = null;
    }

    private void updateState(int newState, String msg) {
        state = newState;
        int i = callbacks.beginBroadcast();
        while (i > 0) {
            i--;
            try {
                callbacks.getBroadcastItem(i).onStateChanged(newState, msg);
            } catch (Exception e) {
                L.e(TAG, "状态回调失败", e);
            }
        }
        callbacks.finishBroadcast();
    }
}
