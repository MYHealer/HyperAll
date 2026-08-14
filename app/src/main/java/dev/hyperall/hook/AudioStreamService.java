package dev.hyperall.hook;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.PowerManager;
import android.util.Log;

import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Collections;

import dev.hyperall.FileLog;

/**
 * 音频捕获 + HTTP 推流服务
 *
 * 使用 REMOTE_SUBMIX 捕获手机系统音频（需要 CAPTURE_AUDIO_OUTPUT 权限，
 * MiLink 系统应用已有此权限，hook 代码继承）。
 * 编码为 AAC-LC，通过 HTTP 推送给 ESP32 DLNA 渲染器。
 */
public class AudioStreamService {

    private static final String TAG = "HyperAll.Stream";

    // Audio config
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNELS = AudioFormat.CHANNEL_IN_STEREO;
    private static final int CHANNEL_COUNT = 2;
    private static final int BIT_RATE = 128000;  // 128kbps AAC

    // State
    private static final AtomicBoolean sRunning = new AtomicBoolean(false);
    private static ServerSocket sServerSocket;
    private static Thread sAcceptThread;
    private static AudioRecord sAudioRecord;
    private static MediaCodec sEncoder;
    private static final CopyOnWriteArrayList<Socket> sClients = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<Socket, LinkedBlockingQueue<byte[]>> sClientQueues = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Socket, Thread> sClientWriters = new ConcurrentHashMap<>();
    private static final int MAX_QUEUE_FRAMES = 50;  // 每客户端最多缓冲 50 帧（~500ms）
    private static final int HTTP_PORT = 8090;
    private static volatile Runnable sOnAllClientsDisconnected;
    private static volatile Thread sPendingDisconnectThread;
    private static final long RECONNECT_GRACE_MS = 15000;
    private static PowerManager.WakeLock sWakeLock;

    // AAC-LC 44100Hz Stereo → ADTS header 模板（7字节）
    private static final int ADTS_PROFILE = 0;
    private static final int ADTS_SR_INDEX = 4; // 44100Hz
    private static final int ADTS_CHANNELS = 2;

    private static byte[] buildAdtsHeader(int frameLen) {
        int fullLen = frameLen + 7;
        byte[] hdr = new byte[7];
        hdr[0] = (byte) 0xFF;
        hdr[1] = (byte) 0xF1; // MPEG-4, layer 0, no CRC
        hdr[2] = (byte) ((ADTS_PROFILE << 6) | (ADTS_SR_INDEX << 2) | (ADTS_CHANNELS >> 2));
        hdr[3] = (byte) ((ADTS_CHANNELS << 6) | (fullLen >> 11));
        hdr[4] = (byte) ((fullLen >> 3) & 0xFF);
        hdr[5] = (byte) (((fullLen & 7) << 5) | 0x1F); // buffer fullness = 0x7FF (VBR)
        hdr[6] = (byte) 0xFC;
        return hdr;
    }

