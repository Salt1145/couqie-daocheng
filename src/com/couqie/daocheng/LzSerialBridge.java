package com.couqie.daocheng;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 串口桥 —— 让**手机上的 nxbus App（瑞希报站模拟器）** 能像驱动真 LED 屏那样驱动**凑企鹅导乘屏固件**。
 *
 * <p>nxbus（瑞希报站模拟器）是手机端的报站 App：选线路、点报站，把串口帧发到屏上。
 * 本桥让它可以像连真 LED 屏那样连到本 App。
 *
 * 【为什么是这么个东西】（定）
 *   目标拓扑（约定的）：
 *       手机（nxbus App＝瑞希报站模拟器，选线路、点报站）
 *            │  WebSocket 二进制帧
 *            ▼
 *       平板（本 App）  ← 就是这里
 *            │  把帧写进固件的串口文件
 *            ▼
 *       凑企鹅导乘屏固件（/dev/ttymxc1）
 *
 *   nxbus（瑞希报站模拟器）App 侧的发送逻辑是现成的（`ScreenSender.send()` → `UsbBridgeService.usbWrite()`），
 *   它以为自己在连一个真 LED 屏。所以**手机端一行都不用改** —— 只要平板这边
 *   提供一个"和 UsbBridgeService 协议一致"的服务，并且把收到的帧送进固件即可。
 *
 * 【协议约定】（照抄 nxbus（瑞希报站模拟器）Android 端的 UsbBridgeService，保证手机端能直接连）
 *   · 连上后先发一条文本  {"type":"hello","app":"nxbus-usbserial","usb":true,...}
 *   · 客户端发【二进制帧】= 原始串口字节 → 原样写进固件串口 → 回 {"type":"ack","bytes":N}
 *   · 固件回读的字节 → 以二进制帧广播给所有客户端
 *   · 纯 HTTP GET / 返回探活 JSON（方便 curl 排查）
 *   · WebSocket 握手走标准 RFC6455（Sec-WebSocket-Key + SHA1 + base64）
 *
 * 【与真串口的差别】
 *   真串口是"字节流 + 设备异步回数据"；这里是"往文件追加 + 轮询读新增部分"。
 *   固件侧是**轮询式 read**（实测 strace：read 3655 次、select 0 次），
 *   所以追加字节它下一次 read 就能拿到 —— 不需要 select/poll。
 *   反向（固件 → 客户端）用"记住上次读到的文件长度，只读新增部分"实现。
 */
public class LzSerialBridge {

    private static final String TAG = "LzSerialBridge";

    /** 客户端连上后收到的第一条文本（字段与 UsbBridgeService 对齐）。 */
    private static final String HELLO_APP = "nxbus-usbserial";

    // ---- 单例（App 里只跑一个） ----
    private static volatile LzSerialBridge INSTANCE;

    public static LzSerialBridge get() { return INSTANCE; }

    /** 单路（改造前的用法，保留）。 */
    public static LzSerialBridge start(int port, File serialFile) {
        return start(port, new File[]{serialFile});
    }

    /**
     * 多路：**同一帧写进每一个文件**。
     *
     * 双屏就是靠这个 ——用户确认：「同一份帧，只是软件布局不一样，软件是一个」。
     * 对应 lzscreensim/run.sh 里的 BRIDGE_SERIAL=/tmp/fake1 + BRIDGE_SERIAL2=/tmp/fake2：
     * 桥收到一帧就同时写前屏和侧屏两路，两块屏各自按自己的布局画。
     */
    public static LzSerialBridge start(int port, File[] serialFiles) {
        stopInstance();
        LzSerialBridge b = new LzSerialBridge(port, serialFiles);
        INSTANCE = b;
        // 桥一起来就把之前挂过的 USB 串口接上。
        //   为什么要这一步：USB 是在 MainActivity.onCreate 里初始化的，
        //   而桥是 boot() 里才 start —— 顺序上 USB 可能先到。
        //   不在这里补一手的话，`setUsb` 会因为 INSTANCE 还是 null 而丢掉，
        //   表现就是"设置里显示 USB 已连接，但客户端一帧都收不到"。
        if (sUsb != null) b.usb = sUsb;
        b.startServer();
        return b;
    }

    /** 记一份 USB 串口，桥起来时自动接上（语义同 {@link #setPtyOnce}）。 */
    private static UsbSerial sUsb;
    public static void setUsbOnce(UsbSerial u) {
        sUsb = u;
        LzSerialBridge b = INSTANCE;
        if (b != null) b.usb = u;
    }

