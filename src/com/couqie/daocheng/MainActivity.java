package com.couqie.daocheng;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.CompoundButton;
import android.widget.Toast;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * 凑企鹅导程屏 · 独立 App
 *
 * 打开就是屏：不依赖容器、不依赖浏览器、不开端口、不依赖电脑。
 *
 * 画面从哪来：App 自己起 armel 固件（在 APK 的 lib/ 里 —— 只有那里能 exec，
 * targetSdk≥29 时 SELinux 不许 exec 私有目录里的文件，真机实测 error=13），
 * 固件通过改造版垫片把画面写进 **App 私有目录里那块"文件版共享内存"**，
 * App 直接 mmap 那块内存读像素画到屏幕上 —— 原来那套
 * 「帧缓冲 → 桥 → JPEG → WebSocket → 浏览器」整整两跳全免。
 *
 * ⚠ 本文件**刻意不用 lambda**：本工程的编译方式是 `javac -bootclasspath android.jar`，
 *   而那个 android.jar 里没有 `java.lang.invoke.LambdaMetafactory`，
 *   用 lambda 会报「找不到符号 metafactory」。全部改用匿名内部类。
 */
public class MainActivity extends Activity {

    private static final String TAG = "LzScreen";
    private static final String PREF = "lz";
    /**
     * 资源版本：**assets 里任何东西变了都必须改这个**，否则 App 会跳过解包、
     * 继续用设备上那份旧副本 —— 表现成"代码改了、新包也装了，行为一点没变"。
     * （已经踩过一次：换了垫片没改版本号，固件还在用旧的，白查一轮。）
     * v2 = 垫片加 LZPREFIXMAP（/tmp 与 /home/canrun 前缀映射）
     * v3 = 固件本体换成"重定位版"：段从 0x8000 整体上移到 0x10000，
     *      绕开内核 mmap_min_addr 限制（原版在 mmap_min_addr>0x8000 的设备上
     *      会报 "failed to map segment"，比如鸿蒙手机）。
     *      重定位版与原始固件画面**逐像素完全相同**（已验证 0 差异）。
     *      改动清单见 tmp/lzprobe/relocate.py 的注释。
     * v4（）= 固件换成"liuzhou合并"那整套 14 个（原版地址 0x8000），
     *      picture 底图换成 332 那份（原来的包里混着调试图 tb1~4.png / P100.png）。
     *      固件程序走 lib/（不走 assets），所以换了固件也要改版本号 ——
     *      改的是 picture 这一份，必须让它重新解包。
     */
    //   v5（晚）= 修"底图全没"：解包不再把空目录当文件 open（以前会抛错然后被吞掉），
    //      取不到的文件改成 E 日志 + history.log 记录；另外每次启动都跑一次底图自检补齐。
    //   v6（深夜）= 垫片换成"侧屏运行期改读 config.cp"那版（不再需要 -cp 固件副本），
//      所以 assets/rootfs/liblzipc.so 变了 —— 版本号必须跟着变，否则设备会跳过重新解包，
//      跑的还是旧垫片（这次就踩到了：装上去侧屏还在读 config.txt）。
    // 升版：固件从 APK 的 lib/armeabi-v7a 挪到了 assets/fw/（为的是能在
    //   纯 64 位设备上安装）。**已装过旧版的设备，磁盘上还是没有 fw/ 目录**，
    //   而 unpackIfNeeded 是按版本号判断要不要重新铺的 —— 版本号不变就会跳过，
    //   结果就是「缺少 .../lz/fw/libldlinux.so、固件没起来」。
    //   ⇒ 必须换版本号，让老设备重铺一次。同时 LzRuntime.unpackIfNeeded 里也加了
    //     关键文件存在性校验做双保险。
    private static final String ASSET_VERSION = "lz--qine";

    /** 选官方更新包（zip）用的请求码。 */
    private static final int REQ_PICK_FW_ZIP = 2001;

    private LzRuntime rt;
    private ScreenView screenView;
    /** 第二块屏（侧屏 CP）。双屏模式才挂得上。 */
    private ScreenView screenView2;
    /**
     * 状态**不再显示在界面上**（用户要求删掉左上角那行调试文字）。
     * 保留这个对象只是为了接住原来的 `setText` 调用点、把它当"当前状态"的内存记录：
     * 出问题时（固件没起来、需要设置）才通过 Toast 提一句，平时一个字都不显示。
     */
    private TextView status;
    private SharedPreferences sp;

    // USB 串口（约定：支持 USB 串口）
    //
    //   和固件那套 PTY 是**并存**的两条路：
    //     · PTY —— 固件自己把 fd 递出来，虚拟串口，只在跑固件时才有
    //     · USB —— 插一根 CH340/CP210x/FTDI/PL2303 就能收发，不依赖固件
    //   两边收到的数据都进同一条广播（LzSerialBridge），客户端不用区分来源。
    private UsbSerial usb;
    /** 设置面板里的日志控件；面板没开时为 null（回调里跳过就行）。 */
    private TextView usbLogView;
    /** 设置面板里的状态控件。 */
    private TextView usbStateView;
    /** 设置面板里的连接按钮（状态变了要改文案）。 */
    private Button usbBtnView;
    /** 设置面板里的「直通统计」：收到多少字节、转发给固件多少帧、固件给了几路串口。 */
    private TextView usbStatView;

    /**
     * 启动加载动画的宿主（FrameLayout）：里面先放 screenBox，再叠一层 BootSplash。
     * 固件真正画出画面后调 {@code bootSplash.fadeOut()}，动画自己淡出并移除。
     * 见 {@link BootSplash} 的类注释（为什么要有它、什么时候停）。
     */
    private android.widget.FrameLayout splashHost;
    private BootSplash bootSplash;
    /** 未导入固件时的欢迎界面；导入后为 null。 */
    private WelcomeView welcomeView;
    /** 防止重复触发淡出（"屏已连接"可能被调用多次）。 */
    private boolean splashDismissed;