    /** 获取 WakeLock，防止息屏后 CPU 休眠导致音频中断 */
    private static void acquireWakeLock() {
        try {
            if (sWakeLock == null) {
                Class<?> atClass = Class.forName("android.app.ActivityThread");
                Object app = atClass.getMethod("currentApplication").invoke(null);
                android.content.Context ctx = (android.content.Context) app;
                PowerManager pm = (PowerManager) ctx.getSystemService(android.content.Context.POWER_SERVICE);
                sWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HyperAll:AudioStream");
                sWakeLock.acquire();
                Log.i(TAG, "WakeLock acquired");
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock failed: " + t.getMessage());
        }
    }

    private static void releaseWakeLock() {
        try {
            if (sWakeLock != null && sWakeLock.isHeld()) {
                sWakeLock.release();
                Log.i(TAG, "WakeLock released");
            }
            sWakeLock = null;
        } catch (Throwable ignored) {}
    }

    /** 为新客户端创建写入线程（非阻塞，编码线程不卡） */
    private static void startClientWriter(Socket client) {
        LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(MAX_QUEUE_FRAMES);
        sClientQueues.put(client, queue);

        Thread writer = new Thread(() -> {
            try {
                OutputStream os = client.getOutputStream();
                while (sRunning.get() && !client.isClosed()) {
                    byte[] frame = queue.take();  // 阻塞等待帧
                    try {
                        os.write(frame);
                        os.flush();
                    } catch (java.io.IOException e) {
                        // 写入失败，退出写入线程
                        break;
                    }
                }
            } catch (InterruptedException ignored) {
            } catch (Exception ignored) {}
            // 清理
            sClientQueues.remove(client);
            sClientWriters.remove(client);
            sClients.remove(client);
            try { client.close(); } catch (Exception ignored) {}
            Log.i(TAG, "Client writer stopped, remaining=" + sClients.size());
            if (sClients.isEmpty()) {
                startDisconnectGracePeriod();
            }
        }, "client-writer");
        writer.setDaemon(true);
        sClientWriters.put(client, writer);
        writer.start();
    }

    public static String start() {
        if (sRunning.get()) {
            Log.w(TAG, "Already running, url=" + getUrl());
            return getUrl();
        }

        try {
            // 0. 获取 WakeLock，防止息屏后 CPU 休眠
            acquireWakeLock();

            // 1. Start HTTP server
            sServerSocket = new ServerSocket(HTTP_PORT);
            sRunning.set(true);

            sAcceptThread = new Thread(() -> {
                while (sRunning.get()) {
                    try {
                        Socket client = sServerSocket.accept();
                        Log.i(TAG, "Client connected: " + client.getInetAddress());
                        client.setKeepAlive(true);
                        client.setTcpNoDelay(true);
                        sClients.add(client);
                        cancelDisconnectGracePeriod();
                        // 发送 HTTP headers
                        OutputStream os = client.getOutputStream();
                        String headers = "HTTP/1.1 200 OK\r\n"
                                + "Content-Type: audio/aac\r\n"
                                + "Connection: close\r\n\r\n";
                        os.write(headers.getBytes());
                        os.flush();
                        // 启动独立写入线程
                        startClientWriter(client);
                    } catch (java.io.IOException e) {
                        if (sRunning.get()) {
                            Log.w(TAG, "Accept error: " + e.getMessage());
                        }
                    }
                }
            }, "http-accept");
            sAcceptThread.setDaemon(true);
            sAcceptThread.start();

            // 2. Setup REMOTE_SUBMIX AudioRecord（4x 缓冲，吸收抖动）
            // 优先尝试小米 MiuiAudioPlaybackRecorder（低延迟 captureMode=1）
            AudioFormat audioFormat = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNELS)
                    .build();

            int bufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNELS,
                    AudioFormat.ENCODING_PCM_16BIT);

            sAudioRecord = createMiuiLowLatencyRecorder(audioFormat, bufSize * 4);
            if (sAudioRecord == null) {
                // Fallback: 标准 AudioRecord
                sAudioRecord = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(bufSize * 4)
                        .build();
                Log.i(TAG, "Using standard AudioRecord (REMOTE_SUBMIX)");
            }

            if (sAudioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord init failed! state=" + sAudioRecord.getState());
                stop();
                return null;
            }

            // 3. Setup AAC encoder — 优先硬件编码器，降低延迟和 CPU 占用
            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufSize);

            // 优先尝试高通硬件编码器，再尝试通用硬件，最后 fallback 到软件编码器
            String[] encoderCandidates = {
                "OMX.qcom.audio.encoder.aac",    // Qualcomm hardware
                "OMX.google.aac.encoder",         // Google hardware
            };
            sEncoder = null;
            for (String name : encoderCandidates) {
                try {
                    sEncoder = MediaCodec.createByCodecName(name);
                    Log.i(TAG, "Using hardware encoder: " + name);
                    break;
                } catch (Exception e) {
                    Log.d(TAG, "Encoder " + name + " not available: " + e.getMessage());
                }
            }
            if (sEncoder == null) {
                sEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                Log.i(TAG, "Using default software encoder");
            }
            sEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

            // 4. Start capture + encode loop
            sAudioRecord.startRecording();
            sEncoder.start();