    public static void stopInstance() {
        LzSerialBridge b = INSTANCE;
        INSTANCE = null;
        if (b != null) b.shutdown();
    }

    // ---- 状态 ----
    private final int port;
    /**
     * PTY 模式（）：设了它就直接往 PTY master 写帧，不用文件。
     * 与socat PTY↔PTY 语义等价 —— 见 LzPty 类注释。
     */
    private LzPty pty;

    public void setPty(LzPty p) {
        this.pty = p;
        startPtyReader();
    }

    // ==================================================================
    //  USB 串口（真实硬件，CH340 之类）
    // ==================================================================
    /**
     * USB 串口实例。和 PTY **并存**：
     * <ul>
     *   <li>读：USB 收到的字节 → {@link #injectFromUsb(byte[])} → 和固件数据走同一条广播</li>
     *   <li>写：{@link #writeToFirmware(byte[])} 里两边都写</li>
     * </ul>
     * 这样网页/手机客户端完全不用区分"这一帧是从固件来的还是从 USB 来的"。
     */
    private UsbSerial usb;
    /** 从 USB 串口收到多少字节（给界面显示，和固件的计数分开）。 */
    private volatile long bytesFromUsb = 0;

    public void setUsb(UsbSerial u) {
        this.usb = u;
        if (u != null) log("USB 串口已挂到桥上（和固件 PTY 并存）");
    }

    /**
     * USB 串口收到的数据灌进来 —— 走桥**原本**的广播通路。
     *
     * <p>站点客户端那边看到的就是普通数据帧，跟从固件读出来的一模一样。
     * 这是刻意的：界面上不需要两套解析逻辑。
     */
    public void injectFromUsb(byte[] data) {
        if (data == null || data.length == 0) return;
        bytesFromUsb += data.length;

        // ① 最关键的一步：**把 USB 收到的帧转发给固件**。
        //
        //用户「APP 里面是绿色的字，它都说已连接，我是怀疑 APP 到固件这条路有问题」
        //   —— 确实是这条路断了。上一版只做了 broadcastBinary（广播给网页/手机客户端），
        //   **固件那边一帧都没收到**，所以屏幕当然不动。
        //
        //   真正的链路应该是：
        //     真实报站器 ──串口线──> USB-TTL ──> 本 App ──PTY──> 固件 ──> 屏幕
        //   这里补的就是「本 App ──PTY──> 固件」这一段。
        //
        //   第二个参数 false = 不要再写回 USB（否则自己收到自己，跟真实报站器打回环）。
        int n = writeToFirmware(data, false);
        if (n < 0) {
            // 固件还没把 PTY fd 递过来时，这里会失败 —— 但不能丢，
            // 只提示一次，免得刷屏
            if (!usbToFwWarned) {
                usbToFwWarned = true;
                log("⚠ USB 收到数据，但固件串口(PTY)还没就绪 —— 这帧暂时没送达固件");
            }
        } else {
            usbToFwWarned = false;
            // 让用户能在日志里**直接看到链路通了**，不用猜：
            //   前 3 帧每帧都报，之后每 50 帧报一次（避免刷屏）。
            usbToFwFrames++;
            if (usbToFwFrames <= 3 || usbToFwFrames % 50 == 0) {
                log("✓ USB→固件 转发第 " + usbToFwFrames + " 帧（" + data.length
                        + " 字节），固件串口路数=" + (pty == null ? 0 : pty.count()));
            }
        }

        // ② 同时广播给客户端，网页/手机上照样能实时看到原始字节
        broadcastBinary(data);
    }

    /** USB→固件 送出失败只提示一次，避免刷屏。 */
    private volatile boolean usbToFwWarned = false;
    /** 已成功转发给固件的帧数（日志里报给用户看，确认链路是通的）。 */
    private volatile long usbToFwFrames = 0;

    public long getBytesFromUsb() { return bytesFromUsb; }
    public boolean isUsbOpen() { return usb != null && usb.isOpen(); }

    /**
     * 已经成功转发给固件的帧数。
     *
     * <p>加这个给界面显示：用户问「这个串口可以直通固件吗」——
     * 光说"是直通的"没用，得让他在界面上亲眼看到"收到 N 字节 / 转发了 M 帧"，
     * 才知道这段链路真的通了、而不是卡在某一环。
     */
    public long getUsbToFwFrames() { return usbToFwFrames; }

    /** 固件当前递过来几路串口 fd（0 = 固件还没就绪，USB 数据送不进去）。 */
    public int getPtyCount() { return pty == null ? 0 : pty.count(); }