    // ==================================================================
    //  点一下屏幕 → 出菜单（要求）
    //
    //  为什么不在 ScreenView 上挂 OnClickListener：
    //    ScreenView 是**压在画面上的一个 View**（固件画完 App 再画上去），
    //    给它挂点击监听，它就会参与触摸分发、把本来可能给固件的触摸吃掉；
    //    而且屏在点的时候要能**立刻**响应，不能等手指在屏上滑一下才发现点错了。
    //  所以放在 Activity 这一层判断手势：
    //    · 按下 → 抬起，位移 < 20dp、时长 < 600ms  → 算"点一下"，弹菜单，并把这次触摸吞掉；
    //    · 其它（滑动、长按拖动）→ 原样往下传，不影响任何东西。
    //  ⚠ 只认"单指"，多指（比如以后做手势）不触发，免得误弹。
    // ==================================================================
    private static final int TAP_SLOP_DP = 20;
    private static final long TAP_MAX_MS = 600;
    private float downX, downY;
    private long downT;
    private boolean tapCandidate;

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                downT = ev.getEventTime();
                // 手上还有第二根手指就不算"点击"
                tapCandidate = (ev.getPointerCount() == 1);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                tapCandidate = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (tapCandidate) {
                    int slop = dp(TAP_SLOP_DP);
                    if (Math.abs(ev.getX() - downX) > slop || Math.abs(ev.getY() - downY) > slop) {
                        tapCandidate = false;      // 手指在动 → 不是点击
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
                boolean tap = tapCandidate
                        && ev.getPointerCount() == 1
                        && (ev.getEventTime() - downT) <= TAP_MAX_MS;
                tapCandidate = false;
                if (tap && !isFinishing()) {
                    // 先让 View 树看到这一次 UP（不然个别控件可能停在"按下"态），再弹菜单
                    super.dispatchTouchEvent(ev);
                    showMenu();
                    return true;
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                tapCandidate = false;
                break;
        }
        return super.dispatchTouchEvent(ev);
    }

    /** dp → px。 */
    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 串口桥端口 —— 与 nxbus（瑞希报站模拟器）App 的 UsbBridgeService 默认端口一致（8899）。 */
    private static final int BRIDGE_PORT = 8899;

    /** 上一次写进状态栏的"屏状态"文本（桥的状态要接在它后面，不能覆盖它）。 */
    private String lastScreenStatus = null;

    /** 配置项（与 凑企鹅导程屏配置.txt 对齐）。 */
    // 补全 + 加对照表 + 支持自定义
    //
    //   原设计只能从少量预设中选择，而且覆盖不全（例如缺少 tjgj / jqbs）。
    //   所以三件事一起改：
    //     ① 预设补全（tjgj / jqbs / qc 背靠背）
    //     ② 每个代码带「颜色 + 中文名」对照，直接显示在下拉框里
    //     ③ 末尾一个「自定义…」，填什么都不拦（预设外的代码照样能用，只是没有对照）
    //
    //   对照表：
    //     bsgj → 绿色 普通公交     jdgj → 黄色 嘉定公交
    //     jsky → 粉色 锦山客运     jsgj → 蓝色 久事公交     sjgj → 松江红 松江公交
    //     lz → 540    pd → 480    tj → 360
    //     cp → 侧屏   qp → 前屏   lp → 路牌   qc → 背靠背屏幕
    static final String[] CORPS = {
            "bsgj", "jqgj", "pdgj", "jdgj", "jsky", "jsgj", "sjgj", "tjgj", "jqbs"};
    static final String[] POSES = {"qp", "cp", "lp", "qc"};
    static final String[] TYPES = {"lz", "pd", "tj"};

    /** 公司代码 → {颜色, 中文名}；没列进来的代码照样能用，只是不显示对照。 */
    static final String[][] CORP_MAP = {
            {"bsgj", "绿色", "普通公交"},
            {"jdgj", "黄色", "嘉定公交"},
            {"jsky", "粉色", "锦山客运"},
            {"jsgj", "蓝色", "久事公交"},
            {"sjgj", "松江红", "松江公交"},
    };

    /** 屏位置代码 → 中文名。 */
    static final String[][] POSE_MAP = {
            {"qp", "", "前屏"},
            {"cp", "", "侧屏"},
            {"lp", "", "路牌"},
            {"qc", "", "背靠背屏幕"},
    };

    /** 屏类型代码 → 画面高度。 */
    static final String[][] TYPE_MAP = {
            {"lz", "", "540"},
            {"pd", "", "480"},
            {"tj", "", "360"},
    };

    /**
     * 把代码翻成「代码 · 颜色 · 名称」，没有对照就只返回代码本身。
     *
     * <p>为什么显示要带代码本身：用户改配置时要能对得上 config.txt 里那个字段，
     * 只显示"绿色 普通公交"反而不知道填什么。
     */
    static String labelOf(String code, String[][] map) {
        if (code == null) return "";
        if (map != null) {
            for (int i = 0; i < map.length; i++) {
                if (map[i][0].equals(code)) {
                    StringBuilder s = new StringBuilder(code);
                    if (map[i].length > 1 && map[i][1] != null && map[i][1].length() > 0) {
                        s.append(" · ").append(map[i][1]);
                    }
                    if (map[i].length > 2 && map[i][2] != null && map[i][2].length() > 0) {
                        s.append(" · ").append(map[i][2]);
                    }
                    return s.toString();
                }
            }
        }
        return code;
    }

    /** 选中一个代码后的回调（自定义输入也会走到这里）。 */
    interface CodePick { void pick(String code); }

    static final String[] FONTS = {"fangzheng", "wqy"};
    static final String[] ROTATES = {"180", "90", "270", "0"};
    /** 图片广告 / 视频的开关值（配置里就是 1/0）。 */
    static final String[] YESNO = {"1", "0"};
    static final String[] YESNO_LABEL = {"显示", "不显示"};
    /**
     * 字体选项。值与 lzscreensim/bin/lcdsim.py 的 LCD_FONT_MODE 对齐：
     *   fangzheng 方正综艺体（默认） / wqy 文泉驿正黑 / custom 备用字体
     */
    static final String[] FONT_LABELS = {"方正综艺体（需更新包自带）", "文泉驿正黑", "备用字体"};
    static final String[] FONT_VALUES = {"fangzheng", "wqy", "custom"};

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 进沉浸式全屏。
        //
        // 【为什么以前没做】这台 App 最初只跑在 V8H 报站机上 —— 那是电视盒子形态，
        //   系统根本没有导航栏，所以"不处理全屏"也看不出毛病。
        //   换到手机（小米15）上，底部那条手势导航条就露出来了，
        //   而且它会把画面顶上去、比例也变了，观感很差。
        //
        // 【做法】三件事一起：
        //   ① 隐藏状态栏 + 导航栏（immersive sticky：用户上滑能临时唤出，几秒后自动缩回）
        //   ② layoutInDisplayCutoutMode=SHORT_EDGES：允许画面进刘海/挖孔区，不浪费那一条
        //   ③ setDecorFitsSystemWindows(false)：让布局自己铺满，不被系统 inset 挤小
        //   Android 30+ 用 WindowInsetsController（新 API），旧版本回退到 setSystemUiVisibility。
        enterImmersive();
        rt = new LzRuntime(this);
        sp = getSharedPreferences(PREF, MODE_PRIVATE);

        // 双屏布局：两块屏上下排，**顶上不留任何条**。
        //
        //   为什么用 LinearLayout 而不是原来的 FrameLayout：
        //     原来一块屏铺满，现在要上下两块各占一半。
        //   单屏模式（设置里关掉 dual）保持老样子 —— 一块屏铺满，行为和改造前一致。
        //
        //   ⚠ 两块屏都用 weight=1 等分，而不是写死高度：
        //     屏是 1920x540（3.56:1）的宽条，固定高度在不同纵横比的设备上会一块挤一块空。
        //   ⚠ 注意这是一行**扁条**（3.56:1），纵向只要多出几十 dp 的条，
        //     等比缩放后的画面就会明显变窄、上下留黑边 —— 所以状态条绝不能参与布局。
        LinearLayout rootV = new LinearLayout(this);
        rootV.setOrientation(LinearLayout.VERTICAL);
        rootV.setBackgroundColor(Color.BLACK);

        final boolean dual = sp.getBoolean("dualScreen", true);
        final int rot0 = parseInt(sp.getString("rotate", "180"), 180);
        LinearLayout screenBox = new LinearLayout(this);
        screenBox.setOrientation(LinearLayout.VERTICAL);
        // 画面在 ScreenView 内部是按 1920x540 等比缩放后**居中**画的（见它的 onDraw），
        //   但如果 ScreenView 这个 View 本身没占满容器、或者贴在角落，看着就不居中。
        //   这里给容器加 CENTER，单屏/双屏都保证"画面在可视区正中"。
        screenBox.setGravity(android.view.Gravity.CENTER);

        screenView = new ScreenView(this);
        screenView.setRotationDeg(rot0);
        // ⚠ 这里原来是 `dual ? 1f : 1f`（两个分支一模一样，等于写死 1f）——
        //   是当初写双屏时的手误，没有实际作用，直接写 1f。
        screenBox.addView(screenView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 关掉双屏时：**不创建第二块屏的 View**，也不建它的帧缓冲、不起它的固件进程
        //   —— 于是它彻底不显示，剩下那块屏自然铺满整个可视区（这就是"隐藏"）。
        if (dual) {
            screenView2 = new ScreenView(this);
            // 侧屏的旋转**跟前屏一样**：两块屏装在车上朝向一致，
            // 差别只在线路数据的屏位置字段（qp/cp），不是画面朝向。
            screenView2.setRotationDeg(rot0);
            screenBox.addView(screenView2, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            screenView2 = null;   // 明确置空：下面所有 dual 分支都靠它判空
        }

        // （约定：界面上不显示调试文字）
        //
        //   原来顶上挂一条 `wrap_content` 的状态栏（约 15~20dp 高，半透明压在画面上面），
        //   显示"屏已连接 ×2 · 桥8899 客户端0"。用户不要它了。
        //
        //   处理方式（重点，不只是把字删掉）：
        //     ① **不再参与布局** —— 如果只是把文字置空，那条 20dp 的黑条还在，
        //        画面会被压窄一截（3.56:1 的扁屏，20dp 的条在 1000dp 高的屏幕上是肉眼可见的变形）；
        //     ② **点一下屏幕就出菜单**（用户「要点击屏幕可以打开菜单」）。
        //        实现不在 View 上，而是在 Activity 的 dispatchTouchEvent（见同文件底部）——
        //        为什么：ScreenView 是压在画面上的 View，给它挂点击会把固件的触控吞掉；
        //        在 Activity 这一层"按下→抬起且没怎么动"才算一次点击，别的都不干预。
        //        ⚠ 这是设置（含"固件"切换）和日志的**唯一入口**，绝不能只剩一个小角落能点。
        //     ③ 跟"屏准备好了没有"有关的状态照旧记在内存里（见 setScreenStatus），
        //        正常什么都不显示，只有出问题才 Toast 提一句。

        // 启动加载动画（用户要"超级雷霆企鹅"那张）。
        //   原来 App 起来到固件出第一帧之间是**纯黑**，看不出是在加载还是卡死。
        //   做法：用 FrameLayout 把 screenBox 包起来，再叠一层 BootSplash 盖在上面；
        //   固件真的画出东西之后调 fadeOut()，它自己淡出并移除，之后不占 CPU。
        //   ⚠ 必须在 screenBox 之后 addView，顺序决定谁在上面。
        splashHost = new android.widget.FrameLayout(this);
        splashHost.addView(screenBox, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bootSplash = new BootSplash(this);
        splashHost.addView(bootSplash, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 屏幕区吃掉**全部**高度（底下不再有状态条）；放进 splashHost 而不是直接进 rootV
        rootV.addView(splashHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        status = new TextView(this);     // 只当"当前状态"的内存记录用，不挂到界面上
        status.setText("正在准备…");

        setContentView(rootV);
        enterWelcomeIfNoFirmware();

        // 先无条件按**默认配置**起屏，再决定要不要把设置框盖上来。
        //   为什么这么做：原来首次进来只弹设置框、不 boot ——
        //   万一用户不点（或像自动化测试那样没人点），App 就一直停在设置框上、屏是黑的。
        //   现在改成"立刻用默认值跑起来，设置框只是叠在上面给你调"，所见即所得。
        // 约定：启动不弹设置框，设置从菜单进入。
        //   原来首次启动会自动弹出设置框（`if (!configured) showSettings(true)`），
        //   现在**去掉了** —— 打开就是屏，要改设置自己点顶部状态条进菜单。
        //   boot() 本来就用默认配置起屏，所以不弹框也能直接看到画面。
        boot();

        // v3：**启动时完全不碰 USB**。
        //
        //   经过：v1 是 boot() 之后立刻初始化 USB → 已知问题：「屏幕点不亮、固件起不来」。
        //        v2 改成延迟 3 秒 + try-catch。
        //        v3 干脆**不在启动路径上做任何 USB 动作** —— 只在用户打开
        //        「设置 → USB 串口」点连接时才初始化。
        //
        //   理由：报站屏的第一职责是出画面。USB 是附加功能，不该有任何机会
        //   参与启动竞争（哪怕只是枚举一下设备、注册一个广播）。
        //   需要 USB 的人自己进设置点一次，这个代价换"启动绝对干净"值得。
        //
        //   下面这行只是把实例准备好（不枚举、不申请权限、不注册广播，
        //   纯 Java 对象构造），让设置面板打开时能立刻用。
        try {
            usb = UsbSerial.get(this);
            initUsbSerial();
        } catch (Throwable t) {
            Log.e(TAG, "USB 对象准备失败（不影响固件）: " + t, t);
        }

        // 自动走串口（约定：检测到 USB 串口连接就自动走串口）。
        //
        //   分两步，都不碰固件启动的窗口：
        //     ① 立刻注册 USB 插拔广播 —— 不申请权限、不枚举设备、不弹框，零风险；
        //        插上那一刻系统发广播，App 自动连上。
        //     ② **延迟 3 秒**再查一次"现在是不是已经插着了" —— 因为广播只在插入瞬间发，
        //        App 冷启动时线早就插着的话是收不到那条广播的。
        //        延迟是为了先让固件稳稳起来（之前被 USB 抢启动窗口坑过一次）。
        //
        //   波特率跟固件走（已知 config.txt 里有波特率），用户手动改过才以他改的为准。
        final int baudForUsb;
        {
            int tmp;
            try { tmp = sp.getInt("usb_baud2", rt.effectiveSerialBaud(0)); }
            catch (Throwable t) { tmp = 9600; }
            baudForUsb = tmp;
        }
        try {
            usb.enableAutoConnect(baudForUsb, false);   // 先只注册广播
            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        Log.i(TAG, "USB: 延迟检查是否已经插着（波特率 " + baudForUsb + "）");
                        usb.enableAutoConnect(baudForUsb, true);
                    } catch (Throwable t) {
                        Log.e(TAG, "USB 自动连接失败（不影响固件）: " + t, t);
                    }
                }
            }, 3000);
        } catch (Throwable t) {
            Log.e(TAG, "USB 自动连接注册失败（不影响固件）: " + t, t);
        }
    }

    /**
     * 把 USB 串口挂上：设回调、接到桥上。
     *
     * <p>回调都可能在 USB 读线程里触发，所以界面部分一律 runOnUiThread。
     * 数据部分直接塞给 {@link LzSerialBridge#injectFromUsb(byte[])} ——
     * 它内部自己会广播，不用再包一层线程。
     */
    private void initUsbSerial() {
        usb = UsbSerial.get(this);
        usb.setListener(new UsbSerial.Listener() {
            @Override public void onLog(final String line) {
                runOnUiThread(new Runnable() {
                    public void run() { appendUsbLog(line); }
                });
            }
            @Override public void onData(byte[] data) {
                // 关键：USB 收到的字节走桥原本那条广播通路，
                //   客户端那边跟"从固件读到的数据"完全一样，不需要第二套解析。
                LzSerialBridge b = LzSerialBridge.get();
                if (b != null) b.injectFromUsb(data);
            }
            @Override public void onState(final boolean open, final String chipName) {
                runOnUiThread(new Runnable() {
                    public void run() { refreshUsbState(open, chipName); }
                });
            }
            @Override public void onToast(final String msg) {
                // 连不上 USB 的具体原因（没插设备 / 不是已知芯片 / 权限）
                //   必须让用户看得见 —— 只写日志的话"点了没反应"就真的查不到。
                runOnUiThread(new Runnable() {
                    public void run() {
                        try {
                            android.widget.Toast.makeText(MainActivity.this, msg,
                                    android.widget.Toast.LENGTH_LONG).show();
                        } catch (Throwable t) {
                            Log.w(TAG, "Toast 失败: " + t);
                        }
                    }
                });
            }
        });
        LzSerialBridge b = LzSerialBridge.get();
        if (b != null) b.setUsb(usb);
        else LzSerialBridge.setUsbOnce(usb);   // 桥还没起 —— 记下来，等它起来自动接
    }

    /** 往设置面板的日志区追加一行；面板没开就只留在 logcat 里。 */
    private void appendUsbLog(String line) {
        Log.i(TAG, "USB: " + line);
        if (usbLogView == null) return;
        CharSequence old = usbLogView.getText();
        StringBuilder sb = new StringBuilder();
        if (old != null) sb.append(old);
        sb.append(line).append('\n');
        // 只留最近 40 行，避免 TextView 越滚越慢
        String[] lines = sb.toString().split("\n");
        if (lines.length > 40) {
            sb.setLength(0);
            for (int i = lines.length - 40; i < lines.length; i++) sb.append(lines[i]).append('\n');
        }
        usbLogView.setText(sb);
        updateUsbStats();
    }

    /**
     * 刷新「直通统计」那一行。
     *
     * <p>三个数字分别对应三段链路，卡在哪一段一眼就能看出来：
     * <pre>
     *   收到 N 字节    ← USB 这一头通了（N 不动 = 设备没发数据 / 波特率不对）
     *   转发 M 帧      ← App→固件 通了（M 不动但 N 在动 = 卡在 PTY）
     *   固件串口 X 路  ← 固件把 fd 交出来了（0 = 固件没起来，或没递 fd）
     * </pre>
     */
    private void updateUsbStats() {
        if (usbStatView == null) return;
        LzSerialBridge b = LzSerialBridge.get();
        long recv = (b != null) ? b.getBytesFromUsb() : 0;
        long frames = (b != null) ? b.getUsbToFwFrames() : 0;
        int ptyN = (b != null) ? b.getPtyCount() : 0;
        StringBuilder s = new StringBuilder();
        s.append("收到 ").append(recv).append(" 字节");
        s.append("  ·  转发给固件 ").append(frames).append(" 帧");
        s.append("  ·  固件串口 ").append(ptyN).append(" 路");
        if (ptyN <= 0) s.append("  ⚠ 固件还没交出串口");
        usbStatView.setText(s.toString());
    }

    /** 刷新设置面板里的 USB 状态行和按钮文案。 */
    private void refreshUsbState(boolean open, String chipName) {
        if (usbStateView != null) {
            usbStateView.setText(open
                    ? ("● 已连接  " + chipName + "  " + usb.getBaud() + " 8N1")
                    : "○ 未连接（插上 CH340 之类的 USB 转串口，或点下面的按钮）");
            usbStateView.setTextColor(open ? 0xFF2E7D32 : 0xFF888888);
        }
        if (usbBtnView != null) {
            usbBtnView.setText(open ? "断开 USB 串口" : "连接 USB 串口");
        }
        setStatus(open ? ("USB 串口已连接 · " + chipName) : "USB 串口未连接");
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    /** 只记进内存（界面不再显示；排查时看 logcat 的 LzScreen 一行就行）。 */
    private void setStatus(final String s) {
        Log.i(TAG, "状态: " + s);
        if (status != null) status.setText(s);
    }

    /**
     * 记"屏状态"。
     *
     * 要求删掉左上角那行调试文字，所以这里**正常情况下一律不显示**。
     *   但"屏到底起没起来"是必须能看见的信息 —— 出问题又没提示的话，
     *用户只会看到一块黑屏、不知道点一下屏幕就能进菜单。所以：
     *     · 正常 → 不显示任何东西；
     *     · 异常 → Toast 报一句（几秒后自己消失，不占布局、不压画面）。
     */
    private void setScreenStatus(final String s) {
        lastScreenStatus = s;
        setStatus(s);
        boolean bad = s != null && (s.contains("失败") || s.contains("没连上") || s.contains("做不到"));
        if (bad) {
            runOnUiThread(new Runnable() {
                public void run() {
                    Toast.makeText(MainActivity.this, s + "\n（点一下屏幕可以看日志 / 改设置）",
                            Toast.LENGTH_LONG).show();
                }
            });
        }
    }

    /**
     * 把启动动画淡出掉（只做一次）。
     *
     * 触发点：固件已经画出画面（{@code setScreenStatus("屏已连接")} 那条路径）。
     * 用 boolean 去重：那条路径在双屏下可能走好几次，淡出只该做一遍。
     */
    private void dismissSplash() {
        if (splashDismissed) return;
        splashDismissed = true;
        final BootSplash sp0 = bootSplash;
        if (sp0 != null) {
            runOnUiThread(new Runnable() {
                public void run() { sp0.fadeOut(); }
            });
        }
    }

    // ==================================================================
    // 启动流程：解包 → 建屏 → 写配置 → 起固件 → 开始渲染
    // ==================================================================

    /**
     * 还没导入固件时，直接显示欢迎界面（铺在 screens 之上）。
     *
     * <p>本程序不内置固件和素材；第一次启动盘上什么都没有。这里显示
     * {@link WelcomeView}，提供「导入官方更新包（.zip）」与「打开设置」两个按钮，
     *用户导入完再重新走 {@link #boot()}。
     */
    private void enterWelcomeIfNoFirmware() {
        if (!FwImporter.listInstalled(rt.root()).isEmpty()) return;
        if (welcomeView != null) return;
        welcomeView = new WelcomeView(this, new WelcomeView.Callback() {
            @Override public void onPickZip() { pickFirmwareZip(); }
            @Override public void onOpenSettings() {
                rt.pauseWatchdog();
                showSettings(false);
            }
        });
        splashHost.addView(welcomeView, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (bootSplash != null) bootSplash.stop();
    }

    private void dismissWelcome() {
        if (welcomeView == null) return;
        if (welcomeView.getParent() instanceof ViewGroup) {
            ((ViewGroup) welcomeView.getParent()).removeView(welcomeView);
        }
        welcomeView = null;
    }

    private void boot() {
        setStatus("准备运行环境…");
        new Thread(new Runnable() {
            public void run() { bootWorker(); }
        }, "lz-boot").start();
    }

    private void bootWorker() {
        try {
            // ---- 共用 ----
            // 约定：**固件与素材是两件独立的事**。
            //   公司字段取用户保存的值；只有选了"浦东素材方案"且用户没存过公司时，
            //   才用 jsgj 当**默认**（不锁，设置里随时能改）。
            final String assetScheme = sp.getString("assetScheme", LzRuntime.ASSET_STD);
            final String corp = sp.getString("corp",
                    LzRuntime.isJiushiAssets(assetScheme) ? LzRuntime.JIUSHI_CORP : "pdgj");
            Log.i(TAG, "素材方案 = " + assetScheme + "，公司 = " + corp);
            final String font = sp.getString("font", "wqy");
            final int rot = parseInt(sp.getString("rotate", "180"), 180);
            final boolean dual = sp.getBoolean("dualScreen", true);

            // ---- 固件：不再内置，从用户导入的官方更新包里来 ----
            //   取设置里保存的那套；它不在已导入列表里就用列表里第一套。
            java.util.List<String> installedFw = FwImporter.listInstalled(rt.root());
            String wantFw = sp.getString("firmware", "");
            if (installedFw.isEmpty()) {
                // 欢迎界面已经负责引导导入，这里不再弹 Toast。
                runOnUiThread(new Runnable() {
                    public void run() { enterWelcomeIfNoFirmware(); }
                });
                return;
            }
            if (!installedFw.contains(wantFw)) wantFw = installedFw.get(0);
            final String fwName = wantFw;
            rt.setFirmware(fwName);
            //   约定：一律按 540（lz 屏型）——
            //     屏类型**固定写 "lz"**，画面高度固定 1920x540，不再按固件改。
            final String typeForFw = "lz";

            // ---- 第一块屏（前屏 QP）----
            final String p1 = sp.getString("s1pose", "qp");
            final String i1 = sp.getString("s1img", "1");
            final String v1 = sp.getString("s1video", "1");

            // ---- 第二块屏（侧屏 CP）----
            final String p2 = sp.getString("s2pose", "cp");
            final String i2 = sp.getString("s2img", "1");
            final String v2 = sp.getString("s2video", "0");

            // 先钉死屏高（每块屏各自一份），再建共享内存。顺序不能反：
            //   createFramebuffer 是按 shmH[disp] 建文件的，建完再改高度 = 文件和固件、App 三方对不上。
            rt.setScreenType(0, typeForFw);
            rt.setScreenType(1, typeForFw);
            rt.unpackIfNeeded(ASSET_VERSION, new LzRuntime.Progress() {
                public void onProgress(final String what, final int pct) {
                    runOnUiThread(new Runnable() {
                        public void run() { status.setText(what + "  " + pct + "%"); }
                    });
                }
            });
            rt.linkQtAliases();   // Qt 的 E / 非 E 两个名字指向同一实体（assets 只放实体，省 16MB）

            // 给 glibc 打「禁用 clone3」补丁。
            //
            //   为什么必须做：Android 6.1 内核有 clone3 但**没有** MADV_GUARD_INSTALL
            //   （那是 6.12 才有的），glibc 2.43 走 clone3 路径时会先 madvise 那个新特性、
            //   失败后回退 mprotect 设栈守卫、但位置算到了栈中间，
            //   于是新线程一启动就 SIGSEGV_ACCERR（实测 si_addr 正好是那个守卫页）。
            //   把 clone3 号改成 436 让内核返回 ENOSYS，glibc 自动回退老 clone，
            //   就跟 V8H（Linux 4.19，本来就没 clone3）走同一条路 —— 那条路是通的。
            //
            //   失败不阻断启动：最坏情况是跟以前一样崩，而不是连界面都进不去。
            try {
                rt.patchGlibcClone3();
            } catch (Throwable t) {
                Log.w(TAG, "clone3 补丁异常（继续启动，最坏情况是固件仍崩）: " + t);
            }

            // 铺这一套固件的 system/ 素材（先删旧的，免得两套的 system 混在一起）
            try {
                setStatus("铺固件素材…");
                rt.syncFirmwareAssets(fwName);
            } catch (Throwable t) {
                Log.w(TAG, "铺固件 system 素材失败（继续启动）: " + t);
            }

            // 底图**每次启动都自检 + 补齐**。
            //   素材不再内置 —— 底图来自导入的官方更新包（system/picture）。
            try {
                int[] pic = rt.ensurePictureAssets();
                if (pic[0] == 0) {
                    setScreenStatus("导入包里没有底图（system/picture 为空）");
                } else if (pic[1] < pic[0]) {
                    setScreenStatus("底图少了：导入包里应有 " + pic[0] + " 张，实际只有 " + pic[1] + " 张");
                }
                // 迎宾图（可切换）：**必须在底图补齐之后**做 ——
                //   ensurePictureAssets 是"缺了才拷"，先覆盖会被它当成缺，再拷回原版。
                rt.applyWelcomeImage(sp.getString("welcomeImg", LzRuntime.DEFAULT_WELCOME));
                // 久事(jsgj)素材方案：把那 5 张覆盖进去（只覆盖，其余不动）
                if (LzRuntime.isJiushiAssets(assetScheme)) {
                    rt.applyJiushiPictures();
                    // 伪浦东模式：再把含绿色的底图换成 _pd 副本（绿 → #0769B4）。
                    // 必须在 applyJiushiPictures **之后**：那 5 张是用户调好的，不能被这里盖掉。
                    rt.applyFakePudongPictures();
                } else {
                    // 关键：**关掉模式时把底图还原成原版**。
                    //   `ensurePictureAssets()` 是"缺了才拷"——被 _pd 覆盖过的文件还在、只是内容变了，
                    //   所以不主动回拷的话，蓝底图会永久留在设备上（实测"换不回来"就是这个）。
                    rt.restorePicturesFromAsset();
                }
            } catch (Throwable t) {
                Log.e(TAG, "底图自检失败: " + t);
            }
            final String t1 = typeForFw;
            final String t2 = typeForFw;

            setStatus("写配置…");
            // 两块屏**各写各的配置文件**（第0块→config.txt，第1块→config.cp），
            //   这样"这个设置是给哪块屏的"在文件层面就是清楚的（已知的乱点）。
            rt.writeConfig(0, corp, p1, t1, i1, v1);
            if (dual) rt.writeConfig(1, corp, p2, t2, i2, v2);
            // 字体：照 lcdsim.py 的做法切换（拷文件，不改名）
            if ("custom".equals(font)) {
                // 自定义字体不再内置；从导入更新包取（没有就用 null，回退文泉驿）
                File c = new File(rt.root(), "fw/" + fwName + "/system/custom.ttf");
                LzRuntime.FONT_CUSTOM = c.isFile() ? c : null;
            } else {
                LzRuntime.FONT_CUSTOM = null;
            }
            rt.applyFontMode(font);
            rt.prepareFakeTty();

            setStatus("建屏…");
            File fb = rt.createFramebuffer(0);
            if (dual) rt.createFramebuffer(1);   // 侧屏那块也建出来（高度按它自己的类型）

            setStatus("起固件…");
            // 先过"内核允不允许低地址映射"这一关。
            //   固件是非 PIE、段固定在 0x8000；内核 mmap_min_addr > 0x8000 的设备会拒绝装载。
            //   这里能自救就自救（有 root），救不了就给一句人话，别让用户看天书。
            final String blocked = rt.ensureLowMmapAllowed();
            if (blocked != null) {
                runOnUiThread(new Runnable() {
                    public void run() { showBlocked(blocked); }
                });
                return;
            }
            rt.stopFirmware();

            // 两块屏各起一个固件实例（同一份固件、不同 QWS_DISPLAY / LZ_TTYMAP）。
            //   哪一块起不来都不该拖累另一块 —— 所以分别记录、分别报。
            int started = 0;
            for (int d = 0; d < (dual ? 2 : 1); d++) {
                if (rt.startFirmware(d)) started++;
                else Log.w(TAG, "屏" + d + " 固件没起来");
            }
            if (started == 0) {
                setScreenStatus("起固件失败：这台设备的 lib 里没有「"
                        + LzRuntime.firmwareLabel(fwName) + "」的程序");
                return;
            }

            // 等固件把屏连上（各自日志里出现 "Connected to VFB"）。
            //   两块屏的日志是分开的（fw.log / fw_cp.log），各自判各自的。
            boolean ok0 = false, ok1 = false;
            File log0 = new File(rt.runDir(), "fw.log");
            File log1 = new File(rt.runDir(), "fw_cp.log");
            for (int i = 0; i < 60; i++) {
                Thread.sleep(500);
                if (!ok0 && log0.exists() && LzRuntime.readText(log0).contains("Connected to VFB")) ok0 = true;
                if (dual && !ok1 && log1.exists() && LzRuntime.readText(log1).contains("Connected to VFB")) ok1 = true;
                if (ok0 && (!dual || ok1)) break;
                if (!rt.firmwareAlive(0) && (!dual || !rt.firmwareAlive(1))) break;
            }

            // 连 PTY：垫片在固件进程里建了 PTY，master fd 要通过 socket 递过来。
            //   ⚠ 必须等固件**启动之后**才能连（socket 是随固件进程起的）。
            //   拿不到也不算致命：桥会退回文件方式（见 LzSerialBridge.writeToFirmware）。
            //   重试窗口要和垫片侧对齐：固件 open 串口时会**循环等最多 5 秒**，
            //   App 在这期间连上就能拿到 fd。所以这里也等够（30 × 500ms = 15 秒，留余量）。
            //
            // 双屏修正（约定：支持双屏）：
            //   · 原来每块屏只建 **2** 个 PTY（数据 ttymxc1/3 与 温度 ttymxc3/4），
            //     双屏两块屏各建 2 个 → 一共 **4** 个 fd 要收。
            //   · 而且原来 `if (ptyN > 0) break` —— **拿到前屏那 2 个就跑了**，
            //     侧屏固件起得晚，它的 socket 永远没人连 → 侧屏收不到任何帧。
            //   · 现在：按屏分开 socket（LzPty.defaultSockPath(dir, disp)），
            //     这里等**够预期路数**（单屏 2 / 双屏 4）才停。
            final int wantFd = dual ? 4 : 2;
            int ptyN = -1;
            for (int i = 0; i < 30; i++) {
                ptyN = rt.connectPty(dual);
                if (ptyN >= wantFd) break;
                Thread.sleep(500);
            }
            android.util.Log.i(TAG, "PTY 连接结果: " + ptyN + " / " + wantFd + " 个 fd"
                    + (ptyN < wantFd ? "（没等够，可能有一块屏的固件没起来）" : ""));

            final boolean connected = ok0;
            final boolean connected1 = ok1;
            final ByteBuffer pixels = rt.mapPixels(fb);
            final ByteBuffer pixels1 = dual
                    ? rt.mapPixels(new File(rt.shmDir(), rt.shmFileName(1))) : null;
            // 约定：不提供伪浦东模式
            //   原来这里会按素材方案决定要不要给画面加一层逐像素换色滤镜（recolorPixels）。
            //   那层滤镜每帧要扫 1920×540 = 103 万像素，实测两个渲染线程各吃 45% CPU。
            //   既然这功能没用处，整个删掉 —— 不放开关、不留分支，省下的 CPU 直接还给设备。
            //
            //   注意：**素材方案（jiushi 那 5 张底图）保留**，那是真图，和这个换色滤镜是两回事。

            runOnUiThread(new Runnable() {
                public void run() {
                    screenView.setRotationDeg(rot);
                    screenView.attach(pixels, rt.shmWidth(), rt.shmHeight());
                    screenView.startRender();
                    if (dual && screenView2 != null && pixels1 != null) {
                        screenView2.setRotationDeg(rot);
                        screenView2.attach(pixels1, rt.shmWidth(), rt.shmHeight());
                        screenView2.startRender();
                    }
                    // 这里原来是 `屏已连接 ×2 · 桥8899 客户端0` ——用户要删的那行字。
                    //   现在正常时不显示；只有"固件根本没连上屏"才报（否则用户只见黑屏、不知点哪）。
                    boolean anyOk = connected || connected1;
                    setScreenStatus(anyOk ? "屏已连接" : "固件没连上屏");
                    // 固件已经出画面了，把启动动画淡出掉。
                    //   只在**至少一块屏连上**时才淡出 —— 都没连上就留着动画，
                    //   让用户至少看到"还在转"，而不是一片黑不知道死没死。
                    if (anyOk) dismissSplash();
                    refreshBridgeStatus();
                    // 桥**默认就起**（约定：串口桥默认启动）。
                    //   原来要用户先进菜单手动"启动并保持开启"，等于默认没有数据通道 ——
                    //   屏亮着但收不到任何线路数据，只能显示"请发送线路数据"。
                    //   串口桥本身不占资源（就是监听一个端口 + 往文件追加），没有理由默认关着。
                    if (LzSerialBridge.get() == null) {
                        startBridge();
                        refreshBridgeStatus();
                    }
                }
            });

            // 固件崩了自动拉起（验收标准 ⑦）。屏要重新挂一遍：
            // 固件退出时可能把屏文件一起 unlink 掉，不重挂就会"重启了但还是黑的"。
            //
            // 看门狗现在**按屏**回调，只重挂**崩了的那一块**。
            //   原来是一次性把两块都重挂 —— 一块正常显示时也会被换成新映射（闪一下），
            //   而且以前只盯第 0 块屏，侧屏死了永远没人管（症状：侧屏一直黑着）。
            //   ⚠ 高度用 rt.shmHeight(d)（每块屏各自的高度），不能用 shmHeight()（永远第 0 块）——
            //     换了 480/720 高的固件后，两块屏高度可以不一样。
            rt.startWatchdog(new LzRuntime.OnRestart() {
                public void onRestarted(final int disp) {
                    try {
                        final ByteBuffer px = rt.mapPixels(
                                new File(rt.shmDir(), rt.shmFileName(disp)), disp);
                        runOnUiThread(new Runnable() {
                            public void run() {
                                ScreenView v = (disp == 0) ? screenView : screenView2;
                                if (v == null) return;
                                v.attach(px, rt.shmWidth(), rt.shmHeight(disp));
                                v.startRender();
                                Log.i(TAG, disp == 0 ? "前屏固件崩过，已自动拉起" : "侧屏固件崩过，已自动拉起");
                            }
                        });
                    } catch (Throwable t) {
                        Log.e(TAG, "重启后重挂屏" + disp + "失败", t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "启动失败", t);
            setStatus("启动失败：" + t);
        }
    }

    // ==================================================================
    // 顶栏菜单
    // ==================================================================
    private void showMenu() {
        new AlertDialog.Builder(this)
                .setTitle("凑企鹅导程屏")
                .setItems(new String[]{"设置", "重启固件", "看固件日志", "串口桥（连手机）", "关于", "退出"},
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                // 改设置前先按住看门狗（换固件时它会按旧固件把进程拉回来，见 pauseWatchdog）
                                if (w == 0) { rt.pauseWatchdog(); showSettings(false); }
                                else if (w == 1) { rt.stopFirmware(); boot(); }
                                else if (w == 2) showLog();
                                else if (w == 3) showBridge();
                                else if (w == 4) showAbout();
                                else finish();
                            }
                        })
                .show();
    }

    /** 关于框：名称、副标题、许可证、声明、系统限制。 */
    private void showAbout() {
        new AlertDialog.Builder(this)
                .setTitle("关于")
                .setMessage("凑企鹅导程屏\n"
                        + "兼容凯伦固件的安卓程序\n\n"
                        + "本程序以 GPL-2.0 协议开源。\n"
                        + "固件与素材不随 App 内置，由用户导入官方更新包提供。\n\n"
                        + "本程序为独立实现，与任何固件/屏幕/硬件厂商无关联、无授权关系，\n"
                        + "不冒用他人名义，也不分发任何第三方固件或素材。\n"
                        + "桥对二进制帧不解析，只原样转发。\n\n"
                        + "—— 系统限制 ——\n"
                        + "· 仅支持 32 位 ARM 设备（armeabi-v7a）\n"
                        + "· 内核需允许映射低地址 0x8000（非 PIE 固件）\n"
                        + "· 更新包只能是 zip（Android 无 rar 解压）\n"
                        + "· 固件与素材需用户自行导入\n"
                        + "· 桥端口 8899 无鉴权无加密，仅限可信局域网\n"
                        + "· 画面固定 1920×540\n\n"
                        + "详见工程根目录的 LICENSE、DISCLAIMER.md 与 docs/系统限制.md。")
                .setPositiveButton("确定", null)
                .show();
    }

    /**
     * 串口桥面板 —— 让手机上的 nxbus App（瑞希报站模拟器）连过来驱动这块屏。
     *
     * 这个面板要做的事：把"手机该填什么地址"直接写在脸上（用户不用去翻设置找 IP），
     * 并且实时显示有没有客户端连上、收了多少字节。
     */
    private void showBridge() {
        StringBuilder b = new StringBuilder();
        LzSerialBridge br = LzSerialBridge.get();
        b.append("作用：让手机上的 nxbus App（瑞希报站模拟器）连过来，\n")
         .append("      像驱动真 LED 屏那样驱动这块凑企鹅导程屏。\n\n");
        b.append("本机地址（手机要填这个）：\n")
         .append("  ").append(LzSerialBridge.localAddresses()).append('\n')
         .append("端口: ").append(BRIDGE_PORT).append("    路径: /ws\n\n");
        b.append("状态: ").append(br == null ? "未启动" : br.statusLine()).append('\n');
        if (br != null && br.clientCount() > 0) {
            b.append("✓ 已有客户端连上\n");
        }
        b.append("\n固件串口文件: run/fakeA");

        final TextView tv = new TextView(this);
        tv.setTextSize(14f);
        tv.setPadding(40, 40, 40, 40);
        tv.setTextIsSelectable(true);
        tv.setText(b.toString());
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle("串口桥")
                .setView(sv)
                .setPositiveButton(br == null ? "启动" : "停止", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (LzSerialBridge.get() == null) startBridge();
                        else LzSerialBridge.stopInstance();
                        refreshBridgeStatus();
                    }
                })
                .setNeutralButton(LzSerialBridge.get() == null ? "启动并保持开启" : "关掉", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (LzSerialBridge.get() == null) {
                            startBridge();
                            getPreferences(MODE_PRIVATE).edit().putBoolean("bridgeAuto", true).apply();
                        } else {
                            LzSerialBridge.stopInstance();
                            getPreferences(MODE_PRIVATE).edit().putBoolean("bridgeAuto", false).apply();
                        }
                        refreshBridgeStatus();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 启动串口桥（对应固件的 fakeA 串口文件）。 */
    private void startBridge() {
        // 先把 PTY 交给桥（如果有）—— 这样桥写帧走真 tty，不再往文件追加。
        //   对应socat PTY↔PTY 方案；见 LzPty 类注释。
        if (rt != null && rt.pty() != null && rt.pty().count() > 0) {
            LzSerialBridge.setPtyOnce(rt.pty());
        }
        // 双屏：**同一帧写两路**（前屏 fakeA、侧屏 fakeC）。
        //   对应 lzscreensim/run.sh 的 BRIDGE_SERIAL + BRIDGE_SERIAL2；
        //用户确认「同一份帧，只是软件布局不一样，软件是一个」。
        File[] serial = sp.getBoolean("dualScreen", true)
                ? new File[]{rt.serialFileFor(0), rt.serialFileFor(1)}
                : new File[]{rt.serialFileFor(0)};
        LzSerialBridge.start(BRIDGE_PORT, serial);
    }

    /**
     * 桥的状态。
     *
     * 原来这里把它拼在顶部状态栏"屏已连接"后面显示
     *   （`屏已连接 ×2 · 桥8899 客户端0`）—— 就是用户要删的那行字。
     *   现在只记进 logcat 和"串口桥"面板里（那边本来就有完整的监听/客户端信息），
     *   界面上一个字都不显示。
     */
    private void refreshBridgeStatus() {
        LzSerialBridge br = LzSerialBridge.get();
        String base = lastScreenStatus == null ? "屏已连接" : lastScreenStatus;
        if (br != null && br.isRunning()) {
            Log.i(TAG, base + " · 桥" + br.getPort() + " 客户端" + br.clientCount());
        } else {
            Log.i(TAG, base + " · 桥未启动");
        }
    }

    /** 设备不支持时的说明弹窗（大字、可直接读，不用去翻日志）。 */
    private void showBlocked(String msg) {
        status.setText("这台设备不支持（点这里看详情）");
        TextView tv = new TextView(this);
        tv.setTextSize(15f);
        tv.setPadding(40, 40, 40, 40);
        tv.setTextIsSelectable(true);
        tv.setText(msg);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("跑不起来：内核限制")
                .setView(sv)
                .setPositiveButton("知道了", null)
                .setNeutralButton("看完整日志", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { showLog(); }
                })
                .show();
    }

    private void showLog() {
        String s;
        try {
            // 三个东西一起看：
            //   帧缓冲统计 = **固件到底画了没有**的硬证据（放最前面，一眼就能看到）
            //     只有它能分清"固件没画"和"App 没显示"：
            //     非零像素 = 0 → 固件的问题；> 0 → 固件画了，问题在 App 显示这一层。
            //   startup.log = 我写的启动环境（设备/ABI/关键文件 md5/环境变量）
            //                 —— 独立文件，**不会被固件输出清掉**
            //   fw.log      = 固件自己的输出（含垫片日志）—— 只给尾部，
            //                 因为开头那几百行前缀重定向没信息量、还把有用的顶掉了
            File startup = new File(rt.runDir(), "startup.log");
            File fw = new File(rt.runDir(), "fw.log");
            StringBuilder sb = new StringBuilder();
            sb.append("########## 帧缓冲（固件画了没有）##########\n");
            sb.append(rt.describeFramebuffer()).append('\n');
            // history.log：跨轮次的历史（崩了几次、每次怎么死的）
            //   它既不会被截断也不会被覆盖，是"反复崩"这类问题唯一可靠的记录。
            File hist = new File(rt.runDir(), "history.log");
            sb.append("\n########## history.log（崩了几次）##########\n");
            sb.append(hist.exists() ? LzRuntime.readText(hist) : "(还没有 history.log)\n");
            sb.append("\n########## startup.log ##########\n");
            sb.append(startup.exists() ? LzRuntime.readText(startup)
                    : "(没有 startup.log —— 说明连 startFirmware() 都没走到)\n");
            sb.append("\n########## fw.log（尾部）##########\n");
            if (fw.exists()) {
                String t = LzRuntime.readText(fw);
                sb.append("（共 ").append(t.length()).append(" 字）\n");
                sb.append(t.length() > 8000 ? t.substring(t.length() - 8000) : t);
            } else {
                sb.append("(还没有 fw.log)\n");
            }
            s = sb.toString();
            if (s.length() > 60000) {
                s = "（太长，只显示最后 60000 字）\n\n" + s.substring(s.length() - 60000);
            }
        } catch (Exception e) { s = "读日志失败: " + e; }

        TextView tv = new TextView(this);
        tv.setTextSize(10f);
        tv.setTextIsSelectable(true);
        tv.setText(s);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        // 弹窗给大一点，一次能看更多行（原来太小，只能看到最后一行，很难查）
        android.app.Dialog d = new AlertDialog.Builder(this)
                .setTitle("固件日志（可滚动，共 " + s.length() + " 字）")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .create();
        d.show();
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.9),
                    (int) (getResources().getDisplayMetrics().heightPixels * 0.85));
        }
    }

    /**
     * 选一个官方更新包（zip）来导入。
     *
     * 官方更新包原样是 .rar；Android 自带解压只认 zip，所以这里要求先转成 zip 再选。
     * 导入的内容：更新包里的 system/pic-*（固件程序）、system/config.txt、
     * system/picture/**（底图）和 sd/**（素材）。
     */
    private void pickFirmwareZip() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("application/zip");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(i, REQ_PICK_FW_ZIP);
        } catch (Throwable t) {
            Toast.makeText(this, "这台设备没有可用的文件选择器：" + t, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK_FW_ZIP) return;
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        Toast.makeText(this, "正在导入固件…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            public void run() {
                File tmp = new File(rt.tmpDir(), "fw-import.zip");
                try {
                    java.io.InputStream in = getContentResolver().openInputStream(uri);
                    if (in == null) throw new java.io.IOException("打不开所选文件");
                    java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.close();
                    in.close();
                    FwImporter.Result r = FwImporter.importZip(MainActivity.this, rt.root(), tmp);
                    tmp.delete();
                    final String msg = "已导入固件 " + r.id + "（" + r.files + " 个文件）";
                    Log.i(TAG, msg);
                    runOnUiThread(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                            // 导入完成后把选中的固件切到它，下次保存/启动用它
                            getPreferences(MODE_PRIVATE).edit().putString("firmware", r.id).commit();
                            dismissWelcome();
                            rt.setFirmware(r.id);
                            boot();
                        }
                    });
                } catch (final Throwable t) {
                    Log.e(TAG, "导入固件失败", t);
                    runOnUiThread(new Runnable() {
                        public void run() {
                            Toast.makeText(MainActivity.this, "导入失败：" + t.getMessage(),
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                } finally {
                    if (tmp.exists()) tmp.delete();
                }
            }
        }, "lz-fw-import").start();
    }

