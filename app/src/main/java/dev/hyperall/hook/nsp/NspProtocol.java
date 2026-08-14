package dev.hyperall.hook.nsp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import dev.hyperall.FileLog;

/**
 * NSP 协议纯 Java 实现 (基于 TCP 抓包逆向)
 *
 * 真实协议格式 (从 PCAPdroid tcpdump 抓包确认):
 *   - TCP 端口 4053, 默认 IP 192.168.1.1
 *   - 消息头 16 字节: [totalLen(4LE)][dir(4LE)][msgType(4LE)][connId(4LE)]
 *   - 消息类型为数字: ONLI=0, VSTA=2, VOK=3
 *   - 方向: 手机=0x02, 同屏器=0x01
 *   - ONLI payload 从偏移 24 开始, TLV 格式: [type(1)][len(1)][value(N)]
 *   - TLV: 0x01=密码, 0x02=版本, 0x04=宽度, 0x05=高度
 */
public class NspProtocol {

    private static final String TAG = "HyperAll.NspProtocol";

    private static void debugLog(String msg) {
        try {
            java.io.FileWriter fw = new java.io.FileWriter("/sdcard/Download/cast_debug.log", true);
            fw.write(android.text.format.DateFormat.format("HH:mm:ss", new java.util.Date()) + " [Proto] " + msg + "\n");
            fw.flush(); fw.close();
        } catch (Exception ignored) {}
    }

    // NSP 消息类型 — 数字编码 (从抓包确认)
    public static final int MSG_ONLI = 0x00;  // 在线握手
    public static final int MSG_VSTA = 0x02;  // 视频开始请求 (同屏器→手机)
    public static final int MSG_VOK  = 0x03;  // 视频就绪确认 (手机→同屏器)
    public static final int MSG_VDAT = 0x02;  // 视频数据 (与 VSTA 相同类型, 区分靠子类型)

    // 方向标识
    public static final int DIR_PHONE  = 0x02;  // 手机发出
    public static final int DIR_DONGLE = 0x01;  // 同屏器发出

    // ONLI 子头标志 (偏移 16-19)
    public static final int ONLI_FLAG_PHONE  = 0x80000001;  // 手机 ONLI
    public static final int ONLI_FLAG_ACK    = 0x80000000;  // ONLI ACK

    // 视频格式
    public static final int FMT_H264  = 1;
    public static final int FMT_H265  = 2;
    public static final int FMT_MJPEG = 4;
    public static final int FMT_RAW   = 8;

    // 默认连接参数
    public static final int DEFAULT_PORT = 4053;

    // TCP 连接
    private Socket mSocket;
    private InputStream mIn;
    private OutputStream mOut;
    private InetSocketAddress mTargetAddr;
    private boolean mConnected = false;
    private boolean mOnline = false;

    // 连接 ID (从抓包看到手机和同屏器各分配一个 connId)
    private int mLocalConnId = 0;
    private int mRemoteConnId = 0;
    private boolean mGotRemoteConnId = false;
    private int mSeq = 0;
    private int mFrameLogCount = 0;

    // 复用发送缓冲区（避免每帧 allocate）
    private byte[] mSendBuffer = new byte[48 + 1024 * 128]; // header 48 + 最大 JPEG 128KB

    /**
     * 接收回调
     */
    public interface Callback {
        void onMessage(int msgType, ByteBuffer data);
        void onError(String msg);
    }

    private Callback mCallback;
    private Thread mReceiveThread;

    public NspProtocol() {
    }

    /**
     * 连接到同屏器 (TCP)
     */
    public void connect(String ip, int port) {
        mTargetAddr = new InetSocketAddress(ip, port > 0 ? port : DEFAULT_PORT);
        debugLog("connect TCP to " + ip + ":" + (port > 0 ? port : DEFAULT_PORT));

        try {
            // 找到 WiFi 网络并获取本地地址
            Network wifiNetwork = findWifiNetwork();
            if (wifiNetwork != null) {
                // 绑定进程到 WiFi 网络
                Context ctx = (Context) Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null);
                if (ctx != null) {
                    ConnectivityManager cm = (ConnectivityManager)
                            ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null) {
                        cm.bindProcessToNetwork(wifiNetwork);
                        Log.i(TAG, "bindProcessToNetwork wifi OK");
                    }
                }
            }