    /**
     * 起一个线程把固件写回串口的数据读走。
     *
     * 【为什么必须有】对应用户方案里 socat 的**反向转发**：
     *   socat 是双向的（固件 → /tmp/fake1 → 桥）。我只做了桥 → 固件那一半，
     *   固件 → 桥这一半还挂在**文件**上 —— PTY 模式下就永远没人读 master，
     *   固件写回的字节全堆在 tty 缓冲里。
     *   （文件方案下同样的毛病表现成 fakeA 越涨越大。）
     *
     * 【为什么用线程】真 tty 的 read 会**阻塞等待**（没数据不返回），
     *   这正是 tty 该有的语义；用一个专职线程阻塞读最自然。
     *   ⚠ 注意这与垫片里那个 pthread_create 不同 —— 那个跑在 armel 固件进程里
     *   （MuMu 上不支持），这里是 **Java 线程**，在 App 进程里，任何设备都行。
     */
    private void startPtyReader() {
        if (pty == null || pty.count() == 0) return;
        if (ptyReader != null) return;
        ptyReaderRunning = true;
        ptyReader = new Thread(new Runnable() {
            public void run() { ptyReadLoop(); }
        }, "lz-pty-read");
        ptyReader.start();
        log("PTY 读取线程已启动（把固件写回串口的数据取走）");
    }

    private void ptyReadLoop() {
        byte[] buf = new byte[1024];
        while (ptyReaderRunning) {
            try {
                int n = pty.read(0, buf);   // 阻塞读（真 tty 语义）
                if (n > 0) {
                    byte[] got = new byte[n];
                    System.arraycopy(buf, 0, got, 0, n);
                    bytesFromFirmware += n;
                    // 走桥**原本**的通路 ——
                    //   别自己发明新接口：广播给网页客户端的就是这个 broadcastBinary。
                    broadcastBinary(got);
                } else if (n < 0) {
                    // read 失败（比如 fd 被关）—— 歇一下再试，别空转烧 CPU
                    Thread.sleep(200);
                }
            } catch (Throwable t) {
                if (ptyReaderRunning) log("PTY 读取出错: " + t);
                try { Thread.sleep(300); } catch (InterruptedException ie) { break; }
            }
        }
    }

    private Thread ptyReader;
    private volatile boolean ptyReaderRunning = false;

    /**
     * 静态入口：把 PTY 交给"当前那个桥实例"（桥是单例，界面那边不方便拿实例）。
     * 桥没起来时记住它，等桥起来自动接上。
     */
    private static LzPty sPty;
    public static void setPtyOnce(LzPty p) {
        sPty = p;
        LzSerialBridge b = INSTANCE;
        if (b != null) b.pty = p;
    }

    /**
     * 这两项**不再用来喂串口**（约定：不用文件当虚拟串口）。
     * 保留它们只是为了 /health 里能报出"固件这边的串口叫什么"（诊断用，不参与收发）。
     */
    private final File[] serialFiles;
    private volatile boolean running = false;
    private ServerSocket server;
    private Thread acceptThread;
    private final CopyOnWriteArrayList<WsClient> clients = new CopyOnWriteArrayList<>();

    /** 已往串口写了多少字节（给界面显示用）。 */
    private volatile long bytesToFirmware = 0;
    /** 从固件读回多少字节。 */
    private volatile long bytesFromFirmware = 0;

    // ---- 给界面看的日志（与 UsbBridgeService 同款） ----
    public interface Sink { void onLog(String line); }
    private static final List<String> LOGBUF = new ArrayList<>();
    private static Sink sink;
    private static final int LOGMAX = 300;

    public static void setSink(Sink s) {
        sink = s;
        if (s != null) synchronized (LOGBUF) { for (String l : LOGBUF) s.onLog(l); }
    }
    public static void clearLog() { synchronized (LOGBUF) { LOGBUF.clear(); } }

    private static void log(String s) {
        Log.i(TAG, s);
        synchronized (LOGBUF) {
            LOGBUF.add(s);
            if (LOGBUF.size() > LOGMAX) LOGBUF.remove(0);
        }
        Sink k = sink;
        if (k != null) k.onLog(s);
    }

    private LzSerialBridge(int port, File[] serialFiles) {
        this.port = port;
        this.serialFiles = serialFiles;
        this.pty = sPty;   // 桥起来时若 PTY 已就绪，直接接上
    }

    /** 第一路（界面显示/日志用）。 */
    /** 只是名字（诊断用），文件本身不再参与收发。 */
    private File primarySerial() { return serialFiles[0]; }

