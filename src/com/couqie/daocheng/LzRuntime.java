package com.couqie.daocheng;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * 凑企鹅导程屏的**运行时引擎** —— 把原来靠 shell 脚本 + 容器做的那套搬进 App。
 *
 * 对应原来 `lz-start.sh` 的 7 步，这里做了 1/3/4/5/7（第 6 步"起桥"整个不要：
 * 原来是把帧缓冲编成 JPEG 经 WebSocket 推给浏览器，App 里**直接读帧缓冲画**）。
 *
 * 关键结论（都是真机/WSL 实测出来的，不是推断）：
 *   · 安卓 App **不能** exec 自己私有目录里的文件（SELinux，targetSdk≥29）
 *     → 需要 exec 的两个文件（armel 加载器、固件主程序）放进 APK 的 lib/armeabi-v7a/
 *   · 安卓**没有可写的 /tmp** → 垫片用改造版，共享内存目录由 LZSHM_DIR 指到 App 私有目录
 *   · 安卓没有 `/tmp/.qtvfb_mouse-0` → 真实 ftok 会失败，所以垫片里拦了 ftok 改成
 *     "按路径字符串算 djb2 稳定 key"；App 侧用**同一个算法**算出该建到哪个文件名
 *   · 伪串口原来用 socat 建 PTY，安卓没有 socat → 实测**普通文件也能顶替**
 */
public class LzRuntime {

    private static final String TAG = "LzRuntime";

    /**
     * `mmap` 的 MAP_ANONYMOUS 标志位，字面量 0x20。
     *
     * 【为什么不用 `android.system.OsConstants.MAP_ANONYMOUS`】（实测踩的坑）
     *   本机是 Android 9（rk356x_box_32），它的 `core-libart.jar` 里
     *   **没有 `MAP_ANONYMOUS` 这个字段**（实测：PROT_READ / PROT_WRITE / MAP_PRIVATE /
     *   MAP_FIXED 都在，唯独 MAP_ANONYMOUS / MAP_ANON / MAP_NORESERVE 缺失）。
     *   于是 `sget android/system/OsConstants->MAP_ANONYMOUS:I` 一执行就抛
     *   `NoSuchFieldError`，`canMapAt()` 被 catch 兜住后恒定返回 false ——
     *   表现出来就是「明明内核允许低地址映射，App 却弹『跑不起来：内核限制』」。
     *
     *   把这个常量换成字面量之后，`canMapAt()` 才真正能分辨"内核禁止"和"能映射"。
     *   值取自 Linux `asm-generic/mman-common.h`，与 Android 官方定义一致，不随 API 版本变。
     *
     *   教训：判据函数里引用的隐藏常量，先用探针确认它在目标系统上真的存在，
     *   否则整个判据会静默失效（catch 吞掉异常 → 永远 false → 误报）。
     */
    private static final int MAP_ANONYMOUS_SAFE = 0x20;

    // ==================================================================
    //  android.system.Os 反射句柄（为了 Android 4 兼容）
    // ==================================================================
    /**
     * 为什么不能直接写 {@code android.system.Os.mmap(...)}：
     * 那个类**API 21 才有**。Dalvik 在加载/验证本类的方法时就要解析它，
     * Android 4 上会直接 {@code NoClassDefFoundError} —— 而且是加载期就炸，
     * 连方法体里的 {@code if (SDK_INT >= 21)} 都轮不到执行。
     *
     * <p>反射把类型引用变成字符串，老系统上那个类永远不会被触碰。
     * 拿不到（= 老系统）时这些句柄为 null，调用方走 {@code *Legacy} 分支。
     */
    private static final java.lang.reflect.Method M_MMAP, M_MUNMAP, M_SYMLINK;

    /** PROT_READ | PROT_WRITE —— 内核 ABI 固定值，不需要 OsConstants。 */
    private static final int PROT_RW = 0x1 | 0x2;
    /** MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED —— 同上，内核 ABI 固定值。 */
    private static final int MAP_FLAGS = 0x2 | MAP_ANONYMOUS_SAFE | 0x10;