            Thread encodeThread = new Thread(() -> {
                Log.i(TAG, "Audio capture started, URL=" + getUrl());

                byte[] pcmBuf = new byte[4096];
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long totalPcm = 0, totalAac = 0, lastLogTime = System.currentTimeMillis();
                int droppedFrames = 0;

                while (sRunning.get()) {
                    // Read PCM
                    int read = sAudioRecord.read(pcmBuf, 0, pcmBuf.length);
                    if (read <= 0) continue;
                    totalPcm += read;

                    // Feed to encoder
                    int inIdx = sEncoder.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = sEncoder.getInputBuffer(inIdx);
                        inBuf.clear();
                        inBuf.put(pcmBuf, 0, read);
                        sEncoder.queueInputBuffer(inIdx, 0, read,
                                System.nanoTime() / 1000, 0);
                    }

                    // Get encoded output
                    int outIdx;
                    while ((outIdx = sEncoder.dequeueOutputBuffer(info, 0)) >= 0) {
                        ByteBuffer outBuf = sEncoder.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0) {
                            byte[] aacData = new byte[info.size];
                            outBuf.get(aacData);
                            totalAac += aacData.length;

                            // 每 5 秒输出诊断日志
                            long now = System.currentTimeMillis();
                            if (now - lastLogTime > 5000) {
                                Log.i(TAG, "Stats: pcm=" + (totalPcm/1024) + "KB aac=" + (totalAac/1024)
                                        + "KB clients=" + sClients.size() + " dropped=" + droppedFrames);
                                lastLogTime = now;
                                droppedFrames = 0;
                            }

                            // 手动加 ADTS header
                            byte[] adts = buildAdtsHeader(aacData.length);
                            byte[] frame = new byte[7 + aacData.length];
                            System.arraycopy(adts, 0, frame, 0, 7);
                            System.arraycopy(aacData, 0, frame, 7, aacData.length);

                            // 非阻塞：放入每个客户端的队列，队满则丢帧
                            for (Socket client : sClients) {
                                LinkedBlockingQueue<byte[]> queue = sClientQueues.get(client);
                                if (queue != null) {
                                    if (!queue.offer(frame)) {
                                        // 队列满了，丢掉最旧的帧
                                        queue.poll();
                                        queue.offer(frame);
                                        droppedFrames++;
                                    }
                                }
                            }
                        }
                        sEncoder.releaseOutputBuffer(outIdx, false);
                    }
                }