    // ==================================================================
    //  对外状态
    // ==================================================================
    public int getPort() { return port; }
    public int clientCount() { return clients.size(); }

    /**
     * **断开所有手机客户端**（第 1 条）。
     *
     * 为什么换固件/重启固件时必须调：
     *   桥是**常驻**的（只启动一次、端口一直是 8899），手机那边连上后**不会自己重连**。
     *   而固件重启后，它的 PTY 是全新的一对 —— 手机如果继续用这条老连接，
     *   发来的帧只会被写进新 PTY（其实也能），但**手机那边并不知道固件换过**，
     *   它的"已握手/已推送"状态还是旧的，常常表现为"传了新线路，屏没反应"。
     *   主动断开，手机端会按它的重连逻辑重新握手、重新推一遍数据。
     */
    public void kickAllClients(String why) {
        int n = 0;
        for (WsClient c : clients) {
            try { c.close(); n++; } catch (Throwable ignore) {}
        }
        clients.clear();
        log("已断开 " + n + " 个客户端（" + why + "），等手机重连后重新推送");
    }

    public static void kickClients(String why) {
        LzSerialBridge b = INSTANCE;
        if (b != null) b.kickAllClients(why);
    }
    public boolean isRunning() { return running; }
    public long getBytesToFirmware() { return bytesToFirmware; }
    public long getBytesFromFirmware() { return bytesFromFirmware; }

    /** 连上的客户端数量 + 收发字节，拼一行给界面显示。 */
    public String statusLine() {
        if (!running) return "未启动";
        return "监听 " + port + " · 客户端 " + clients.size()
                + " · 发出 " + bytesToFirmware + "B · 收回 " + bytesFromFirmware + "B";
    }

    // ==================================================================
    //  往固件串口写
    // ==================================================================
    /**
     * 把一帧写进固件的串口文件。
     *
     * ⚠ 为什么是"追加"（seek 到末尾）而不是"覆盖"：
     *   固件是**轮询式 read**（实测 strace：read 3655 次 / select 0 次），
     *   它一直从当前位置往后读。如果我们覆盖开头，它的读位置就乱了。
     *   追加则天然是"新数据排在后面"，它下一次 read 正好读到。
     *
     * ⚠ 文件会一直变大 —— 每发一帧就长一点。所以这里顺手做一次**裁剪**：
     *   当文件超过阈值时，把它截断成"只保留最后 64KB"。
     *   为什么安全：固件读到 EOF 就会回去继续轮询，裁剪不会让它读到垃圾；
     *   而 64KB 足够保留最近若干帧（一帧通常 20~600 字节）。
     */
    public int writeToFirmware(byte[] data) {
        return writeToFirmware(data, true);
    }

