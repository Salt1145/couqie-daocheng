package com.couqie.daocheng;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * USB 转串口（CH340 / CH341 / CH9102 / CP210x / FTDI / PL2303 / CDC-ACM）。
 *
 * <h3>这个类是干什么的</h3>
 * 让 App 能直接插一根 USB-TTL（CH340 之类）读真实串口数据，不再只能靠固件那套 PTY 假串口。
 * 收到的字节交给 {@link LzSerialBridge} 广播给网页/手机客户端 —— 和"从固件读到的数据"
 * 走同一条通路，所以客户端那边不需要区分来源。
 *
 * <h3>协议代码的来源</h3>
 * 各芯片的初始化序列（控制传输的 bmRequestType/bRequest/wValue/wIndex）是照
 * nxbus（瑞希报站模拟器）的 Android 端里 {@code com.nxbussim.usbserial.UsbBridgeService} 的实现搬过来的 ——
 * 那份是在真机上撞过坑的：
 * <ul>
 *   <li>CH340 混着一个 Interrupt 端点，只按方向挑会抓错端点、数据掉黑洞 ⇒ 必须限定 Bulk</li>
 *   <li>CH340 必须**先** SERIAL_INIT(0xA1) 再写分频，反过来分频会被冲掉</li>
 *   <li>Android 12+ 申请 USB 权限时 PendingIntent 必须带 FLAG_MUTABLE，
 *       否则"点了允许也收不到回调"</li>
 * </ul>
 *
 * <h3>和原实现的差别</h3>
 * 原实现只负责**发**（读线程读到了数据但什么也没做）；这里重点是**收** ——
 * 读到的字节立刻回调出去。
 */
public class UsbSerial {

    private static final String TAG = "LzUsb";
    public static final String ACTION_USB_PERM = "com.couqie.daocheng.USB_PERMISSION";

    /** 界面回调。都可能在子线程被调用，调用方自己 post 回 UI。 */
    public interface Listener {
        /** 一行日志（给界面显示）。 */
        void onLog(String line);
        /** 从 USB 串口收到的数据。 */
        void onData(byte[] data);
        /** 开/关状态变化。 */
        void onState(boolean open, String chipName);
        /**
         * 弹一句提示给用户看。
         *
         * <p>为什么要有它：USB 连不上的原因（没插设备、不是已知芯片、权限没给）
         * 只写进日志区的话，用户不点开设置、或者面板已经关了，就完全看不到 ——
         * 表现就是"点了连接没反应、串口进不去"。用 Toast 直接怼脸最省事。
         */
        void onToast(String msg);
    }

    private final Context ctx;
    private final UsbManager usbManager;
    private Listener listener;

    private UsbDevice device;
    private UsbDeviceConnection conn;
    private UsbInterface iface;
    private UsbEndpoint epOut, epIn;

    private volatile boolean running = false;
    private int baud = 9600;

    private Thread readThread;
    private boolean receiverRegistered = false;

    private static UsbSerial INSTANCE;

    public static synchronized UsbSerial get(Context c) {
        if (INSTANCE == null) INSTANCE = new UsbSerial(c.getApplicationContext());
        return INSTANCE;
    }

    private UsbSerial(Context c) {
        this.ctx = c;
        this.usbManager = (UsbManager) c.getSystemService(Context.USB_SERVICE);
    }

    public void setListener(Listener l) { this.listener = l; }

    public int getBaud() { return baud; }
    public boolean isOpen() { return conn != null; }
    public String chipName() {
        return device == null ? "-" : chip(device.getVendorId());
    }

    private void log(String s) {
        Log.i(TAG, s);
        Listener l = listener;
        if (l != null) l.onLog(s);
    }

    private void state(boolean open) {
        Listener l = listener;
        if (l != null) l.onState(open, chipName());
    }

