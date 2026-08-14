package dev.hyperall.hook.nsp;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import dev.hyperall.FileLog;

public class NspSession {

    private static final String TAG = "HyperAll.NspSession";
    private static volatile NspSession sInstance;

    private static void debugLog(String msg) {
        Log.d("HyperAll", msg);
        try {
            java.io.FileWriter fw = new java.io.FileWriter("/data/local/tmp/cast_debug.log", true);
            fw.write(android.text.format.DateFormat.format("HH:mm:ss", new java.util.Date()) + " [NSP] " + msg + "\n");
            fw.flush(); fw.close();
        } catch (Exception ignored) {}
    }

    private volatile boolean mStreaming = false;
    private final String mDongleIp;
    private final int mDonglePort;

    private NspProtocol mProtocol;
    private MediaProjection mProjection;
    private VirtualDisplay mVirtualDisplay;
    private ImageReader mImageReader;
    private HandlerThread mImageThread;
    private android.content.Context mAppContext;

    /** 直接查询 PowerManager 判断屏幕状态，比广播可靠 */
    private boolean isScreenInteractive() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    mAppContext.getSystemService(android.content.Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Exception e) {
            return true; // 出错时保守认为屏幕亮着
        }
    }
    private final int mScreenWidth;
    private final int mScreenHeight;
    private final int mDensityDpi;

    private static final int TARGET_FPS = 20;
    private static final long FRAME_INTERVAL_MS = 1000 / TARGET_FPS;

    // 发送分辨率 — 保持手机屏幕比例
    private int mSendWidth;
    private int mSendHeight;
    // 复用 ByteArrayOutputStream 避免每帧分配
    private Bitmap mScaledBitmap;
    private ByteArrayOutputStream mJpegBuffer;

    private final AtomicReference<Image> mLatestImage = new AtomicReference<>();

    private final Semaphore mFrameReady = new Semaphore(0, true);

    private static final String CAST_FLAG_FILE = "/data/local/tmp/hyperall_casting";

    public static void start(MediaProjection projection, String dongleIp, int port) {
        if (sInstance != null) { stop(); }
        sInstance = new NspSession(projection, dongleIp, port);
        sInstance.startInternal();
    }

    public static void stop() {
        NspSession s = sInstance;
        sInstance = null;
        if (s != null) s.stopInternal();
    }

    public static boolean isActive() {
        return sInstance != null && sInstance.mStreaming;
    }



    /**
     * 发送遥控器按键事件到同屏器
     *
     * 按键映射 (Android KeyEvent codes):
     *   26 = POWER, 25 = VOLUME_DOWN, 24 = VOLUME_UP
     *    3 = HOME,   4 = BACK,         82 = MENU
     */
    public static void sendRemoteKey(int keyCode) {
        NspSession s = sInstance;
        if (s == null || !s.mStreaming) {
            debugLog("sendRemoteKey: no active session, keyCode=" + keyCode);
            return;
        }
        debugLog("sendRemoteKey: keyCode=" + keyCode);
        // TODO: 通过 NSP 协议发送按键到同屏器
        // NspProtocol.sendKeyEvent(s.mProtocol, keyCode);
    }

    /** 写标记文件，供 system_server hook 跨进程读取 */
    private static void setCastFlag(boolean active) {
        try {
            if (active) {
                java.io.FileWriter fw = new java.io.FileWriter(CAST_FLAG_FILE);
                fw.write("1");
                fw.close();
            } else {
                new java.io.File(CAST_FLAG_FILE).delete();
            }
        } catch (Exception ignored) {}
    }

    /** 供 system_server hook 调用，检查是否正在投屏 */
    public static boolean isCastingActive() {
        return new java.io.File(CAST_FLAG_FILE).exists();
    }

    private NspSession(MediaProjection projection, String dongleIp, int port) {
        mProjection = projection;
        mDongleIp = dongleIp;
        mDonglePort = port > 0 ? port : 4053;
        DisplayMetrics dm = Resources.getSystem().getDisplayMetrics();
        mDensityDpi = dm.densityDpi;
        mScreenWidth = dm.widthPixels;
        mScreenHeight = dm.heightPixels;

        // 保持手机屏幕比例，长边 1080（同屏器协商参数匹配）
        int maxDim = Math.max(mScreenWidth, mScreenHeight);
        int minDim = Math.min(mScreenWidth, mScreenHeight);
        float scale = 1080f / maxDim;
        if (mScreenWidth > mScreenHeight) {
            mSendWidth = 1080;
            mSendHeight = Math.round(minDim * scale);
        } else {
            mSendWidth = Math.round(minDim * scale);
            mSendHeight = 1080;
        }
        // 确保宽高是偶数（JPEG 编码要求）
        mSendWidth = mSendWidth & ~1;
        mSendHeight = mSendHeight & ~1;

        // 预分配复用对象
        mScaledBitmap = Bitmap.createBitmap(mSendWidth, mSendHeight, Bitmap.Config.ARGB_8888);
        mJpegBuffer = new ByteArrayOutputStream(65536);
    }

    private void startInternal() {
        debugLog("startInternal: " + mScreenWidth + "x" + mScreenHeight);

        try {
            mProtocol = new NspProtocol();
            mProtocol.connect(mDongleIp, mDonglePort);
            debugLog("TCP connected");

            mProtocol.setCallback(new NspProtocol.Callback() {
                @Override
                public void onMessage(int msgType, ByteBuffer data) {
                    handleNspMessage(msgType, data);
                }
                @Override
                public void onError(String msg) {
                    debugLog("NSP error: " + msg);
                    // 不直接 stop，让 sender 线程检测到 send 失败后重连
                    // 只在非投屏状态下才 stop
                    if (!mStreaming) stop();
                }
            });

            mProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    // 直接查询 PowerManager，不依赖可能收不到的广播
                    boolean interactive = isScreenInteractive();
                    debugLog("Projection onStop, interactive=" + interactive);
                    if (interactive) {
                        // 屏幕亮着 → 用户主动停止
                        stop();
                    } else {
                        // 屏幕关闭 → 系统行为，保持会话存活继续投帧
                        debugLog("Screen off projection stop, keeping session alive");
                    }
                }
            }, new Handler(Looper.getMainLooper()));

            // 获取 app context（供 isScreenInteractive 使用）
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            mAppContext = ((android.app.Application) atClass.getMethod("currentApplication").invoke(null));

            // V5 方案: VD(null) → ImageReader+listener → resize(dpi=1) → setSurface
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    mVirtualDisplay = mProjection.createVirtualDisplay(
                            "capture", mScreenWidth, mScreenHeight, mDensityDpi,
                            0x10, null, null, null);

                    mImageReader = ImageReader.newInstance(
                            mScreenWidth, mScreenHeight, android.graphics.PixelFormat.RGBA_8888, 4);

                    // listener 在 setSurface 之前注册
                    mImageThread = new HandlerThread("img-cb");
                    mImageThread.start();
                    mImageReader.setOnImageAvailableListener(reader -> {
                        Image img = reader.acquireLatestImage();
                        if (img == null) return;
                        Image old = mLatestImage.getAndSet(img);
                        if (old != null) try { old.close(); } catch (Exception ignored) {}
                        mFrameReady.release();
                    }, new Handler(mImageThread.getLooper()));

                    mVirtualDisplay.resize(mScreenWidth, mScreenHeight, 1);
                    mVirtualDisplay.setSurface(mImageReader.getSurface());
                    debugLog("VD ready, state=" + mVirtualDisplay.getDisplay().getState());

                } catch (Throwable t) {
                    debugLog("VD FAILED: " + t);
                } finally {
                    latch.countDown();
                }
            });
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS);

            if (mVirtualDisplay == null || mImageReader == null) {
                debugLog("VD or IR null");
                return;
            }

            mStreaming = true;
            setCastFlag(true);
            startFrameSender();

            mProtocol.startReceive();
            mProtocol.sendOnline();
            debugLog("ONLI sent");

        } catch (Throwable t) {
            debugLog("Start failed: " + t);
        }
    }

    private void stopInternal() {
        mStreaming = false;
        setCastFlag(false);
        if (mImageReader != null) {
            mImageReader.setOnImageAvailableListener(null, null);
            mImageReader.close();
            mImageReader = null;
        }
        if (mImageThread != null) { mImageThread.quitSafely(); mImageThread = null; }
        if (mVirtualDisplay != null) { mVirtualDisplay.release(); mVirtualDisplay = null; }
        if (mProtocol != null) { mProtocol.disconnect(); mProtocol = null; }
        if (mScaledBitmap != null) { mScaledBitmap.recycle(); mScaledBitmap = null; }
        Image img = mLatestImage.getAndSet(null);
        if (img != null) try { img.close(); } catch (Exception ignored) {}
        FileLog.i(TAG, "Session stopped");
    }

    private boolean mGotFirstVsta = false;
    private volatile boolean mCanSend = false;

    private void handleNspMessage(int msgType, ByteBuffer data) {
        debugLog("MSG: 0x" + Integer.toHexString(msgType) + " dataLen=" + (data != null ? data.remaining() : 0));
        try {
            if (msgType == 0x00) {
                mProtocol.setOnline(true);
                mProtocol.sendOnlineAck();
                debugLog("ONLI ACK");
            } else if (msgType == 0x02) {
                if (!mGotFirstVsta) {
                    mGotFirstVsta = true;
                    mProtocol.sendVideoReady(mScreenWidth, mScreenHeight, TARGET_FPS, NspProtocol.FMT_MJPEG);
                    debugLog("VOK sent");
                    Thread.sleep(100);
                    mProtocol.sendVideoInit(mScreenWidth, mScreenHeight, TARGET_FPS, NspProtocol.FMT_MJPEG);
                    debugLog("VideoInit sent");
                    mCanSend = true;
                    debugLog("Live sending ENABLED");
                }
            } else {
                // 记录所有未知消息（包括同屏器按键事件）
                debugLog("UNKNOWN MSG: 0x" + Integer.toHexString(msgType)
                        + " dataLen=" + (data != null ? data.remaining() : 0));
                if (data != null && data.remaining() > 0) {
                    byte[] raw = new byte[Math.min(data.remaining(), 64)];
                    data.get(raw);
                    StringBuilder hex = new StringBuilder();
                    for (byte b : raw) hex.append(String.format("%02X", b & 0xFF));
                    debugLog("UNKNOWN MSG hex: " + hex);
                }
            }
        } catch (Throwable t) {
            debugLog("handleMsg err: " + t);
        }
    }

    // ========== 测试图片 ==========

    private void sendTestImage() {
        new Thread(() -> {
            try {
                debugLog("Creating test image...");
                Bitmap bmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(android.graphics.Color.RED);
                android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
                android.graphics.Paint paint = new android.graphics.Paint();
                paint.setColor(android.graphics.Color.WHITE);
                paint.setTextSize(30);
                paint.setAntiAlias(true);
                canvas.drawText("HyperAll", 40, 160, paint);
                canvas.drawText("Test OK!", 50, 200, paint);

                ByteArrayOutputStream os = new ByteArrayOutputStream(16384);
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, os);
                bmp.recycle();
                byte[] jpeg = os.toByteArray();
                os.close();
                debugLog("Test JPEG: " + jpeg.length + " bytes, sending 10 frames...");

                for (int i = 0; i < 10; i++) {
                    if (!mStreaming) break;
                    mProtocol.sendVideoFrame(jpeg, 240, 320, NspProtocol.FMT_MJPEG);
                    debugLog("Test frame #" + (i+1));
                    Thread.sleep(1000);
                }
                debugLog("Test done");
            } catch (Exception e) {
                debugLog("Test err: " + e.getMessage());
            }
        }, "test-img").start();
    }

    private void startFrameSender() {
        Thread sender = new Thread(() -> {
            int sent = 0, dropped = 0, reconnects = 0;
            long lastPingTime = 0;
            debugLog("Sender started");
            while (mStreaming) {
                try {
                    // 每 3 秒发一次心跳（不管屏幕状态都要发，否则同屏器超时断联）
                    long now = System.currentTimeMillis();
                    if (now - lastPingTime > 3000 && mProtocol != null) {
                        try {
                            mProtocol.sendPing();
                            lastPingTime = now;
                        } catch (Exception e) {
                            debugLog("Ping failed, will reconnect: " + e.getMessage());
                            if (!tryReconnect(reconnects)) break;
                            reconnects++;
                            continue;
                        }
                    }

                    if (!mFrameReady.tryAcquire(500, TimeUnit.MILLISECONDS)) {
                        continue;
                    }
                    Image image = mLatestImage.getAndSet(null);
                    if (image == null) continue;

                    if (!mCanSend) {
                        image.close();
                        dropped++;
                        continue;
                    }

                    try {
                        sendFrame(image);
                        sent++;
                        if (sent <= 5 || sent % 100 == 0) debugLog("Frame #" + sent);
                    } catch (Exception e) {
                        debugLog("send err: " + e.getMessage());
                        // 断线重连
                        if (mStreaming && mProtocol != null) {
                            image.close();
                            if (!tryReconnect(reconnects)) break;
                            reconnects++;
                            continue;
                        }
                    } finally {
                        image.close();
                    }

                    Thread.sleep(FRAME_INTERVAL_MS);
                } catch (InterruptedException e) { break; }
            }
            debugLog("Exit: sent=" + sent + " dropped=" + dropped + " reconnects=" + reconnects);
        }, "nsp-sender");
        sender.setDaemon(true);
        sender.start();
    }

    /** 尝试重连，最多等 15 秒 */
    private boolean tryReconnect(int attempt) {
        if (attempt >= 5) {
            debugLog("Max reconnect attempts reached, stopping");
            stop();
            return false;
        }
        int delay = Math.min(1000 * (1 << attempt), 8000); // 1s, 2s, 4s, 8s, 8s
        debugLog("Reconnect #" + (attempt + 1) + " in " + delay + "ms");
        try { Thread.sleep(delay); } catch (InterruptedException e) { return false; }
        if (!mStreaming) return false;

        mCanSend = false;
        mGotFirstVsta = false;
        boolean ok = mProtocol.reconnect();
        if (ok) {
            debugLog("Reconnected OK, waiting for handshake...");
            // 等待同屏器回复 VSTA → 触发 handleNspMessage → mCanSend = true
            // 最多等 10 秒
            for (int i = 0; i < 100 && mStreaming; i++) {
                try { Thread.sleep(100); } catch (InterruptedException e) { break; }
                if (mCanSend) {
                    debugLog("Handshake complete after reconnect");
                    return true;
                }
            }
            debugLog("Handshake timeout after reconnect");
        }
        return ok;
    }

    private void sendFrame(Image image) throws Exception {
        if (mProtocol == null || !mStreaming) return;

        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();

        Bitmap bmp = Bitmap.createBitmap(image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
        buffer.rewind();
        bmp.copyPixelsFromBuffer(buffer);

        // 缩放到目标分辨率
        Canvas canvas = new Canvas(mScaledBitmap);
        canvas.drawBitmap(bmp, null, new Rect(0, 0, mSendWidth, mSendHeight), null);
        bmp.recycle();

        // JPEG 70% — 在 240x320 同屏器上肉眼无区别，帧大小减半
        mJpegBuffer.reset();
        mScaledBitmap.compress(Bitmap.CompressFormat.JPEG, 70, mJpegBuffer);

        byte[] jpeg = mJpegBuffer.toByteArray();

        if (jpeg.length > 0) {
            mProtocol.sendVideoFrame(jpeg, mSendWidth, mSendHeight, NspProtocol.FMT_MJPEG);
        }
    }
}