    /**
     * 写一帧进串口。
     *
     * @param alsoUsb 是否**同时**写 USB 串口。
     *   <ul>
     *     <li>{@code true}（客户端发来的帧）—— 固件 PTY 和 USB 硬件两边都写，
     *         因为不知道用户到底想让屏动还是让外设动，两边都给最稳。</li>
     *     <li>{@code false}（**USB 收到的帧**）—— 只写固件 PTY。
     *         为什么要这样：USB 收到的数据如果再写回 USB，等于自己收到自己发的东西，
     *         接真实报站器时会形成回环（对方发一帧、我们原样回一帧）。</li>
     *   </ul>
     */
    public int writeToFirmware(byte[] data, boolean alsoUsb) {
        if (data == null || data.length == 0) return 0;

        boolean hasUsb = alsoUsb && (usb != null && usb.isOpen());
        int usbWritten = 0;
        if (hasUsb) {
            try {
                usbWritten = usb.write(data);
            } catch (Throwable t) {
                log("USB 写入异常: " + t);
                usbWritten = -1;
            }
        }

        // 约定：不用文件当虚拟串口。
        //   所以这里只有一条真实通路 —— 写 PTY master。没有 PTY 就是"没有串口"，如实报错。
        //   （原来"写 PTY 失败就退回往 run/fakeA 追加"的分支已经删掉：
        //     文件方案会让固件读到自己写出去的东西，状态机必乱，而且"看似成功"。）
        if (pty == null || pty.count() == 0) {
            if (hasUsb && usbWritten > 0) {
                // USB 写成功了 —— 这一帧确实发出去了，不算失败
                noSerialWarned = false;
                bytesToFirmware += data.length;
                return data.length;
            }
            if (noSerialWarned) return -1;
            noSerialWarned = true;
            log("✗ 没有可用的串口（PTY 和 USB 都没开）—— 这一帧丢掉");
            return -1;
        }
        noSerialWarned = false;

        // 【最终定案，用户两次报错后重写】：
        //     **旧固件恢复"往所有路都写"，只有 388 走"只写报站口"**。
        //
        // 【为什么不能对旧固件按屏只写一路】上一版写成"每块屏只写它的报站口"，
        //   本意是修副屏，结果**把旧固件的双屏弄坏了**（约定：
        //   其他旧的固件双屏也出问题了"）。根因：
        //     · 两块屏的 fd 存在同一个数组里：masters[0..N] = 前屏，masters[N..M] = 侧屏；
        //     · 旧固件（332/349…）的侧屏**报站口不一定跟主屏同一个下标**
        //       —— 侧屏以前用的是 CP 版程序（读 ttymxc2/4），现在虽然同程序跑两遍，
        //       但"哪一路是报站口"这件事在两块屏上并不能假设相同；
        //     · 一旦只写"第 0 路"，侧屏那一路就**永远收不到** → 副屏不动。
        //   而**原来的写法是"往每一路都写一遍"** —— 它笨，但它天然覆盖了两块屏的
        //   所有可能端口，所以双屏一直是好的。**恢复它。**
        //
        // 【为什么 388 不能也往所有路写】388 有 4 个口（ttymxc1/2/3/4），
        //   报站明确在 **ttymxc2**。往 4 路都灌一遍 = 让固件在别的口上收到重复帧，
        //   行为不可预期（另一个 agent 实测：只有 ttymxc2 才是 fd_bzq）。
        //   所以 388 **单独**走"只写报站口"。
        //
        // 【怎么区分】reportIdx = 报站口在这套固件端口表里的下标；
        //     · 388 → reportIdx = 1（ttymxc2），走单路写
        //     · 其它 → reportIdx 由 setReportIndex 置成 0，但同时用一个开关表示"没启用"
        //   这里用 reportIdx < 0 表示"没启用单路写"（见 setReportIndex）。
        if (reportIdx >= 0) {
            // ---------- 388：只写报站口那一路上 ----------
            int ok = 0;
            for (int slot = 0; slot < 2; slot++) {
                int st = pty.slotStartOf(slot);
                int cnt = pty.slotCountOf(slot);
                if (st < 0 || cnt <= 0) {
                    // 加诊断：这一屏根本没有 fd，不是"写失败"，别混成一个错误
                    log("单路写：屏" + slot + " 没有可用 fd（slotStart=" + st
                            + ", slotCount=" + cnt + "）—— 跳过");
                    continue;
                }
                int idx = st + Math.min(reportIdx, cnt - 1);
                int w = pty.write(idx, data);
                if (w > 0) {
                    ok++;
                } else {
                    // 加诊断：把"哪一路、为什么"打出来。
                    //   原来这里只有一句"写固件串口失败"，看不出是 fd 死了还是下标算错。
                    log("单路写：屏" + slot + " 的 idx=" + idx
                            + "（slotStart=" + st + ", cnt=" + cnt
                            + ", reportIdx=" + reportIdx + "）write 返回 " + w + " → 失败");
                }
            }
            if (ok > 0) {
                bytesToFirmware += (long) data.length * ok;
                return data.length;
            }
            // 单路全失败 → 落到下面"往所有路写"兜底，宁可多发不能漏发
            log("⚠ 报站口单路写失败（pty.count()=" + pty.count() + "），退回往所有路写");
        }

        // ---------- 旧固件（以及 388 兜底）：往每一路都写一遍 ----------
        //   这就是改造前的原行为，双屏靠它才一直正常。
        int ok = 0;
        // 加诊断：把每次失败的详细信息攒起来，最后一次性打出来。
        //   原来这条分支失败时只记"第 N 路写入失败"，看不出是 fd 死了、还是 Os.write 抛的什么异常。
        StringBuilder failDetail = new StringBuilder();
        for (int i = 0; i < pty.count(); i++) {
            int w = pty.write(i, data);
            if (w > 0) {
                ok++;
                failStreak[i] = 0;          // 这条通路恢复了，清零
            } else {
                // 改：**不再"一次失败就判死"**。
                //
                //   原来这里立刻 invalidate(i)，然后 i-- 重试。问题是：如果失败是**瞬时**的
                //   （典型：write 被信号打断抛 EINTR），那么下一次还是失败，再 invalidate……
                //   循环下来**一次请求就能把整批 fd 全清光**（实测 pty.count() 8 → 0），
                //   之后桥一直报「写固件串口失败」，必须等固件重启重新递 fd 才恢复。
                //
                //   现在的判据：**连续 FAIL_LIMIT 帧都写不进去**才算这一路真死了。
                //   瞬时的 EINTR / 对端暂时没读，都不再误杀 fd。
                failDetail.append(" [").append(i).append("]=ret").append(w);
                int streak = (i >= 0 && i < failStreak.length) ? ++failStreak[i] : FAIL_LIMIT;
                if (streak < FAIL_LIMIT) {
                    log("第 " + i + " 路 PTY 写入失败（返回 " + w + "，连续 " + streak
                            + "/" + FAIL_LIMIT + "）→ 先不动它，下一帧再看");
                    continue;               // 不 invalidate，也不 i--
                }
                log("⚠ 第 " + i + " 路 PTY 连续 " + streak + " 帧写入失败 → 判失效（固件可能重启过）");
                pty.invalidate(i);
                i--;                         // invalidate 会把后面的往前挪，下标要回退一格
            }
        }
        if (ok == 0) {
            // 全失败时把"总共几路、各自返回多少"打出来 —— 排查时这一句最有用
            log("✗ 全部路都写失败：pty.count()=" + pty.count()
                    + "，逐路结果：" + (failDetail.length() == 0 ? "(无)" : failDetail.toString())
                    + "，data.length=" + data.length);
            return -1;
        }
        bytesToFirmware += (long) data.length * ok;
        return data.length;
    }