    // ==================================================================
    //  广播接收（插拔 / 权限回调）
    // ==================================================================
    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)) {
                log("USB 插入，尝试打开…");
                close();
                tryOpen(baud);
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                log("USB 被拔出，释放句柄");
                close();
            } else if (ACTION_USB_PERM.equals(a)) {
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    log("USB 权限已授予");
                    open(i.getParcelableExtra(UsbManager.EXTRA_DEVICE));
                } else {
                    log("USB 权限被拒绝");
                }
            }
        }
    };

    private void ensureReceiver() {
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(ACTION_USB_PERM);
        try {
            // Android 13+ 动态注册时必须显式给 EXPORTED/NOT_EXPORTED，
            // 否则抛 SecurityException（原项目踩过：一开就崩）
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                ctx.registerReceiver(rx, f);
            }
            receiverRegistered = true;
        } catch (Throwable t) {
            log("注册 USB 广播失败：" + t);
        }
    }

    // ==================================================================
    //  打开 / 关闭
    // ==================================================================

    /**
     * 开启「插上就自动连」。
     *
     * <p>用户「让主线检测到 USB 串口连接就自动走串口」。
     *
     * <h3>怎么做到"检测"</h3>
     * 靠系统的 {@code ACTION_USB_DEVICE_ATTACHED} 广播 —— 插上 USB 时系统会发，
     * 我们注册好接收器就行。**注册广播本身不需要任何权限、不会弹框**，
     * 所以放在启动路径上是安全的。
     *
     * @param baudRate 波特率（调用方传固件实际用的那个）
     * @param checkNow true = 顺便查一下"现在是不是已经插着了"。
     *                 因为广播只在**插入那一刻**发，App 启动时如果线已经插着，
     *                 是收不到那条广播的，必须主动查一次。
     *                 ⚠ 这个查询会在有设备时触发权限申请框，所以调用方要延迟几秒再调，
     *                   别和固件启动抢时间。
     */
    public void enableAutoConnect(int baudRate, boolean checkNow) {
        this.baud = baudRate > 0 ? baudRate : this.baud;
        boolean first = !receiverRegistered;
        ensureReceiver();
        if (first) {
            log("自动连接已开启（波特率 " + this.baud + "），插上 USB 串口就自动用");
        }
        if (checkNow) {
            tryOpen(this.baud);
        }
    }

    /** 找设备 → 要权限 / 直接打开。 */
    public void tryOpen(int baudRate) {
        this.baud = baudRate > 0 ? baudRate : this.baud;
        ensureReceiver();
        if (usbManager == null) {
            log("这台设备没有 USB 服务");
            toast("这台设备没有 USB Host 服务");
            return;
        }

        HashMap<String, UsbDevice> list = usbManager.getDeviceList();
        if (list.isEmpty()) {
            log("没插 USB 设备");
            // 这句提示很关键：很多人是在"手机正插着数据线连电脑"的状态下点连接，
            //   那时手机是 device 不是 host，getDeviceList() 必然是空的。
            toast("没找到 USB 设备：要用 OTG 线插上 CH340，不能是正连电脑的那根线");
            return;
        }

        UsbDevice best = null;
        for (UsbDevice d : list.values()) {
            int vid = d.getVendorId();
            log(String.format("发现 USB: %s VID=%04x PID=%04x",
                    d.getProductName() == null ? "?" : d.getProductName(),
                    vid, d.getProductId()));
            if (vid == 0x1a86 || vid == 0x10c4 || vid == 0x0403 || vid == 0x067b) best = d;
        }
        if (best == null) {
            if (list.size() == 1) {
                best = list.values().iterator().next();
                log("没有已知串口芯片，但只有这一个设备，试着打开");
            } else {
                log("有 " + list.size() + " 个 USB 设备，但都不是已知串口芯片");
                toast("发现 " + list.size() + " 个 USB 设备，但没有 CH340/CP210x/FTDI/PL2303");
                return;
            }
        }
        device = best;

        if (usbManager.hasPermission(device)) {
            open(device);
        } else {
            log("申请 USB 权限…（手机上会弹授权框，记得勾选默认打开）");
            toast("请在弹出的框里点允许");
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                // Android 12+ 系统要往 Intent 里塞 extras，IMMUTABLE 会收不到回调
                flags |= 0x02000000;   // PendingIntent.FLAG_MUTABLE
            } else {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 0,
                    new Intent(ACTION_USB_PERM).setPackage(ctx.getPackageName()), flags);
            usbManager.requestPermission(device, pi);
        }
    }

    /**
     * 权限兜底：在 {@code onResume} 里调一次。
     *
     * <p>为什么要这个：USB 授权对话框关掉之后，正常路径是走我们注册的广播
     * （{@link #ACTION_USB_PERM}）回调。但有些 ROM（MIUI/HyperOS 尤其）会把
     * 这种广播拦掉、或者因为 targetSdk 的 RECEIVER_NOT_EXPORTED 限制收不到，
     * 于是**用户明明点了"允许"，App 里却一直显示未连接** ——用户说的"串口进不去"。
     *
     * <p>对话框一关，Activity 必然 onResume；这时主动查一次 hasPermission，
     * 有就直接连。不依赖广播。
     */
    public void checkPermissionAndOpen() {
        if (conn != null) return;            // 已经开着
        if (device == null) return;          // 还没选过设备
        if (usbManager == null) return;
        try {
            if (usbManager.hasPermission(device)) {
                log("onResume 兜底：权限已授予，直接打开");
                open(device);
            }
        } catch (Throwable t) {
            log("权限兜底检查出错: " + t);
        }
    }

    /** 手机上弹一句，不用去翻 logcat 就能知道卡在哪。 */
    private void toast(final String msg) {
        Listener l = listener;
        if (l != null) l.onToast(msg);
    }

    /**用户已经在别处授过权时直接调这个。 */
    public void open(UsbDevice d) {
        if (d == null) return;
        close();
        device = d;
        iface = d.getInterface(0);
        if (iface == null) { log("设备没有接口"); return; }

        epOut = epIn = null;
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint e = iface.getEndpoint(i);
            // 必须限定 Bulk：CH340 有个 Interrupt 端点(ep_81)，只按方向挑会抓错
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_OUT) { if (epOut == null) epOut = e; }
            else { if (epIn == null) epIn = e; }
        }
        if (epOut == null && epIn == null) { log("没有 Bulk 端点，这设备不是串口"); return; }

        conn = usbManager.openDevice(d);
        if (conn == null) { log("openDevice 失败（权限没给？）"); return; }
        if (!conn.claimInterface(iface, true)) {
            log("claimInterface 失败（别的程序占着这个串口？）");
            close();
            return;
        }
        log(String.format("✅ USB 串口已打开 %s OUT=%s IN=%s",
                chip(d.getVendorId()),
                epOut == null ? "-" : String.format("0x%02x", epOut.getAddress()),
                epIn == null ? "-" : String.format("0x%02x", epIn.getAddress())));

        running = true;
        initChip();
        startRead();
        state(true);
    }

    public void close() {
        running = false;
        Thread t = readThread;
        readThread = null;
        if (t != null) t.interrupt();
        try { if (conn != null && iface != null) conn.releaseInterface(iface); } catch (Throwable ignored) {}
        try { if (conn != null) conn.close(); } catch (Throwable ignored) {}
        boolean was = conn != null;
        conn = null; iface = null; epOut = epIn = null;
        if (was) state(false);
    }

    /** Activity 销毁时调，避免 receiver 泄漏。 */
    public void release() {
        close();
        if (receiverRegistered) {
            try { ctx.unregisterReceiver(rx); } catch (Throwable ignored) {}
            receiverRegistered = false;
        }
    }

    private String chip(int vid) {
        switch (vid) {
            case 0x1a86: return "CH340/CH341";
            case 0x10c4: return "CP210x";
            case 0x0403: return "FTDI";
            case 0x067b: return "PL2303";
            default: return String.format("USB(%04x)", vid);
        }
    }

    // ==================================================================
    //  芯片初始化（协议序列照搬 nxbus（瑞希报站模拟器）Android 端的真机验证版）
    // ==================================================================
    private void initChip() {
        if (conn == null) return;
        int vid = device != null ? device.getVendorId() : 0;
        int pid = device != null ? device.getProductId() : 0;
        log(String.format("设串口参数 %d 8N1（%s VID=%04x PID=%04x）", baud, chip(vid), vid, pid));
        try {
            if (vid == 0x1a86 && pid == 0x7523) setCh340();       // 最常见的 CH340
            else if (vid == 0x1a86) setCh341();                    // CH341 / CH9102
            else if (vid == 0x10c4) setCp210x();
            else if (vid == 0x0403) setFtdi();
            else if (vid == 0x067b) setPl2303();
            else setCdcAcm();
        } catch (Throwable t) {
            log("设串口参数异常：" + t);
        }
    }

    /** 写一个 CH340 寄存器：值放 wIndex（WCH 的约定，不是 data 缓冲） */
    private int ch340Reg(int reg, int value) {
        return conn.controlTransfer(0x40, 0x9A, reg, value, null, 0, 500);
    }

    /**
     * CH340：0x1312 = 分频低 16 位，0x0F2C = 分频高字节。
     * 分频值查表（与 usb-serial-for-android 的 CH34x 驱动一致）。
     *
     * <p>⚠ 顺序不能反：必须**先** SERIAL_INIT(0xA1) 再写分频，
     * 反过来会把刚写的分频冲掉 —— 表现是"改了波特率没反应"。
     */
    private void setCh340() {
        int div;
        switch (baud) {
            case 2400:   div = 0xd901; break;
            case 4800:   div = 0x6402; break;
            case 9600:   div = 0xb202; break;
            case 19200:  div = 0xd902; break;
            case 38400:  div = 0x6403; break;
            case 57600:  div = 0xcc02; break;
            case 115200: div = 0xcc03; break;
            default:
                log("CH340 不支持 " + baud + "，按 9600 试");
                div = 0xb202;
        }
        int lo = div & 0xFFFF;
        int hi = (div >> 16) & 0xFF;
        int r0 = conn.controlTransfer(0x40, 0xA1, 0x0000, 0x0000, null, 0, 500);
        int r1 = ch340Reg(0x1312, lo);
        int r2 = ch340Reg(0x0F2C, hi);
        int r3 = ch340Reg(0x2518, 0x00C3);   // LCR: 8 数据位 / 无校验 / 1 停止位
        log("CH340 " + baud + " 分频 0x" + Integer.toHexString(div)
                + " → init=" + r0 + " reg1312=" + r1 + " reg0F2C=" + r2 + " lcr=" + r3);
    }

    /** CH341/CH9102：档位下标写进 0x1312 */
    private void setCh341() {
        int[] rates = {2400, 4800, 9600, 19200, 38400, 57600, 115200};
        int idx = -1;
        for (int i = 0; i < rates.length; i++) if (rates[i] == baud) idx = i;
        if (idx < 0) { log("CH341 不支持 " + baud); return; }
        int r0 = conn.controlTransfer(0x40, 0xA1, 0x0000, 0x0000, null, 0, 500);
        int r1 = conn.controlTransfer(0x40, 0x9A, 0x1312, 0xC2C1, new byte[]{(byte) idx, 0x00}, 2, 500);
        int r2 = conn.controlTransfer(0x40, 0x9A, 0x2518, 0x00C3, null, 0, 500);
        conn.controlTransfer(0x40, 0xA1, 0x501F, 0xD90A, null, 0, 500);
        log("CH341 " + baud + " 档位 idx=" + idx + " → init=" + r0 + " reg=" + r1 + " lcr=" + r2);
    }

    /** CP210x：vendor 0x1E 写 4 字节分频（48MHz / baud），再 0x03 设 8N1 */
    private void setCp210x() {
        int div = 48000000 / Math.max(1, baud);
        byte[] d = new byte[]{(byte) (div & 0xff), (byte) ((div >> 8) & 0xff),
                              (byte) ((div >> 16) & 0xff), (byte) ((div >> 24) & 0xff)};
        int r1 = conn.controlTransfer(0x41, 0x1E, 0, 0, d, 4, 500);
        int r2 = conn.controlTransfer(0x41, 0x03, 0x0800, 0, null, 0, 500);   // 8N1
        conn.controlTransfer(0x41, 0x00, 0x0001, 0, null, 0, 500);            // IFN_ENABLE
        log("CP210x 分频 " + div + " → baud=" + r1 + " lcr=" + r2);
    }

    /** FTDI：0x03 写分频（3MHz / baud），0x04 写 8N1 */
    private void setFtdi() {
        int div = 3000000 / Math.max(1, baud);
        int value = div & 0x3FFF;
        int index = (div >> 14) & 0x03;
        int r1 = conn.controlTransfer(0x40, 0x03, value, index, null, 0, 500);
        int r2 = conn.controlTransfer(0x40, 0x04, 0x0008, 0, null, 0, 500);
        log("FTDI 分频 " + div + " → baud=" + r1 + " line=" + r2);
    }

    /** PL2303：0x20 写 7 字节 line coding（必须是 vendor 型 0x21） */
    private void setPl2303() {
        byte[] d = new byte[7];
        d[0] = (byte) (baud & 0xff); d[1] = (byte) ((baud >> 8) & 0xff);
        d[2] = (byte) ((baud >> 16) & 0xff); d[3] = (byte) ((baud >> 24) & 0xff);
        d[4] = 0; d[5] = 0; d[6] = 8;
        int r = conn.controlTransfer(0x21, 0x20, 0, 0, d, d.length, 500);
        log("PL2303 设置 " + baud + " 8N1 → " + r);
    }

    /** CDC-ACM 标准设备 */
    private void setCdcAcm() {
        byte[] d = new byte[7];
        d[0] = (byte) (baud & 0xff); d[1] = (byte) ((baud >> 8) & 0xff);
        d[2] = (byte) ((baud >> 16) & 0xff); d[3] = (byte) ((baud >> 24) & 0xff);
        d[4] = 0; d[5] = 0; d[6] = 8;
        int r1 = conn.controlTransfer(0x21, 0x20, 0, 0, d, d.length, 1000);
        int r2 = conn.controlTransfer(0x21, 0x22, 0x0003, 0, null, 0, 500);
        log("CDC 设置 " + baud + " 8N1 → line=" + r1 + " ctrl=" + r2);
    }

    // ==================================================================
    //  读写
    // ==================================================================

    /** 往串口写。返回实际写出的字节数，<0 表示失败。 */
    public int write(byte[] data) {
        UsbDeviceConnection c = conn;
        UsbEndpoint e = epOut;
        if (c == null || e == null || data == null || data.length == 0) return -1;
        int off = 0;
        while (off < data.length) {
            int n = c.bulkTransfer(e, data, off, data.length - off, 1000);
            if (n <= 0) return off > 0 ? off : n;
            off += n;
        }
        return off;
    }

    private void startRead() {
        if (epIn == null) { log("没有 Bulk IN 端点 —— 只能发不能收"); return; }
        Thread old = readThread;
        if (old != null && old.isAlive()) return;

        readThread = new Thread(new Runnable() {
            @Override public void run() {
                byte[] buf = new byte[4096];
                long total = 0;
                while (running && conn != null) {
                    try {
                        int n = conn.bulkTransfer(epIn, buf, buf.length, 500);
                        if (n > 0) {
                            byte[] d = new byte[n];
                            System.arraycopy(buf, 0, d, 0, n);
                            total += n;
                            // 这里才是和原实现的区别：原版读到了什么都不做，
                            //   我们立刻回调出去，让桥广播给客户端。
                            Listener l = listener;
                            if (l != null) l.onData(d);
                            if (total >= 1024 || n >= buf.length) {
                                Log.i(TAG, "USB 累计收到 " + total + " 字节");
                            }
                        }
                    } catch (Throwable t) {
                        if (running) log("串口读异常: " + t);
                        break;
                    }
                }
            }
        }, "usb-rx");
        readThread.start();
    }
}