    static {
        java.lang.reflect.Method mm = null, mu = null, sy = null;
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            try {
                Class<?> os = Class.forName("android.system.Os");
                mm = os.getMethod("mmap", long.class, long.class, int.class, int.class,
                        java.io.FileDescriptor.class, long.class);
                mu = os.getMethod("munmap", long.class, long.class);
                sy = os.getMethod("symlink", String.class, String.class);
            } catch (Throwable ignored) {
                // 拿不到就全部按老系统处理
            }
        }
        M_MMAP = mm;
        M_MUNMAP = mu;
        M_SYMLINK = sy;
    }

    /**
     * 屏尺寸：**固定 1920 × 540**。
     *
     * 约定：一律按 540（lz 屏型）——
     *   所以 480 / 720 这两档**已经拆掉**了（它们只存在过十几个小时，是我自作主张按固件分的）。
     *   现在不管选哪套固件、配置里写什么屏型，建屏一律 1920x540，底图按 540 摆。
     *
     * ⚠ 为什么以前要分高度：14 套固件里，388 / 229 / jiading / pudong 的**原始画布**确实不是 540。
     *用户要的是"在这块屏上按 540 显示"，不是"按它们原来那块屏的高度显示"，
     *   所以高度以用户为准，固定 540。
     */
    public static final int SHM_W = 1920;
    public static final int SHM_H_LZ = 540;
    /** 下面两个只是历史留名（有些老注释还提到），**不再参与任何计算**。 */
    @Deprecated public static final int SHM_H_PD = 480;
    @Deprecated public static final int SHM_H_TJ = 360;
    @Deprecated public static final int SHM_H_720 = 720;

    /**
     * 按屏型代码取高度。
     *
     * 约定：一律按 540（lz 屏型）→ **不再有 480 / 720 两种高度**，
     *   不管配置里写 pd / tj / 什么，一律按 540 建屏；屏型字段照写进 config（固件自己会读）。
     */
    public static int heightOf(String screenType) {
        return SHM_H_LZ;
    }

    // ==================================================================
    //  固件清单（新增：提供的 "liuzhou合并" 全套固件）
    // ==================================================================
    /**
     * 可选固件。**顺序就是下拉框里的顺序**。
     *
     * 每一项 = { 固件目录名, 界面上的名字, 画面高度 }。
     *
     * 为什么固件目录按"名字"建、不按顺序号建：
     *   · 从 APK 的 lib/armeabi-v7a/fw/ 解出来的是 `libfw-<目录名>.so`，
     *     **换顺序、加固件都不会串位**（按序号命名的话，删一个就全错位）；
     *   · assets 里每个固件一个目录 `<目录名>/`，并保留硬盘上原包的目录结构
     *     （`system/` 素材、`sd/picture/` 里的图）—— 以后要真机拷 SD 卡也能直接对应。
     *
     * 目录名**只用 ASCII**：armel 固件是 GBK 程序，路径里带中文容易出事；
     * 界面上的中文名字放在第二个字段里。
     */
    /**
     * 内置固件已经彻底移除：固件改由用户导入「官方更新包」提供。
     *
     * <p>导入的包是官方那种结构（rar/zip 解出来的目录）：
     * <pre>
     *   liuzhou/system/pic-liuzhou388
     *   liuzhou/system/config.txt
     *   liuzhou/system/picture/*.png
     *   liuzhou/sd/picture/、liuzhou/sd/video/
     * </pre>
     * 解析和落盘见 {@link FwImporter}。
     */
    public static final String[][] FIRMWARES = new String[0][];

    /** 没有内置固件，所以不存在"默认固件"。保留这个名字只为兼容旧设置里可能存着的值。 */
    public static final String DEFAULT_FIRMWARE = "";

    /** 界面显示的名字（下拉框用）—— 现在由已导入固件列表动态给出。 */
    public static String[] firmwareLabels() {
        return new String[0];
    }

    /** 某个固件名是不是有效（防设置里存了个已经删掉的名字）。 */
    public static boolean isKnownFirmware(String name) {
        return name != null && !name.isEmpty();
    }

    /** 固件标识 → 界面上显示的名字（给状态/日志用）。 */
    public static String firmwareLabel(String name) {
        return name == null || name.isEmpty() ? "（未导入固件）" : name;
    }

    /** 画面高度。固定 540。 */
    public static int firmwareHeight(String name) { return SHM_H_LZ; }
    /** QVFb 头长度（与 lzshm.py / 固件 / 桥一致）。 */
    public static final int QVFB_DATA_OFFSET = 1084;

    /** 固件 ftok 的那个"鼠标管道"路径。安卓上这个文件不存在，但垫片已改成按字符串算 key。 */
    private static final String QVFB_PIPE = "/tmp/.qtvfb_mouse-0";
    /** Qt 用 'b' 当 proj_id（见 lzshm.py 的 ord("b")）。 */
    private static final int QVFB_PROJ = 'b';

    private final Context ctx;
    private final File root;        // App 私有根：把整个运行环境摊在这儿
    /**
     * 两块屏各一个固件进程：下标 0 = 前屏(QP)，1 = 侧屏(CP)。
     *
     * 为什么是"同一份固件跑两遍"而不是两个不同的二进制：
     *   `pic-liuzhou332` 和 `pic-liuzhou332-cp` **只差 5 个字节**（实测 cmp -l），
     *   而且那 5 个字节全是字符串 —— `/home/canrun/config.txt`→`config.cp`、
     *   `/dev/ttymxc1`→`ttymxc2`、`/dev/ttymxc3`→`ttymxc4`。
     *   这三样**恰好全是本 App 用环境变量控制的**（配置文件靠目录内容、
     *   串口靠 LZ_TTYMAP），所以不需要第二份固件：**同一个文件跑两个实例**，
     *   给不同的 QWS_DISPLAY / LZ_TTYMAP 即可。
     */
    private final Process[] fwProc = new Process[2];

    /** 两块屏各一个启动标志（数组元素是 final，只能逐个记）。 */
    private int fwCount = 0;
    /** 当前屏高（由屏型决定，默认柳州 540）。 */
    /**
     * 每块屏的画面高度：下标 0 = 前屏，1 = 侧屏。
     *
     * 现在**两块都是 540**（约定：一律按 540（lz 屏型）），这个数组留着只是为了
     *   不破坏按屏取高度的写法；setScreenType 现在忽略参数、一律给 540。
     */
    private final int[] shmH = { SHM_H_LZ, SHM_H_LZ };

    /**
     * 屏类型 → 画面高度。**每块屏各一份**。
     *
     * 现在**两块都是 540**（约定：一律按 540（lz 屏型）），这个数组留着只是为了
     *   不破坏按屏取高度的写法；setScreenType 现在忽略参数、一律给 540。
     */
    public void setScreenType(int disp, String t) { this.shmH[disp] = heightOf(t); }

    /** 单屏时代的调用点（只设第一块）。 */
    public void setScreenType(String t) { setScreenType(0, t); }
    public int shmHeight() { return shmH[0]; }

    public int shmHeight(int disp) { return shmH[disp]; }
    public int shmWidth()  { return SHM_W; }

    public LzRuntime(Context c) {
        this.ctx = c.getApplicationContext();
        this.root = new File(ctx.getFilesDir(), "lz");
    }

    /**
     * 设置（SharedPreferences）。
     *
     * ⚠ 名字 `"lz"` 必须与 `MainActivity.PREF` 一致 —— 那边是 private 常量，没法直接引，
     *   改名字时**两处都要改**（这里 + MainActivity:50），否则设置读不到、写不进。
     *
     * 懒加载：LzRuntime 在 bootWorker 之前就构造好了，那时读 prefs 也可以，
     *   但没必要提前占用 —— 而且放进构造函数里会让单测（不启 Context 的场景）不好写。
     */
    private android.content.SharedPreferences prefs() {
        if (prefs == null) prefs = ctx.getSharedPreferences("lz", Context.MODE_PRIVATE);
        return prefs;
    }

    private android.content.SharedPreferences prefs;

    public File root()        { return root; }
    public File shmDir()      { return new File(root, "shm"); }
    public File semDir()      { return new File(root, "sem"); }
    public File homeDir()     { return new File(root, "home"); }
    public File qtDir()       { return new File(root, "qt"); }
    public File rootfsDir()   { return new File(root, "rootfs"); }
    public File runDir()      { return new File(root, "run"); }

    /** 临时目录 —— LZPREFIXMAP 里 {@code /tmp} 就映射到这里。 */
    public File tmpDir()      { return new File(root, "tmp"); }



    /**
     * **第 `disp` 块屏自己的"运行时生成目录"**（`route` / `busstop_picture`）。
     *
     * <h3>新增：为什么这两类目录必须按屏分开</h3>
     * 已知问题：「**上屏总是定格在第一屏，切站不变；但每次传进来的线路名都是对的**」。
     * 从两块屏的固件日志里读出了完整机制（不是推断，见下）：
     *
     * <pre>
     *   前屏收到线路数据 → rm -rf ~/route/bashi_sh/*.txt → 写入新站名表
     *   侧屏同时也收到   → rm -rf ~/route/bashi_sh/*.txt → 把前屏刚写的删了
     *                                ↑
     *                 前屏此刻正走 initial_zongzhan 去读 → 读到【空】
     *                                ↓
     *        gonggong.line_xl_c=;  up_all_station=0;  zhanxu_type=0xffffffff
     *                                ↓
     *                  draw kaiji（退回开机页）→ 停在第一屏再也不动 ✗
     * </pre>
     *
     * 日志实证：两块屏对**同一批路径**发 rm，而且**计数不一样**
     * （`route/bashi_sh/*.txt` 前屏 6 次 / 侧屏 4 次）—— 典型的一方把另一方的文件清掉了。
     *
     * <h3>为什么"分开"是对的，而不是破坏了原设计</h3>
     * · 这两类目录正是 {@link #clearGeneratedDirs()} 认定的**固件生成物**，
     *   本来就该每块屏各一份；
     * · 两块屏画的内容本来就不同（前屏宣传页/线路名，侧屏站名表），
     *   共用一个目录只会互相覆盖；
     * · 参考实现（`lzscreensim/run.sh`）两块屏也共享 `HOME=/home/canrun`，
     *   它没出问题只是**时序上没撞上**（写普通文件是瞬时的，而 PTY 是阻塞写、
     *   两块屏消费节奏不同）—— 不是它做对了，是它运气好。
     *
     * <h3>⚠ 只分这两个目录，其余仍然共享</h3>
     * 字体（13MB）、图片素材、`config.txt`/`config.cp` 继续共用 `home/` ——
     * 不用复制大文件，改动面最小。真正会互相踩的就是"收到数据 → 清目录 → 重写"这条路。
     */
    public File genDirFor(int disp, String name) {
        File base = (disp == 0) ? homeDir() : new File(root, "home_cp");
        File dir = new File(base, name);

        // 侧屏的两个运行目录**主动建出来**（防御性，理据见下）。
        //
        // 【为什么要有这一步】垫片的 lz_side_screen_config() 会把侧屏的
        //     /home/canrun/route/        → /home/canrun_cp/route/
        //     /home/canrun/busstop_picture/ → /home/canrun_cp/busstop_picture/
        //   改写过去。而 open(O_CREAT) **不会自动创建中间层目录** ——
        //   如果 /home/canrun_cp 这条链上任何一层不存在，改写后的写操作就会失败。
        //
        // 【为什么判断它"可能就是侧屏刷不进去的原因"是**未证实**的】
        //   ⚠ 必须写清楚：我并没有在真正的垫片环境里复现过这一点。
        //   模拟器用的是 socat + 真实 /home/canrun，**根本没加载 liblzipc.so**，
        //   所以在那里设 LZ_SCREEN_SIDE=1 是空操作，做不出这个场景。
        //   这一步加在这里的理由是"有它不会错、缺它可能出错"，属于**兜底**，
        //   不是已经定位到的根因。真因要等活动屏上抓 logcat 才能确认。
        //
        // 【为什么加在 genDirFor()】它是侧屏这两条路径的**唯一出口**
        //   （LZPREFIXMAP 的构造、clearGenerated() 都经过它），
        //   在这一处 mkdirs 两边同时覆盖，不用各改一次、也不会漏。
        //   前屏不在这里建：前屏用 home/，由 homeDir().mkdirs() 统一建。
        if (disp != 0) {
            boolean ok = dir.mkdirs();
            if (ok) {
                Log.i(TAG, "侧屏目录已创建: " + dir.getAbsolutePath());
            } else if (!dir.isDirectory()) {
                Log.e(TAG, "✗ 侧屏目录建不出来: " + dir.getAbsolutePath()
                        + "（侧屏写入会失败）");
            }
        }
        return dir;
    }

    /** 第 `disp` 块屏的配置文件：第 0 块 config.txt、第 1 块 config.cp。 */
    public File configFile(int disp) {
        return new File(homeDir(), disp == 0 ? "config.txt" : "config.cp");
    }

    public File configFile()  { return configFile(0); }

    /**
     * 第 `disp` 块屏**自己的**波特率状态文件。
     *
     * 为什么必须每块屏一份（查清的根因，有实测证据）
     *
     * 【现象】两块屏收的串口字节**完全相同**（fakeA 与 fakeC 的 md5 都是
     *   04cf3e584464bce0935b7c5304f01f15），但侧屏(CP)的竖排站名列表、
     *   以及固件自己拼的「首末班 / 服务时间」那一行，**全是错字**；
     *   而前屏(QP)画的是宣传图，看不出问题。
     *
     * 【根因】`baund.txt` 被两块屏**共享**，而它是**可变的运行状态**：
     *   固件启动时会做"自动识别波特率"(analyrenweiganyu_baund / writebaund /
     *   set_baundflag)，把结果**写回**这个文件，并置 `guding_flag=1`（= 已固定，
     *   以后不再听 config.txt）。实测到的日志：
     *       前屏 fw.log  : baund_guding_flag=0x0; baund=19200   ← 读到了配置值
     *       侧屏 fw_cp.log: baund_guding_flag=0x1; baund=9600    ← 读到了被写坏的值
     *   轮询实测（把文件重置成 19200 后启动 App）：
     *       t=0s  baund=[19200]  固件进程数=1
     *       t=2s  baund=[9600]   固件进程数=3    ← 固件一起来就改成 9600
     *   于是**谁后启动谁读到 9600**。波特率判错 → 固件的分帧/超时判据错一倍
     *   → 从串口流里取字符串时**起始偏移错位** → GBK 双字节错位配对 → 乱码。
     *
     * 【为什么表现成"有的对有的错"】错位是**位置相关**的：
     *   · 短、定长、位置固定的串（「130路」「50216666」「首」「末」「A --> B」）
     *     错位后仍可能碰回对齐 → 看着正常；
     *   · 长、不定长的串（竖排站名、固件拼的「首末班」那一行）一旦错位就一路错下去。
     *
     * 【修法】给每块屏一个**独立的** baund.txt，靠垫片已有的 LZPREFIXMAP
     *   精确路径映射实现（不改固件、不改垫片）。两块屏从此各读各写的，
     *   谁都不会污染谁。见 {@link #startFirmware(int)} 里 LZPREFIXMAP 的构造。
     */
    public File baundFileFor(int disp) {
        // 第 0 块仍用原来的 home/baund.txt（单屏时代的路径，保持兼容）；
        // 第 1 块用 home/baund.cp.txt（与 config.txt / config.cp 的命名风格一致）。
        return new File(homeDir(), disp == 0 ? "baund.txt" : "baund.cp.txt");
    }

    /**
     * 需要 exec 的文件（libldlinux.so / libcanary.so / 全部 libfw-*.so）。
     *
     * <p>回退到 {@code nativeLibraryDir}。
     *
     * <p>中途试过「放 assets/fw、解压到私有目录再 exec」，那是为了让纯 64 位的小米15 能装。
     * 结果把实际使用的小米平板5 搞坏了 —— 原因是 **Android 10（API 29）起，
     * SELinux 禁止 untrusted_app 执行 app_data_file**（也就是 /data/data/<pkg>/ 下的文件），
     * 固件解压到 files/lz/fw/ 再 execve 直接 EACCES，表现就是"固件起不来、屏幕点不亮"。
     *
     * <p>而 APK 自带的 {@code lib/armeabi-v7a} 解出来落在 {@code /data/app/<pkg>/lib/arm/}，
     * 标签是 {@code apk_data_file} 而不是 {@code app_data_file}，**系统明确允许 exec** ——
     * 这是 Android 官方支持的 native 库加载路径，从 API 1 到今天都没变。
     *
     * <p>V8H 之所以之前用 assets 方案也能跑，是因为它是 Android 9（没有那条限制）；
     * 小米15 那天能跑是因为手动把 SELinux 设成了 Permissive。这两种都不该是常态。
     */
    public File libDir()      { return new File(ctx.getApplicationInfo().nativeLibraryDir); }

    // ==================================================================
    // ① lzFtok —— 必须与垫片里的 ftok() **逐位一致**
    // ==================================================================
    /**
     * 复刻垫片里拦截后的 ftok：djb2 哈希路径字符串，再拼 proj_id。
     *
     * ⚠ 三个必须对齐的细节（错一个 key 就对不上，屏就黑了）：
     *   ① 初始值 5381，每步 `h = h*33 + c`；
     *   ② **按 32 位无符号回绕**（armel 上 `unsigned long` 是 32 位）；
     *   ③ 结果 = `((h & 0xffff) << 8) | (proj_id & 0xff)`。
     */
    public static int lzFtok(String path, int projId) {
        int h = 5381;
        for (int i = 0; i < path.length(); i++) {
            h = h * 33 + (path.charAt(i) & 0xFF);   // Java int 本身就是 32 位回绕
        }
        return ((h & 0xFFFF) << 8) | (projId & 0xFF);
    }

    /**
     * 第 `disp` 块屏对应的 Qt 管道路径。
     *
     * Qt 的 QVFb 驱动用 `/tmp/.qtvfb_mouse-<N>` 区分第 N 块屏（见 lzscreensim/run.sh：
     * CP 那句是 `qvfb_shm.create(pipe="/tmp/.qtvfb_mouse-1")`）。
     * 共享内存的 key = ftok(这个路径, 'b')，所以**换个路径就等于换了块屏**。
     */
    public static String qvfbPipe(int disp) {
        return "/tmp/.qtvfb_mouse-" + disp;
    }

    /** 第 `disp` 块屏在 shm 目录里的文件名（8 位十六进制）。 */
    public String shmFileName(int disp) {
        return String.format("%08x", lzFtok(qvfbPipe(disp), QVFB_PROJ));
    }

    /** 前屏（disp=0）的文件名 —— 单屏时代的调用点继续用它。 */
    public String shmFileName() { return shmFileName(0); }

    // ==================================================================
    // ② 首启解包：assets → 私有目录
    // ==================================================================
    public interface Progress { void onProgress(String what, int percent); }

    private static final String VER_FILE = ".unpacked_version";

    /**
     * 关键运行文件在不在 —— 用来判断「版本号没变但环境其实是残的」。
     *
     * <p>只查最要紧的那几个（缺了必然起不来），不做全量比对：全量比对要遍历几千个文件，
     * 每次启动都做太慢。
     *
     * <p>固件回退到 nativeLibraryDir 之后，libldlinux.so 不再由解压产生，
     * 所以这里**不检查它**（它由 APK 的 lib/ 提供，系统保证存在）。
     * 只查 assets 解压出来的那几样。
     */
    private boolean keyRuntimeFilesPresent() {
        String[] must = {
                "rootfs/liblzipc.so",        // 垫片
                "rootfs/lib/libc.so.6",      // glibc
                "qt/lib/libQtGui.so.4.8.5",
                "qt/lib/libQtCore.so.4.8.5",
        };
        for (String p : must) {
            if (!new File(root, p).isFile()) {
                Log.w(TAG, "关键文件缺失: " + p);
                return false;
            }
        }
        return true;
    }

    /**
     * 把 assets 里的运行环境摊到私有目录。已解过且版本一致就跳过（省首启时间）。
     *
     * ⚠ 这是**只覆盖、不删除**的：包里删掉的文件不会从设备上消失。
     *   （所以 home/picture 的补齐单独由 {@link #ensurePictureAssets()} 负责，每次启动都查。）
     *
     * @return 是否真的解包了
     */
    public boolean unpackIfNeeded(String version, Progress cb) throws IOException {
        int missed = 0;
        File ver = new File(root, VER_FILE);
        if (ver.exists()) {
            String have = readText(ver).trim();
            if (version.equals(have)) {
                // 版本号相同不代表一定完整 —— 必须再验关键文件。
                //
                //   踩过的坑：固件从 lib/armeabi-v7a 挪到 assets/fw/ 之后，
                //   已经装过旧版的设备磁盘上没有 fw/ 目录，而版本号没变 ⇒ 这里直接跳过，
                //   后面的启动就报「缺少 .../lz/fw/libldlinux.so、固件没起来」，
                //   界面上只看到企鹅 booting、永远进不去。
                //   ⇒ 关键文件不在就强制重铺一遍（只覆盖、不删除，安全）。
                if (keyRuntimeFilesPresent()) {
                    Log.i(TAG, "运行环境已是 " + version + "，跳过解包");
                    if (cb != null) cb.onProgress("运行环境已就绪", 100);
                    return false;
                }
                Log.w(TAG, "版本号是 " + version + " 但关键文件缺失，强制重新铺一次");
            } else {
                Log.i(TAG, "运行环境版本变了（" + have + " → " + version + "），重新解包");
            }
        }
        root.mkdirs();
        AssetManager am = ctx.getAssets();
        List<String> all = new ArrayList<>();
        collect(am, "", all, false);
        if (cb != null) cb.onProgress("发现 " + all.size() + " 个文件", 0);
        int n = 0;
        for (String p : all) {
            File dst = new File(root, p);
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            // 取不到的**不许静默跳过**：打 E 日志、记 history.log。
            //   （上一版"底图全没、界面一点提示都没有"，就是静默跳过害的。）
            if (!copyAssetSafe(am, p, dst)) {
                missed++;
                Log.e(TAG, "解包失败（这个文件没铺出来）: " + p);
            }
            n++;
            if (cb != null && (n % 40 == 0 || n == all.size())) {
                cb.onProgress("解包 " + n + "/" + all.size(), n * 100 / Math.max(1, all.size()));
            }
        }
        writeText(ver, version);
        Log.i(TAG, "解包完成：" + n + " 个文件 → " + root + (missed > 0 ? "（其中 " + missed + " 个没铺出来）" : ""));
        if (missed > 0) appendHistory("解包有 " + missed + " 个文件没铺出来");
        applyFirmwareConfig();
        return true;
    }

    /**
     * 按**当前固件**把 `home/config.txt` / `config.cp` 的第 1~3 行改成它原包的样子。
     *
     * <h3>已知问题：「388 左侧的『投诉电话』四个字变成了 0,0」</h3>
     *
     * 根因：`assets/home/config.txt` 是**青浦那一套**的模板，所有固件共用：
     * <pre>
     *   模板（青浦）        388 原包
     *   第1行 jqgj,,hs,19200   bsgj,,,
     *   第2行 lz,qp,1,1;       lz,qp,1,1
     *   第3行 7,5,3;5         7          ← 只有一个亮度值，多出来的三段它当成别的字段
     *   第4行 （空）           （空）
     *   第5行 青浦巴士;投诉电话;69220747;   （空）
     * </pre>
     * 388 拿到青浦那份，第 3 行多两个亮度段 → 它把多出来的值当内容画在"投诉电话"那个位置
     * → 屏上就是 **`0,0`**。
     *
     * 做法：**只用 `assets/home/config.<固件>.txt` 的前 3 行**去覆盖当前 config 的前 3 行，
     * 其余行（尤其第 5 行的公司名/投诉电话/号码 —— 那是 App 的「公司」设置写进去的）
     * **一个字都不动**。
     *
     * ⚠ 只有**确实存在** `config.<固件>.txt` 时才动（现在只有 388 有）。
     *   其它固件（332/349…）保持原样，行为完全不变。
     */
    private void applyFirmwareConfig() {
        try {
            // 配置模板不再内置 —— 改从导入的官方更新包读取
            // （<root>/fw/<fw>/system/config.txt）。
            File tplFile = new File(new File(new File(root, "fw"), fw), "system/config.txt");
            if (!tplFile.isFile()) return;
            String tpl;
            try {
                FileInputStream in = new FileInputStream(tplFile);
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
                in.close();
                tpl = new String(bo.toByteArray(), "UTF-8");
            } catch (Throwable noTpl) {
                Log.w(TAG, "读导入包 config.txt 失败，保持现有 config 不变: " + noTpl);
                return;
            }
            String[] tl = tpl.replace("\r", "").split("\n", -1);
            for (int disp = 0; disp < 2; disp++) {
                File f = configFile(disp);
                if (!f.exists()) continue;
                List<String> lines = new ArrayList<>();
                for (String s : readText(f).replace("\r", "").split("\n", -1)) lines.add(s);
                // 只覆盖前 3 行（第1行公司/协议/波特率、第2行屏类型、第3行亮度）
                boolean changed = false;
                for (int i = 0; i < 3 && i < tl.length; i++) {
                    String want = tl[i];
                    // 第 1 行：公司代码/协议/波特率由 writeConfig 随后会按设置再改一次，
                    //   这里只保证"段数别多"（388 原包是 `bsgj,,,` 三段）
                    if (i == 0) continue;   // 第 1 行交给 writeConfig，别打架
                    if (i < lines.size()) {
                        if (!want.equals(lines.get(i))) { lines.set(i, want); changed = true; }
                    } else {
                        while (lines.size() < i) lines.add("");
                        lines.add(want); changed = true;
                    }
                }
                if (changed) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < lines.size(); i++) { if (i > 0) sb.append('\n'); sb.append(lines.get(i)); }
                    writeText(f, sb.toString());
                    Log.i(TAG, "屏" + disp + " config 已按固件「" + fw + "」对齐：第2行="
                            + (lines.size() > 1 ? lines.get(1) : "") + "  第3行="
                            + (lines.size() > 2 ? lines.get(2) : ""));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "按固件对齐 config 失败（不影响运行）: " + t);
        }
    }

    /**
     * `assets/home/picture/` 里的**文件名清单**（只有文件名，不带目录）。
     *
     * 为什么需要它：aapt 打出来的 APK **没有目录条目**，`AssetManager.list("home/picture")`
     * 会返回空数组（而 `open` 单个文件是好的）。所以不能靠 list 枚举，只能点名。
     * 这份清单由 `tools/stage-firmware.js` 在摆素材时**自动写进本文件**
     * （见脚本里"写清单"那一段）—— 换素材就重跑脚本 + 重新编译，别手改。
     */
    /**
     * 素材不再内置 —— 底图改由导入的官方更新包提供
     * （{@code <root>/fw/<fw>/system/picture}），本清单已作废，保留空数组占位。
     */
    private static final String[] PICTURE_MANIFEST = {
    };

    /**
     * 给 Qt 库建**运行时别名软链**。
     *
     * 为什么需要：固件 NEEDED 的是**带 E** 的名字（libQtGuiE.so.4），
     * 而 QtGui 自己 NEEDED 的是**不带 E** 的名字（libQtNetwork.so.4 / libQtCore.so.4）——
     * 同一个文件要两个名字。
     *
     * 为什么不在打包时就建软链：**aapt 会把软链展开成副本**，白白多占约 16MB
     * （11.7×2 + 3.6×2 + 1.1×2）。所以 assets 里只放 3 个实体，别名在这里建。
     */
    public void linkQtAliases() {
        File lib = new File(qtDir(), "lib");
        String[][] pairs = {
                {"libQtGui.so.4.8.5",     "libQtGuiE.so.4"},
                {"libQtGui.so.4.8.5",     "libQtGui.so.4"},
                {"libQtCore.so.4.8.5",    "libQtCoreE.so.4"},
                {"libQtCore.so.4.8.5",    "libQtCore.so.4"},
                {"libQtNetwork.so.4.8.5", "libQtNetworkE.so.4"},
                {"libQtNetwork.so.4.8.5", "libQtNetwork.so.4"},
        };
        for (String[] p : pairs) {
            File real = new File(lib, p[0]);
            File alias = new File(lib, p[1]);
            if (!real.exists()) { Log.w(TAG, "别名跳过（实体不在）: " + p[0]); continue; }
            if (alias.exists()) continue;
            if (makeSymlink(real.getName(), alias.getAbsolutePath())) {
                Log.i(TAG, "别名: " + p[1] + " -> " + p[0]);
            } else {
                // 软链建不了就退化成硬拷贝（多占空间但一定能跑）
                try {
                    copyFileSimple(real, alias);
                    Log.w(TAG, "软链失败，改用拷贝: " + p[1]);
                } catch (Exception e2) {
                    Log.e(TAG, "别名彻底失败: " + p[1] + " " + e2);
                }
            }
        }
    }

    // ==================================================================
    //  给 glibc 打「禁用 clone3」补丁
    // ==================================================================
    /**
     * 让 32 位 glibc 不再用 {@code clone3} 建线程，改回老的 {@code clone}。
     *
     * <h3>非做不可的原因（实测对比两台机器）</h3>
     * <pre>
     *   V8H（ZTE S100V8H，Linux 4.19）：
     *     内核没有 clone3 ⇒ glibc 自动走老 clone ⇒ 不碰 MADV_GUARD ⇒ 正常出画面
     *
     *   小米15（Android 17，Linux 6.1）：
     *     有 clone3 ⇒ glibc 走新路径，strace 抓到的链条是：
     *       madvise(addr, 4096, 0x66)         = -1 EINVAL
     *         （0x66=102=MADV_GUARD_INSTALL，Linux 6.12 才引入，6.1 内核不认）
     *       mprotect(low, 4096, PROT_NONE)    = 0   ← glibc 回退设栈守卫
     *       mprotect(mid, 4096, PROT_NONE)    = 0   ← 但位置算到了栈中间
     *       clone3(stack = mid - 0x90)        = tid
     *       SIGSEGV { si_code=SEGV_ACCERR, si_addr=mid }   ← 新线程一启动就撞守卫
     * </pre>
     * 也就是说：**崩溃跟画面、跟帧缓冲、跟串口都没关系，纯粹是 glibc 2.43
     * 的线程栈守卫机制用了一个 Android 6.1 不支持的内核特性。**
     *
     * <h3>做法</h3>
     * 直接重写 glibc 里的 {@code syscall()} 函数体（48 字节，恰好能放下 12 条 ARM 指令）：
     * <pre>
     *   原：mov ip,sp / push {r4,r5,r6,r7} / mov r7,r0 / mov r0,r1 / mov r1,r2 /
     *       mov r2,r3 / ldm ip,{r3,r4,r5,r6} / svc #0 / pop {...} /
     *       cmn r0,#0x1000 / bxlo lr / b #errno
     *   新：mov ip,sp / push {r4,r5,r6,r7} / mov r7,r0 / movw r12,#0x1b3 /
     *       cmp r7,r12 / addeq r7,r12,#1 / mov r0,r1 / mov r1,r2 / mov r2,r3 /
     *       svc #0 / pop {...} / bx lr
     * </pre>
     * 关键就是那两行：{@code cmp r7, #435}（clone3）+ {@code addeq r7, r12, #1}
     * —— 把 435 改成 436。ARM 没有 436 号系统调用，内核返回 ENOSYS，
     * glibc 收到后自动回退到老 {@code clone}，于是走 V8H 那条不会崩的路径。
     *
     * <h3>代价（明确写在这里，别当没这回事）</h3>
     * 为了在 48 字节里塞进判断，去掉了两样东西：
     * <ol>
     *   <li>{@code ldm ip,{r3,r4,r5,r6}} —— 第 5、6 个参数不再从栈上传。
     *       影响：&gt;4 参数且走 {@code syscall()} 通用入口的调用会失败。
     *       实际不受影响：clone3（2 参数）、clone、mprotect（3 参数）都够用；
     *       而 mmap 这种 6 参数的是 glibc 自己的内联 svc，根本不经过 syscall()。</li>
     *   <li>{@code cmn/bxlo/b} 的 errno 转换 —— 失败时返回负 errno 而不是 -1+errno。
     *       对 clone3 回退路径无影响（glibc 只看返回值是否 &lt; 0）。</li>
     * </ol>
     *
     * <h3>安全性</h3>
     * <ul>
     *   <li>只在**内核版本 &gt;= 5.3**（真的有 clone3）时才动；老内核直接跳过。</li>
     *   <li>用**原始 48 字节做唯一匹配**，不是硬编码文件偏移 —— 换 glibc 版本时
     *       匹配不到就安全退出（打 E 日志），不会把文件写坏。</li>
     *   <li>改之前先把原文件备份成 {@code libc.so.6.orig}，出问题能一键还原。</li>
     *   <li>幂等：已经是补丁版就直接返回 true，重复调用无害。</li>
     * </ul>
     *
     * @return true = 现在处于「clone3 已禁用」状态（打过补丁或本来就是老内核）
     */
    public boolean patchGlibcClone3() {
        // ---- ① 内核有没有 clone3？没有就不用动 ----
        final String rel = readKernelRelease();
        if (!kernelHasClone3(rel)) {
            Log.i(TAG, "内核 " + rel + " 没有 clone3，glibc 走老 clone，无需补丁");
            return true;
        }

        File libc = new File(new File(rootfsDir(), "lib"), "libc.so.6");
        if (!libc.isFile()) {
            Log.e(TAG, "✗ 找不到 libc，没法打 clone3 补丁: " + libc);
            return false;
        }

        // ---- ② 原始 syscall() 函数体（glibc 2.43 / armhf，48 字节）----
        final byte[] ORIG = {
                13, -64, -96, -31, -16, 0, 45, -23, 0, 112, -96, -31, 1, 0, -96, -31,
                2, 16, -96, -31, 3, 32, -96, -31, 120, 0, -100, -24, 0, 0, 0, -17,
                -16, 0, -67, -24, 1, 10, 112, -29, 30, -1, 47, 49, -49, -120, -4, -22};
        // ---- ③ 替换成「把 435 改成 436」的版本 ----
        final byte[] NEW = {
                13, -64, -96, -31, -16, 0, 45, -23,      // mov ip,sp ; push {r4,r5,r6,r7}
                0, 112, -96, -31,                          // mov r7, r0
                -77, -63, 0, -29,                          // movw r12, #0x1b3   (clone3)
                12, 0, 87, -31,                            // cmp r7, r12
                1, 112, -116, 2,                           // addeq r7, r12, #1  (435→436)
                1, 0, -96, -31,                            // mov r0, r1
                2, 16, -96, -31,                           // mov r1, r2
                3, 32, -96, -31,                           // mov r2, r3
                0, 0, 0, -17,                              // svc #0
                -16, 0, -67, -24,                          // pop {r4,r5,r6,r7}
                30, -1, 47, -31};                          // bx lr

        try (RandomAccessFile raf = new RandomAccessFile(libc, "rw")) {
            long len = raf.length();
            if (len > Integer.MAX_VALUE - 64) {
                Log.e(TAG, "libc 太大，放弃: " + len);
                return false;
            }
            byte[] buf = new byte[(int) len];
            raf.seek(0);
            raf.readFully(buf);

            int at = indexOf(buf, ORIG);
            if (at < 0) {
                // 没匹配到原函数体 —— 先看是不是已经打过补丁了
                int already = indexOf(buf, NEW);
                if (already >= 0) {
                    Log.i(TAG, "glibc 已是 clone3-disabled 版本（@" + already + "），无需重复打补丁");
                    return true;
                }
                Log.e(TAG, "✗ libc 里找不到 syscall() 原始函数体，"
                        + "这个 glibc 版本跟预期不同，不敢乱改（未修改文件）");
                return false;
            }

            // 唯一性检查：出现多次说明匹配到别的地方了，宁可不改
            int at2 = indexOf(buf, at + 1, ORIG);
            if (at2 >= 0) {
                Log.e(TAG, "✗ 原始函数体在 libc 里出现多次（" + at + " 和 " + at2
                        + "），无法确定改哪一处，放弃（未修改文件）");
                return false;
            }

            // ---- ④ 备份 ----
            File backup = new File(libc.getParentFile(), "libc.so.6.orig");
            if (!backup.exists()) {
                try (FileOutputStream out = new FileOutputStream(backup)) {
                    out.write(buf);
                }
                Log.i(TAG, "已备份原始 libc → " + backup.getName());
            }

            // ---- ⑤ 写入补丁 ----
            System.arraycopy(NEW, 0, buf, at, NEW.length);
            raf.seek(0);
            raf.write(buf);
            Log.i(TAG, "✓ glibc clone3 补丁已写入 @0x" + Integer.toHexString(at)
                    + "（435 → 436，迫使走老 clone）");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "✗ 打 clone3 补丁失败: " + t, t);
            return false;
        }
    }

    /** 读内核 release 字符串；读不到返回空串（当作老内核处理）。 */
    private String readKernelRelease() {
        // /proc/sys/kernel/osrelease 比 /proc/version 干净（只有版本号，没有编译器信息）
        for (String p : new String[]{"/proc/sys/kernel/osrelease", "/proc/version"}) {
            try (FileInputStream in = new FileInputStream(p)) {
                byte[] b = new byte[256];
                int n = in.read(b);
                if (n > 0) return new String(b, 0, n, "UTF-8").trim();
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    /**
     * 这个内核版本有没有 clone3（Linux 5.3 引入）。
     * 解析不出数字时**当作没有**（保守：不改文件总比改坏强）。
     */
    private boolean kernelHasClone3(String release) {
        if (release == null || release.isEmpty()) return false;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("^(\\d+)\\.(\\d+)").matcher(release);
        if (!m.find()) return false;
        try {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            if (major > 5) return true;
            if (major == 5 && minor >= 3) return true;
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 在 byte[] 里找第一处 needle，返回下标；找不到 -1。 */
    private static int indexOf(byte[] hay, byte[] needle) {
        return indexOf(hay, 0, needle);
    }

    /** 从 from 开始找。 */
    private static int indexOf(byte[] hay, int from, byte[] needle) {
        if (needle == null || needle.length == 0) return -1;
        final int last = hay.length - needle.length;
        outer:
        for (int i = Math.max(0, from); i <= last; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** 拷一个 asset；取不到就返回 false 并打 W 日志（调用方决定是不是致命）。 */
    private boolean copyAssetSafe(AssetManager am, String name, File dst) {
        try {
            copyAsset(am, name, dst);
            return true;
        } catch (IOException e) {
            Log.w(TAG, "asset 取不到: " + name + "（" + e.getMessage() + "）");
            return false;
        }
    }

    /**
     * 列 assets 下一个目录里**所有叶子**（文件）。
     *
     * ⚠ 实测的坑：aapt 打出来的 APK **没有目录条目**，
     *   所以 `am.list("home/picture")` 会返回**空数组**（不抛错），而不是列出 108 个文件。
     *   因此这里列出来的东西**只能当"候选"**，调用方必须用 `open()` 兜底
     *   （能 open 出来的才算文件）。这就是底图之前"应有 0 个"的根因。
     *
     * @param softFail true = 目录取不到就当空的（给可选素材用）
     */
    private void collect(AssetManager am, String dir, List<String> out, boolean softFail) throws IOException {
        // 结尾的 "/" 会让 list() 返回 0 项 → 先去掉
        while (dir.length() > 1 && dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
        String[] list;
        try {
            list = am.list(dir);
        } catch (IOException e) {
            if (softFail) return;
            throw e;
        }
        if (list == null || list.length == 0) {
            // 叶子/空目录：抛给调用方，由它用 open 判断"是文件还是空目录"
            if (!dir.isEmpty()) out.add(dir);
            return;
        }
        for (String s : list) {
            collect(am, dir.isEmpty() ? s : dir + "/" + s, out, softFail);
        }
    }

    /** 单屏/旧调用点用的重载（等同于 softFail=false）。 */
    private void collect(AssetManager am, String dir, List<String> out) throws IOException {
        collect(am, dir, out, false);
    }

    private void copyAsset(AssetManager am, String name, File dst) throws IOException {
        InputStream in = am.open(name);
        try {
            OutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            } finally { out.close(); }
        } finally { in.close(); }
        // 保留源文件的可执行位（pad 脚本会带进来一个 manifest，简单起见全给 755）
        dst.setExecutable(true, false);
    }

    // ==================================================================
    //  当前固件 + 素材同步（固件可切换）
    // ==================================================================
    /** 当前固件（FwImporter 给的名字）。没有内置固件，所以初始为空。 */
    private String fw = "";

    /**
     * 切换固件。
     *
     * ⚠ 只改"接下来起哪一份"，不动正在跑的固件 —— 调用方（MainActivity）负责
     *   stopFirmware() → syncForFirmware() → boot()。
     */
    public void setFirmware(String name) {
        if (name != null && name.length() > 0) {
            // 第 1 条：换固件先把手机客户端**断开**。
            LzSerialBridge.kickClients("切换固件 " + this.fw + " → " + name);
            this.fw = name;
        } else {
            this.fw = "";
        }
        shmH[0] = SHM_H_LZ;
        shmH[1] = SHM_H_LZ;
        Log.i(TAG, "当前固件 = " + (fw.isEmpty() ? "（未导入）" : fw)
                + "（画面固定 " + SHM_W + "x" + shmH[0] + "）");
    }

    public String firmware() { return fw; }

    /**
     * 第 `disp` 块屏要跑的固件程序。**来自导入的官方更新包**，不再是内置的 libfw-*.so。
     *
     * <p>存放位置：{@code <root>/fw/<固件名>/pic-liuzhouNNN}。
     * 注意——Android 10+ 的 SELinux 不允许 untrusted_app 执行 app_data_file
     * （见 {@link #libDir()} 的注释），所以这份程序能不能直接 exec 要看设备；
     * 不能 exec 时由 App 用「自带加载器」的方式起（见 {@link FwImporter#prepareLaunch}）。
     */
    public File firmwareBin(int disp) {
        if (fw == null || fw.length() == 0) return new File(root, "fw/(none)");
        File dir = new File(new File(root, "fw"), fw);
        return new File(dir, FwImporter.programRel(root, fw));
    }

    /** 某个固件目录在 assets 里有没有 `system/`。内置固件已删，永远返回 false。 */
    public boolean firmwareAssetsExist(String name) {
        return false;
    }

    /** 这套固件的程序在不在（导入过就有了）。 */
    public boolean firmwareBinExists(String name) {
        if (name == null || name.length() == 0) return false;
        File dir = new File(new File(root, "fw"), name);
        return new File(dir, FwImporter.programRel(root, name)).isFile();
    }

    /**
     * 把这套固件的**素材**同步到 `home/` 下（`system/` 和 `picture/`）。
     *
     * 为什么要"同步"而不是"解包"：
     *   `unpackIfNeeded()` 是**只覆盖、不删除**的（见它的注释）。14 套固件的素材
     *   是**互相叠加**的（都往 home/picture 里放 png），要是只覆盖，切到 A 再切到 B，
     *   A 多出来的图会留在 B 的目录里 —— 画面就可能混进别的城市/别的版本的图。
     *   所以这里每次切换时：**先删掉 home/system、home/picture，再整份重铺这一套的素材**。
     *
     * ⚠ 只动这两个目录：
     *   · `picture/route` 是**站牌图素材**（不是运行时数据，运行时数据走的是
     *     `/home/canrun/route` → 已按屏映射到 home_cp/route，见 genDirFor）；
     *   · `Settings/`、字体、`config.txt` / `config.cp`、`baund.txt` 都是**共用**的，一律不碰。
     *
     * @return 铺了多少个文件
     */
    public int syncFirmwareAssets(String name) throws IOException {
        // 修的真 bug（约定：不能丢素材）：
        //   上一版这里有**三处**都错了，合起来的效果是"把平板上所有底图删光、一张都不铺回来"：
        //     ① `deleteTree(home/picture)` 先把整套素材删了 —— 该删（上一套固件留下的图会混进来）；
        //     ② 然后去 assets 的 `<固件名>/picture` 里重新铺 —— 而那个目录**根本没打进包**
        //        （素材统一放在 assets/home/picture 了）；
        //     ③ `collect(softFail=true)` + `copyAssetSafe` 把"目录不存在"吞掉了，只打一行 W 日志。
        //   ⇒ 结果：picture 被删空，然后"跳过"，一张都不回来。**默默失败**是最坏的失败方式。
        //
        //   现在的规则：
        //     · 只删 `system/`（每套固件自己的系统文件）；
        //     · `picture/` 改成**逐文件覆盖**，不再整目录删（底图是共用的那一份，见 unpackIfNeeded）；
        //     · 铺完**数一遍**，数和预期对不上就大声报（日志 + 返回给界面提示）。
        // 素材来自导入的官方更新包（FwImporter 已经把包解在 <root>/fw/<name>/ 里）。
        // 原样把 system/ 下的所有文件铺到 home/system；并把包里的 picture 覆盖到 home/picture。
        File fwDir = new File(new File(root, "fw"), name);
        File srcSystem = new File(fwDir, "system");
        deleteTree(new File(homeDir(), "system"));
        new File(homeDir(), "system").mkdirs();
        int n = 0;
        if (srcSystem.isDirectory()) {
            n += copyTree(srcSystem, new File(homeDir(), "system"));
        }
        File srcPic = new File(srcSystem, "picture");
        if (srcPic.isDirectory()) {
            copyTree(srcPic, new File(homeDir(), "picture"));
        }
        Log.i(TAG, "固件 " + name + " 的 system 素材已铺: " + n + " 个文件");
        return n;
    }

    /** 递归拷贝目录树，返回文件数。 */
    private static int copyTree(File src, File dst) {
        if (src == null || !src.exists()) return 0;
        if (src.isFile()) {
            File par = dst.getParentFile();
            if (par != null) par.mkdirs();
            try {
                copyFile(src, dst);
                return 1;
            } catch (IOException e) {
                Log.w(TAG, "复制失败 " + src + " → " + dst + ": " + e.getMessage());
                return 0;
            }
        }
        File[] kids = src.listFiles();
        if (kids == null) return 0;
        dst.mkdirs();
        int n = 0;
        for (File k : kids) n += copyTree(k, new File(dst, k.getName()));
        return n;
    }

    private static void copyFile(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        OutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 铺**共用底图** `home/picture/`（来自 assets/home/picture，14 套固件共用这一份）。
     *
     * 与 {@link #unpackIfNeeded} 的区别：
     *   unpack 只在"资源版本号变了"时才整包解一遍；这里**每次启动都跑**，
     *   并且会**数一遍**、和 APK 里的条目数对比 —— 因为这次就是"平板上图片全没了"
     *   而界面上什么都没提示，必须让它自己会说话。
     *
     * @return {APK 里应有的文件数, 铺完实际存在的文件数}
     */
    /**
     * 铺**底图** `home/picture/`。
     *
     * 素材**不再内置**，改从导入的官方更新包里取
     * （{@code <root>/fw/<fw>/system/picture}）。没有导入固件时返回 {0,0}，
     * 由调用方提示"请先导入更新包"。
     *
     * @return {应有文件数, 实际存在的文件数}
     */
    public int[] ensurePictureAssets() {
        File picDir = new File(homeDir(), "picture");
        picDir.mkdirs();
        File injectedPic = null;
        if (fw != null && fw.length() > 0) {
            injectedPic = new File(new File(new File(root, "fw"), fw), "system/picture");
        }
        if (injectedPic == null || !injectedPic.isDirectory()) {
            Log.w(TAG, "没有导入固件/没有 system/picture —— 底图来源为空");
            return new int[]{0, countFiles(picDir)};
        }
        int expect = countFiles(injectedPic);
        int copied = copyTree(injectedPic, picDir);
        int have = countFiles(picDir);
        Log.i(TAG, "底图自检：更新包里有 " + expect + " 个，铺了 " + copied
                + " 个，现在实际 " + have + " 个");
        if (have < expect) {
            appendHistory("底图有问题：应有 " + expect + "，实际 " + have);
        }
        return new int[]{expect, have};
    }

    // ==================================================================
    //  迎宾图（shouju_js_g）两个版本可切换 —— 要求
    // ==================================================================
    /**
     * 迎宾图的**两个版本**：{ 设置里存的值, 包内的资源名 }。
     *
     * 为什么做法是"覆盖同一个文件名"：
     *   固件里**没有任何配置项**管迎宾图 —— 它是自己拼文件名
     *   （`shouju_js` + 屏型后缀 → `shouju_js_g(1920x540).png`），从 picture 目录读。
     *   所以切换 = 启动时把选中的那张**复制成这个文件名**，固件完全不用改。
     */
    public static final String[][] WELCOME_IMAGES = {
        {"icon",  "shouju_g_icon.png"},    // 原版：绿色车图标（原包 system/picture 里就是它）
        {"photo", "shouju_g_photo.png"},   // 白金刚：实车照片
    };
    public static final String DEFAULT_WELCOME = "icon";
    /** 固件实际去读的那个文件名（写死，见上面的说明）。 */
    private static final String WELCOME_TARGET = "shouju_js_g(1920x540).png";

    public static String[] welcomeLabels() {
        return new String[]{"原版（图标）", "白金刚（实车）"};
    }

    /**
     * 把选中的迎宾图铺成固件要读的那个文件。
     *
     * 迎宾图素材不再内置，改用导入包里的
     * {@code fw/<fw>/system/picture_variants/}；没有就保持导入包原本那张。
     */
    public boolean applyWelcomeImage(String variant) {
        String src = null;
        for (String[] v : WELCOME_IMAGES) if (v[0].equals(variant)) src = v[1];
        if (src == null) src = WELCOME_IMAGES[0][1];
        File dst = new File(homeDir(), "picture/" + WELCOME_TARGET);
        File par = dst.getParentFile();
        if (par != null) par.mkdirs();
        File fwDir = new File(new File(root, "fw"), fw);
        File base = new File(fwDir, "system/picture_variants/" + src);
        if (!base.isFile()) {
            Log.w(TAG, "导入包里没有迎宾图变体 " + src + "，保持原样");
            return false;
        }
        try {
            copyFile(base, dst);
            Log.i(TAG, "迎宾图 = " + src + " → picture/" + WELCOME_TARGET
                    + "（" + dst.length() + " 字节）");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "铺迎宾图失败（保持原来的）: " + t);
            return false;
        }
    }

    // ==================================================================
    //  浦东：新版底图 + jsgj 公司（（已知）
    // ==================================================================
    // ---- 素材方案（与固件下拉框**完全独立**）----
    //   已知：这 5 张不是什么"浦东固件"的素材。
    //     查过二进制：pic-pudong224 里 js_p1 / js_daoli_* / shouju_js **0 次引用**；
    //     而柳州系（349/332…）里全都有。名字前缀 js = 久事，槽位 jsgj 也是久事。
    //   ⇒ 它们是**久事(jsgj)画面模板**，任何柳州系程序在"公司=jsgj"时就会画这套。
    public static final String ASSET_STD = "std";       // 标准：liuzhou合并\system\picture
    public static final String ASSET_JIUSHI = "jiushi"; // 久事 jsgj 新版：在其上只覆盖 5 张
    /** 久事素材方案首选的公司字段（只是默认值，**不锁**）。 */
    public static final String JIUSHI_CORP = "jsgj";

    public static String[] assetSchemeLabels() {
        // 约定：不提供伪浦东模式——
        //   这里原来叫「伪浦东模式」，其实只是**多覆盖 5 张久事(jsgj)底图**，
        //   名字容易让人以为还有换色滤镜（那层滤镜已删）。现在按实际用途改名。
        return new String[]{"标准（柳州）", "久事 jsgj（覆盖 5 张底图）"};
    }

    public static boolean isJiushiAssets(String scheme) {
        return ASSET_JIUSHI.equals(scheme);
    }

    /**
     * 久事(jsgj)那 5 张覆盖到 home/picture。
     * 素材不再内置 —— 源改为导入包里的 {@code system/picture_jiushi/}
     * （官方包里如果有这个目录就拿来覆盖）。没有就返回 0。
     */
    public int applyJiushiPictures() {
        int n = 0;
        String[] names = {"js_daolizhan_p2(1920x540).png", "js_daoli_mo_p7(1920x540).png",
                "js_daoli_p7(1920x540).png", "js_p1(1920x540).png", "shouju_js(1920x540).png"};
        File srcDir = new File(new File(new File(root, "fw"), fw), "system/picture_jiushi");
        for (String nm : names) {
            File src = new File(srcDir, nm);
            if (!src.isFile()) { Log.w(TAG, "导入包里没有久事素材: " + nm); continue; }
            File dst = new File(homeDir(), "picture/" + nm);
            File par = dst.getParentFile();
            if (par != null) par.mkdirs();
            try { copyFile(src, dst); n++; } catch (Throwable t) { Log.e(TAG, "覆盖久事素材失败: " + nm, t); }
        }
        Log.i(TAG, "久事(jsgj)素材已覆盖 " + n + "/" + names.length + " 张");
        return n;
    }

    /**
     * 伪浦东模式的还原：把被 `_pd` 覆盖过的底图从**导入包的 system/picture** 里重新拷一遍。
     * 源改为导入包（素材不内置）。
     */
    public int restorePicturesFromAsset() {
        int n = 0;
        File srcPic = new File(new File(new File(root, "fw"), fw), "system/picture");
        for (String nm : FAKE_PUDONG_NAMES) {
            File src = new File(srcPic, nm);
            if (!src.isFile()) continue;
            File dst = new File(homeDir(), "picture/" + nm);
            File par = dst.getParentFile();
            if (par != null) par.mkdirs();
            try { copyFile(src, dst); n++; } catch (Throwable t) { Log.e(TAG, "还原底图失败: " + nm, t); }
        }
        File vd = new File(srcPic, "../picture_variants");
        for (String nm : FAKE_PUDONG_VARIANT_NAMES) {
            File src = new File(vd, nm);
            if (!src.isFile()) continue;
            try { copyFile(src, new File(homeDir(), "picture/" + nm)); n++; } catch (Throwable t) {}
        }
        Log.i(TAG, "底图已还原为原版 " + n + " 张");
        return n;
    }

    /**
     * 伪浦东模式覆盖过的底图清单（必须与 {@link #applyFakePudongPictures()} 一一对应）。
     */
    public static final String[] FAKE_PUDONG_NAMES = {
            "shouju_js_g(1920x540).png", "js_p1_g(1920x540).png",
            "js_daoli_p7_g(1920x540).png", "js_daoli_mo_p7_g(1920x540).png",
            "js_daolizhan_p2_g(1920x540).png",
            "shouju_g_icon.png", "shouju_g_photo.png",
            "shouju(1366x340).png", "shouju(jd)1920x360.png",
            "fuwuyu.png", "lrbc.png", "wendu_js_g(132x66).png",
            "jiantou-js-white-g(16x22).png",
            "lz_first_down_base.png", "lz_last_base.png",
            "pdgj_arrive_last_base.png", "pdgj_arrive_last_down_base.png",
            "pdgj_first_base.png", "pdgj_last_base.png", "pdgj_next_first_base.png",
    };
    /** 源在 picture_variants 下的那两张（同名目标）。 */
    public static final String[] FAKE_PUDONG_VARIANT_NAMES = {
            "shouju_g_icon.png", "shouju_g_photo.png",
    };

    /**
     * 把**含绿色的底图**换成对应的 `_pd` 版（绿 #4AAC33 → 浦东蓝 #0769B4）。
     *
     * 为什么用"副本"而不是改原图：
     *   原图 `xxx_g(...).png` 一个字节都不动；本模式下把 `xxx_g_pd.png` **同名覆盖**进
     *   `home/picture/xxx_g(...).png`。关掉本模式后，下一次启动 `syncFirmwareAssets()`
     *   会**先删 home/picture 再整份重铺**，`_pd` 版自然消失 —— 回退是全自动的。
     *
     * ⚠ 这段模式依赖的 `_pd` 预生成副本原本打在 APK 里；素材不再内置后，
     *   只有导入包里自带 `_pd` 副本时才会生效，否则一张都不覆盖（返回 0）。
     *
     * @return 成功覆盖的张数
     */
    public int applyFakePudongPictures() {
        int n = 0;
        int miss = 0;
        File srcPic = new File(new File(new File(root, "fw"), fw), "system/picture");
        for (String nm : FAKE_PUDONG_NAMES) {
            File src = new File(srcPic, nm.replace(".png", "_pd.png"));
            File dst = new File(homeDir(), "picture/" + nm);
            File par = dst.getParentFile();
            if (par != null) par.mkdirs();
            if (src.isFile()) {
                try { copyFile(src, dst); n++; } catch (Throwable t) { miss++; }
            } else miss++;
        }
        File vd = new File(srcPic, "../picture_variants");
        for (String nm : FAKE_PUDONG_VARIANT_NAMES) {
            File src = new File(vd, nm.replace(".png", "_pd.png"));
            File dst = new File(homeDir(), "picture/" + nm);
            if (src.isFile()) {
                try { copyFile(src, dst); n++; } catch (Throwable t) { miss++; }
            } else miss++;
        }
        Log.i(TAG, "伪浦东模式底图已覆盖 " + n + " 张（缺 " + miss + " 张）");
        return n;
    }

    /**
     * 把浦东的**新版底图**覆盖到 home/picture。
     *
     * 素材不再内置 —— 源改为导入包里的 {@code system/picture_pudong/}。
     *
     * @return 成功覆盖的张数
     */
    public int applyPudongPictures() {
        int n = 0;
        String[] names = {"js_daolizhan_p2(1920x540).png", "js_daoli_mo_p7(1920x540).png",
                "js_daoli_p7(1920x540).png", "js_p1(1920x540).png", "shouju_js(1920x540).png"};
        File srcDir = new File(new File(new File(root, "fw"), fw), "system/picture_pudong");
        for (String nm : names) {
            File src = new File(srcDir, nm);
            File dst = new File(homeDir(), "picture/" + nm);
            File par = dst.getParentFile();
            if (par != null) par.mkdirs();
            if (src.isFile()) {
                try { copyFile(src, dst); n++; } catch (Throwable t) { Log.e(TAG, "浦东底图拷贝失败: " + nm, t); }
            } else Log.w(TAG, "导入包里没有浦东底图: " + nm);
        }
        Log.i(TAG, "浦东新版底图已覆盖 " + n + "/" + names.length + " 张");
        return n;
    }

    /** 递归删掉一个目录（不存在就什么都不做）。 */
    private static void deleteTree(File f) {
        if (!f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    // ==================================================================
    // ③ 建屏（对应 lzshm.py 的 create）
    // ==================================================================
    /**
     * 建（或重建）那块"文件版共享内存"。
     *
     * 头格式与 lzshm.py 一字不差：
     *   int w,h,depth,linesize,dataOffset;  int 0,0,w,h;  int 0; int 0;
     *   char[1024] 填充;  int 4,4,255,0;   然后紧跟 linesize*h 字节 BGRA。
     * `default` 是别名（垫片在 key 对不上时的兜底），必须建。
     */
    public File createFramebuffer() throws IOException { return createFramebuffer(0); }

    /**
     * 建第 `disp` 块屏。
     *
     * ⚠ 注意 `default` 别名**只给第 0 块屏建** —— 那是垫片在 key 算不出来时的兜底，
     *   两块屏抢同一个别名没有意义（后建的会把先建的顶掉），
     *   而第 1 块屏的 key 是稳定算得出来的，不需要兜底。
     */
    public File createFramebuffer(int disp) throws IOException {
        shmDir().mkdirs();
        File f = new File(shmDir(), shmFileName(disp));
        int linesize = SHM_W * 4;
        final int shmH = this.shmH[disp];      // 每块屏自己的高度
        long total = QVFB_DATA_OFFSET + (long) linesize * shmH;

        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.setLength(total);
            ByteBuffer h = ByteBuffer.allocate(QVFB_DATA_OFFSET).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(SHM_W).putInt(shmH).putInt(32).putInt(linesize).putInt(QVFB_DATA_OFFSET);
            h.putInt(0).putInt(0).putInt(SHM_W).putInt(shmH);
            h.putInt(0).putInt(0);
            h.position(h.position() + 1024);
            h.putInt(4).putInt(4).putInt(255).putInt(0);
            raf.seek(0);
            raf.write(h.array());
            // 整屏清零：避免首帧是上一轮的残影
            byte[] zero = new byte[64 * 1024];
            long left = (long) linesize * shmH;
            raf.seek(QVFB_DATA_OFFSET);
            while (left > 0) {
                int n = (int) Math.min(zero.length, left);
                raf.write(zero, 0, n);
                left -= n;
            }
        }
        // default 别名（只给第 0 块屏，理由见方法注释）
        if (disp == 0) {
            File alias = new File(shmDir(), "default");
            if (alias.exists()) alias.delete();
            if (!makeSymlink(f.getAbsolutePath(), alias.getAbsolutePath())) {
                Log.w(TAG, "建 default 别名失败（垫片有 key 兜底，不一定致命）");
            }
        }
        Log.i(TAG, "屏" + disp + "已建：" + f + " (" + SHM_W + "x" + shmH + ", " + total + " 字节, key=" + shmFileName(disp) + ")");
        return f;
    }

    /** 映射帧缓冲的像素区（只读）。渲染线程用它直接读，零拷贝。 */
    public ByteBuffer mapPixels(File fb) throws IOException { return mapPixels(fb, 0); }

    /** 映射第 `disp` 块屏的像素区（高度按那块屏自己的类型算）。 */
    public ByteBuffer mapPixels(File fb, int disp) throws IOException {
        FileChannel ch = new FileInputStream(fb).getChannel();
        long len = (long) SHM_W * 4 * shmH[disp];
        return ch.map(FileChannel.MapMode.READ_ONLY, QVFB_DATA_OFFSET, len).order(ByteOrder.LITTLE_ENDIAN);
    }

    // ==================================================================
    // ④ config.txt + 字体模式（对应 lz-start.sh 的第 4 步）
    // ==================================================================
    /** 单屏时代的调用点（只写第一块屏的配置）。 */
    public void writeConfig(String corp, String screenPos, String screenType) throws IOException {
        writeConfig(0, corp, screenPos, screenType, "1", "1");
    }

    /**
     * 写**第 `disp` 块屏**的配置文件。
     *
     * 设计到底给哪块屏必须说清楚 —— 两块屏的设置是**分开的两份文件**：
     *     第 0 块（前屏 QP）→ `config.txt`      ← QP 固件写死了读这个名
     *     第 1 块（侧屏 CP）→ `config.cp`       ← CP 固件写死了读这个名
     *   （两份固件只差 5 个字节，其中 3 个就是 `config.txt`→`config.cp` 这个文件名。
     *    所以**不是**同一份 config 里写两段——虽然配置格式支持 `屏1…;屏2…` 两段，
     *    但双屏跑法是两个进程各读各的文件，这一点以 lzscreensim/run.sh 为准。）
     *
     * 每一份的格式（提供的说明）：
     *   第一行：公司,屏位置,协议,波特率        ← 公司两块共用，屏位置留空
     *   第二行：屏类型,屏位置,图片广告,视频;   ← 这块屏自己的四项
     *   第三行：高亮,中亮,低亮;光敏临界值
     *   第四行：网卡,声卡
     *   第五行：公司名;投诉电话标签;号码;
     *   第六行：界面翻转
     *
     * ⚠ 第二行只动**第一段**（`segs[0]`）：万一以后固件真按"两段"读，
     *   保留第二段不动比删掉它安全。
     *
     * @param img   图片广告 1/0
     * @param video 视频 1/0
     */
    public void writeConfig(int disp, String corp, String screenPos, String screenType,
                            String img, String video) throws IOException {
        homeDir().mkdirs();
        File f = configFile(disp);
        List<String> lines = new ArrayList<>();
        if (f.exists()) {
            for (String s : readText(f).split("\n", -1)) lines.add(s);
        }
        while (lines.size() < 2) lines.add("");
        // 第一行
        String[] f0 = lines.get(0).split(",", -1);
        if (f0.length == 0) f0 = new String[]{""};
        f0[0] = corp;
        lines.set(0, join(f0, ","));
        // 第二行：只改分号内的第一段
        String l1 = lines.get(1);
        String[] segs = l1.split(";", -1);
        String[] seg0 = segs[0].split(",", -1);
        if (seg0.length < 2) { String[] t = new String[2]; System.arraycopy(seg0, 0, t, 0, seg0.length); seg0 = t; }
        // 第二行 = 屏类型,屏位置,图片广告,视频   ← 注意**类型在前、位置在后**
        //（提供的例子 `lz,cp,1,1;`：lz=类型 cp=位置 1=图片广告 1=视频）
        seg0[0] = screenType;
        seg0[1] = screenPos;
        if (seg0.length < 4) {
            String[] t = new String[4];
            System.arraycopy(seg0, 0, t, 0, seg0.length);
            seg0 = t;
        }
        seg0[2] = img;
        seg0[3] = video;
        segs[0] = join(seg0, ",");
        lines.set(1, join(segs, ";"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) { if (i > 0) sb.append('\n'); sb.append(lines.get(i)); }
        writeText(f, sb.toString());
        Log.i(TAG, "屏" + disp + " 配置(" + f.getName() + "): 第一行=" + lines.get(0)
                + "  第二行=" + lines.get(1));
    }

    /**
     * 切换屏上字体 —— 对齐 lzscreensim/bin/lcdsim.py 的 apply_font()。
     *
     * 【为什么这样做】
     *   此前的实现用 `renameTo` 改名切字体，实测选 wqy 或方正都会出问题。
     *   参考实现 lcdsim.py 的行为：
     *     fangzheng → 从 `.fangzheng.bak` **拷贝还原**（不是改回名字）
     *     wqy       → 把 FZZYJW.TTF 改名成 .disabled，Qt 回退 wqy-zenhei.ttc
     *     custom    → 把选的字体**拷成** FZZYJW.TTF
     *   所以三个关键点必须照做：
     *
     *   ① **切换前先清掉字体目录里挡路的杂字体**
     *      字体目录里若残留 ZIKU.ttf（字体目录里只应有一个用户字体槽 FZZYJW.TTF），
     *      Qt 扫目录会先挑到它，「把方正体藏起来 → 回退文泉驿」就会失效。
     *
     *   ② 用**拷贝覆盖**，不要 rename
     *      rename 一旦失败/被占用就卡在那个状态、还改不回来；拷贝是幂等的。
     *
     *   ③ **两个位置一起换**
     *      `qt/fonts/FZZYJW.TTF` 是 Qt 自己读的（屏上首选）；
     *      `home/ZIKU.ttf` 是有些固件版本读的备用位；只换一个会出现「切了没反应」。
     *
     * @param mode fangzheng（默认）/ wqy / custom
     */
    public void applyFontMode(String mode) {
        File fonts = new File(qtDir(), "fonts");
        File fz = new File(fonts, "FZZYJW.TTF");       // Qt 的用户字体槽
        File fzBak = new File(fonts, "FZZYJW.TTF.fangzheng.bak");
        File fzDis = new File(fonts, "FZZYJW.TTF.disabled");
        File ttc = new File(fonts, "wqy-zenhei.ttc");  // 回退字体（GPL，随仓库分发）
        File ziku = new File(homeDir(), "ZIKU.ttf");   // 备用位（固件读它）
        // 方正字体（商业字体，不随仓库分发）与自定义字体的来源：导入的更新包
        File fwSystem = new File(new File(new File(root, "fw"), fw), "system");
        File fzSrc = new File(fwSystem, "FZZYJW.TTF");
        File zikuSrc = new File(fonts, "ZIKU_fangzheng.ttf");

        try {
            // ---- ① 清掉挡路的杂字体（照抄 _clean_stray_fonts）----
            for (String n : new String[]{"ZIKU.ttf", "ZIKU.TTF",
                    "ZIKU_EN_AL.ttf", "ZIKU_EN_BD.ttf", "ZIKU_EN_BLK.ttf"}) {
                File p = new File(fonts, n);
                if (p.exists()) {
                    File bak = new File(fonts, n + ".stray_bak");
                    if (bak.exists()) bak.delete();
                    if (p.renameTo(bak)) Log.i(TAG, "清掉挡路的杂字体 " + n + " → " + bak.getName());
                }
            }

            String m = (mode == null || mode.isEmpty()) ? "wqy" : mode.toLowerCase();

            // ---- ② 按模式摆字体 ----
            if (m.equals("wqy") || m.equals("wqy-zenhei") || m.equals("zenhei")) {
                // 文泉驿：把用户字体槽腾空（改名藏起来），Qt 自己回退到同目录的 .ttc
                if (fz.exists()) {
                    if (fzDis.exists()) fzDis.delete();
                    if (!fz.renameTo(fzDis)) Log.w(TAG, "藏起 FZZYJW.TTF 失败");
                }
                if (!ttc.exists()) Log.w(TAG, "wqy-zenhei.ttc 不存在，回退不了");
                // 备用位也跟着换成文泉驿 —— 否则固件读 ZIKU.ttf 时还是老字体
                copyTo(new File(fonts, "wqy-zenhei.ttc"), ziku);
                Log.i(TAG, "字体 = 文泉驿正黑（FZZYJW.TTF 已藏起，ZIKU.ttf 也换成文泉驿）");

            } else if (m.equals("custom") && FONT_CUSTOM != null && FONT_CUSTOM.exists()) {
                // 自定义：拷成用户字体槽 + 备用位（照抄 lcdsim.py 的 custom 分支）
                if (!fzBak.exists() && fz.exists()) copyTo(fz, fzBak);   // 先备份原字体
                copyTo(FONT_CUSTOM, fz);
                copyTo(FONT_CUSTOM, ziku);
                Log.i(TAG, "字体 = 自定义 " + FONT_CUSTOM.getName() + "（已装成 FZZYJW.TTF + ZIKU.ttf）");

            } else {
                // 方正综艺体：字体不再内置，来自导入的更新包（<fw>/system/FZZYJW.TTF）
                if (fzSrc.isFile()) {
                    copyTo(fzSrc, fz);
                    if (zikuSrc.isFile()) copyTo(zikuSrc, ziku);
                    Log.i(TAG, "字体 = 方正综艺体（来自导入包 " + fzSrc + "）");
                } else if (fzBak.exists()) {
                    copyTo(fzBak, fz);
                    Log.i(TAG, "字体 = 方正综艺体（来自备份）");
                } else if (fzDis.exists()) {
                    if (fz.exists()) fz.delete();
                    if (!fzDis.renameTo(fz)) Log.w(TAG, "还原 FZZYJW.TTF 失败");
                } else {
                    // 没有方正字体（没导入 / 更新包里也没有）→ 回退文泉驿
                    Log.w(TAG, "没有方正字体（未导入或更新包不含 FZZYJW.TTF），回退文泉驿");
                    if (ttc.exists()) copyTo(ttc, ziku);
                }
            }

            Log.i(TAG, "字体现状: FZZYJW.TTF=" + fz.exists() + "(" + (fz.exists() ? fz.length() : 0) + "B)"
                    + " .disabled=" + fzDis.exists()
                    + " ZIKU.ttf=" + ziku.exists() + "(" + (ziku.exists() ? ziku.length() : 0) + "B)"
                    + " wqy.ttc=" + ttc.exists());
        } catch (Throwable t) {
            Log.w(TAG, "切字体出错（继续启动，不因此拦住固件）: " + t);
        }
    }

    /** 自定义字体的来源（界面选完写这里；null = 没选）。 */
    public static File FONT_CUSTOM = null;

    /** 把一个文件拷成另一个（覆盖）。失败只记日志 —— 字体问题不该拦住固件启动。 */
    private static void copyTo(File src, File dst) {
        try {
            if (src == null || !src.exists()) return;
            File p = dst.getParentFile();
            if (p != null) p.mkdirs();
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] b = new byte[64 * 1024];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                out.flush();
            } finally { in.close(); out.close(); }
            Log.i(TAG, "拷贝字体 " + src.getName() + " → " + dst.getName() + " (" + dst.length() + "B)");
        } catch (Throwable t) {
            Log.w(TAG, "拷贝字体失败 " + src + " → " + dst + ": " + t);
        }
    }

    /** 伪串口目标文件（安卓没 socat，用普通文件顶替 —— WSL 实测可行）。 */
    public void prepareFakeTty() throws IOException {
        runDir().mkdirs();
        // 两块屏共 4 个：前屏 fakeA/fakeB，侧屏 fakeC/fakeD。
        // 一次全建齐 —— 两块屏的固件启动时间不同，缺哪个都会让那一块开不了串口。
        for (String n : allSerialFiles()) {
            File f = new File(runDir(), n);
            if (!f.exists()) f.createNewFile();
        }
    }

    /**
     * 把启动环境落到 **startup.log**（独立文件，不会被 pb.start() 截断）。
     *
     * 里面记录的是排查"固件起不来"最需要的东西：
     * 环境变量、命令行、设备 ABI、Android 版本、以及**两个 ELF 的头几个字节**
     * （用来确认文件真的解出来了、没被截断、确实是 armel ELF）。
     */
    private void writeStartupInfo(List<String> cmd, java.util.Map<String, String> env) {
        try {
            runDir().mkdirs();
            StringBuilder b = new StringBuilder();
            b.append("===== 固件启动环境 =====\n");
            for (String k : new String[]{"LZSHM_DIR", "LZSEM_DIR", "LZPREFIXMAP", "QWS_DISPLAY",
                    "HOME", "QT_PLUGIN_PATH", "QT_QWS_FONTDIR", "LZ_TTYMAP", "LZSHIM_DEBUG"}) {
                b.append("  ").append(k).append('=').append(env.get(k)).append('\n');
            }
            b.append("  命令行: ").append(cmd).append('\n');
            b.append("\n===== 设备 =====\n");
            b.append("  机型: ").append(android.os.Build.MANUFACTURER).append(' ')
                    .append(android.os.Build.MODEL).append('\n');
            b.append("  Android ").append(android.os.Build.VERSION.RELEASE)
                    .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n");
            b.append("  ABI列表: ").append(java.util.Arrays.toString(
                    android.os.Build.SUPPORTED_ABIS)).append('\n');
            b.append("  32位ABI: ").append(java.util.Arrays.toString(
                    android.os.Build.SUPPORTED_32_BIT_ABIS)).append('\n');
            b.append("  nativeLibDir: ").append(libDir()).append('\n');
            // 装载诊断：直接回答"为什么装不进去"
            b.append('\n').append(diagnoseLoader());
            // 32 位 ARM 探针：一刀切开"环境问题"与"补丁问题"
            //    （加：鸿蒙手机上固件装载成功后瞬间 SIGSEGV、fw.log 一个字都没有，
            //      而 WSL 和 MuMu 上都正常。光看固件日志分不清是环境还是补丁，
            //      所以每轮启动都跑一次这个静态探针，结论直接写进 startup.log。）
            b.append("\n===== 32 位 ARM 探针（判断是环境还是补丁）=====\n");
            b.append(runCanary());
            // busstop_picture 清空结果 —— 已知的坑：那目录里的图是固件生成的，
            //   预先留着会让固件跳过生成、导致"帧收到了但线路不显示"。
            //   写进 startup.log 才能在手机上一眼确认这次到底清干净没有。
            b.append("\n===== 固件生成目录（必须为空：图 + 线路数据）=====\n");
            b.append("  上次清空: ").append(busstopClearInfo()).append('\n');
            File bp = new File(homeDir(), "busstop_picture");
            int bpN = 0;
            File[] bpK = bp.listFiles();
            if (bpK != null) for (File k : bpK) bpN += countFiles(k);
            b.append("  busstop_picture 当前文件数: ").append(bpN).append(bp.exists() ? "" : "（目录不存在）").append('\n');
            File rt2 = new File(homeDir(), "route");
            int rt2N = 0;
            File[] rt2K = rt2.listFiles();
            if (rt2K != null) for (File k : rt2K) rt2N += countFiles(k);
            b.append("  route 当前文件数: ").append(rt2N).append(rt2.exists() ? "" : "（目录不存在）").append('\n');
            b.append("  Qt 字形缓存: ").append(qtCacheClearInfo()).append('\n');
            b.append("\n===== 关键文件 =====\n");
            b.append("  当前固件: ").append(fw).append("（").append(firmwareLabel(fw))
                    .append("，画面高度 ").append(shmH[0]).append("）\n");
            for (File f : new File[]{new File(libDir(), "libldlinux.so"),
                    firmwareBin(0), firmwareBin(1),
                    new File(rootfsDir(), "liblzipc.so")}) {
                b.append("  ").append(f.getAbsolutePath())
                        .append("  存在=").append(f.exists())
                        .append("  大小=").append(f.length())
                        .append("  可读=").append(f.canRead())
                        .append("  可执行=").append(f.canExecute())
                        .append("  md5=").append(md5Of(f)).append('\n');
            }
            writeText(new File(runDir(), "startup.log"), b.toString());
        } catch (Throwable t) {
            Log.w(TAG, "写 startup.log 失败: " + t);
        }
    }

    /**
     * 往 **history.log** 追加一条运行期事件。
     *
     * 为什么专门开一个文件：fw.log 会被 `pb.start()` 截断、startup.log 会被每次启动覆盖
     * （这两个坑我都踩过）。所以"固件崩了几次、每次怎么死的"这类**跨轮次的历史**，
     * 必须有一个**只追加、没人覆盖**的地方 —— 就是它。
     */
    public void appendHistory(String line) {
        try {
            runDir().mkdirs();
            java.io.FileOutputStream fo = new java.io.FileOutputStream(
                    new File(runDir(), "history.log"), true);
            fo.write((new java.text.SimpleDateFormat("HH:mm:ss")
                    .format(new java.util.Date()) + "  " + line + "\n").getBytes("UTF-8"));
            fo.close();
        } catch (Throwable t) {
            Log.w(TAG, "写 history.log 失败: " + t);
        }
    }

    /**
     * 装载诊断 —— 起固件**之前**先查一遍"这台设备能不能装下这个程序"。
     *
     * 为什么需要：鸿蒙上失败时报的是
     *     libfw332.so: failed to map segment from shared object
     * 这句话太笼统，对应好几种完全不同的病因。这里把它拆开逐项查：
     *
     *   ① **文件本身**：ELF 头对不对、32 位还是 64 位、段地址多少 —— 排除低级问题
     *   ② **内核让不让执行**：读 `/proc/sys/abi/*`（Android 会在这里列出支持的 ABI）
     *      —— 这是"内核认不认 armel"的直接证据，不是猜
     *   ③ **低地址映射限制**：读 `/proc/sys/vm/mmap_min_addr` 最关键
     *      —— 固件的第一个段在 **0x8000（32KB）**。如果这个值大于 0x8000，
     *         非 PIE 程序就装不进去，**正好产生 "failed to map segment"**
     *   ④ **进程地址空间限制**：`/proc/self/limits`
     *   ⑤ **实际试映射**：真去 mmap 0x8000 那块地址，看内核给不给
     *      —— 最硬的证据：不信任何参数，直接试
     */
    public String diagnoseLoader() {
        StringBuilder b = new StringBuilder();
        b.append("===== 装载诊断 =====\n");
        try {
            File fwBin = firmwareBin(0);
            File ld = new File(libDir(), "libldlinux.so");

            b.append("① 文件检查（当前固件: ").append(fw).append("）\n");
            for (File f : new File[]{ld, fwBin}) {
                b.append("   ").append(f.getName()).append("  ").append(f.length()).append(" 字节\n");
                b.append("     ").append(describeElf(f)).append('\n');
            }

            b.append("② 内核 ABI 支持（/proc/sys/abi/）\n");
            File abiDir = new File("/proc/sys/abi");
            if (abiDir.isDirectory()) {
                String[] names = abiDir.list();
                if (names != null && names.length > 0) {
                    for (String n : names) b.append("   ").append(n).append('\n');
                } else {
                    b.append("   （空 —— 内核没有注册任何额外 ABI）\n");
                }
            } else {
                b.append("   （没有 /proc/sys/abi 目录）\n");
            }

            b.append("③ 低地址映射限制（固件段在 0x8000）\n");
            String mma = readProcFile("/proc/sys/vm/mmap_min_addr");
            b.append("   mmap_min_addr = ").append(mma == null ? "(读不到)" : mma.trim()).append('\n');
            if (mma != null) {
                try {
                    long v = Long.parseLong(mma.trim());
                    b.append("   → ").append(v <= 0x8000
                            ? "允许映射到 0x8000（低地址不是障碍）"
                            : ("禁止映射 " + v + " 以下的地址，而固件段在 0x8000 —— "
                               + "这会直接导致 failed to map segment")).append('\n');
                } catch (Exception ignore) {}
            }

            b.append("④ 进程地址空间限制（/proc/self/limits）\n");
            String lim = readProcFile("/proc/self/limits");
            if (lim != null) {
                for (String line : lim.split("\n")) {
                    if (line.contains("address space") || line.contains("Max data")) {
                        b.append("   ").append(line.trim()).append('\n');
                    }
                }
            } else {
                b.append("   （读不到）\n");
            }

            // 这里原来只试 0x8000 / 0x10000（那两版固件的段地址）。
            //   "合并"这套固件是**原版地址**（段在 0x8000），所以这里直接按当前固件
            //   自己声明的最低段地址来试，结论才有意义。
            long need = firmwareFirstLoadAddr();
            b.append("⑤ 实际试映射（最硬的证据，按当前固件的段地址）\n");
            if (need > 0) b.append("   ").append(tryMapAt(need)).append('\n');
            b.append("   ").append(tryMapAt(0x8000)).append('\n');
            b.append("   ").append(tryMapAt(0x10000)).append('\n');

            b.append("=====================\n");
        } catch (Throwable t) {
            b.append("诊断出错: ").append(t).append('\n');
        }
        return b.toString();
    }

    /** 读 ELF 头，报出关键信息（机器类型决定"内核认不认"）。 */
    private String describeElf(File f) {
        try {
            byte[] h = new byte[64];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(h);
            in.close();
            if (n < 64) return "文件太短";
            if (!(h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F')) return "不是 ELF";
            int elfClass = h[4] & 0xff;
            int machine = (h[18] & 0xff) | ((h[19] & 0xff) << 8);
            int type = (h[16] & 0xff) | ((h[17] & 0xff) << 8);
            long entry = readU32LE(h, 24);
            String cls = elfClass == 1 ? "32位" : elfClass == 2 ? "64位" : "?";
            String m = machine == 40 ? "ARM(32位)" : machine == 183 ? "AArch64(64位)"
                     : machine == 62 ? "x86-64" : ("machine=" + machine);
            String t2 = type == 2 ? "EXEC(非PIE)" : type == 3 ? "DYN(PIE)" : ("type=" + type);
            return cls + "  " + m + "  " + t2 + "  入口=0x" + Long.toHexString(entry);
        } catch (Throwable t) { return "读失败: " + t; }
    }

    private static long readU32LE(byte[] b, int off) {
        return (b[off] & 0xffL) | ((b[off + 1] & 0xffL) << 8)
             | ((b[off + 2] & 0xffL) << 16) | ((b[off + 3] & 0xffL) << 24);
    }

    private String readProcFile(String path) {
        try {
            byte[] buf = new byte[8192];
            FileInputStream in = new FileInputStream(path);
            int n = in.read(buf);
            in.close();
            return n > 0 ? new String(buf, 0, n, "UTF-8") : "";
        } catch (Throwable t) { return null; }
    }

    // ==================================================================
    //  Android 4 兼容小工具
    // ==================================================================

    /**
     * 建软链 —— 兼容 Android 4。
     *
     * <p>API ≥ 21 用 {@code android.system.Os.symlink}；老系统（Android 4.x）没有这个类，
     * 退到 shell 的 {@code ln -s}。两条都失败返回 false，调用方自己决定是拷贝还是放弃。
     */
    private static boolean makeSymlink(String target, String linkPath) {
        if (M_SYMLINK != null) {
            try {
                M_SYMLINK.invoke(null, target, linkPath);
                return true;
            } catch (Throwable t) {
                // 落到下面用 ln 再试一次
            }
        }
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"ln", "-s", target, linkPath});
            return p.waitFor() == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (p != null) p.destroy(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 朴素文件拷贝 —— 替代 {@code java.nio.file.Files.copy}（那个要 API 26）。
     *
     * <p>只在「软链建不出来」的兜底路径上用，一个 11MB 的 Qt 库拷一份完全可接受。
     */
    private static void copyFileSimple(File src, File dst) throws IOException {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 真的去 mmap 一块指定地址的内存 —— 关于"低地址能不能用"最硬的证据。
     *
     * ⚠ 用 MAP_FIXED 会**覆盖**已有映射，所以这里只是短暂申请+立刻释放，
     *   而且只试一个小页；失败就说明这个地址不可用。
     */
    private String tryMapAt(long addr) {
        if (android.os.Build.VERSION.SDK_INT < 21) {
            Boolean ok = canMapAtLegacy(addr);
            return "mmap(0x" + Long.toHexString(addr) + ") → "
                    + (ok == null ? "? 读不到 mmap_min_addr，无法判断"
                       : (ok ? "✓ 内核允许（读 /proc 判断）" : "✗ mmap_min_addr 比它大"));
        }
        long p = -1;
        try {
            // ⚠ Os.mmap 的 fd 参数类型是 FileDescriptor（不是 int）——
            //   匿名映射要传 null（传 -1 编译不过）
            p = ((Long) M_MMAP.invoke(null, Long.valueOf(addr), Long.valueOf(4096),
                    Integer.valueOf(PROT_RW), Integer.valueOf(MAP_FLAGS), null, Long.valueOf(0)))
                    .longValue();
            boolean ok = (p == addr);
            if (ok) { try { M_MUNMAP.invoke(null, Long.valueOf(p), Long.valueOf(4096)); } catch (Throwable ignore) {} }
            return "mmap(0x" + Long.toHexString(addr) + ") → "
                    + (ok ? "✓ 成功（内核允许）" : "✗ 内核给了别的地址: " + p);
        } catch (Throwable t) {
            return "mmap(0x" + Long.toHexString(addr) + ") → ✗ " + t;
        }
    }

    /**
     * 起固件前的**最后一道关卡**：检查这台设备允不允许固件装载，不允许就尽量自救。
     *
     * 【为什么需要】（已用内核级证据查清的因果链）
     *   固件是 **非 PIE**，第一个段**固定在 0x8000**（GCC 4.7 时代的链接默认值）。
     *   现代内核的 `vm.mmap_min_addr` 默认 32768 —— 边界**正好卡在 0x8000**：
     *     · = 32768 的设备 → 放行（小米平板、MuMu 都是这个值）
     *     · > 32768 的设备 → 拒绝（鸿蒙上实测 `mmap(0x8000) → EPERM`）
     *   一旦被拒，加载器就报 "failed to map segment from shared object"、退出码 127。
     *
     * 【试过的、走不通的路】（别重复踩）
     *   · 改固件段地址：零 R_ARM_RELATIVE 重定位，代码里全是硬编码绝对地址；
     *     完整平移（段+动态指针+重定位+节头）后仍 SIGSEGV —— 崩在主程序自己的 init
     *   · 让内核直接执行（绕开 ld.so）：`strace: execve() = -1 EPERM`，内核路径同样受限
     *   · 唯一不需要源码的办法是 qemu（它自己做加载），但那要另打包
     *
     * 【所以这里做两件事】
     *   ① **自救**：如果设备有 root（`su` 可用），把 mmap_min_addr 调回 32768 —— 这一步能直接解决问题
     *   ② **说人话**：自救不了就明确告诉用户"是内核限制，不是 App 坏了"，而不是让他看天书
     *
     * @return null 表示可以继续；否则返回给用户看的说明
     */
    public String ensureLowMmapAllowed() {
        // 关键：**按固件自己声明的段地址来测**，不要写死 0x8000。
        //   固件本体换成了重定位版，段从 0x8000 搬到了 0x10000。
        //   而这里原来写死检查 0x8000 —— 结果在鸿蒙手机上，明明固件已经不需要低地址了，
        //   却被这个检查拦住不让跑（用户看到的就是那个"内核限制"弹窗）。
        //   教训：判据要跟着被判断的对象走，不能写死。
        //
        // **判定逻辑回到 v7（只信 canMapAt 实测）**。
        //   中途我曾加过一条"先读 mmap_min_addr 数值就放行"的旁路，那是为了绕开
        //   canMapAt 在这台机器上的假阴性；但真正的病根不在旁路，而在 canMapAt 自己：
        //   它引用了 OsConstants.MAP_ANONYMOUS —— 这台 Android 9 的 core-libart 里
        //   根本没有这个字段，sget 直接抛 NoSuchFieldError，于是 canMapAt 恒定返回 false。
        //   把 MAP_ANONYMOUS 换成字面量 0x20 之后，canMapAt 就恢复了分辨能力，
        //   旁路也就不需要了（留着反而会掩盖真的内核限制）。
        long need = firmwareFirstLoadAddr();
        if (need <= 0) {
            need = 0x10000;                 // 读不出来就按重定位版的要求测
        }

        // 放行时返回 null（下面直接 return 这个空串引用）
        String allowed = null;

        if (canMapAt(need)) {
            Log.i(TAG, "设备允许映射 0x" + Long.toHexString(need) + "，固件可以装载");
            return allowed;
        }
        Log.w(TAG, "设备**禁止**映射 0x" + Long.toHexString(need) + " —— 固件会装载失败");

        // 自救：有 root 就把它调回来
        appendHistory("检测到 mmap(0x" + Long.toHexString(need) + ") 被拒，尝试自救");
        if (tryLowerMmapMinAddr()) {
            if (canMapAt(need)) {
                appendHistory("自救成功：已把 mmap_min_addr 调到 4096");
                Log.i(TAG, "自救成功");
                return allowed;
            }
            appendHistory("调了 mmap_min_addr 但仍然映射不了 —— 可能被别的机制挡住");
        } else {
            appendHistory("自救失败：没有 root 权限");
        }

        return "这台设备不支持这个程序。\n\n"
             + "原因（实测确认）：\n"
             + "  本机内核禁止映射到低地址\n"
             + "     实测 mmap(0x" + Long.toHexString(need) + ") → 被拒\n"
             + "  而凑企鹅导程屏固件是 2012 年编的非 PIE 程序，段地址是写死的（0x8000）\n\n"
             + "当前固件: " + fw + "（" + firmwareLabel(fw) + "）\n"
             + "能用的办法：\n"
             + "  · 换一台设备（多数安卓机的 mmap_min_addr 是 32768，0x10000 完全够）\n"
             + "  · 或让设备 root 后运行本 App（会自动调低限制）\n"
             + "  · 或找固件厂家重新链接一版（把起始地址改到 0x10000 以上就行）\n\n"
             + "──────── 排查用：App 眼里的固件实况 ────────\n"
             + firmwareFacts()
             + "\n──────── 排查用：32 位 ARM 探针 ────────\n"
             + runCanary();
    }

    /**
     * 读固件 ELF 里**第一个可装载段**的虚拟地址 —— 也就是"内核至少要允许映射到哪"。
     *
     * 为什么要读它而不是写死常数：原始固件是 0x8000、重定位版是 0x10000，
     * 写死任何一个都会在换版本时出错（这个坑刚踩过）。
     * 只在内存里读 64 字节头部 + 程序头表，不做任何写操作。
     */
    private long firmwareFirstLoadAddr() {
        return firstLoadAddrOf(firmwareBin(0));
    }

    /** 读任意一个固件 ELF 的最低 PT_LOAD 地址（多固件切换后，凡是要看"段在哪"的地方都走它）。 */
    private long firstLoadAddrOf(File fwFile) {
        try {
            FileInputStream in = new FileInputStream(fwFile);
            // ⚠ InputStream.read() **不保证一次读满** —— 必须循环读（这里原来偷懒写了一次 read，
            //   是可疑点之一；改成 readFully 语义，读不满就报错而不是拿半截数据去解析）
            byte[] h = new byte[52];
            if (!readFully(in, h)) { in.close(); return -1; }
            long e_phoff = readU32LE(h, 28);
            int e_phnum = (h[44] & 0xff) | ((h[45] & 0xff) << 8);
            // ⚠ skip() 也**不保证跳够** —— 同样要循环
            if (!skipFully(in, e_phoff - 52)) { in.close(); return -1; }
            int want = 32 * Math.min(e_phnum, 16);
            byte[] ph = new byte[want];
            if (!readFully(in, ph)) { in.close(); return -1; }
            in.close();
            long first = Long.MAX_VALUE;
            for (int i = 0; i + 32 <= want; i += 32) {
                long type = readU32LE(ph, i);
                if (type != 1) continue;                 // 只要 PT_LOAD
                long vaddr = readU32LE(ph, i + 8);
                if (vaddr < first) first = vaddr;
            }
            return first == Long.MAX_VALUE ? -1 : first;
        } catch (Throwable t) {
            Log.w(TAG, "读固件段地址失败: " + t);
            return -1;
        }
    }

    /** 循环读到读满为止（FileInputStream.read 一次不保证读满）。 */
    private static boolean readFully(FileInputStream in, byte[] buf) {
        try {
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) return false;
                off += n;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 循环跳过，直到跳够或到文件尾。 */
    private static boolean skipFully(FileInputStream in, long n) {
        try {
            if (n <= 0) return true;
            long done = 0;
            while (done < n) {
                long s = in.skip(n - done);
                if (s <= 0) {
                    if (in.read() < 0) return false;      // skip 返回 0 时退化成单字节读
                    s = 1;
                }
                done += s;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把"App 眼里的固件实况"拼成一段文字，直接显示给用户—— 用于排查
     * "我明明换了补丁版，App 却还在按旧地址检查"这类问题。
     * 不用猜、不用连 adb：弹窗里直接看到路径、大小、md5、以及解析出的段地址。
     */
    public String firmwareFacts() {
        StringBuilder b = new StringBuilder();
        try {
            File fwBin = firmwareBin(0);
            b.append("当前固件: ").append(fw).append("（").append(firmwareLabel(fw))
                    .append("，画面 ").append(SHM_W).append("x").append(shmH[0]).append("）\n");
            b.append("固件路径: ").append(fwBin.getAbsolutePath()).append('\n');
            b.append("libDir(): ").append(libDir()).append('\n');
            b.append("存在: ").append(fwBin.exists()).append("   大小: ").append(fwBin.length()).append('\n');
            b.append("md5: ").append(md5Of(fwBin)).append('\n');
            b.append("（332 原版固件 md5 = 28c11617b6547ccff8223c36660b2602，"
                    + "App 里的是它逐字节原样的一份）\n");
            long need = firstLoadAddrOf(fwBin);
            b.append("解析出的第一个段地址: ");
            b.append(need > 0 ? ("0x" + Long.toHexString(need)) : "解析失败");
            b.append('\n');
            b.append("（这套固件都是原版地址：应为 0x8000）\n");
            b.append("ELF 头前 64 字节:\n");
            byte[] h = new byte[64];
            FileInputStream in = new FileInputStream(fwBin);
            int n = in.read(h);
            in.close();
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < n; i++) {
                hex.append(String.format("%02x ", h[i]));
                if ((i + 1) % 16 == 0) hex.append('\n');
            }
            b.append(hex);
        } catch (Throwable t) {
            b.append("读取失败: ").append(t);
        }
        return b.toString();
    }

    /**
     * 老系统（Android 4，没有 android.system.Os）判断某个地址能不能 mmap。
     *
     * <p>退化成读 ：内核的规则就是「映射地址必须 &gt;= 这个值」，
     * 语义和真的去 mmap 一次等价，而且**不会**像 MAP_FIXED 那样有覆盖已有映射的风险。
     *
     * @return true/false = 判断结果；null = 读不到 /proc，无法判断
     */
    private Boolean canMapAtLegacy(long addr) {
        String s = readProcFile("/proc/sys/vm/mmap_min_addr");
        if (s == null) return null;
        try {
            long min = Long.parseLong(s.trim());
            return addr >= min;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 试试能不能在指定地址 mmap（MAP_FIXED）。这是判断内核限制最直接的办法。 */
    private boolean canMapAt(long addr) {
        if (android.os.Build.VERSION.SDK_INT < 21) {
            Boolean ok = canMapAtLegacy(addr);
            return ok == null ? true : ok;   // 读不到就乐观放行，让固件自己去试
        }
        try {
            long p = ((Long) M_MMAP.invoke(null, Long.valueOf(addr), Long.valueOf(4096),
                    Integer.valueOf(PROT_RW), Integer.valueOf(MAP_FLAGS), null, Long.valueOf(0)))
                    .longValue();
            if (p == addr) {
                try { M_MUNMAP.invoke(null, Long.valueOf(p), Long.valueOf(4096)); } catch (Throwable ignore) {}
                return true;
            }
            return false;
        } catch (Throwable t) {
            Log.i(TAG, "mmap(0x" + Long.toHexString(addr) + ") 失败: " + t);
            return false;
        }
    }

    /**
     * 尝试用 root 把 mmap_min_addr 调回 32768。
     *
     * 为什么要试这个：安卓默认值本来就是 32768（AOSP 的 init 就是这么设的），
     * 是某些 ROM 把它调高了才导致老程序装不进去。有 root 的话调回去**完全合理**。
     * 没有 root 就安静失败，不弹任何东西。
     */
    private boolean tryLowerMmapMinAddr() {
        String[] suPaths = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "su"};
        for (String su : suPaths) {
            if (!su.equals("su") && !new File(su).exists()) continue;
            try {
                // 原值是 32768、改的是回 32768 —— 那是"重定位版（段 0x10000）"时代写的。
                //   现在这套合进来的固件是**原版地址（段 0x8000）**，而内核的判定是 <= 才放行
                //   （0x8000 == 32768 仍然放行，但留一档余量更稳：4096）。
                ProcessBuilder pb = new ProcessBuilder(su, "-c",
                        "echo 4096 > /proc/sys/vm/mmap_min_addr");
                pb.redirectErrorStream(true);
                Process p = pb.start();
                boolean done = p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS);
                if (!done) { p.destroyForcibly(); continue; }
                int rc = p.exitValue();
                Log.i(TAG, "su(" + su + ") 调 mmap_min_addr 退出码=" + rc);
                if (rc == 0) return true;
            } catch (Throwable t) {
                // 没有 su / 被拒绝 —— 正常情况，继续试下一个
            }
        }
        return false;
    }

    /**
     * 探针：跑一个**静态 armel 小程序**，用来把"环境问题"和"补丁问题"一刀切开。
     *
     * 【为什么要它】（，被鸿蒙手机那个 SIGSEGV 逼出来的）
     *   现在的情况是：补丁版固件在 WSL（qemu + 真 ld.so）和 MuMu（同档 mmap_min_addr）
     *   上都能正常出画面，**只有那台鸿蒙手机装载成功后瞬间 SIGSEGV、且 fw.log 一个字都不打**。
     *   这说明它死在动态加载器内部 —— 但那到底是
     *       ① 这台设备/这个兼容层**根本跑不了 32 位 ARM 程序**（环境问题），还是
     *       ② 我的补丁**哪里还不对**（补丁问题）
     *   光看固件的日志分不出来。
     *
     *   这个探针（libcanary.so）是：
     *     · **静态链接**、没有 .dynamic —— 不经过 ld.so，排除掉加载器那一整层变量
     *     · 第一个段就在 **0x10000** —— 和补丁版固件要求完全一样
     *     · 它自己会打印一段话并返回 0
     *   所以：
     *     能跑出那段话 → 设备能跑 32 位 ARM、也能映射 0x10000 → 问题在补丁，继续查
     *     跑不出来     → 是环境/兼容层的限制 → 跟补丁无关，方向要换
     */
    public String runCanary() {
        File c = new File(libDir(), "libcanary.so");
        StringBuilder b = new StringBuilder();
        b.append("探针: ").append(c.getAbsolutePath()).append('\n');
        if (!c.exists()) {
            b.append("  ✗ 探针文件不存在（打包时漏了？）\n");
            return b.toString();
        }
        b.append("  大小: ").append(c.length())
         .append("   md5: ").append(md5Of(c)).append('\n');
        b.append("  （静态 armel、段在 0x10000、不经 ld.so）\n");
        try {
            ProcessBuilder pb = new ProcessBuilder(c.getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean done = p.waitFor(8, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                b.append("  ✗ 探针 8 秒没退出（卡住了）\n");
                return b.toString();
            }
            byte[] out = new byte[8192];
            // 探针 v2 的输出比 v1 长得多（要报告 ldrex 结果 + 逐级内存），
            // 缓冲要够大，而且要把已有内容全读出来（read 一次不保证读满）
            int total = 0;
            long deadline = System.currentTimeMillis() + 3000;
            while (total < out.length && System.currentTimeMillis() < deadline) {
                int n = p.getInputStream().read(out, total, out.length - total);
                if (n <= 0) break;
                total += n;
            }
            String s = total > 0 ? new String(out, 0, total, "UTF-8") : "";
            int rc = p.exitValue();
            b.append("  退出码: ").append(rc).append('\n');
            b.append("  输出: ").append(s.trim().isEmpty() ? "(空)" : s.trim()).append('\n');
            if (rc == 0) {
                b.append("  ✓ 结论：这台设备**能**跑 32 位 ARM、**能**映射 0x10000\n");
                b.append("     → 固件若仍失败，问题在补丁，不在环境\n");
            } else {
                b.append("  ✗ 结论：这台设备**跑不了**这个静态 32 位 ARM 程序\n");
                b.append("     → 是环境/兼容层的限制，跟补丁无关\n");
            }
        } catch (Throwable t) {
            b.append("  ✗ 起探针就失败了: ").append(t).append('\n');
        }
        return b.toString();
    }

    /** 算文件 md5（用来确认设备上那份和打包时是同一个文件）。 */
    public static String md5Of(File f) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[65536];
            int r;
            while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
            in.close();
            StringBuilder s = new StringBuilder();
            for (byte x : md.digest()) s.append(String.format("%02x", x));
            return s.toString();
        } catch (Throwable t) { return "(算不了: " + t + ")"; }
    }

    /**
     * 描述帧缓冲现状 —— **判断"固件到底画了没有"的硬证据**。
     *
     * 为什么要专门做这件事：日志正常**不等于**画面出来了。
     * 固件可能起来了、连上屏了、读到了素材，但一幅都没画（或者画完就被清了）。
     * 只有去数那块内存里的**非零像素**才能分清：
     *   非零 = 0  → 固件确实没画 → 查固件/素材/配置
     *   非零 > 0  → 固件画了 → 那问题在 App 的显示/旋转/尺寸这一层
     */
    public String describeFramebuffer() {
        StringBuilder b = new StringBuilder();
        try {
            File f = new File(shmDir(), shmFileName());
            b.append("  文件: ").append(f.getAbsolutePath()).append('\n');
            b.append("  存在: ").append(f.exists()).append("  大小: ").append(f.length())
                    .append("  （应为 ").append(QVFB_DATA_OFFSET + (long) SHM_W * 4 * shmH[0]).append("）\n");
            File alias = new File(shmDir(), "default");
            b.append("  default 别名: ").append(alias.exists())
                    .append(alias.exists() ? (" -> " + (alias.getCanonicalPath())) : "").append('\n');
            if (!f.exists()) { b.append("  ✗ 帧缓冲不存在\n"); return b.toString(); }

            // 读头部
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                b.append("  头: w=").append(raf.readInt()).append(" h=").append(readIntLE(raf))
                        .append(" depth=").append(readIntLE(raf))
                        .append(" linesize=").append(readIntLE(raf))
                        .append(" dataoff=").append(readIntLE(raf)).append('\n');
            } finally { raf.close(); }

            // 数非零像素（抽样：每 7 个像素取一个，够判断"画没画"了）
            ByteBuffer px = mapPixels(f);
            px.position(0);
            int step = 7, nz = 0, total = 0, distinct = 0;
            java.util.HashSet<Integer> seen = new java.util.HashSet<Integer>();
            int n = px.asIntBuffer().remaining();
            for (int i = 0; i < n; i += step) {
                int v = px.getInt(i * 4);
                total++;
                if ((v & 0x00FFFFFF) != 0) nz++;
                if (seen.size() < 700) seen.add(v & 0x00FFFFFF);
            }
            distinct = seen.size();
            b.append("  抽样 ").append(total).append(" 像素：非零 ").append(nz)
                    .append("  颜色种类 ").append(distinct).append('\n');
            if (nz == 0) {
                b.append("  结论：全黑 —— **固件没有画任何东西**（问题在固件/素材/配置，不在 App 显示）\n");
            } else {
                b.append("  结论：**有画面**（").append(nz * 100 / Math.max(1, total))
                        .append("% 非零）—— 固件画了；若屏幕仍看不见，问题在 App 显示这一层\n");
            }
        } catch (Throwable t) {
            b.append("  读帧缓冲出错: ").append(t).append('\n');
        }
        return b.toString();
    }

    private static int readIntLE(RandomAccessFile r) throws IOException {
        int a = r.read(), b2 = r.read(), c = r.read(), d = r.read();
        return (d << 24) | (c << 16) | (b2 << 8) | a;
    }

    // ==================================================================
    // ⑤ 起固件（对应 lz-start.sh 的第 7 步）
    // ==================================================================

    /**
     * 清空 `home/busstop_picture` —— 那个目录里的图是**固件自己生成的**，不是素材。
     *
     * 为什么这件事是"每次起固件前必做"，见 {@link #startFirmware()} 里的长注释。
     * 简述：预先存在的图会让固件跳过生成 → 串口帧收到了但线路显示不出来。
     *
     * 行为：
     *   · 目录不存在 → 建一个空的（固件要往里面写，目录得先有）
     *   · 目录里所有文件/子目录 → 删掉（`up/`、`down/`、`else/` 三层一起）
     *   · **只删这个目录里的东西**，绝不碰 `home/` 下别的（picture/route/Settings 都是素材）
     */
    /**
     * 清空**固件自己生成**的那两个目录 —— 起固件前必做。
     *
     *用户指出来的两个坑，本质是同一个：
     *   · `busstop_picture/` —— 站牌底图、箭头、到站/离站拼图，**是固件算出来写进去的**；
     *   · `route/`          —— 上一次推给屏的线路数据（屏上残留的那条 130 就是这么来的）。
     *   这两样都**不是随包分发的素材**。包里带着它们（或上一次跑剩下的）会出两种毛病：
     *     ① 固件以为自己已经生成/已经收到过了，跳过该做的事；
     *     ② 屏上直接显示一条**并不存在**的线路。
     *
     * 为什么不能只从包里删：`unpackIfNeeded()` 是**只覆盖、不删除**的 ——
     *   包里删掉的文件，在已经装过旧版的设备上依然留在私有目录里。
     *   而且它**只在版本号变化时才重新解包**，所以必须每次起固件前自己清一遍。
     *
     * 为什么每次起都清：固件重新生成/重新接收都很快，
     *   而"带着旧数据启动"是确定会出问题的 —— 用一点启动时间换确定性，值得。
     *
     * ⚠ 只清这两个目录。`picture/`（宣传图）、`Settings/`、`config.txt` 都是**素材**，一律不动。
     */
    private void clearGeneratedDirs() {
        // **route（线路数据）永远不清**，只清 busstop_picture（固件生成物）。
        //   （10-05 那个开关原本连 route 一起清，是这次指出的 bug。）
        //    所以这里先看设置（默认**不清**），要清得自己去设置里打开。
        //
        // 【为什么做成开关而不是直接删掉】
        //   清这两个目录原本是为了"不带上一轮的旧图启动"。而不清的**好处**是：
        //   开机后屏上立刻显示上次的线路，不用干等着网页推数据 —— 对车上其实更有用。
        //   代价是"网页还没推新数据之前，屏上是旧线路"。
        //   留个开关，万一真出现旧线路残留，用户自己就能打开，不用等我重编 APK。
        boolean clear = prefs().getBoolean("clearOnBoot", false);
        if (!clear) {
            lastBusstopClear = "（设置里关了：开机不清 busstop_picture）";
            Log.i(TAG, "跳过 busstop_picture 清理（设置 clearOnBoot=false）；route 始终不清");
        } else {
            // 修 bug（约定：切换配置不得丢失线路数据）：
            //   原来这里对两块屏都清 route。侧屏自从改走 home_cp/route 之后，
            //   `clearGenerated(0, "route")` 删的就是**前屏真正的 home/route**（推送的线路数据），
            //   于是切完固件线路就没了。**route 是用户推送的数据，不是固件生成物，一律不清。**
            //   只清 busstop_picture —— 那才是固件每轮按当前线路自己重画的图。
            for (int disp = 0; disp < 2; disp++) {
                clearGenerated(disp, "busstop_picture");
            }
        }
        // Qt 的字形缓存**照旧清**（不受上面开关影响）——
        //用户说的是"route和picture"，没提字形缓存；而这个是**实测确认**的根因：
        //   缓存坏了 Qt 永远不会自己重建，画面会出现怪字（「首 OTYRO 末 QRYRT」那类）。
        //   见 clearQtFontCache 的注释。
        clearQtFontCache();
    }

    /**
     * 清掉 Qt 的字形缓存 `tmp/qtembedded-<N>/fonts/*.qsf`。
     *
     * 【这是"字画错"的根因】（实测确认，不是推断）
     *   Qt 4 按「字号+字重」把字形点阵缓存成 `<字号>_<字重>.qsf`。
     *   实测：把设备上所有 .qsf 删掉 → 重启 → 画面**全部恢复正常**：
     *     之前: 「首 OTYRO 末 QRYRT 额 YQ搜」「夯 黎 橇 戾」（怪字）
     *     之后: 「首 05:30 末 23:35 票价:2元」「曲阳路玉田路 玉田路曲阳路 …」（全对）
     *   根因就是缓存里的字形是坏的 —— 一旦坏，Qt 认为缓存有效就永远不重建，
     *   所以必须由我们主动清。
     *
     * 【只清 .qsf，保留 fontdb】
     *   fontdb 记录"字体目录里有哪几个字体文件"，字体没变就不用重建；
     *   .qsf 才是字形点阵缓存。删掉后 Qt 按当前字体重建，代价只是首次渲染稍慢。
     *
     * 【两块屏各自的目录都要清】
     *   前屏是 qtembedded-0、侧屏是 qtembedded-1，各有一份缓存。
     */
    private void clearQtFontCache() {
        File tmpRoot = new File(root, "tmp");
        int total = 0;
        for (int disp = 0; disp < 2; disp++) {
            File dir = new File(tmpRoot, "qtembedded-" + disp + "/fonts");
            if (!dir.isDirectory()) continue;
            File[] kids = dir.listFiles();
            if (kids == null) continue;
            int n = 0;
            for (File k : kids) {
                if (k.isFile() && k.getName().endsWith(".qsf")) {
                    if (k.delete()) n++;
                }
            }
            if (n > 0) Log.i(TAG, "清掉屏" + disp + " 的 Qt 字形缓存 " + n + " 个（.qsf）");
            total += n;
        }
        lastQtCacheClear = "清掉 " + total + " 个 .qsf";
    }

    /** 最近一次清 Qt 字形缓存的结果（给 startup.log 看，排查用）。 */
    private volatile String lastQtCacheClear = "（还没清过）";

    public String qtCacheClearInfo() { return lastQtCacheClear; }

    /**
     * 清空第 `disp` 块屏的某个生成目录。
     *
     * 路径从"共享的 home/"改成 {@link #genDirFor}(disp, name) ——
     *   两块屏各有各的 route / busstop_picture，不再互相踩（详见 genDirFor 的注释）。
     */
    private void clearGenerated(int disp, String name) {
        File dir = genDirFor(disp, name);
        try {
            if (!dir.exists()) {
                dir.mkdirs();
                lastBusstopClear += name + disp + "=新建; ";
                Log.i(TAG, "屏" + disp + " " + name + " 不存在，已建空目录：" + dir);
                return;
            }
            int n = deleteChildren(dir);
            int left = dir.listFiles() == null ? 0 : dir.listFiles().length;
            lastBusstopClear += name + "=清" + n + "剩" + left + "; ";
            Log.i(TAG, "已清空 " + name + "（删了 " + n + " 项）");
        } catch (Throwable t) {
            // 清不掉不该拦住启动 —— 但那说明这次很可能还是老样子，所以记明确一点
            lastBusstopClear += name + "=失败(" + t + "); ";
            Log.w(TAG, "清空 " + name + " 失败（可能导致显示不对）: " + t);
        }
    }
    /**
     * 手动清空**两块屏的 route（线路数据）**，返回给用户看的一句话。
     *
     * <h3>为什么单独做一个手动入口，而不是塞进"开机清空"开关</h3>
     * 开机的 `clearGeneratedDirs()` 刻意**永不清 route**（约定）：
     * route 是推上来的线路数据，不是固件生成物，清了就等于开机空屏等数据。
     * 但偶尔真需要它 —— 比如换了线路、或上一份数据把固件状态搞乱了，
     * 这时候要的是"**现在**清掉、立刻重新推"，而不是"以后每次开机都清"。
     * 所以做成一次性按钮：点一下清当前这份，不动设置。
     *
     * <h3>清完会发生什么</h3>
     * route 目录清空后，固件下次读不到线路数据，会回到「请发送线路数据」的等待态；
     * 网页/巴士通重新推一份就能恢复。**不会**动 busstop_picture（那是固件重画的图）。
     */
    public String clearRouteNow() {
        StringBuilder sb = new StringBuilder();
        for (int disp = 0; disp < 2; disp++) {
            File dir = genDirFor(disp, "route");
            int before = dir.listFiles() == null ? 0 : dir.listFiles().length;
            clearGenerated(disp, "route");
            int after = dir.listFiles() == null ? 0 : dir.listFiles().length;
            sb.append("屏").append(disp).append(": ").append(before).append(" → ")
              .append(after).append(" 项\n");
            Log.i(TAG, "手动清 route：屏" + disp + " " + before + " → " + after + " 项");
        }
        return sb.toString().trim();
    }

    /**
     * PTY 实例（加）。桥写帧就往它的 master fd 写。
     *
     * 时序：垫片在固件进程里建 PTY 并把 master fd 通过 AF_UNIX socket 递出来；
     *   本 App 连上去收 fd。**必须在固件启动之后**调用（垫片的 socket 是随固件起的）。
     */
    private LzPty pty;

    public LzPty pty() { return pty; }

    /**
     * 连垫片的 socket 把 PTY master fd 收过来。
     * @return 收到的 fd 个数；&lt;0 失败
     */
    public int connectPty() {
        return connectPty(false);
    }

    /**
     * 连垫片的 PTY 递送 socket，把 master fd 收进来。
     *
     * 双屏时要连**两次**（两块屏各一个 socket，见
     *   {@link LzPty#defaultSockPath(java.io.File, int)}）。
     *   只连前屏的话，侧屏那 2 个 fd 永远拿不到 → 桥只往前屏写 →
     *   **双屏时只有一块屏动**。
     *
     * ⚠ 调用方是重试循环（侧屏固件起得晚），所以这里对"还没起来的那块屏"
     *   必须**安静地返回**、不能抛；[LzPty#receiveFrom] 已按屏去重，
     *   重复调用不会把同一批 fd 塞两遍。
     *
     * @param dual 是否双屏（false 时只连前屏，行为与改造前完全一致）
     * @return 目前累计收到的 fd 总数
     */
    public int connectPty(boolean dual) {
        if (pty == null) pty = new LzPty();
        File tmp = new File(root, "tmp");
        pty.receiveFrom(LzPty.defaultSockPath(tmp, 0), 0);
        if (dual) pty.receiveFrom(LzPty.defaultSockPath(tmp, 1), 1);
        Log.i(TAG, "connectPty(dual=" + dual + ") -> 累计 " + pty.count() + " 个 fd");
        // 【最终版】：**只有 388 启用"只写一路"，其它固件往每一路都写。**
        //
        //   为什么旧固件不能只写一路（用户连着报两次的问题）：
        //     两块屏的 fd 在同一个数组里（masters[0..N]=前屏、masters[N..M]=侧屏），
        //     而"哪一路是报站口"在侧屏上**不能假设跟主屏相同** ——
        //     只要假设错了，侧屏那一路就永远收不到 ⇒ 副屏不动。
        //     改造前的写法是"往每一路都写一遍"，笨但天然覆盖两块屏的所有端口，
        //     所以双屏一直好的。**旧固件恢复它。**
        //
        //   为什么 388 必须只写一路：
        //     388 有 4 个口，报站明确在 ttymxc2；往 4 路都灌 = 固件在别的口收到重复帧，
        //     行为不可预期（另一个 agent 用 strace 实测 fd_bzq 就是 ttymxc2）。
        //
        //   判据：这是不是 388。是 → setReportIndex(它在端口表里的下标)，否则 → -1（不启用）。
        LzSerialBridge br = LzSerialBridge.get();
        if (br != null) {
            int[] ports = portsForFirmware(fw);
            if ("388".equals(fw)) {
                br.setReportIndex(LzPty.reportIndexFor(ports, reportPortForFirmware(fw)));
            } else {
                br.setReportIndex(-1);      // 旧固件：往每一路都写（恢复原行为）
            }
        }
        return pty.count();
    }

    /**
     * 这套固件的**报站串口**是 ttymxc 几号。
     *
     * 388 是 2（另一个 agent 用 strace 实测：`openat("/dev/ttymxc2")` 才是报站口，
     * 而且它压根不开 ttymxc1 收报站）；其余固件都是 1。
     */
    public static int reportPortForFirmware(String firmware) {
        if ("388".equals(firmware)) return 2;
        return 1;
    }

    /** 最近一次清空"固件生成目录"的结果（给界面/日志看，排查用）。 */
    private volatile String lastBusstopClear = "（还没清过）";

    public String busstopClearInfo() { return lastBusstopClear; }

    /** 数一个目录（含子目录）里的文件总数 —— 给 startup.log 报"清干净没有"。 */
    private static int countFiles(File f) {
        if (f.isFile()) return 1;
        File[] kids = f.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File k : kids) n += countFiles(k);
        return n;
    }

    /** 删掉一个目录下的所有子项，返回删掉的项数。目录本身保留。 */
    private static int deleteChildren(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File k : kids) {
            if (deleteRecursively(k)) n++;
        }
        return n;
    }

    /** 递归删除（文件/目录都可以）。返回是否删干净。 */
    private static boolean deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursively(k);
        }
        return f.delete();
    }

    public boolean startFirmware() throws IOException { return startFirmware(0); }

    /**
     * 起第 `disp` 块屏的固件实例。
     *
     * 两块屏的差别**只有三处**（对齐 lzscreensim/run.sh 的双屏跑法）：
     *   QWS_DISPLAY  qvfb（=第0块） / qvfb:1          ← Qt 用哪块 QVFb
     *   LZ_TTYMAP    ttymxc1,ttymxc3   / ttymxc2,ttymxc4  ← 固件开哪两个串口
     *   读的配置     config.txt（目录里本来就有）/ config.cp（本 App 额外放的）
     * 配置那一条不需要在这里做 —— 固件按**文件名**去读，两个文件都在同一个 home 里，
     * 各实例的固件二进制决定了它读哪个（QP 读 config.txt、CP 那份读 config.cp），
     * 而我们用的是**同一份固件**（读 config.txt）……
     *
     * ⚠ 上面这条**必须靠实测确认**，不能想当然：我们只有 QP 那份二进制，
     *   它写死了读 config.txt。CP 要读 config.cp 就得让**第 1 块屏也去读 config.cp**。
     *   当前做法：给第 1 块屏单独一个 home 目录（软链素材 + 自己的 config.txt，
     *   内容 = CP 的配置）。这样不用第二个固件也能得到 CP 的布局。
     */
    public boolean startFirmware(int disp) throws IOException {
        File ld = new File(libDir(), "libldlinux.so");     // armel 的 ld-linux.so.3
        // 第 0 块 = QP 固件；第 1 块 = CP 固件（只差 5 个字节：读 config.cp + 开 ttymxc2/4）。
        //
        // 多固件版：文件由 {@link #firmwareBin(int)} 按**当前选中的固件**给出
        //   （lib/fw/libfw-<目录名>.so / libfw-<目录名>-cp.so）。
        //   ⚠ 这套合进来的固件是**原版字节**（段在 0x8000），不是之前那个"重定位版"
        //     （段 0x10000）。两者都只管"程序装得进去那一步"，用法完全一样。
        File fw = firmwareBin(disp);
        File shim = new File(rootfsDir(), "liblzipc.so");  // 改造版垫片（放私有目录即可：只要 mmap 不要 exec）
        if (!ld.exists()) { Log.e(TAG, "缺少 " + ld); return false; }
        // CP 那份不存在就退回 QP 那份（语义和以前一样：侧屏没有专门程序时用同一份，
        // 差别只在垫片按屏分开的目录 / 串口 / QWS_DISPLAY 上）
        if (!fw.exists()) fw = firmwareBin(0);
        if (!fw.exists()) { Log.e(TAG, "缺少 " + fw); return false; }
        if (!shim.exists()) { Log.e(TAG, "缺少 " + shim); return false; }

        File fwDir = new File(homeDir(), "system");   // 固件的工作目录
        fwDir.mkdirs();

        // 起固件前清空 busstop_picture
        //
        // 【为什么必须清】这个目录里的图是固件自己算出来写进去的（站牌底图、箭头、
        //   到站/离站的各种拼图），不是随包分发的素材。如果里面预先就有文件，固件的
        //   "生成"这一步会以为自己已经做过了而跳过 —— 表现就是
        //   **串口帧明明收到了、线路却显示不出来**。
        //
        // 【为什么不能只从包里删】`unpackIfNeeded()` 是**只覆盖、不删除**的：
        //   包里删掉的文件，在**已经装过旧版的设备**上依然留在私有目录里。
        //   所以必须在每次起固件之前清一遍，才能把老设备也治好。
        //
        // 【为什么每次起都清】固件重新生成很快（就是画几张图），
        //   而"带着旧图启动"是确定会出问题的 —— 用一点点启动时间换确定性，值得。
        //   注意放在 startFirmware() 里而不是 unpack 里：这样重启固件也会清。
        //
        // 要求「每次开机不要清除 route 和 picture」→ 做成开关
        //   （见 clearGeneratedDirs 的注释：默认不再清，但设置里能打开）。
        if (disp == 0) clearGeneratedDirs();   // 只在第 0 块时执行一次（两块屏一起清）

        // 固件重启 → 作废**这块屏**旧的那批 PTY fd。
        //
        //   放这里的原因是：**这是所有重启路径的必经之地** ——
        //     · 菜单「重启固件」/ 设置「保存并启动」 → stopFirmware() → boot() → startFirmware()
        //     · 看门狗（固件崩了自己拉起）      → createFramebuffer() + startFirmware()
        //   两条路都会走到本函数，所以挂这里不会有漏网的。
        //
        //   ⚠ 不重置的后果（用户报的「切设置后桥失效、必须重启 App」）：
        //     新固件建了新 PTY，而 App 因为 `gotSlot` 仍是 true 而不去收新 fd，
        //     桥就一直往**已经死掉的旧 PTY** 写。详见 LzPty.resetSlot() 的注释。
        if (pty != null) pty.resetSlot(disp);

        // **固件重启后必须重新收 fd**（第 1/2 条的正面做法）。
        //   原来这里只把旧 fd 作废，然后指望 bootWorker 那个"连 30 次"的重试循环；
        //   而 bootWorker 只在启动时跑一次，切换设置/看门狗拉起根本不会经过它 ——
        //   结果就是"旧 fd 作废了、新 fd 没人收"，桥一直处于"没有串口"的状态。
        //   这里起一个短线程去收（不能在这条线程上阻塞：startFirmware 还在给进程做准备），
        //   每块屏独立收自己的 socket。
        final int d0 = disp;
        new Thread(new Runnable() {
            public void run() {
                if (pty == null) pty = new LzPty();
                File tmp = new File(root, "tmp");
                String sock = LzPty.defaultSockPath(tmp, d0);
                for (int i = 0; i < 20; i++) {
                    pty.receiveFrom(sock, d0);
                    if (pty.slotHasFds(d0)) {
                        Log.i(TAG, "屏" + d0 + " 重启后已重新收到 PTY fd（累计 " + pty.count() + " 路）");
                        return;
                    }
                    try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                }
                Log.e(TAG, "✗ 屏" + d0 + " 重启后 5 秒内没收到 PTY fd —— 这块屏会收不到串口数据"
                        + "（桥现在只走 PTY，不再退回文件）");
            }
        }, "lz-pty-reacquire-" + d0).start();

        // 重置**本屏自己**的波特率文件（两块屏各读各写的，见 resetBaundFile 的方法注释）
        resetBaundFile(disp);

        List<String> cmd = new ArrayList<>();
        cmd.add(ld.getAbsolutePath());
        cmd.add("--preload"); cmd.add(shim.getAbsolutePath());
        cmd.add("--library-path");
        cmd.add(new File(qtDir(), "lib").getAbsolutePath() + ":" + new File(rootfsDir(), "lib").getAbsolutePath());
        cmd.add(fw.getAbsolutePath());
        cmd.add("-nomouse");
        cmd.add("-qws");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(fwDir);
        pb.redirectErrorStream(true);
        // 日志按屏分开：合写一个文件的话，两块屏的输出会交叉，什么都查不出来。
        // 第 0 块仍叫 fw.log（"看固件日志"和以前一样），第 1 块叫 fw_cp.log。
        pb.redirectOutput(new File(runDir(), disp == 0 ? "fw.log" : "fw_cp.log"));

        // ---- 环境变量：与 lz-start.sh 逐项对齐，除了共享内存/串口路径 ----
        java.util.Map<String, String> env = pb.environment();
        env.put("LZSHM_DIR", shmDir().getAbsolutePath());     // 改造版垫片认这个
        env.put("LZSEM_DIR", semDir().getAbsolutePath());     // // 路径前缀映射（改造版垫片认 LZPREFIXMAP）。
        //
        //    为什么必须做这件事：这套固件（和它带的 Qt Embedded）**写死了两个绝对路径前缀**，
        //    安卓上这两个都用不了：
        //      ① /tmp/qtembedded-<display> —— Qt 要在那儿建数据目录、还要 bind 一个 Unix socket，
        //         而**安卓没有可写的 /tmp**（这台平板上 /tmp 是 shell:shell 771）→ 固件启动即 abort：
        //             "Cannot create Qt for Embedded Linux data directory: /tmp/qtembedded-0"
        //      ② /home/canrun/... —— 固件读 config.txt / picture / busstop_picture / route 用的是
        //         **写死的绝对路径，根本不认 HOME**。容器里这路径真实存在所以看不出来；
        //         安卓上不存在 → 图片全加载不到（日志刷 "QPixmap::scaled: Pixmap is a null pixmap"）
        //         → 屏是黑的。
        //
        //    垫片把这两个前缀整棵子树搬到 App 私有目录（/tmp 那 40 次、/home/canrun 那 650 次
        //    在 WSL 里逐条数过），并且拦齐了 Qt/固件实际会用到的所有带路径的系统调用：
        //      open/creat/access、mkdir、stat64/lstat64、bind、chmod、unlink —— 逐个是查出来的，不是猜的。
        //
        //    ⚠ 试过 Qt 自己的 QWS_DATA_HOME 开关：WSL 实测**无效**，所以只能从路径这一层拦。
        File tmpHome = new File(root, "tmp");
        tmpHome.mkdirs();
        // 每块屏**自己的** baund.txt —— 必须放在 /home/canrun 那条**前面**。
        //
        // 【为什么顺序不能反】垫片的 prefix_remap() 是**按顺序扫、首个命中就返回**
        //   （见 lzipc-env.c 的 prefix_remap：命中即 return out）。
        //   如果把 /home/canrun 放前面，它会先把 /home/canrun/baund.txt 吃掉，
        //   这条精确映射就永远轮不上 —— 白改。
        //
        // 【匹配规则】垫片要求"前缀整段相等，且后面紧跟 '/' 或正好结尾"。
        //   这里给的键就是**完整文件路径**，所以命中时 path[klen]=='\0'，正好符合。
        //
        // 【为什么修这个】见 baundFileFor() 的长注释：两块屏共享 baund.txt，
        //   固件会把自动识别出的波特率写回去并置"已固定"，后启动的那块屏
        //   读到 9600（config 里是 19200）→ 分帧错位 → 文字乱码。
        // 追加两条**按屏分开**的映射（修「上屏定格第一屏」）：
        //    route / busstop_picture 是固件的"运行时生成目录"，两块屏收到数据都会
        //    「先 rm -rf 清空、再重写」。共用一份的话，一块屏清的时候会把另一块
        //    刚写的删掉 —— 前屏读到空 → line_xl_c 空、站数 0 → 退回开机页并停住。
        //    病因与修法都和上面的 baund.txt 一模一样，机制详见 genDirFor()。
        //
        //   ⚠ 顺序要紧：垫片是**取第一个命中的前缀**，所以更长的必须排在前面。
        //     `/home/canrun/route` 必须排在 `/home/canrun` 之前，否则永远匹配不到。
        // 侧屏的 /home/canrun 整个子树由**垫片**搬到 home_cp（见 lz_side_screen_config），
        //   所以这里只给前屏映射 /home/canrun；侧屏只映射 /home/canrun_cp。
        //   ⚠ 顺序要紧（垫片取第一个命中的更长的前缀），/home/canrun_cp 要排在前面。
        // 定稿：**读的共享、写的分开**。
        //   · 侧屏 config.txt→config.cp、route/、busstop_picture/ 由垫片改写（lz_side_screen_config）；
        //   · picture / Settings 等只读素材**共享** home/（所以这里要把 /home/canrun 也映射给侧屏，
        //     垫片改写后的 /home/canrun_cp/route 会先命中下面那条更长的 /home/canrun_cp）。
        env.put("LZPREFIXMAP",
                "/home/canrun/baund.txt=" + baundFileFor(disp).getAbsolutePath() + "," +
                "/home/canrun/route=" + genDirFor(disp, "route").getAbsolutePath() + "," +
                "/home/canrun/busstop_picture=" +
                        genDirFor(disp, "busstop_picture").getAbsolutePath() + "," +
                "/home/canrun_cp=" + new File(root, "home_cp").getAbsolutePath() + "," +
                "/tmp=" + tmpHome.getAbsolutePath() + "," +
                "/home/canrun=" + homeDir().getAbsolutePath());
        // 显式告诉垫片这块屏是前屏还是侧屏（不靠间接推断）
        env.put("LZ_SCREEN_SIDE", disp == 0 ? "0" : "1");
        // Qt 绘制追踪（把每次画什么/画在哪 写成 JSONL，用于抽 layout）
        //   只在 App 这边打开；关掉就不会有任何开销。
        env.put("LZ_TRACE_DRAW", "1");
        env.put("LZ_TRACE_OUT", new File(runDir(), disp == 0 ? "draw.log" : "draw_cp.log").getAbsolutePath());
        // 第 0 块写 "qvfb"（等价 qvfb:0，与改造前一字不差）；第 1 块写 "qvfb:1"。
        env.put("QWS_DISPLAY", disp == 0 ? "qvfb" : ("qvfb:" + disp));
        env.put("HOME", homeDir().getAbsolutePath());
        env.put("QT_PLUGIN_PATH", new File(qtDir(), "plugins").getAbsolutePath());
        env.put("QT_QWS_FONTDIR", new File(qtDir(), "fonts").getAbsolutePath());
        // 串口按屏分：第 0 块用 ttymxc1/ttymxc3（→ fakeA/fakeB），
        // 第 1 块用 ttymxc2/ttymxc4（→ fakeC/fakeD）。
        // ⚠ 设备号必须错开：两块屏如果都映射 ttymxc1，后起的那块会把先起的顶掉，
        //   表现成"两块屏显示同一份东西、或者一块干脆不动"。
        env.put("LZ_TTYMAP", ttyMapFor(disp));

        // PTY 模式（）：让垫片把 /dev/ttymxc* 指向**真 PTY**，
        //   而不是普通文件 —— 与socat PTY↔PTY 方案语义等价。
        //   原因见 LzPty 的类注释：普通文件会让固件读到自己写回的内容、状态机混乱。
        //   ⚠ 只在第 0 块屏启动时建 socket（两块屏共用同一个 PTY 递送服务）。
        env.put("LZ_TTY_PTY", "1");
        // 改成**按屏分开**的 socket 路径（修「双屏时侧屏收不到任何帧」）。
        //    上面那句"两块屏共用同一个 PTY 递送服务"的假设是**错的**：
        //    两个固件是两个进程、各跑一份垫片，"共用"的结果是侧屏垫片探到
        //    "已有活着的 socket"就复用了前屏那个，**它自己的 fd 永远递不出来**。
        //    详见 LzPty.defaultSockPath(dir, disp) 的注释。
        env.put("LZ_PTY_SOCK", LzPty.defaultSockPath(new File(root, "tmp"), disp));
        // 垫片的诊断日志。排查阶段必须开 —— 它会打出每一次路径重定向、
        // 每一次 ftok/shmget/shmat，是"走到哪一步断的"的唯一证据来源。
        // （正式版再关掉：日志量大，会拖慢启动。）
        env.put("LZSHIM_DEBUG", "1");
        // 让 **ld.so 自己**把装载过程打出来（加）。
        //
        // 为什么要这个：手机上出现的症状是「fw.log 共 0 字」——
        //   固件进程连一条消息都没输出就 SIGSEGV 了。这说明它死在
        //   **动态加载器内部**（映射段 / 处理重定位），还没轮到程序自己跑。
        //   而 ld.so 平时是不吭声的，崩了就什么都没有，查不下去。
        //   LD_DEBUG 是 ld.so 自己的调试开关：开了它就会把"我在映射哪个库、
        //   我正在处理哪条重定位"逐步打到 stderr —— 而 stderr 正是 App 收进 fw.log 的。
        //   这样即使它中途崩，fw.log 里也会留下**最后一步是什么**。
        //
        //   取值 libs,reloc：两个阶段都覆盖 ——
        //     libs  覆盖"找库/映射库"阶段（如果崩在重定位之前，只看 reloc 会什么都看不到）
        //     reloc 覆盖"处理重定位"阶段
        //   排查完可以关掉（输出量大，会拖慢启动）。
        env.put("LD_DEBUG", "libs,reloc");

        Log.i(TAG, "起固件: " + cmd);

        // ⚠ 顺序陷阱（本实现踩过）：`pb.redirectOutput(同一个文件)` 会在 **pb.start() 时
        //    把那个文件截断**。所以环境日志**不能**在 start() 之前往 fw.log 里写 ——
        //    写了也会被 start() 清掉。（症状：真机上"看固件日志"只有固件自己那几行，
        //    我写的 400 字环境信息一个字都不见，让人误判成"新代码没跑到"。）
        //    改成写到**另一个文件** startup.log，谁都清不掉它。
        writeStartupInfo(cmd, env);
        fwProc[disp] = pb.start();
        if (disp == 0) fwCount = 0;
        // "起过一次"的看门狗闸门也在这里打开（见 watchdogPaused）。
        watchdogPaused = false;
        Log.i(TAG, "屏" + disp + " 固件已启动 pid=" + pidOf(fwProc[disp]));
        return true;
    }

    /**
     * 把**第 `disp` 块屏自己的** baund.txt 重置成配置文件里的波特率。
     *
     * 【为什么必须做】（从固件日志里读出来的）
     *   固件会在启动时做"自动识别波特率"，把结果**写回** baund.txt 并置
     *   `guding_flag=1`（= 已固定，不再听 config.txt）。实测：把文件重置成
     *   19200 后启动 App，**2 秒内**就被固件改成了 9600。
     *
     *   原来两块屏共用同一个 baund.txt，于是谁后启动谁读到被写坏的 9600：
     *       前屏 fw.log:    baund_guding_flag=0x0; baund=19200    ← 对
     *       侧屏 fw_cp.log: baund_guding_flag=0x1; baund=9600     ← 错（被污染）
     *   波特率判错 → 固件分帧/超时判据差一倍 → 取字符串时起始偏移错位
     *   → GBK 双字节错位配对 → **长串文字整片崩**（短的定长串还能碰回对齐，
     *   所以「130路」「50216666」「首」「末」看着正常）—— 正是观察到的现象。
     *
     * 【现在的做法】每块屏写**自己的**那一份（见 {@link #baundFileFor(int)}），
     *   两块屏互不干扰；起固件前各自重置成配置里的 19200。
     *
     * 【格式】纯数字 + CRLF（`19200\r\n`）—— 原包 canrun/baund.txt 就是这个，一字不差。
     */
    private void resetBaundFile(int disp) {
        try {
            File f = baundFileFor(disp);
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            writeText(f, BAUD_LINE);
            Log.i(TAG, "屏" + disp + " 已重置 " + f.getName() + " = " + BAUD_LINE.trim()
                    + " (" + f.length() + "B)");
        } catch (Throwable t) {
            Log.w(TAG, "重置屏" + disp + " baund 失败（可能导致串口分帧错位）: " + t);
        }
    }

    /** 单屏时代的调用点（只重置第 0 块）。 */
    private void resetBaundFile() { resetBaundFile(0); }

    // ==================================================================
    //  读固件**实际**用的串口波特率（给 USB 串口用）
    // ==================================================================
    /**
     * 这套固件现在到底用多少波特率（给 USB 串口用）。
     *
     * <h3>取值规则（设计定稿）</h3>
     * <pre>
     *   ① config.txt / config.cp 第 1 行第 4 个字段 —— 非空就用它
     *      （当前素材：config.txt = jqgj,,hs,19200 → 19200；388 的是 bsgj,,, → 空）
     *   ② 兜底 **9600** —— 约定「默认应该 9600」
     * </pre>
     *
     * <h3>⚠ 特意**不读** baund.txt</h3>
     * 一开始本鲸想读它（固件运行时会把识别结果写回去，看起来最权威）。
     * 但那是**陷阱**：{@code resetBaundFile} 每次起固件前都会把它写成
     * {@link #BAUD_LINE}（19200），也就是**这个文件里躺的是 App 自己写的值，
     * 不是固件真正要的速率**。读它就等于永远返回 19200，把用户要的 9600 顶掉了。
     *
     * <h3>为什么 388 那套看不出波特率</h3>
     * {@code config.388.txt} 第一行是 {@code bsgj,,,} —— 第 4 个字段是空的，
     * 说明这套固件不靠 config 指定，直接用它自己的默认（9600）。
     *
     * @param disp 0 = 前屏（config.txt），1 = 侧屏（config.cp）
     * @return 一定是正数
     */
    public int effectiveSerialBaud(int disp) {
        int v = readBaudFromFile(configFile(disp), 3);
        if (v > 0) {
            Log.i(TAG, "屏" + disp + " 串口波特率取自 " + configFile(disp).getName() + " = " + v);
            return v;
        }
        Log.i(TAG, "屏" + disp + " config 里没写波特率，用默认 9600");
        return 9600;
    }

    /** config.txt 第 1 行是逗号分隔，波特率在第 {@code idx} 个字段（默认第 4 个，索引 3）。 */
    private int readBaudFromFile(File f, int idx) {
        try {
            if (!f.isFile()) return -1;
            String text = readText(f).replace("\r", "");
            String[] lines = text.split("\n", -1);
            if (lines.length == 0) return -1;
            String[] cols = lines[0].split(",", -1);
            if (cols.length <= idx) return -1;
            String s = cols[idx].trim();
            if (s.isEmpty()) return -1;
            int v = Integer.parseInt(s);
            return (v >= 300 && v <= 1000000) ? v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** baund.txt 的内容（原包就是这个值，含 CRLF）。 */
    private static final String BAUD_LINE = "19200\r\n";

    /**
     * **这套固件要开哪几个串口**（返回 ttymxcN 里的 N）。
     *
     * <h3>新增：为什么必须按固件区分</h3>
     * 之前这里是写死的 `{1, 3}`，因为 332/333/…/349 这些老固件都只开
     * `/dev/ttymxc1`（主）和 `/dev/ttymxc3`（次）。**388 不一样**：
     * <pre>
     *   老固件（332/343）：报站走 ttymxc1，只开 2 个口 (1, 3)
     *   388（20251119）：报站走 **ttymxc2**，要开 **4 个口 (1, 2, 3, 4)**
     * </pre>
     * 写死 {1,3} 的后果（另一个 agent 在模拟器上实测出来的）：
     * <pre>
     *   openat("/dev/ttymxc3") = 11          ← 成功
     *   openat("/dev/ttymxc2") = -1 ENOENT   ← 垫片没建这一路，打开失败
     *   → fd_bzq = -1（fd_bzq 就是"报站串口"的 fd，-1 = 打开失败）
     *   → 固件永远收不到帧 → xieyiflag 一直是 0x55 → 屏上不绘制
     * </pre>
     * 注意：垫片的 PTY 表上限 `LZ_PTY_MAX = 4`、App 的 `LzPty.MAX = 4`，
     * 所以 4 路刚好放得下，不用改容量。
     *
     * @return 形如 `{1,3}` 或 `{1,2,3,4}`
     */
    public static int[] portsForFirmware(String firmware) {
        if ("388".equals(firmware)) {
            // 388 的四个口都要建：它除了报站(2) 还有 3/4 两路（温度、按键之类），
            // 少建一个就会在 strace 里看到 ENOENT。
            return new int[]{1, 2, 3, 4};
        }
        // 其余固件（332/333/…/349、229、嘉定、浦东）历来只开 1 和 3
        return new int[]{1, 3};
    }

    /**
     * 第 `disp` 块屏的串口映射（对应 lzscreensim/run.sh 里两块屏各建一套 PTY）。
     *
     *   前屏(QP)：/dev/ttymxc1 → run/fakeA、/dev/ttymxc3 → run/fakeB
     *   侧屏(CP)：/dev/ttymxc2 → run/fakeC、/dev/ttymxc4 → run/fakeD
     *
     * ⚠ 两块的**设备号必须错开**。都用 ttymxc1 的话，桥往一个文件写、
     *   另一块屏读不到自己的那份，表现成"只有一块屏动"。
     */
    public String ttyMapFor(int disp) {
        // ⚠ 深夜改（这是"串口没连上副屏"的直接原因）：
        //   以前侧屏只登记 ttymxc2/4 —— 那是"侧屏有自己那份程序（CP 版）"时代的假设，
        //   CP 版的二进制里把设备名改成了 ttymxc2/4。
        //   现在**前屏侧屏用同一份原版程序**（约定：不修改原版固件），
        //   它写死了开 /dev/ttymxc1 和 /dev/ttymxc3 —— **侧屏进程也开的是 1/3**！
        //   于是侧屏的垫片先按 LZ_TTYMAP 建好了 ttymxc2/4（那两对没人用），
        //   固件真正 open 的 ttymxc1/3 才现场建出来，而这两路**没被登记进 LZ_TTYMAP**，
        //   最后交给 App 的 fd 里就没有侧屏正在用的那两路 → "副屏串口连不上"。
        //
        //   修法：两块屏都登记 **固件真正会打开的那几个口**，
        //   各自指向**自己那套**伪串口文件。文件路径本身无所谓（现在只走 PTY，
        //   文件只用来占位），真正的隔离靠的是"每个进程自己的 PTY 对"。
        //
        // 口子列表**不再写死 {1,3}**，改成按固件来（见 portsForFirmware）。
        //   388 要 4 个口，写死两个就是"388 收不到帧"的根因。
        int[] ports = portsForFirmware(fw);
        // 文件名按"屏 + 序号"生成：前屏 fakeA..fakeD，侧屏 fakeC0..（保证两块屏互不干扰）
        //   ⚠ 前屏沿用 fakeA/fakeB 这两个老名字（保持兼容），第 3/4 路才用 fakeA3/fakeA4
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ports.length; i++) {
            // 【已回退，别再改这里】：
            //   我一度把侧屏的设备号整体后移（旧固件 1/3→2/4、388 1..4→5..8），
            //   理由是"两块屏设备号必须错开"。**实测：一点用都没有。**
            //
            //   为什么错：**对照物是 lzscreensim（那套跑得通的模拟器）**。
            //   它双屏时的 LZ_TTYMAP 是【按固件、不按屏】的 —— 两块屏登记同一套设备号，
            //   靠"每个进程自己那份 PTY"隔离，而不是靠设备号错开。
            //   我把设备号改错开后，就跟这个能跑通的参照物不一致了。
            //   ⇒ 两屏用同一套设备号 + 不同文件，这是**验证过**的做法，恢复。
            String dev = "/dev/ttymxc" + ports[i];
            String fn;
            if (i == 0)      fn = (disp == 0) ? "fakeA" : "fakeC";
            else if (i == 1) fn = (disp == 0) ? "fakeB" : "fakeD";
            else             fn = ((disp == 0) ? "fakeA" : "fakeC") + ports[i];   // fakeA3/fakeA4
            if (sb.length() > 0) sb.append(',');
            sb.append(dev).append('=').append(new File(runDir(), fn).getAbsolutePath());
        }
        return sb.toString();
    }

    /** 第 `disp` 块屏的"主"串口文件（桥往这里写帧）。 */
    public File serialFileFor(int disp) {
        return new File(runDir(), disp == 0 ? "fakeA" : "fakeC");
    }

    /** 起固件前要预备好的所有串口文件（两块屏共 4 个）。 */
    public String[] allSerialFiles() {
        return new String[]{"fakeA", "fakeB", "fakeC", "fakeD"};
    }

    public static int pidOf(Process p) {
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return (Integer) f.get(p);
        } catch (Throwable t) { return -1; }
    }

    public boolean firmwareAlive() { return firmwareAlive(0); }

    public boolean firmwareAlive(int disp) {
        return fwProc[disp] != null && fwProc[disp].isAlive();
    }

    /** 两块屏里有几块活着（看门狗/界面判断用）。 */
    public int aliveCount() {
        int n = 0;
        for (int i = 0; i < 2; i++) if (firmwareAlive(i)) n++;
        return n;
    }

    /**
     * 固件退出后，把它**怎么死的**追加到 fw.log。
     *
     * 为什么需要：固件崩掉时 Android 的 logcat 里可能什么都没有（它是被信号打死的，
     * 不是 Java 异常）。而"起来后又崩"和"压根没起来"是两种完全不同的病，
     * 靠日志有没有内容来猜太不可靠 —— 直接把退出码落盘，就有硬证据了。
     *   exitValue() > 0        → 被信号打死（128+N，N 是信号号；如 134=SIGABRT、139=SIGSEGV）
     *   exitValue() == 0       → 自己正常退出（那多半是配置让它退的）
     */
    public void logFirmwareExit() { logFirmwareExit(0); }

    public void logFirmwareExit(int disp) {
        if (fwProc[disp] == null) return;
        try {
            int code = fwProc[disp].exitValue();
            String desc;
            if (code > 128) {
                int sig = code - 128;
                String[] names = { "", "SIGHUP", "SIGINT", "SIGQUIT", "SIGILL", "SIGTRAP",
                        "SIGABRT", "SIGBUS", "SIGFPE", "SIGKILL", "SIGUSR1", "SIGSEGV" };
                desc = "被信号打死 " + (sig < names.length ? names[sig] : "?") + "(" + sig + ")";
            } else if (code == 0) {
                desc = "自己正常退出（退出码 0）";
            } else {
                desc = "异常退出（退出码 " + code + "）";
            }
            String line = "\n[lz] 屏" + disp + " 固件退出：exitValue=" + code + "  " + desc + "\n";
            // ⚠ 这个坑我踩了三次，所以把结论写清楚，别再改回去：
            //   ① fw.log   —— 会被 pb.start() **截断**（redirectOutput）
            //   ② startup.log —— 会被下一次 writeStartupInfo() **覆盖**（writeText 是覆盖写）
            //   所以运行期的历史事件一律写 **history.log**：只追加、没有任何地方覆盖它。
            appendHistory(line.trim());
            Log.i(TAG, "固件退出记录: " + desc);
        } catch (IllegalThreadStateException e) {
            // 还活着，正常
        } catch (Throwable t) {
            Log.w(TAG, "记固件退出失败: " + t);
        }
    }

    // ==================================================================
    // 看门狗：固件崩了自动拉起（验收标准 ⑦）
    // ==================================================================
    private Thread watchdog;
    private volatile boolean watchRunning;
    private int restartCount;

    /**
     * 看门狗：**每一块屏各自**盯着，死了就重建那块屏 + 只拉起那一块。
     *
     * <h3>修的两个真 bug（平板上一眼就看见了）</h3>
     * 原来只盯第 0 块屏（`!firmwareAlive()`），而且重启时调的是**不带屏号**的
     * `createFramebuffer()` + `startFirmware()`：
     * <ol>
     *   <li>侧屏（CP）死了它根本不管 —— 侧屏就那么黑着；</li>
     *   <li>前屏死了它按**前屏的高度**重建两块屏 —— 换了高度不同的固件后，
     *       侧屏的共享内存被建成前屏那个尺寸，侧屏写进去就跑到画面外/花屏。</li>
     * </ol>
     * 现在按屏分别判断、分别重建（`createFramebuffer(disp)` / `startFirmware(disp)`），
     * 重挂画面只重挂**那一块**（以前两块都重挂，会把正在正常显示的那块也换成新映射）。
     *
     * @param onRestart 某一屏被拉起后调用，参数该屏序号（0 前屏、1 侧屏）
     */
    public interface OnRestart { void onRestarted(int disp); }

    public void startWatchdog(final OnRestart onRestart) {
        if (watchdog != null) return;
        watchRunning = true;
        final boolean dual = prefs().getBoolean("dualScreen", true);
        final int n = dual ? 2 : 1;
        watchdog = new Thread(new Runnable() {
            public void run() {
                int[] dead = new int[2];
                while (watchRunning) {
                    try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
                    // 切固件期间不许插手。
                    //   换固件时要先 stopFirmware()（进程没了）、再重建共享内存、再起新的，
                    //   这段空窗如果被看门狗当成"崩了"，它就会**按旧固件**把程序重新拉起来，
                    //   结果切成新的又马上被换回旧的（或者两个抢同一块屏）。
                    if (watchdogPaused) {
                        dead[0] = dead[1] = 0;
                        continue;
                    }
                    for (int d = 0; d < n; d++) {
                        if (!watchRunning) break;
                        if (firmwareAlive(d)) { dead[d] = 0; continue; }
                        if (fwProc[d] == null) { dead[d] = 0; continue; }   // 本来就没起（单屏/启动失败已报过）
                        dead[d]++;
                        // 连查两次都是死的才动手，避免把"正在启动"误判成"崩了"
                        if (dead[d] < 2) continue;
                        // 先把它**怎么死的**记下来再重启 —— 否则每次重启都会清空现场，
                        //    "为什么崩"这个最关键的信息永远看不到。
                        logFirmwareExit(d);
                        Log.w(TAG, "看门狗：屏" + d + " 固件不在了，重新拉起");
                        appendHistory("看门狗：屏" + d + " 固件不在了，重新拉起（第 " + restartCount + " 次）");
                        restartCount++;
                        dead[d] = 0;
                        try {
                            // 先把这块屏旧的两个串口文件清空。
                            //   理由（实测）：armel 固件是**轮询读**串口文件的，读到末尾就停在那儿；
                            //   进程死了再拉起，读位置从头开始 → 会把上一轮留下的旧帧再吃一遍，
                            //    状态机就乱了。清空之后新固件只看到"从现在起"的新帧。
                            for (File f : new File[]{serialFileFor(d),
                                    new File(runDir(), d == 0 ? "fakeB" : "fakeD")}) {
                                try { new java.io.FileOutputStream(f).close(); } catch (Throwable ignore) {}
                            }
                            createFramebuffer(d);        // 只重建这一块（高度按这一块自己的）
                            startFirmware(d);            // 只拉起这一块
                            if (onRestart != null) onRestart.onRestarted(d);
                        } catch (Throwable t) {
                            Log.e(TAG, "看门狗重启屏" + d + "失败", t);
                        }
                    }
                }
            }
        }, "lz-watchdog");
        watchdog.start();
        Log.i(TAG, "看门狗已启动（盯 " + n + " 块屏）");
    }

    public void stopWatchdog() {
        watchRunning = false;
        if (watchdog != null) { watchdog.interrupt(); watchdog = null; }
    }

    /**
     * 看门狗的"暂停"闸 —— 切固件期间为 true，固件重新起来（{@link #startFirmware(int)}）时自动放开。
     */
    private volatile boolean watchdogPaused = false;

    public void pauseWatchdog() {
        watchdogPaused = true;
        Log.i(TAG, "看门狗已暂停（切固件中）");
    }

    /** 收干净：先 TERM 再 KILL，别留僵尸（验收标准 ⑦）。**两块屏都收。** */
    public void stopFirmware() {
        for (int d = 0; d < 2; d++) stopFirmware(d);
    }

    public void stopFirmware(int disp) {
        Process p = fwProc[disp];
        // 停之前先把这一屏的 PTY fd 作废 ——
        //   否则从"进程被杀"到"新固件递出新 fd"这几秒里，桥还在往已经断掉的对端写。
        if (pty != null) pty.resetSlot(disp);
        if (p == null) return;
        try {
            int pid = pidOf(p);
            p.destroy();
            for (int i = 0; i < 20 && p.isAlive(); i++) {
                Thread.sleep(50);
            }
            if (p.isAlive()) { p.destroyForcibly(); }
            Log.i(TAG, "屏" + disp + " 固件已停止 pid=" + pid);
        } catch (Exception e) {
            Log.w(TAG, "停屏" + disp + "固件出错: " + e.getMessage());
            try { p.destroyForcibly(); } catch (Exception ignore) {}
        }
        fwProc[disp] = null;
    }

    // ==================================================================
    // 小工具
    // ==================================================================
    public static String readText(File f) throws IOException {
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0, r;
            while (off < b.length && (r = in.read(b, off, b.length - off)) > 0) off += r;
        }
        return new String(b, "UTF-8");
    }

    public static void writeText(File f, String s) throws IOException {
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes("UTF-8"));
        }
    }

    private static String join(String[] a, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(sep); sb.append(a[i]); }
        return sb.toString();
    }
}