    /**
     * 报站串口是第几路（按 LzPty 的 fd 顺序，= 设备号从小到大）。
     *
     * <p>语义改了：
     * <ul>
     *   <li><b>-1（默认）= 不启用单路写</b> —— 往每一路都写。这是改造前的原行为，
     *       旧固件（332/349…）的双屏一直靠它，**必须保持**。</li>
     *   <li><b>&gt;= 0 = 只写这一路</b> —— 只有 388 用（报站在 ttymxc2，4 个口不能乱灌）。
     *       由 {@code LzRuntime.connectPty()} 按固件设置。</li>
     * </ul>
     *
     * <p>⚠ 上一版把它默认成 0（"只写第 0 路"），结果旧固件只写了前屏那一路，
     * <b>副屏收不到</b> ——用户报的"改完之后旧固件双屏也出问题"就是这个。
     */
    private volatile int reportIdx = -1;

    /**
     * 每一路连续写失败的帧数。到 {@link #FAIL_LIMIT} 才判这一路 fd 失效。
     *
     * <p>为什么要计数而不是"一次失败就判死"：实测，PTY 写会被信号打断
     * （{@code InterruptedIOException: write interrupted}，即 EINTR）。那是**瞬时**的，
     * 下一帧往往就好了；但旧逻辑立刻 invalidate 并重试，循环下来一次请求就能把 8 路
     * 全清光，桥从此一直报「写固件串口失败」。
     */
    private final int[] failStreak = new int[LzPty.MAX];

    /** 连续失败多少帧才判这一路真死了。取 3：足够滤掉瞬时 EINTR，又不至于拖着死 fd 太久。 */
    private static final int FAIL_LIMIT = 3;

    /**
     * @param idx &gt;= 0 表示只写这一路；&lt; 0 表示不启用（往每一路都写）
     */
    public void setReportIndex(int idx) {
        this.reportIdx = idx;
        if (idx < 0) {
            log("串口：报站帧往【每一路】都写（不启用单路写，旧固件双屏用）");
        } else {
            log("串口：报站帧只写第 " + idx + " 路（ttymxc" + (idx + 1) + "）");
        }
    }

    /** "没有串口"只报一次，别把日志刷爆。 */
    private boolean noSerialWarned = false;

    // ==================================================================
    //  起服务
    // ==================================================================
    private void startServer() {
        if (running) return;
        running = true;
        // 读位置从当前文件末尾开始（只推"从现在起"的新数据给客户端）

        acceptThread = new Thread(new Runnable() {
            public void run() {
                try {
                    server = new ServerSocket(port, 8, null);
                    StringBuilder names = new StringBuilder();
                    for (File sf : serialFiles) {
                        if (names.length() > 0) names.append(" + ");
                        names.append(sf.getName());
                    }
                    log("串口桥已启动，监听 " + port + "（只走 PTY，共 " + (pty == null ? 0 : pty.count())
                            + " 路；固件串口: " + names + "）");
                    log("本机地址: " + localAddresses());
                    while (running) {
                        final Socket s = server.accept();
                        s.setTcpNoDelay(true);
                        new Thread(new Runnable() {
                            public void run() { handleClient(s); }
                        }, "lz-ws-cli").start();
                    }
                } catch (Throwable t) {
                    if (running) log("✗ 监听失败: " + t);
                }
            }
        }, "lz-ws-accept");
        acceptThread.start();

        // 固件→手机 的方向只走 PTY（lz-pty-read 线程），
        //   原来那个"轮询 run/fakeA 文件新增字节"的线程已删掉 ——用户不许用文件当串口。
    }