            mSocket = new Socket();
            mSocket.setTcpNoDelay(true);
            mSocket.setSoTimeout(15000); // 15s 超时，容忍网络抖动

            // 如果找到 WiFi 网络，用它的 SocketFactory 创建 socket（强制走 WiFi）
            if (wifiNetwork != null) {
                try {
                    mSocket = wifiNetwork.getSocketFactory().createSocket();
                    mSocket.setTcpNoDelay(true);
                    mSocket.setSoTimeout(15000);
                    Log.i(TAG, "Socket created via WiFi NetworkSocketFactory");
                } catch (Throwable t) {
                    Log.w(TAG, "WiFi SocketFactory failed, using default: " + t.getMessage());
                    mSocket = new Socket();
                    mSocket.setTcpNoDelay(true);
                    mSocket.setSoTimeout(15000);
                }
            }

            mSocket.connect(mTargetAddr, 5000);
            mSocket.setKeepAlive(true);
            mSocket.setSoTimeout(15000); // 15s 超时，容忍网络抖动

            mIn = mSocket.getInputStream();
            mOut = mSocket.getOutputStream();
            mConnected = true;

            mLocalConnId = 0x5600 | (int)(Math.random() * 0xFF);
            debugLog("TCP connected, localConnId=0x" + Integer.toHexString(mLocalConnId));
            FileLog.i(TAG, "TCP connected to " + mTargetAddr);
        } catch (IOException e) {
            debugLog("TCP connect failed: " + e.getMessage());
            FileLog.e(TAG, "TCP connect failed", e);
            mConnected = false;
        } catch (Throwable t) {
            debugLog("TCP connect error: " + t.getMessage());
            FileLog.e(TAG, "TCP connect error", t);
            mConnected = false;
        }
    }

    private Network findWifiNetwork() {
        try {
            Context ctx = (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (ctx == null) return null;

            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;

            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    // 验证是同屏器 WiFi（IP 在 192.168.1.x 网段）
                    android.net.LinkProperties lp = cm.getLinkProperties(network);
                    if (lp != null) {
                        for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                            String addr = la.getAddress().getHostAddress();
                            if (addr.startsWith("192.168.1.")) {
                                Log.i(TAG, "Found dongle WiFi network: " + addr);
                                return network;
                            }
                        }
                    }
                    // 如果没有 192.168.1.x 网段，也返回第一个 WiFi 网络
                    Log.i(TAG, "Found WiFi network (non-dongle)");
                    return network;
                }
            }
            Log.w(TAG, "No WiFi network found");
        } catch (Throwable t) {
            Log.w(TAG, "findWifiNetwork failed: " + t.getMessage());
        }
        return null;
    }

    public void setCallback(Callback cb) {
        this.mCallback = cb;
    }

    public void startReceive() {
        if (mReceiveThread != null) return;
        mReceiveThread = new Thread(this::receiveLoop, "nsp-recv");
        mReceiveThread.setDaemon(true);
        mReceiveThread.start();
    }

    /**
     * 发送 ONLI 在线握手 (基于抓包格式)
     *
     * 抓包格式:
     * [16字节头] [8字节子头] [TLV payload]
     *
     * 头: totalLen(4LE) dir=0x02(4LE) msgType=0x00(4LE) localConnId(4LE)
     * 子头: flags=0x80000001(4LE) 0x00001b00(4LE)
     * TLV: type=0x01 密码, type=0x02 版本, type=0x04 宽度, type=0x05 高度
     */
    public void sendOnline() {
        // 构建 TLV payload
        byte[] password = "12345678aa\0".getBytes();  // 同屏器默认密码
        byte[] version = "1.0\0".getBytes();

        int payloadLen = 2 + password.length + 2 + version.length + 4 + 4;
        int totalLen = 24 + payloadLen;  // 16 header + 8 sub-header + payload

        ByteBuffer buf = ByteBuffer.allocate(totalLen);
        buf.order(ByteOrder.LITTLE_ENDIAN);

        // === 16 字节消息头 ===
        buf.putInt(totalLen);                    // [0-3] totalLen
        buf.putInt(DIR_PHONE);                   // [4-7] 方向=手机(0x02)
        buf.putInt(MSG_ONLI);                    // [8-11] 消息类型=ONLI(0x00)
        buf.putInt(mLocalConnId);                // [12-15] 本地 connId

        // === 8 字节子头 ===
        buf.putInt(ONLI_FLAG_PHONE);             // [16-19] 标志=0x80000001
        buf.putInt(0x001B00);                    // [20-23] 固定值 (从抓包)

        // === TLV payload ===
        // Type 0x01: 密码
        buf.put((byte) 0x01);
        buf.put((byte) password.length);
        buf.put(password);

        // Type 0x02: 版本
        buf.put((byte) 0x02);
        buf.put((byte) version.length);
        buf.put(version);

        // Type 0x04: 屏幕宽度 (little-endian 16-bit)
        buf.put((byte) 0x04);
        buf.put((byte) 0x02);
        buf.putShort((short) 1440);

        // Type 0x05: 屏幕高度
        buf.put((byte) 0x05);
        buf.put((byte) 0x02);
        buf.putShort((short) 3200);

        try {
            mOut.write(buf.array(), 0, totalLen);
            mOut.flush();
            debugLog("ONLI sent: len=" + totalLen + " connId=0x" + Integer.toHexString(mLocalConnId));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < totalLen; i++)
                hex.append(String.format("%02X", buf.array()[i]));
            debugLog("ONLI hex: " + hex);
        } catch (IOException e) {
            debugLog("ONLI send failed: " + e.getMessage());
        }
    }

    /**
     * 发送 ONLI ACK (收到同屏器 ONLI 后回复)
     *
     * 抓包格式:
     * [16字节头] [8字节子头] [TLV payload (与首次 ONLI 相同)]
     *
     * 头: dir=0x02, type=0x00, connId=对端connId
     * 子头: [0x01000080][0x00001b00] (从抓包看到 flags 变为 0x80000001)
     * 子头 bytes 5-7: 从 0x00 变为 0x02 0x01 (ACK 标志?)
     */
    public void sendOnlineAck() {
        byte[] password = "12345678aa\0".getBytes();
        byte[] version = "1.0\0".getBytes();

        int payloadLen = 2 + password.length + 2 + version.length + 4 + 4;
        int totalLen = 24 + payloadLen;

        ByteBuffer buf = ByteBuffer.allocate(totalLen);
        buf.order(ByteOrder.LITTLE_ENDIAN);

        // === 16 字节消息头 ===
        buf.putInt(totalLen);                    // [0-3] totalLen
        buf.putInt(0x00010202);                  // [4-7] ACK 标志 (从抓包)
        buf.putInt(MSG_ONLI);                    // [8-11] msgType=0
        buf.putInt(mRemoteConnId);               // [12-15] 对端 connId

        // === 8 字节子头 ===
        buf.putInt(ONLI_FLAG_PHONE);             // [16-19]
        buf.putInt(0x001B00);                    // [20-23]

        // === TLV payload (与首次相同) ===
        buf.put((byte) 0x01);
        buf.put((byte) password.length);
        buf.put(password);
        buf.put((byte) 0x02);
        buf.put((byte) version.length);
        buf.put(version);
        buf.put((byte) 0x04);
        buf.put((byte) 0x02);
        buf.putShort((short) 1440);
        buf.put((byte) 0x05);
        buf.put((byte) 0x02);
        buf.putShort((short) 3200);

        try {
            mOut.write(buf.array(), 0, totalLen);
            mOut.flush();
            debugLog("ONLI ACK sent: len=" + totalLen);
        } catch (IOException e) {
            debugLog("ONLI ACK send failed: " + e.getMessage());
        }
    }

    /**
     * 发送 VOK (视频就绪确认, 基于抓包)
     *
     * 抓包格式 (22 字节):
     * [totalLen=22][dir=0x02][type=0x03][connId=对端connId] [02 00 00 00 02 00]
     */
    public void sendVideoReady(int width, int height, int fps, int format) {
        ByteBuffer buf = ByteBuffer.allocate(22);
        buf.order(ByteOrder.LITTLE_ENDIAN);

        buf.putInt(22);                          // totalLen
        buf.putInt(DIR_PHONE);                   // dir=0x02
        buf.putInt(0x03);                        // msgType=3 (VOK)
        buf.putInt(mRemoteConnId);               // 对端 connId
        buf.put((byte) 0x02); buf.put((byte) 0x00); buf.put((byte) 0x00); buf.put((byte) 0x00);
        buf.put((byte) 0x02); buf.put((byte) 0x00);

        try {
            mOut.write(buf.array(), 0, 22);
            mOut.flush();
            debugLog("VOK sent: " + width + "x" + height + " fps=" + fps);
        } catch (IOException e) {
            debugLog("VOK send failed: " + e.getMessage());
        }
    }

    /**
     * 发送视频帧 (VDAT, 从 pcap 确认的真实格式)
     *
     * 真实格式 (24字节NSP头 + 24字节VDAT头 + JPEG数据):
     *
     * NSP头 (24字节):
     *   [0-3]  totalLen (uint32LE)
     *   [4-7]  type=2 (uint32LE)
     *   [8-11] sub-type=2 (uint32LE)  ← 之前缺少!
     *   [12-13] srcPort (uint16LE)
     *   [14-15] dstPort (uint16LE)
     *   [16-19] seq (uint32LE)
     *   [20-23] flags (uint32LE)
     *
     * VDAT头 (24字节):
     *   [24-31] timestamp (uint64LE, ms)
     *   [32-33] negotiated=240 (uint16LE)  ← 回显协商值
     *   [34-35] negotiated=320 (uint16LE)
     *   [36-37] reserved=0 (uint16LE)
     *   [38-39] format=4 (uint16LE)  ← 之前是4字节!
     *   [40-43] reserved=0 (uint32LE)
     *   [44-47] jpegLen (uint32LE)  ← 之前完全缺少!
     *   [48+]   JPEG数据
     */
    public synchronized void sendVideoFrame(byte[] jpegData, int width, int height, int format) throws IOException {
        if (!mConnected || mOut == null || jpegData == null) return;

        int totalLen = 24 + 24 + jpegData.length;  // NSP头 + VDAT头 + JPEG

        ByteBuffer buf = ByteBuffer.allocate(totalLen);
        buf.order(ByteOrder.LITTLE_ENDIAN);

        // === 24 字节 NSP 头 (从 pcap 确认) ===
        buf.putInt(totalLen);                        // [0-3]  totalLen
        buf.putInt(DIR_PHONE);                       // [4-7]  type=2 (手机发出)
        buf.putInt(0x02);                            // [8-11] sub-type=2 (视频通道)
        buf.putInt(mRemoteConnId);                   // [12-15] connId (4字节, 不是2x2!)
        buf.putInt(0x00000102);                      // [16-19] seq/ctrl (从 pcap)
        buf.putInt(0);                               // [20-23] flags

        // === 24 字节 VDAT 头 (从 pcap 确认) ===
        buf.putLong(System.currentTimeMillis());     // [24-31] timestamp ms
        buf.putShort((short) 240);                   // [32-33] 协商参数回显
        buf.putShort((short) 320);                   // [34-35] 协商参数回显
        buf.putShort((short) 0);                     // [36-37] reserved
        buf.putShort((short) 4);                     // [38-39] format=4 (MJPEG)
        buf.putInt(0);                               // [40-43] reserved
        buf.putInt(jpegData.length);                 // [44-47] JPEG payload length ← 关键!

        // JPEG 数据
        buf.put(jpegData);

        try {
            // 首帧打印 hex 便于诊断
            if (mFrameLogCount < 2) {
                mFrameLogCount++;
                StringBuilder hex = new StringBuilder();
                byte[] arr = buf.array();
                for (int i = 0; i < Math.min(48, arr.length); i++)
                    hex.append(String.format("%02X", arr[i]));
                debugLog("VDAT hex (first 48): " + hex);
                debugLog("VDAT totalLen=" + totalLen + " jpegLen=" + jpegData.length);
            }
            mOut.write(buf.array(), 0, totalLen);
            mOut.flush();
        } catch (IOException e) {
            FileLog.w(TAG, "sendVideoFrame error", e);
            throw e; // 抛出让调用方感知断线
        }
    }

    /**
     * 发送心跳（synchronized 保护 mOut 不被视频帧写入交错）
     */
    public synchronized void sendPing() throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(16);
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(16);
        buf.putInt(DIR_PHONE);
        buf.putInt(MSG_ONLI);
        buf.putInt(mRemoteConnId);
        if (mOut != null) {
            mOut.write(buf.array(), 0, 16);
            mOut.flush();
        }
    }

    /**
     * 零拷贝帧发送：复用 mSendBuffer，header + data 合并为单次 write
     */
    public synchronized void sendVideoFrameDirect(byte[] frameData, int offset, int length,
                                                   int width, int height, int format) throws IOException {
        if (!mConnected || mOut == null || frameData == null) return;
        if (48 + length > mSendBuffer.length) {
            // 帧数据超出缓冲区，扩容
            mSendBuffer = new byte[48 + length];
        }

        byte[] buf = mSendBuffer;
        int totalLen = 48 + length;

        // NSP 头 (24字节)
        writeLE(buf, 0, totalLen);
        writeLE(buf, 4, DIR_PHONE);
        writeLE(buf, 8, 0x02);
        writeLE(buf, 12, mRemoteConnId);
        writeLE(buf, 16, 0x00000102);
        writeLE(buf, 20, 0);

        // VDAT 头 (24字节)
        long ts = System.currentTimeMillis();
        buf[24] = (byte)(ts); buf[25] = (byte)(ts>>8);
        buf[26] = (byte)(ts>>16); buf[27] = (byte)(ts>>24);
        buf[28] = (byte)(ts>>32); buf[29] = (byte)(ts>>40);
        buf[30] = (byte)(ts>>48); buf[31] = (byte)(ts>>56);
        writeLE16(buf, 32, 240);
        writeLE16(buf, 34, 320);
        writeLE16(buf, 36, 0);
        writeLE16(buf, 38, format);
        writeLE(buf, 40, 0);
        writeLE(buf, 44, length);

        // JPEG 数据拷贝到发送缓冲区
        System.arraycopy(frameData, offset, buf, 48, length);

        try {
            // 单次 write，避免两次 TCP 发送的开销
            mOut.write(buf, 0, totalLen);
            mOut.flush();
        } catch (IOException e) {
            FileLog.w(TAG, "sendVideoFrameDirect error", e);
            throw e;
        }
    }

    /**
     * 单独发送 VideoInit (40字节, 与 VOK 分开)
     */
    public void sendVideoInit(int width, int height, int fps, int format) {
        if (!mConnected || mOut == null) return;

        ByteBuffer buf = ByteBuffer.allocate(44);
        buf.order(ByteOrder.LITTLE_ENDIAN);

        buf.putInt(44);
        buf.putInt(0x00000202);
        buf.putInt(0x02);
        buf.putInt(mRemoteConnId);
        buf.putInt(0x00000100);
        buf.putInt(0x00000000);
        buf.putShort((short) width);
        buf.putShort((short) height);
        buf.putShort((short) fps);
        buf.putShort((short) 0);
        buf.putShort((short) 82);
        buf.putShort((short) width);
        buf.putShort((short) height);
        buf.putShort((short) format);
        buf.putShort((short) 1);
        buf.putShort((short) 0);

        try {
            mOut.write(buf.array(), 0, 44);
            mOut.flush();
            debugLog("VideoInit sent: " + width + "x" + height + " fps=" + fps);
        } catch (IOException e) {
            debugLog("VideoInit failed: " + e.getMessage());
        }
    }

    /**
     * 发送 VOK + VideoInit (合并发送)
     *
     * VOK: 22字节
     * VideoInit: 40字节 (VSTA-like, 从抓包)
     */
    public void sendVideoReadyAndInit(int width, int height, int fps, int format) {
        if (!mConnected || mOut == null) {
            debugLog("VOK+VideoInit skipped: connected=" + mConnected + " mOut=" + (mOut != null));
            return;
        }

        // 用 ByteBuffer (与之前黑屏版本一致), 缓冲区66字节
        ByteBuffer buf = ByteBuffer.allocate(66);
        buf.order(ByteOrder.LITTLE_ENDIAN);

        // VOK (22 bytes)
        buf.putInt(22);
        buf.putInt(DIR_PHONE);
        buf.putInt(0x03);
        buf.putInt(mRemoteConnId);
        buf.put((byte) 0x02); buf.put((byte) 0x00); buf.put((byte) 0x00); buf.put((byte) 0x00);
        buf.put((byte) 0x02); buf.put((byte) 0x00);

        // VideoInit (40 bytes, 与之前黑屏版本一致)
        buf.putInt(40);
        buf.putInt(0x00000202);
        buf.putInt(0x02);
        buf.putInt(mRemoteConnId);
        buf.putInt(0x00000100);
        buf.putInt(0x00000000);
        buf.putShort((short) width);
        buf.putShort((short) height);
        buf.putShort((short) fps);
        buf.putShort((short) 0);
        buf.putShort((short) 82);
        buf.putShort((short) width);
        buf.putShort((short) height);
        buf.putShort((short) format);
        buf.putShort((short) 1);
        buf.putShort((short) 0);

        try {
            byte[] data = buf.array();
            debugLog("VOK+VideoInit writing " + data.length + " bytes, hex=" + bytesToHex(data, data.length));
            mOut.write(data);
            mOut.flush();
            debugLog("VOK+VideoInit sent OK");
        } catch (Throwable t) {
            debugLog("VOK+VideoInit failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    public void disconnect() {
        mConnected = false;
        mOnline = false;
        if (mReceiveThread != null) {
            mReceiveThread.interrupt();
            mReceiveThread = null;
        }
        try {
            if (mSocket != null && !mSocket.isClosed()) mSocket.close();
        } catch (IOException ignored) {}
        mSocket = null;
        mIn = null;
        mOut = null;
        FileLog.i(TAG, "Disconnected");
    }

    /**
     * 断线重连：关闭旧连接，重新建立 TCP + NSP 握手
     * @return true 如果重连成功
     */
    public boolean reconnect() {
        debugLog("Reconnecting...");
        mConnected = false;
        mOnline = false;
        try {
            if (mSocket != null && !mSocket.isClosed()) mSocket.close();
        } catch (IOException ignored) {}
        mSocket = null;
        mIn = null;
        mOut = null;
        mGotRemoteConnId = false;
        mReceiveThread = null;

        // 重新连接 + 重新绑定 WiFi
        try {
            Network wifiNetwork = findWifiNetwork();
            if (wifiNetwork != null) {
                // 重新绑定进程到 WiFi 网络（防止系统切回移动数据）
                try {
                    Context ctx = (Context) Class.forName("android.app.ActivityThread")
                            .getMethod("currentApplication").invoke(null);
                    if (ctx != null) {
                        ConnectivityManager cm = (ConnectivityManager)
                                ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                        if (cm != null) {
                            cm.bindProcessToNetwork(wifiNetwork);
                            debugLog("WiFi re-bound on reconnect");
                        }
                    }
                } catch (Throwable ignored) {}

                try {
                    mSocket = wifiNetwork.getSocketFactory().createSocket();
                } catch (Throwable t) {
                    mSocket = new Socket();
                }
            } else {
                mSocket = new Socket();
            }
            mSocket.setTcpNoDelay(true);
            mSocket.setSoTimeout(15000);
            mSocket.connect(mTargetAddr, 5000);
            mSocket.setKeepAlive(true);

            mIn = mSocket.getInputStream();
            mOut = mSocket.getOutputStream();
            mConnected = true;
            mLocalConnId = 0x5600 | (int)(Math.random() * 0xFF);
            debugLog("Reconnected, localConnId=0x" + Integer.toHexString(mLocalConnId));

            // 重新启动接收线程
            startReceive();

            // 重新发送握手
            sendOnline();

            return true;
        } catch (Throwable t) {
            debugLog("Reconnect failed: " + t.getMessage());
            mConnected = false;
            return false;
        }
    }

    private static int readLE(byte[] buf, int offset) {
        return (buf[offset] & 0xFF)
             | ((buf[offset+1] & 0xFF) << 8)
             | ((buf[offset+2] & 0xFF) << 16)
             | ((buf[offset+3] & 0xFF) << 24);
    }

    private static String bytesToHex(byte[] buf, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len && i < buf.length; i++)
            sb.append(String.format("%02X", buf[i]));
        return sb.toString();
    }

    private static void writeLE(byte[] buf, int offset, int value) {
        buf[offset]   = (byte)(value & 0xFF);
        buf[offset+1] = (byte)((value >> 8) & 0xFF);
        buf[offset+2] = (byte)((value >> 16) & 0xFF);
        buf[offset+3] = (byte)((value >> 24) & 0xFF);
    }

    private static void writeLE16(byte[] buf, int offset, int value) {
        buf[offset]   = (byte)(value & 0xFF);
        buf[offset+1] = (byte)((value >> 8) & 0xFF);
    }

    private void readFully(byte[] buf, int offset, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n = mIn.read(buf, offset + read, len - read);
            if (n < 0) throw new IOException("EOF");
            // 详细日志: 每次 read 返回的字节
            StringBuilder hex = new StringBuilder();
            for (int i = offset + read; i < offset + read + Math.min(n, 32); i++)
                hex.append(String.format("%02X", buf[i]));
            debugLog("readFully: read=" + read + " got=" + n + " need=" + len + " hex=" + hex);
            read += n;
        }
    }

    /**
     * 接收循环 (TCP)
     *
     * 同屏器可能在消息前发送 4 字节前缀/keepalive (04 00 00 00)。
     * 策略: 读16字节 → 如果 totalLen 有效(16-65536)则处理
     *       否则逐字节滑动窗口直到找到有效头
     */
    private void receiveLoop() {
        debugLog("receiveLoop started");
        while (mConnected && mSocket != null && !mSocket.isClosed()) {
            try {
                byte[] headerBuf = new byte[16];
                readFully(headerBuf, 0, 16);
                int totalLen = readLE(headerBuf, 0);

                // 如果 totalLen 无效(如 04 00 00 00 前缀/keepalive), 逐4字节滑动找到有效头
                int maxSkip = 64;
                while ((totalLen < 16 || totalLen > 65536) && maxSkip > 0) {
                    System.arraycopy(headerBuf, 4, headerBuf, 0, 12);
                    readFully(headerBuf, 12, 4);
                    totalLen = readLE(headerBuf, 0);
                    maxSkip -= 4;
                }

                if (totalLen < 16 || totalLen > 65536) {
                    debugLog("Could not find valid header after sliding, skip");
                    continue;
                }

                int direction = readLE(headerBuf, 4);
                int msgType = readLE(headerBuf, 8);
                int connId = readLE(headerBuf, 12);

                // 完整 header hex dump
                StringBuilder hdrHex = new StringBuilder();
                for (int i = 0; i < 16; i++)
                    hdrHex.append(String.format("%02X", headerBuf[i]));
                debugLog("HEADER hex: " + hdrHex);

                // 保存同屏器的 connId
                if (!mGotRemoteConnId && connId != 0) {
                    mRemoteConnId = connId;
                    mGotRemoteConnId = true;
                    debugLog("Remote connId=0x" + Integer.toHexString(mRemoteConnId));
                }

                String typeName;
                switch (msgType) {
                    case 0x00: typeName = "ONLI"; break;
                    case 0x02: typeName = "VSTA"; break;
                    case 0x03: typeName = "VOK"; break;
                    default: typeName = "0x" + Integer.toHexString(msgType); break;
                }

                debugLog("recv " + typeName + " dir=0x" + Integer.toHexString(direction)
                        + " type=0x" + Integer.toHexString(msgType)
                        + " connId=0x" + Integer.toHexString(connId)
                        + " totalLen=" + totalLen);

                // 读取 payload (totalLen - 16 字节头)
                int payloadLen = totalLen - 16;
                if (payloadLen < 0 || payloadLen > 1024 * 1024) {
                    debugLog("invalid payloadLen=" + payloadLen + ", skip");
                    continue;
                }

                byte[] payloadBuf = null;
                if (payloadLen > 0) {
                    payloadBuf = new byte[payloadLen];
                    readFully(payloadBuf, 0, payloadLen);
                }

                ByteBuffer payload = payloadBuf != null ? ByteBuffer.wrap(payloadBuf) : null;

                if (mCallback != null) {
                    mCallback.onMessage(msgType, payload);
                }
            } catch (java.net.SocketTimeoutException e) {
                // 超时正常
            } catch (IOException e) {
                if (mConnected) {
                    Log.w(TAG, "receive error: " + e.getMessage());
                    debugLog("receive error: " + e.getMessage());
                    if (mCallback != null) mCallback.onError(e.getMessage());
                }
                break;
            }
        }
    }

    public boolean isConnected() { return mConnected; }
    public boolean isOnline() { return mOnline; }
    public void setOnline(boolean online) { mOnline = online; }
}