    private void showSettings(final boolean firstRun) {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ll.setPadding(pad, pad, pad, pad);

        // ================================================================
        //用户「我给里面的设置到底是给1屏还是2屏讲清楚，现在乱了」
        //
        //  所以整个设置界面**按屏分组**，每组标题写明白是第几块屏：
        //     ── 第一块屏 ──   类型 / 位置 / 图片广告 / 视频   → 写 config.txt
        //     ── 第二块屏 ──   同样四项                      → 写 config.cp
        //                    （上面挂一个总开关「启用第二块屏」，关掉时这一组变灰）
        //     ── 两块屏共用 ──  公司 / 字体 / 旋转
        //
        //  ⚠ 为什么第二块屏要有总开关（用户选的做法）：
        //    单屏用户不会被第二块的设置搞糊涂；出问题也能一键退回单屏。
        // ================================================================

        // ================================================================
        //用户「你给的都是些没有用的配置（除了屏位置）」
        //
        //  所以设置**只留屏位置**，其余一律撤掉、固定用默认值：
        //    公司 pdgj / 屏类型 lz(540) / 字体 wqy / 旋转 180 / 图片广告 1 / 视频 1
        //
        //  为什么那些是没用的（用户判断，我照办）：
        //    · 公司/字体/旋转 —— 这套模拟器就一种用法，摆出来只会让人以为要调；
        //    · 屏类型 —— 本 App 就是凑企鹅导程屏(540)，换了高度反而对不上素材；
        //    · 图片广告/视频 —— 那是给真机屏配的开关，模拟器里没有对应硬件行为。
        //  真正会改变画面的只有**屏位置**（qp 前屏 / cp 侧屏 / lp 路牌），
        //  固件按它挑完全不同的排版 —— 所以只留它。
        // ================================================================

        // ---- 总开关 ----
        // ================================================================
        //用户定的最终清单：
        //    「公司，字体，屏位置是有用的，其他撤了」
        //
        //  所以设置 = 总开关 + 第一块屏(屏位置) + 第二块屏(屏位置) + 共用(公司/字体)
        //  撤掉的（固定用默认值，不再暴露）：
        //    屏类型  → 固定 lz（540 高，本 App 就是凑企鹅导程屏，换高度反而对不上素材）
        //    旋转    → 固定 180（真机屏倒装，这是对的朝向）
        //    图片广告/视频 → 真机屏的开关，模拟器里没有对应硬件行为
        //
        //  分组的意义（约定：界面要讲清设置给哪块屏）：
        //    第一块屏那组 → 写 config.txt（QP 固件读它）
        //    第二块屏那组 → 写 config.cp （CP 固件读它）
        //    共用那组     → 两份文件都写同样的值
        // ================================================================

        // ---- USB 串口（新增）----
        //
        //  约定：支持 USB 串口。
        //
        //  这里解释清楚它和上面「固件」那条串口不是一回事，免得以后又搞混：
        //    · 固件串口 = 固件进程自己开 /dev/ttymxc*，垫片把它换成 PTY，App 只是中转；
        //      没跑固件就没有这个口。
        //    · USB 串口 = 手机 OTG 插一根 USB 转 TTL（CH340 之类），App 直接用 UsbManager
        //      收发；不需要固件、不需要 PTY，插上就能读真实设备的数据。
        //  两边收到的数据都进 LzSerialBridge 的同一条广播，客户端不用区分。
        ll.addView(sectionTitle("USB 串口"));

        usbStateView = new TextView(this);
        usbStateView.setTextSize(13f);
        usbStateView.setPadding(0, 6, 0, 4);
        ll.addView(usbStateView);

        // 波特率：必须跟固件走，不能自己硬编。
        //
        // 固件读的 config.txt 里也有波特率字段。
        //   之前这里写死默认 9600，而固件实际用的是 19200（App 每次起固件前
        //   把 baund.txt 重置成 19200，固件再自己识别）—— **两边速率差一档，
        //   USB 收到的字节全是乱码，固件当然解析不出来**。
        //
        //   现在默认值来自 rt.effectiveSerialBaud(0)（先看 baund.txt，再看 config.txt，
        //   最后兜底 19200），用户手动改过才以他改的为准。
        //   ⚠ 存储 key 换成了 usb_baud2：旧 key 里可能躺着上一版那个错的 9600，
        //     不能让它继续污染。
        final String[] baudLabels = {"2400", "4800", "9600", "19200", "38400", "57600", "115200"};
        int baudFromFw;
        try { baudFromFw = rt.effectiveSerialBaud(0); }
        catch (Throwable t) { baudFromFw = 19200; }
        final int fwBaud = baudFromFw;
        final String baudCur = String.valueOf(sp.getInt("usb_baud2", fwBaud));
        final Spinner sBaud = addSpinner(ll, "  波特率（默认跟随固件 " + fwBaud + "）", baudLabels, baudCur);
        sBaud.setSelection(Math.max(0, idxOf(baudLabels, baudCur)));

        usbBtnView = new Button(this);
        usbBtnView.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (usb != null && usb.isOpen()) {
                    usb.close();
                    return;
                }
                int baud;
                try { baud = Integer.parseInt(String.valueOf(sBaud.getSelectedItem())); }
                catch (Throwable t) { baud = fwBaud; }
                sp.edit().putInt("usb_baud2", baud).apply();
                if (usb == null) initUsbSerial();
                usb.tryOpen(baud);
            }
        });
        ll.addView(usbBtnView);

        usbLogView = new TextView(this);
        usbLogView.setTextSize(11f);
        usbLogView.setTypeface(android.graphics.Typeface.MONOSPACE);
        usbLogView.setTextColor(0xFF555555);
        usbLogView.setPadding(0, 4, 0, 4);
        ll.addView(usbLogView);

        // ---- 直通统计 ----
        //用户问「这个串口可以直通固件吗」—— 与其嘴上说，不如把数字摆出来：
        //     收到 N 字节    = USB 这一头通了
        //     转发 M 帧      = App→固件 这一段通了（M 不动 = 卡在 PTY）
        //     固件串口 X 路  = 固件到底有没有把 fd 交出来（0 = 固件没起/没交）
        usbStatView = new TextView(this);
        usbStatView.setTextSize(12f);
        usbStatView.setTextColor(0xFF1A237E);
        usbStatView.setPadding(0, 6, 0, 4);
        ll.addView(usbStatView);

        // 面板打开时先把当前状态摆上去（之前连上过就直接显示"已连接"）
        if (usb != null) refreshUsbState(usb.isOpen(), usb.chipName());

        // ---- 固件（不再内置；由用户导入官方更新包）----
        ll.addView(sectionTitle("固件"));
        // 已导入的固件列表（从 <root>/fw/ 里扫出来的）
        final java.util.List<String> installed = FwImporter.listInstalled(rt.root());
        final String[] fwIds = installed.toArray(new String[0]);
        final String[] fwNames = new String[fwIds.length];
        for (int i = 0; i < fwIds.length; i++) fwNames[i] = fwIds[i];

        Button btnImportFw = new Button(this);
        btnImportFw.setText("导入官方更新包（.zip）…");
        ll.addView(btnImportFw);
        btnImportFw.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pickFirmwareZip();
            }
        });

        final TextView fwHint = new TextView(this);
        fwHint.setTextSize(12f);
        fwHint.setPadding(0, 4, 0, 0);
        ll.addView(fwHint);

        // 当前已选的固件（从 prefs 拿；不在列表里就退回第一项）
        final Spinner sFw;
        if (fwIds.length == 0) {
            sFw = addSpinner(ll, "  选哪一套固件（尚未导入，请先点上面的导入按钮）",
                    new String[]{"（未导入固件）"}, "（未导入固件）");
        } else {
            int cur = 0;
            String saved = sp.getString("firmware", "");
            for (int i = 0; i < fwIds.length; i++) if (fwIds[i].equals(saved)) { cur = i; break; }
            sFw = addSpinner(ll, "  选哪一套固件", fwNames, fwNames[cur]);
            sFw.setSelection(cur);
            sFw.setTag(cur);
        }
        final Runnable updHint = new Runnable() {
            public void run() {
                String name = fwIds.length == 0 ? "" : fwIds[selIdx(sFw)];
                boolean binOk = name.length() > 0 && rt.firmwareBinExists(name);
                fwHint.setText("画面固定 " + LzRuntime.SHM_W + "×" + LzRuntime.SHM_H_LZ + "（lz）"
                        + (name.length() == 0
                        ? "   ⚠ 还没有导入固件，请在设置里导入官方更新包"
                        : (binOk ? "" : "   ⚠ 这套固件的程序文件不见了（重新导入一次）")));
            }
        };
        updHint.run();
        sFw.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onItemSelected(android.widget.AdapterView<?> a, View v, int p, long id) {
                updHint.run();
            }
            public void onNothingSelected(android.widget.AdapterView<?> a) { }
        });

        // ---- 总开关 ----
        final CheckBox cbDual = new CheckBox(this);
        cbDual.setText("启用第二块屏（双屏）");
        cbDual.setChecked(sp.getBoolean("dualScreen", true));
        ll.addView(cbDual);

        // ---- 开机清理（约定：开机不清除 route 和 picture）----
        //   默认**不勾** = 不清，跟要求一致。
        //   加载说明写清两边的代价，免得以后有人不知道为什么留这个开关：
        //     不清 → 开机后屏上立刻是上次的线路（不用等网页推数据），但推新数据前是旧内容；
        //     清   → 每次开机从零开始，确定不会带旧图，代价是空屏等到数据来。
        //   ⚠ Qt 字形缓存**不在这个开关的范围**里 —— 那个是"字画错"的实测根因，
        //     必须每次清（缓存坏了 Qt 永远不会自己重建）。
        final CheckBox cbClear = new CheckBox(this);
        cbClear.setText("开机清空站牌图（线路数据 route 永不清）");
        cbClear.setChecked(sp.getBoolean("clearOnBoot", false));
        ll.addView(cbClear);

        // ---- 手动清 route（用户要加）----
        //   和上面那个"开机清空"是两回事：
        //     · 上面那个管 busstop_picture，且**永不动 route**；
        //     · 这个是一次性的，专清 route（推送的线路数据），清完固件回到「请发送线路数据」。
        //   为什么需要：换线路 / 上一份数据把固件状态搞乱时，要的是"现在清掉重新推"，
        //   不是"以后每次开机都清"。所以不做成开关，做成按钮。
        //   二次确认：清完必须重新推数据，手滑点掉会让车上的屏空着。
        Button btnClearRoute = new Button(this);
        btnClearRoute.setText("清除线路数据（route）");
        ll.addView(btnClearRoute);
        btnClearRoute.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("清除线路数据？")
                        .setMessage("会清空两块屏的 route 目录（推送的线路数据）。\n\n"
                                + "清完固件会回到「请发送线路数据」，需要重新用网页/巴士通推一份才能恢复。\n"
                                + "不会动站牌图（busstop_picture）和设置。")
                        .setPositiveButton("清除", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                try {
                                    String r = rt.clearRouteNow();
                                    Log.i(TAG, "clearRouteNow 结果:\n" + r);
                                    new AlertDialog.Builder(MainActivity.this)
                                            .setTitle("已清除")
                                            .setMessage("各屏 route 项数变化：\n" + r
                                                    + "\n\n现在请重新推送线路数据。")
                                            .setPositiveButton("知道了", null)
                                            .show();
                                } catch (Throwable t) {
                                    Log.e(TAG, "清除 route 失败", t);
                                    new AlertDialog.Builder(MainActivity.this)
                                            .setTitle("清除失败")
                                            .setMessage(String.valueOf(t))
                                            .setPositiveButton("知道了", null)
                                            .show();
                                }
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        // ---- 第一块屏 ----
        ll.addView(sectionTitle("第一块屏（前屏）"));
        // 改成带对照 + 可自定义（qc 背靠背也加进来了）
        final String[] pose1Val = { sp.getString("s1pose", "qp") };
        final Spinner s1Pose = addCodeSpinner(ll, "  第一块屏位置", POSES, POSE_MAP, pose1Val[0],
                new CodePick() { public void pick(String c) { pose1Val[0] = c; } });

        // ---- 第二块屏（总开关关掉时灰掉）----
        ll.addView(sectionTitle("第二块屏（侧屏）"));
        final String[] pose2Val = { sp.getString("s2pose", "cp") };
        final Spinner s2Pose = addCodeSpinner(ll, "  第二块屏位置", POSES, POSE_MAP, pose2Val[0],
                new CodePick() { public void pick(String c) { pose2Val[0] = c; } });

        final View[] secondGroup = { s2Pose };
        Runnable applyGrey = new Runnable() {
            public void run() {
                boolean on = cbDual.isChecked();
                for (View v : secondGroup) {
                    v.setEnabled(on);
                    v.setAlpha(on ? 1f : 0.4f);
                }
            }
        };
        applyGrey.run();
        cbDual.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton bb, boolean v) { applyGrey.run(); }
        });

        // ---- 两块屏共用 ----
        ll.addView(sectionTitle("两块屏共用"));
        // 素材方案（）：和固件下拉框**互相独立**。
        //   标准 = liuzhou合并\system\picture；浦东新版 = 在这之上**只覆盖 5 张**。
        final int asIdx = Math.max(0, idxOf(new String[]{LzRuntime.ASSET_STD, LzRuntime.ASSET_JIUSHI},
                sp.getString("assetScheme", LzRuntime.ASSET_STD)));
        final Spinner sAsset = addSpinner(ll, "  素材方案",
                LzRuntime.assetSchemeLabels(), LzRuntime.assetSchemeLabels()[asIdx]);
        // 带对照 + 可自己填（约定：预设要补全（含 tjgj、jqbs））
        final String[] corpVal = { sp.getString("corp", "pdgj") };
        final Spinner sCorp = addCodeSpinner(ll, "  公司（绿/黄/粉/蓝/红 是画面对照）", CORPS, CORP_MAP, corpVal[0],
                new CodePick() { public void pick(String c) { corpVal[0] = c; } });
        // 久事素材方案下，公司下拉框**默认选 jsgj**（不锁，你随时能改）
        {
            final Spinner sCorpFinal = sCorp;
            if (LzRuntime.isJiushiAssets(sp.getString("assetScheme", LzRuntime.ASSET_STD))
                    && !sp.contains("corp")) {
                for (int i = 0; i < CORPS.length; i++)
                    if (CORPS[i].equals(LzRuntime.JIUSHI_CORP)) sCorpFinal.setSelection(i);
            }
        }
        // 迎宾图（要求"可以切换"）：原版图标 / 白金刚实车
        final Spinner sWelcome = addSpinner(ll, "  迎宾图", LzRuntime.welcomeLabels(),
                LzRuntime.welcomeLabels()[Math.max(0, idxOf(new String[]{"icon", "photo"},
                        sp.getString("welcomeImg", LzRuntime.DEFAULT_WELCOME)))]);
        final Spinner sFont = addSpinner(ll, "  字体", FONT_LABELS,
                FONT_LABELS[Math.max(0, idxOf(FONT_VALUES, sp.getString("font", "wqy")))]);

        // 14 项设置 + 几个开关，在小屏上会超出弹窗高度 → 套一层滚动
        ScrollView sv = new ScrollView(this);
        sv.addView(ll);

        new AlertDialog.Builder(this)
                .setTitle(firstRun ? "首次设置" : "设置")
                .setView(sv)
                .setCancelable(!firstRun)
                .setPositiveButton("保存并启动", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        // 看门狗在进设置前就已经按住了（showMenu 里），
                        //   这里只负责把新选的固件存下去；boot() 起来后会自己把闸放开。
                        String newFw = fwIds.length == 0 ? "" : fwIds[selIdx(sFw)];
                        Log.i(TAG, "保存并启动：固件 " + sp.getString("firmware", "-") + " → " + newFw);
                        // 保存必须**能存住**（约定：设置要能保存）。
                        //   用 commit() 而不是 apply()：apply() 是异步落盘，
                        //   紧接着 boot() 会立刻读设置 —— 异步那份可能还没写完，
                        //   表现成"改了设置但这次启动没用上"，最容易误判成"没保存"。
                        // ⚠ 撤掉的那些项这里**显式写回默认值**：老版本存过的值要覆盖掉，
                        //   否则升级后固件还在按上次的旧值排版（表现成"撤了但没生效"）。
                        boolean saved = sp.edit()
                                .putBoolean("dualScreen", cbDual.isChecked())
                                .putBoolean("clearOnBoot", cbClear.isChecked())
                                // 取回调收集的**代码**，不是下拉框的显示文本
                                //   （显示文本是 "bsgj · 绿色 · 普通公交"，直接存会把 config.txt 写坏）
                                .putString("s1pose", pose1Val[0])
                                .putString("s2pose", pose2Val[0])
                                .putString("corp",   corpVal[0])
                                .putString("font",   FONT_VALUES[selIdx(sFont)])
                                .putString("firmware", newFw) /* 按下标取，不用初始回调里的值 */
                                .putString("welcomeImg", selIdx(sWelcome) == 1 ? "photo" : "icon")
                                .putString("assetScheme", selIdx(sAsset) == 1
                                        ? LzRuntime.ASSET_JIUSHI : LzRuntime.ASSET_STD)
                                // 撤掉的项 → 固定默认值
                                //   ⚠ 屏类型**固定 lz / 540**（（已知），不再跟固件走；
                                //     这里只是老版本存的值的清理，别再当成"真相"来读。
                                .putString("s1type", "lz").putString("s2type", "lz")
                                .putString("s1img", "1").putString("s2img", "1")
                                .putString("s1video", "1").putString("s2video", "0")
                                .putString("rotate", "180")
                                .putBoolean("configured", true)
                                .commit();
                        android.util.Log.i(TAG, "设置已保存(commit=" + saved + ")、固件=" + newFw);
                        android.widget.Toast.makeText(MainActivity.this,
                                saved ? "设置已保存" : "设置保存失败！",
                                android.widget.Toast.LENGTH_SHORT).show();
                        screenView.stopRender();
                        if (screenView2 != null) screenView2.stopRender();
                        rt.stopFirmware();
                        boot();
                    }
                })
                .show();
    }

    /** 分组标题（把"这块设置是给哪块屏的"写明白）。 */
    private TextView sectionTitle(String text) {
        TextView t = new TextView(this);
        t.setText("── " + text + " ──");
        t.setTextSize(15f);
        t.setPadding(0, 24, 0, 4);
        t.setTextColor(0xFF805AD5);
        return t;
    }

    /** 在数组里找值的下标（找不到返回 0）。 */
    private static int idxOf(String[] arr, String v) {
        for (int i = 0; i < arr.length; i++) if (arr[i].equals(v)) return i;
        return 0;
    }

    /** Spinner 当前选中项的下标（YESNO_LABEL 显示的是"显示/不显示"，存的是 1/0）。 */
    private static int selIdx(Spinner s) {
        return Math.max(0, s.getSelectedItemPosition());
    }

    private Spinner addSpinner(LinearLayout ll, String label, String[] items, String cur) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setPadding(0, 12, 0, 4);
        ll.addView(t);
        Spinner s = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, items);
        s.setAdapter(ad);
        for (int i = 0; i < items.length; i++) if (items[i].equals(cur)) s.setSelection(i);
        ll.addView(s);
        return s;
    }

    /**
     * 带对照表 + 可自己填的代码选择器（用户要求）。
     *
     * <p>和 {@link #addSpinner} 的区别：
     * <ul>
     *   <li>下拉项显示成 {@code bsgj · 绿色 · 普通公交}（能直接看懂是什么）</li>
     *   <li>当前值不在预设里时，会把它作为一项显示出来（标「当前自定义值」）</li>
     *   <li>最后一项是「自定义…」，选了就弹输入框；**填什么都不拦** ——
     *       预设外的代码照样能存，只是没有对照而已</li>
     * </ul>
     *
     * @param out 选中值回调（初始化时也会回调一次，保证调用方拿到当前值）
     */
    private Spinner addCodeSpinner(LinearLayout ll, String label, String[] codes, String[][] map,
                                   String cur, final CodePick out) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setPadding(0, 12, 0, 4);
        ll.addView(t);

        final java.util.ArrayList<String> labels = new java.util.ArrayList<String>();
        final java.util.ArrayList<String> values = new java.util.ArrayList<String>();
        for (int i = 0; i < codes.length; i++) {
            labels.add(labelOf(codes[i], map));
            values.add(codes[i]);
        }
        boolean curInPreset = false;
        for (int i = 0; i < codes.length; i++) if (codes[i].equals(cur)) curInPreset = true;
        if (!curInPreset && cur != null && cur.length() > 0) {
            labels.add(cur + "  （当前自定义值）");
            values.add(cur);
        }
        labels.add("自定义…（自己填）");
        values.add(null);

        final Spinner s = new Spinner(this);
        final ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, labels);
        s.setAdapter(ad);

        int initIdx = 0;
        for (int i = 0; i < values.size(); i++) {
            if (cur != null && cur.equals(values.get(i))) { initIdx = i; break; }
        }
        s.setSelection(initIdx);
        s.setTag(Integer.valueOf(initIdx));      // 防止初始化回调重复触发

        s.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> a, View v, int pos, long id) {
                Object last = s.getTag();
                if (last instanceof Integer && ((Integer) last).intValue() == pos) return;
                s.setTag(Integer.valueOf(pos));
                if (pos < 0 || pos >= values.size()) return;
                String code = values.get(pos);
                if (code == null) {
                    askCustomCode(s, labels, values, ad, out);
                } else if (out != null) {
                    out.pick(code);
                }
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> a) { }
        });

        ll.addView(s);
        if (out != null && initIdx < values.size() && values.get(initIdx) != null) {
            out.pick(values.get(initIdx));
        }
        return s;
    }

    /** 弹输入框让用户自己填代码；填完插到列表里并选中。 */
    private void askCustomCode(final Spinner s, final java.util.ArrayList<String> labels,
                               final java.util.ArrayList<String> values,
                               final ArrayAdapter<String> ad, final CodePick out) {
        final android.widget.EditText et = new android.widget.EditText(this);
        et.setHint("例如 tjgj / jqbs（填什么都行）");
        new AlertDialog.Builder(this)
                .setTitle("自己填代码")
                .setMessage("不确定填什么就留空取消。预设外的代码也能用，只是不会显示颜色/名称。")
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        String v = et.getText() == null ? "" : et.getText().toString().trim();
                        if (v.length() == 0) {
                            // 空输入 → 退回原来那一项（不要停在"自定义…"上）
                            int back = Math.max(0, values.size() - 2);
                            s.setSelection(back);
                            s.setTag(Integer.valueOf(back));
                            return;
                        }
                        int customIdx = labels.size() - 1;     // "自定义…" 那一项
                        labels.add(customIdx, v + "  （自己填）");
                        values.add(customIdx, v);
                        ad.notifyDataSetChanged();
                        s.setSelection(customIdx);
                        s.setTag(Integer.valueOf(customIdx));
                        if (out != null) out.pick(v);
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        int back = Math.max(0, values.size() - 2);
                        s.setSelection(back);
                        s.setTag(Integer.valueOf(back));
                    }
                })
                .show();
    }

    // ==================================================================
    // 渲染：读帧缓冲 → Bitmap → Canvas（带旋转）
    // ==================================================================
    /**
     * 直接 mmap 固件写的那块内存，画出来。
     *
     * ⚠ **千万不要在这里再换 R/B**（我犯过这个错，被用户一眼看出来）：
     *   帧缓冲里的字节顺序是 B,G,R,A，按**小端**读成一个 int 就是
     *       A<<24 | R<<16 | G<<8 | B
     *   —— 这**正好就是** Android `setPixels` 要的 ARGB 格式，一个字节都不用动。
     *   我一开始"想当然"又换了一次 R/B，结果变成 ABGR，**红蓝整个对调**：
     *   蓝天变夕阳、蓝背心变红背心。
     *   （判据：同一个帧缓冲用别的工具转出来的图颜色是对的 → 说明错在转换这一步，不在固件。）
     */
    static class ScreenView extends View {

        private ByteBuffer fb;
        private Bitmap bmp;
        private int w = 1920, h = 540;
        private int[] px;
        /**
         * 旋转**按"画面该是横的还是竖的"来定**，不能默认 180 然后写死。
         *
         * 为什么：这套固件的画布宽度是固定的 1920，高度跟着固件变（540 / 480 / 720）。
         *   App 里旋转 180 是为了把**倒装的真机屏**摆正 —— 那只是把画面转过来，
         *   画面本身仍然是"横条"。
         *   但如果手机是**竖着拿**、屏在手机上是上下排两块的，能放进竖屏的只有 1920×540……
         *   这里保持原来的 180，不会自作主张改朝向；只是把"按画面尺寸排版"的逻辑
         *   从写死 1920×540 改成按实际数据走（见 onDraw），否则换高度后必花屏。
         */
        private int rotDeg = 180;

        private Thread renderThread;
        private volatile boolean running;

        // 删除：伪浦东模式的逐像素换色（recolor / SRC_COLORS / RECOLOR_RADIUS /
        //   setRecolor / recolorPixels 全部去掉）。
        //   伪浦东模式没有实际用途。
        //   这层滤镜每帧要扫 1920×540 = 103 万像素做 RGB 距离比较，
        //   是渲染线程 CPU 的主要来源之一；功能没用就没必要留着。
        //
        //   ⚠ 如果以后真需要类似效果，**不要在 CPU 侧逐像素做**：
        //     用 ColorMatrixColorFilter 交给 GPU（一行 paint.setColorFilter()），
        //     或者换底图（picture_jiushi 那套就是这么干的）。

        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Matrix matrix = new Matrix();
        /** 帧率上限。固件本身刷新不快，12 帧够用且省电。 */
        private static final int FPS = 12;

        ScreenView(Context c) { super(c); }

        void setRotationDeg(int d) { rotDeg = d; invalidate(); }

        void attach(ByteBuffer buf, int ww, int hh) {
            this.fb = buf;
            this.w = ww;
            this.h = hh;
            this.px = new int[ww * hh];
            Bitmap old = this.bmp;
            // 换成 RGB_565（省 CPU）。
            //
            // 【为什么要换】实测渲染线程 45% CPU，抓栈看到热点在：
            //     SkPreMultiplyColor → FromColor_D32 → GraphicsJNI::SetPixels → Bitmap_setPixels
            //   ARGB_8888 的 setPixels 会对**每个像素**做一次"预乘 alpha"的乘法（103 万次），
            //   而报站屏的画面**根本用不到透明度**（固件画的是不透明底图）。
            //
            // 【换成 565 得到什么】
            //   · 没有 alpha 通道 → 跳过预乘，setPixels 快很多
            //   · 每个像素 2 字节而不是 4 字节 → 内存带宽减半
            //   · 位图本身也省一半内存（1920×540 从 4 MB → 2 MB，双屏省 4 MB）
            //
            // 【代价】色彩精度：565 = 红5绿6蓝5，共 65536 色。
            //   报站屏是纯色块 + 文字，肉眼基本看不出；真要还原可以用 dithering，
            //   但那个又吃 CPU，得不偿失。
            //
            // 【能不能用 copyPixelsFromBuffer 更快】不能直接换：
            //   固件帧是内存字节 B,G,R,A，ARGB_8888 位图实际存 R,G,B,A，
            //   直接拷会红蓝对调；要先做通道交换 —— 那又是 103 万像素的运算，
            //   和 setPixels 差不多，白折腾。
            this.bmp = Bitmap.createBitmap(ww, hh, Bitmap.Config.RGB_565);
            // 换 720 高固件时，旧位图是 1920×540（4MB）、新的是 1920×720（5.5MB），
            //   不回收的话切几次就堆几十 MB 在堆里（LCD 这类机器很容易 OOM）。
            if (old != null && !old.isRecycled() && old != this.bmp) old.recycle();
            Log.i("LzScreen", "attach 帧缓冲 " + ww + "x" + hh + "（RGB_565）");
        }

        void startRender() {
            if (renderThread != null) return;
            running = true;
            renderThread = new Thread(new Runnable() {
                public void run() { renderLoop(); }
            }, "lz-render");
            renderThread.start();
            Log.i("LzScreen", "渲染线程已启动");
        }

        private void renderLoop() {
            while (running) {
                long t0 = System.currentTimeMillis();
                try {
                    fb.position(0);
                    // 直接取：小端读出来的 int 已经是 ARGB，不需要任何通道交换（见类注释）
                    fb.asIntBuffer().get(px);
                    bmp.setPixels(px, 0, w, 0, 0, w, h);
                    postInvalidate();
                } catch (Throwable t) {
                    Log.w("LzScreen", "取帧出错: " + t);
                }
                long dt = System.currentTimeMillis() - t0;
                long wait = Math.max(0, 1000 / FPS - dt);
                try { Thread.sleep(wait); } catch (InterruptedException e) { break; }
            }
        }

        /**
         * 删除 recolorPixels()。
         *
         * 原方法每帧遍历 1920×540 = 103 万像素，对每个像素算它到源绿的 RGB 曼哈顿距离，
         * 落在半径内就混色。实测这是渲染线程 CPU 的主要开销之一。
         * 约定：不提供伪浦东模式—— 功能没用，代码一并清掉。
         *
         * 将来若真要按颜色替换，用 GPU 做：
         *   paint.setColorFilter(new ColorMatrixColorFilter(cm));
         * 一行就能交给硬件，别在 CPU 里逐像素循环。
         */

        void stopRender() {
            running = false;
            if (renderThread != null) { renderThread.interrupt(); renderThread = null; }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawColor(Color.BLACK);
            if (bmp == null) return;
            float vw = getWidth(), vh = getHeight();
            // 这里原来按字段 w/h（默认 540）算 —— 换成 480/720 高的固件后，
            //   attach 之前/之后都会按错的比例缩放（画面被压扁或裁掉一截）。
            //   现在**按这张位图自己的尺寸**算，和字段默认值无关。
            final int bw = bmp.getWidth(), bh = bmp.getHeight();
            boolean swap = (rotDeg == 90 || rotDeg == 270);
            float effW = swap ? bh : bw;
            float effH = swap ? bw : bh;
            if (bmp.isRecycled()) return;   // 重挂时可能正在被替换
            float scale = Math.min(vw / effW, vh / effH);

            matrix.reset();
            matrix.postTranslate(-bw / 2f, -bh / 2f);   // 图心挪到原点
            matrix.postRotate(rotDeg);                // 转
            matrix.postScale(scale, scale);           // 缩放到合适大小
            matrix.postTranslate(vw / 2f, vh / 2f);   // 挪回视图中心
            canvas.drawBitmap(bmp, matrix, paint);
        }
    }

    // ==================================================================
    //  沉浸式全屏（加，见 onCreate 里的说明）
    // ==================================================================
    /**
     * 隐藏状态栏 + 导航栏，让画面铺满整个屏幕（含刘海区）。
     *
     * <p>这套 App 原本只跑 V8H 报站机（电视盒子，本来就没有导航栏），所以一直没做全屏。
     * 换到手机上底部那条手势横条就会露出来，既难看又占高度。
     *
     * <p>两个 API 分支：
     * <ul>
     *   <li>Android 11（30）及以上：{@code WindowInsetsController.hide(systemBars)}
     *       + {@code BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE}（上滑临时出现、自动收回去）</li>
     *   <li>更早版本：老的 {@code SYSTEM_UI_FLAG_*} 组合，同样带 IMMERSIVE_STICKY</li>
     * </ul>
     */
    private void enterImmersive() {
        try {
            Window w = getWindow();
            // ① 允许铺进刘海/挖孔区
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
            // ② 让内容自己铺满，不被系统 inset 挤小
            //
            // API 30+ 那段必须抽到内部类里，不能直接写在这儿。
            //   `WindowInsetsController` / `WindowInsets` 都是**类**（不是常量），
            //   Dalvik 加载 MainActivity 时要解析这些类型；Android 4 上根本没有，
            //   会 NoClassDefFoundError —— 而且是在**类加载期**炸，
            //   连外面的 if (SDK_INT >= 30) 都轮不到执行。
            //   抽进静态内部类 Api30Ui 后，老系统只加载 MainActivity，不会碰 Api30Ui。
            if (Build.VERSION.SDK_INT >= 30) {
                Api30Ui.hideBars(w);
            } else {
                w.getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
        } catch (Throwable t) {
            // 全屏失败不能影响报站本身 —— 顶多是难看，不能崩
            Log.w(TAG, "进入沉浸式失败: " + t);
        }
    }

    /**
     *用户从边缘上滑会把系统栏唤出来，失焦/复焦时重新收回去。
     * 不加这个的话，用户误触一次，导航条就永久回来了。
     */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersive();
    }

    /**
     * USB 权限兜底。
     *
     * <p>为什么需要：USB 授权对话框关掉后，正常路径是走
     * {@link UsbSerial#ACTION_USB_PERM} 那个广播回调。但 MIUI/HyperOS 这类 ROM
     * 会拦掉这种自定义广播（或者因为 targetSdk 的 RECEIVER_NOT_EXPORTED 收不到），
     * 结果就是**用户明明点了"允许"，App 里还一直显示未连接** ——
     *用户说的"串口似乎进不去"。
     *
     * <p>对话框一关 Activity 必然 onResume，这时主动查一次权限，有就直接连。
     * 不依赖广播，也就不受 ROM 限制。
     */
    @Override
    protected void onResume() {
        super.onResume();
        if (usb != null) {
            try {
                usb.checkPermissionAndOpen();
            } catch (Throwable t) {
                Log.w(TAG, "USB 权限兜底出错: " + t);
            }
        }
    }

    // ==================================================================
    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (screenView != null) screenView.stopRender();
        if (rt != null) rt.stopFirmware();   // 别留僵尸进程
        // 释放 USB 串口（关连接 + 注销广播，否则 receiver 泄漏）
        if (usb != null) {
            try { usb.release(); } catch (Throwable t) { Log.w(TAG, "释放 USB 串口出错: " + t); }
        }
        usbLogView = usbStateView = null;
        usbBtnView = null;
    }

    @Override
    public void onBackPressed() {
        showMenu();   // 返回键先出菜单，避免误触把屏关了
    }

    /**
     * API 30+ 的全屏实现（躲开 Android 4 的类加载）。
     *
     * <p>为什么要单独一个类：{@code WindowInsetsController} / {@code WindowInsets}
     * 是 **API 30 才有的类**。如果直接写在 {@link #enterImmersive()} 里，
     * Dalvik 在加载 MainActivity 时就要解析这两个类型 —— Android 4 上直接
     * {@code NoClassDefFoundError}，而且是在**类加载期**，方法体里的
     * {@code if (SDK_INT >= 30)} 根本轮不到执行。
     *
     * <p>抽成静态内部类后，只有真正走到 {@code Api30Ui.hideBars(...)} 那一行，
     * 这个类才会被加载；老系统的分支永远是 else，永远不会碰它。
     */
    private static class Api30Ui {
        static void hideBars(Window w) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }
}