    private void shutdown() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
        for (WsClient c : clients) c.close();
        clients.clear();
        log("串口桥已停止");
    }

    // ==================================================================
    //  单个客户端
    // ==================================================================
    private void handleClient(Socket sock) {
        WsClient cli = null;
        try {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            // ---- 读 HTTP 请求头 ----
            ByteArrayOutputStream hdr = new ByteArrayOutputStream();
            int prev3 = -1, prev2 = -1, prev1 = -1, cur;
            while ((cur = in.read()) >= 0) {
                hdr.write(cur);
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && cur == '\n') break;
                prev3 = prev2; prev2 = prev1; prev1 = cur;
                if (hdr.size() > 16384) break;
            }
            String head = new String(hdr.toByteArray(), "UTF-8");
            String first = head.split("\r\n", 2)[0];

            // ---- 纯 HTTP 探活（方便 curl 排查） ----
            if (!isWebSocketRequest(head)) {
                String path = first.split(" ").length > 1 ? first.split(" ")[1] : "/";
                // `/health` 端点（加）—— 手机端 nxbus（瑞希报站模拟器）App 的
                //   「检测桥连接」就是 GET 这个地址（对应网页 `_bridgeHealth()`，
                //   `js/index.js:2591`）。没有它，那边永远显示「未连接」。
                //
                //   字段名刻意**与网页的桥对齐**：
                //     ok            桥在不在（能应答就是 true）
                //     serial_exists 下游串口在不在（这里=固件的串口文件在不在）
                //     line          当前线路名（本屏不跟踪线路，给空串）
                //   网页按 `ok` / `serial_exists` 两个字段决定显示
                //   正常（绿）/ 串口缺失（橙）/ 未连接（红）。
                boolean serialOk = primarySerial().exists();
                String body = "{\"ok\":true"
                        + ",\"app\":\"" + HELLO_APP + "\""
                        + ",\"serial_exists\":" + serialOk
                        + ",\"serial\":\"" + primarySerial().getName() + "\""
                        + ",\"line\":\"\""
                        + ",\"firmwareSerial\":\"" + primarySerial().getName() + "\""
                        + ",\"clients\":" + clients.size()
                        + ",\"toFirmware\":" + bytesToFirmware + "}";
                byte[] bb = body.getBytes("UTF-8");
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n"
                        + "Access-Control-Allow-Origin: *\r\n"
                        + "Content-Length: " + bb.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
                out.write(bb);
                out.flush();
                sock.close();
                return;
            }

            // ---- WebSocket 握手 ----
            String key = headerValue(head, "Sec-WebSocket-Key");
            if (key == null) { sock.close(); return; }
            String accept = base64(sha1((key.trim() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes("UTF-8")));
            out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes("UTF-8"));
            out.flush();

            cli = new WsClient(sock, in, out);
            clients.add(cli);
            log("客户端接入: " + sock.getInetAddress().getHostAddress()
                    + "（在线 " + clients.size() + "）");
            cli.sendText("{\"type\":\"hello\",\"app\":\"" + HELLO_APP + "\",\"usb\":true"
                    + ",\"clients\":" + clients.size() + ",\"toFirmware\":" + bytesToFirmware + "}");

            // ---- 收帧循环 ----
            while (running && !sock.isClosed()) {
                byte[] payload = cli.readFrame();
                if (payload == null) break;
                int op = cli.lastOpcode;
                if (op == 0x2) {
                    // 二进制 = 原始串口字节 → 写进固件
                    int n = writeToFirmware(payload);
                    if (n >= 0) {
                        cli.sendText("{\"type\":\"ack\",\"bytes\":" + n + "}");
                    } else {
                        cli.sendText("{\"type\":\"error\",\"error\":\"写固件串口失败\"}");
                    }
                } else if (op == 0x1) {
                    // 文本 = JSON 指令。目前只认一种：查状态（其余忽略，保持兼容）
                    String t = new String(payload, "UTF-8");
                    if (t.contains("\"state\"")) {
                        cli.sendText("{\"type\":\"state\",\"clients\":" + clients.size()
                                + ",\"toFirmware\":" + bytesToFirmware + "}");
                    }
                } else if (op == 0x8) {
                    break;                       // close
                } else if (op == 0x9) {
                    cli.sendPong(payload);       // ping → pong
                }
            }
        } catch (Throwable t) {
            // 客户端断开是常态，不刷屏
        } finally {
            if (cli != null) {
                clients.remove(cli);
                cli.close();
                log("客户端断开（在线 " + clients.size() + "）");
            }
        }
    }

    /**
     * 广播二进制帧给所有客户端。
     *
     * <p>必须 synchronized：加 USB 串口之后，**有两个线程会同时调这里** ——
     * 固件的 {@code ptyReadLoop} 和 USB 的 {@code usb-rx}。不加锁的话两边的
     * {@code sendBinary} 会交错写同一个 socket，把 WebSocket 帧切碎，
     * 客户端收到的是乱码/半帧，而且现象随机、极难查。
     * （原来只有固件一个线程在用，所以一直没暴露。）
     */
    public synchronized void broadcastBinary(byte[] d) {
        for (WsClient c : clients) c.sendBinary(d);
    }

    public synchronized void broadcastText(String t) {
        for (WsClient c : clients) c.sendText(t);
    }

    // ==================================================================
    //  工具
    // ==================================================================
    private static boolean isWebSocketRequest(String head) {
        String lower = head.toLowerCase();
        return lower.contains("upgrade: websocket");
    }

    private static String headerValue(String head, String name) {
        for (String line : head.split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase(name)) {
                return line.substring(c + 1).trim();
            }
        }
        return null;
    }

    private static byte[] sha1(byte[] in) throws Exception {
        return MessageDigest.getInstance("SHA-1").digest(in);
    }

    private static String base64(byte[] b) {
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }

    /** 本机所有 IPv4 地址 —— 手机上要填这个 IP 才能连过来。 */
    public static String localAddresses() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a.getAddress().length == 4) {
                        out.add(a.getHostAddress() + "(" + ni.getName() + ")");
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out.isEmpty() ? "（没找到 IPv4 地址）" : join(out);
    }

    private static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) b.append("  ");
            b.append(l.get(i));
        }
        return b.toString();
    }

    // ==================================================================
    //  一个 WebSocket 连接（RFC6455 最小实现，只做我们需要的：文本/二进制/ping/close）
    // ==================================================================
    private static class WsClient {
        final Socket sock;
        final InputStream in;
        final OutputStream out;
        volatile int lastOpcode = -1;

        WsClient(Socket s, InputStream i, OutputStream o) {
            sock = s; in = i; out = o;
        }

        /** 读一帧，返回负载；null = 连接断了。 */
        synchronized byte[] readFrame() {
            try {
                int b0 = in.read();
                if (b0 < 0) return null;
                int b1 = in.read();
                if (b1 < 0) return null;
                lastOpcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((long) in.read() << 8) | in.read();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
                }
                byte[] mask = new byte[4];
                if (masked) readFully(in, mask);
                if (len < 0 || len > 4 * 1024 * 1024) return null;   // 别被巨帧打爆
                byte[] p = new byte[(int) len];
                readFully(in, p);
                if (masked) for (int i = 0; i < p.length; i++) p[i] ^= mask[i & 3];
                return p;
            } catch (Throwable t) {
                return null;
            }
        }

        synchronized void sendText(String s) {
            try { sendFrame(0x1, s.getBytes("UTF-8")); } catch (Throwable ignored) {}
        }

        synchronized void sendBinary(byte[] d) {
            try { sendFrame(0x2, d); } catch (Throwable ignored) {}
        }

        synchronized void sendPong(byte[] d) {
            try { sendFrame(0xA, d); } catch (Throwable ignored) {}
        }

        private void sendFrame(int op, byte[] d) throws IOException {
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write(0x80 | op);
            if (d.length < 126) {
                f.write(d.length);
            } else if (d.length < 65536) {
                f.write(126);
                f.write((d.length >> 8) & 0xFF);
                f.write(d.length & 0xFF);
            } else {
                f.write(127);
                for (int i = 7; i >= 0; i--) f.write((int) (((long) d.length >> (8 * i)) & 0xFF));
            }
            f.write(d);
            out.write(f.toByteArray());
            out.flush();
        }

        void close() {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n <= 0) throw new IOException("EOF");
            off += n;
        }
    }
}
