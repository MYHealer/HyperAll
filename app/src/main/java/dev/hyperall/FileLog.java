package dev.hyperall;

import android.util.Log;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 文件日志 - 写入 /data/local/tmp/hyperall.log
 * 模块运行在目标进程内，此路径所有进程均可写入。
 */
public class FileLog {

    private static final String LOG_PATH = "/data/local/tmp/hyperall.log";
    private static final SimpleDateFormat SDF =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    public static synchronized void i(String tag, String msg) {
        Log.i(tag, msg);
        writeLog("I", tag, msg);
    }

    public static synchronized void w(String tag, String msg) {
        Log.w(tag, msg);
        writeLog("W", tag, msg);
    }

    public static synchronized void w(String tag, String msg, Throwable t) {
        Log.w(tag, msg, t);
        writeLog("W", tag, msg + "\n" + Log.getStackTraceString(t));
    }

    public static synchronized void e(String tag, String msg, Throwable t) {
        Log.e(tag, msg, t);
        writeLog("E", tag, msg + "\n" + Log.getStackTraceString(t));
    }

    public static synchronized void e(String tag, String msg) {
        Log.e(tag, msg);
        writeLog("E", tag, msg);
    }

    public static synchronized void d(String tag, String msg) {
        Log.d(tag, msg);
        writeLog("D", tag, msg);
    }

    /**
     * 写文件日志。业务日志已先行打到 logcat（见上面各方法），
     * 文件写失败不影响 logcat 输出，只记录一条失败标记。
     */
    private static void writeLog(String level, String tag, String msg) {
        try {
            PrintWriter pw = new PrintWriter(new FileWriter(LOG_PATH, true));
            pw.println(SDF.format(new Date()) + " " + level + "/" + tag + ": " + msg);
            pw.flush();
            pw.close();
        } catch (Throwable t) {
            // 只标记一次，避免刷屏
            try { Log.e("HyperAll.FileLog", "write failed: " + t.getMessage()); } catch (Throwable ignored) {}
        }
    }

    /**
     * 清空日志文件
     */
    public static synchronized void clear() {
        try {
            new FileWriter(LOG_PATH, false).close();
        } catch (Throwable ignored) {}
    }
}