                // Cleanup
                try { sAudioRecord.stop(); } catch (Exception ignored) {}
                try { sEncoder.stop(); } catch (Exception ignored) {}
                Log.i(TAG, "Audio capture stopped");
            }, "audio-encode");
            encodeThread.setDaemon(true);
            encodeThread.start();

            Log.i(TAG, "AudioStreamService started on port " + HTTP_PORT + " url=" + getUrl());
            return getUrl();

        } catch (Exception e) {
            Log.e(TAG, "Failed to start", e);
            stop();
            return null;
        }
    }

    public static void stop() {
        sRunning.set(false);
        // 关闭所有客户端
        for (Socket c : sClients) {
            try { c.close(); } catch (Exception ignored) {}
        }
        sClients.clear();
        sClientQueues.clear();
        sClientWriters.clear();
        try { if (sAudioRecord != null) sAudioRecord.release(); } catch (Exception ignored) {}
        try { if (sEncoder != null) sEncoder.release(); } catch (Exception ignored) {}
        try { if (sServerSocket != null) sServerSocket.close(); } catch (Exception ignored) {}
        sAudioRecord = null;
        sEncoder = null;
        sServerSocket = null;
        sOnAllClientsDisconnected = null;
        cancelDisconnectGracePeriod();
        releaseWakeLock();
        Log.i(TAG, "AudioStreamService stopped");
    }

    /**
     * 尝试创建小米 MiuiAudioPlaybackRecorder（低延迟 captureMode=1）
     * 通过反射调用，避免编译时依赖小米私有 API
     * @return AudioRecord 实例，失败返回 null
     */
    private static AudioRecord createMiuiLowLatencyRecorder(AudioFormat format, int bufSize) {
        try {
            // 检测是否为小米设备
            String manufacturer = android.os.Build.MANUFACTURER;
            if (!"Xiaomi".equalsIgnoreCase(manufacturer) && !"Redmi".equalsIgnoreCase(manufacturer)) {
                return null;
            }

            // MiuiAudioPlaybackRecorder 在 miui.audio 包中
            Class<?> miuiRecClass = Class.forName("miui.audio.MiuiAudioPlaybackRecorder");

            // 创建实例: MiuiAudioPlaybackRecorder.createRecorder(Context, AudioFormat, int)
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object app = atClass.getMethod("currentApplication").invoke(null);
            if (app == null) return null;
            android.content.Context ctx = (android.content.Context) app;

            // 尝试 createRecorder(Context, AudioFormat, int) 工厂方法
            java.lang.reflect.Method createMethod = null;
            for (java.lang.reflect.Method m : miuiRecClass.getDeclaredMethods()) {
                if (m.getName().equals("createRecorder") && m.getParameterCount() == 3) {
                    createMethod = m;
                    break;
                }
            }

            if (createMethod == null) {
                // 尝试构造函数
                java.lang.reflect.Constructor<?> ctor = miuiRecClass.getConstructor(
                        android.content.Context.class, AudioFormat.class, int.class);
                Object recorder = ctor.newInstance(ctx, format, bufSize);
                // 设置 captureMode = 1 (低延迟)
                java.lang.reflect.Method setCaptureMode = miuiRecClass.getMethod("setCaptureMode", int.class);
                setCaptureMode.invoke(recorder, 1);
                Log.i(TAG, "MiuiAudioPlaybackRecorder created via constructor (captureMode=1)");
                return (AudioRecord) recorder;
            }

            Object recorder = createMethod.invoke(null, ctx, format, bufSize);
            // 设置 captureMode = 1 (低延迟)
            try {
                java.lang.reflect.Method setCaptureMode = miuiRecClass.getMethod("setCaptureMode", int.class);
                setCaptureMode.invoke(recorder, 1);
            } catch (NoSuchMethodException ignored) {
                // captureMode 可能在构造时已设置
            }
            Log.i(TAG, "MiuiAudioPlaybackRecorder created (captureMode=1, low latency)");
            return (AudioRecord) recorder;

        } catch (ClassNotFoundException e) {
            Log.d(TAG, "MiuiAudioPlaybackRecorder not available: " + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "MiuiAudioPlaybackRecorder init failed: " + t.getMessage());
        }
        return null;
    }

    public static String getUrl() {
        try {
            NetworkInterface iface = NetworkInterface.getByName("wlan0");
            if (iface != null) {
                for (java.net.InetAddress addr : Collections.list(iface.getInetAddresses())) {
                    if (addr instanceof Inet4Address) {
                        return "http://" + addr.getHostAddress() + ":" + HTTP_PORT + "/stream.aac";
                    }
                }
            }
        } catch (Exception ignored) {}
        return "http://0.0.0.0:" + HTTP_PORT + "/stream.aac";
    }

    public static boolean isRunning() {
        return sRunning.get();
    }

    /** 是否有 HTTP 客户端已连接（ESP32 正在拉流） */
    public static boolean hasClients() {
        return !sClients.isEmpty();
    }

    public static void setOnAllClientsDisconnected(Runnable callback) {
        sOnAllClientsDisconnected = callback;
    }

    private static void startDisconnectGracePeriod() {
        cancelDisconnectGracePeriod();
        Thread t = new Thread(() -> {
            try {
                Log.i(TAG, "Reconnect grace period: waiting " + (RECONNECT_GRACE_MS/1000) + "s...");
                Thread.sleep(RECONNECT_GRACE_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (sClients.isEmpty() && sOnAllClientsDisconnected != null) {
                Log.i(TAG, "Grace period expired, no reconnection. Notifying...");
                sOnAllClientsDisconnected.run();
            } else {
                Log.i(TAG, "Grace period expired but clients=" + sClients.size() + ", reconnected!");
            }
            sPendingDisconnectThread = null;
        }, "disconnect-grace");
        t.setDaemon(true);
        sPendingDisconnectThread = t;
        t.start();
    }

    private static void cancelDisconnectGracePeriod() {
        Thread t = sPendingDisconnectThread;
        if (t != null && t.isAlive()) {
            t.interrupt();
        }
        sPendingDisconnectThread = null;
    }
}
