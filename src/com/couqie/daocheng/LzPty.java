package com.couqie.daocheng;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.ParcelFileDescriptor;

import java.io.FileDescriptor;
import java.io.InputStream;

/**
 * 从垫片那里接收 PTY 的 master 端文件描述符 —— <b>与原方案（socat PTY ↔ PTY）语义等价</b>。
 *
 * <h3>为什么要这个东西（约定的）</h3>
 * 原来串口是「把 /dev/ttymxc1 重定向到一个<b>普通文件</b>，桥往文件末尾追加」。已知
 * 他原来的方案是 socat 建的一对<b>真 PTY</b>：
 * <pre>
 *   socat PTY,link=/tmp/fake1,raw,echo=0  PTY,link=/tmp/fakeA,raw,echo=0
 *              ↑ 桥写这端                        ↑ 固件读这端
 * </pre>
 * 普通文件和真 tty 的差别是本质性的，实测后果：固件<b>写回</b>串口的内容取不走、
 * 全堆在同一个文件里（实测 fakeA 涨到 199KB，混着固件写出的 UTF-16 和 U+FFFD），
 * 固件下一次读会<b>读到自己刚写的东西</b> → 状态机混乱（屏上线路号 130/405 乱跳）。
 *
 * <h3>分工</h3>
 * PTY 由<b>垫片</b>建（C 侧有 openpty），因为实测 android.jar 的 {@code android.system.Os}
 * <b>没有 ioctl</b>（TIOCSPTLCK / TIOCGPTN 都要 ioctl），Java 层开不了 PTY。
 * 垫片建好后把 master fd 通过 Unix 域 socket + {@code SCM_RIGHTS} 递给本类。
 *
 * <h3>为什么用 LocalSocket 而不是手写 recvmsg</h3>
 * <ul>
 *   <li>fd 传递（SCM_RIGHTS）<b>只支持 AF_UNIX socket</b> —— 实测 TCP 上发送方 sendmsg
 *       会"成功"、接收方却是 {@code controllen=0}（原生 x86 对照也一样，所以是内核语义、
 *       不是 qemu 问题）。而 Java 里连 AF_UNIX 的正路就是 {@link LocalSocket}。</li>
 *   <li>{@code LocalSocket} <b>内建</b> fd 传递支持：{@code getAncillaryFileDescriptors()}
 *       专门用来收 SCM_RIGHTS 传过来的 fd，比自己拼 struct msghdr 稳得多。</li>
 * </ul>
 * （我第一版误以为要用 {@code UnixDomainSocketAddress} 去连 AF_UNIX，发现 API 30 的
 *  android.jar 里编译不过，就错误地改成了 TCP —— 绕了一大圈。答案本来就是 LocalSocket。）
 */
public class LzPty {

    private static final String TAG = "LzPty";

    /**
     * 能装多少个 PTY master fd —— 按"最宽的固件 × 双屏"留容量。
     *
     * <h3>为什么从 4 提到 8（）</h3>
     * {@code LzRuntime.portsForFirmware("388")} 返回 `{1,2,3,4}`（4 个口），
     * 双屏最坏情况要 4 × 2 = 8 个 fd。按 4 算的话，只要某块屏真的一次收满 4 个，
     * 另一块屏就会一个都放不进（日志表现："屏N 收到 0 个 PTY master fd"）。
     *
     * <h3>⚠ 但"8"这个数目前没有实测依据，别当成定论</h3>
     * 实测 388 的垫片**只报 2 个 fd**（双屏共 4 个），原来的上限 4 本来也放得下。
     * 而且当初看到的"屏1 收到 0 个 fd"，是在**349 + 77628 版垫片**那个组合下出现的，
     * 换回正确垫片后没再复现 —— 所以那个现象不能归因到 MAX 太小。
     *
     * 结论：**8 只是留余量，无害**（多几个空数组槽而已），
     * 但不能反过来说"因为 388 需要 8 个所以曾经坏过"。要回退成 4 也可以，
     * 等真的出现需要 >4 个 fd 的固件再说。
     * 详见 docs/mmap-anonymous-root-cause.md 第五节 B。
     */
    public static final int MAX = 8;

    /**
     * **收到 fd 的顺序 = 设备号从小到大**（垫片从 起保证这一点）。
     *
     * <h3>为什么 App 需要知道这条规则</h3>
     * App 收到的是裸 fd，**看不出它是 ttymxcN 的哪一路**。而不同固件的"报站串口"不一样：
     * <pre>
     *   332/333/…/349/229/嘉定/浦东  → 报站走 ttymxc1  → 下标 0
     *   **388（20251119）          → 报站走 ttymxc2  → 下标 1**
     * </pre>
     * 如果桥一律写"下标 0"，那 388 就永远收不到帧（它等的是 ttymxc2）。
     * 这就是"388 刷不进去"的根因 —— 另一个 agent 在模拟器上用 strace 实测出来的：
     * <pre>
     *   openat("/dev/ttymxc3") = 11          ← 成功
     *   openat("/dev/ttymxc2") = -1 ENOENT   ← 没建/没建对时失败
     *   → fd_bzq = -1 → 永远收不到 → xieyiflag 一直 0x55 → 不绘制
     * </pre>
     *
     * <h3>规则怎么来的</h3>
     * 垫片 `lz_pty_serve_once()` 递 fd 前会按 `lz_dev_number()`（ttymxc 后面的数字）
     * **升序排序**，所以：最小编号（1）排第一、其次 2、3、4。
     * ⚠ 这条规则**两边必须一致** —— 改一边就要改另一边。
     */
    public static final int[] DEV_ORDER = {1, 2, 3, 4};

    /**
     * 某个固件的"报站串口"是 ttymxc 几号 —— 决定桥该往**第几个**收到的主端写。
     *
     * @return 在 {@link #DEV_ORDER} 里的下标（找不到返回 0，即退回 ttymxc1）
     */
    public static int reportIndexFor(int[] ports, int reportPort) {
        if (ports == null || ports.length == 0) return 0;
        for (int i = 0; i < ports.length; i++) {
            if (ports[i] == reportPort) return i;
        }
        // 该口不在列表里 → 退回第 0 个（老固件行为不变）
        return 0;
    }

    /** 收到的 master fd，可直接用 android.system.Os.write 写。 */
    private final FileDescriptor[] masters = new FileDescriptor[MAX];
    private int count = 0;

    /**
     * 这几个读方法也加 synchronized。
     *
     * <p>桥的写法是「先 count() 拿长度 → 循环 pty.write(i)」。
     * 如果 count 和数组不同步，循环中间 count 变小了就会写到 null；
     * 变大了就会漏写。统一在本对象的锁里读，桥看到的才是一个完整快照。
     */
    public synchronized int count() { return count; }

    public synchronized FileDescriptor master(int i) {
        return (i >= 0 && i < count) ? masters[i] : null;
    }

    /** 主串口的 master（桥往这里写帧）。 */
    public FileDescriptor primary() { return master(0); }

    // ========================================================================
    //  连垫片的 socket，把 fd 收过来
    // ========================================================================

    /**
     * 连到垫片的 AF_UNIX socket 并接收 PTY master fd。
     *
     * @param sockPath 垫片 bind 的 socket 路径（LZ_PTY_SOCK 指定的那个；
     *                 它在 App 私有目录里，垫片的 LZPREFIXMAP 已经把 /tmp 映射过去）
     * @return 收到的 fd 个数；&lt;0 表示失败
     */
    /** 已经收过哪几块屏的 socket（下标 = 屏号）。防止重试循环把同一批 fd 塞进来两遍。 */
    private final boolean[] gotSlot = new boolean[2];

    /** 每块屏收到的 fd 在 `masters[]` 里的起点与个数 —— 按屏作废时要用（见 [resetSlot]）。 */
    private final int[] slotStart = { -1, -1 };
    private final int[] slotCount = { 0, 0 };

    /**
     * 某块屏的 fd 在 `masters[]` 里的**起点** —— 桥要"按屏分别写"就必须知道这个。
     *
     * <p>两块屏的 fd 是**存在同一个数组**里的：
     * <pre>
     *   masters[0 .. N-1]  = 前屏(QP)
     *   masters[N .. M-1]  = 侧屏(CP)
     * </pre>
     * 桥是两块屏共用的，只写 `masters[0]` 就只有前屏能收到 —— 那正是
     * 「**副屏发不进去**」的原因。所以桥要按屏取出起点，再按块内偏移选报站口。
     *
     * @return -1 表示这块屏还没收到 fd
     */
    public synchronized int slotStartOf(int slot) {
        if (slot < 0 || slot >= slotStart.length) return -1;
        return slotStart[slot];
    }

    /** 某块屏收到了几路 fd（0 = 还没收到）。见 {@link #slotStartOf(int)}。 */
    public synchronized int slotCountOf(int slot) {
        if (slot < 0 || slot >= slotCount.length) return 0;
        return slotCount[slot];
    }

    /**
     * **作废某一块屏已收到的 fd** —— 这块屏的固件重启后**必须调**，否则桥会一直
     * 往**已经死掉的旧 PTY** 写，表现成"桥失效，得重启整个 App 才好"。
     *
     * <h3>已知问题（由上一版的实现引入）</h3>
     * 现象：设置切换后重启固件，桥失效，必须重启整个 App 才恢复。
     *
     * 根因是我给 [receiveFrom] 加的**按屏去重**（`gotSlot`）：它本意是防止重试循环
     * 把同一批 fd 塞进来两遍，但**固件重启时会换一批新的 PTY**，而 `gotSlot` 还是 true：
     * <pre>
     *   ① App 启动 → 收到固件 A 的 fd → gotSlot[0]=true
     *   ② 改设置 → stopFirmware() → 固件 A 死
     *   ③ boot() → 固件 B 起来，建了【新的】PTY、bind 了【新的】socket
     *   ④ connectPty() → receiveFrom 看到 gotSlot[0]=true → 【直接返回，压根不连】
     *   ⑤ 桥继续往 masters[0..]（固件 A 的 PTY）写 → 屏收不到 ✗
     *   ⑥ 重启 App → 一切重来 → 好了
     * </pre>
     *
     * <h3>⚠ 为什么必须**按屏**清，不能"全清 + 重新收"</h3>
     * 垫片的递送 socket 是**一次性**的：accept 一次、把 fd 用 SCM_RIGHTS 递出去就完了
     * （见垫片里 `lz_pty_serve_once` 的注释：「非阻塞 accept，返回 1 = 已递出」）。
     * 所以**已经收过 fd 的那块屏，再连一次未必还能拿到** ——
     * 一旦把没死那块屏的 fd 也丢掉，它就会变成收不到帧，等于把好的也弄坏。
     * 看门狗又是**按屏**重启的（`startFirmware(disp)`），所以这里必须能精确作废单块屏。
     *
     * @param slot 0 = 前屏，1 = 侧屏
     */
    public synchronized void resetSlot(int slot) {
        if (slot < 0 || slot >= gotSlot.length) return;
        int st = slotStart[slot];
        int n = slotCount[slot];

        // ① 关掉这块屏的那几个 fd。它们连着的固件进程已经死了，留着就是描述符泄漏；
        //    而且不关的话，桥万一还在写，写进去也没人读（PTY 从端已随进程消失）。
        if (st >= 0) {
            for (int i = 0; i < n && st + i < count; i++) {
                FileDescriptor fd = masters[st + i];
                if (fd != null) {
                    try { closeFd(fd); } catch (Throwable ignore) {}
                }
                masters[st + i] = null;
            }
            // ② 紧凑化：把后面的（另一块屏的）fd 往前挪，保持 0..count-1 连续 ——
            //    桥是按 0..count-1 顺序遍历写的（LzSerialBridge.writeToFirmware）。
            int w = st;
            for (int i = st + n; i < count; i++) masters[w++] = masters[i];
            for (int i = w; i < count; i++) masters[i] = null;
            count = w;
            // ③ 被挪动的那块屏，它的起点要跟着前移
            for (int s2 = 0; s2 < slotStart.length; s2++) {
                if (s2 != slot && slotStart[s2] > st) slotStart[s2] -= n;
            }
        }

        gotSlot[slot] = false;
        slotStart[slot] = -1;
        slotCount[slot] = 0;
        android.util.Log.i(TAG, "屏" + slot + " 的 fd 已作废（固件重启），累计剩 " + count + " 路");
    }

    /**
     * 连到某一块屏的垫片 socket，把它的 PTY master fd **追加**进来。
     *
     * @param sockPath 该屏的 socket 路径（见 {@link #defaultSockPath(java.io.File, int)}）
     * @param slot     屏号：0 = 前屏，1 = 侧屏
     * @return 目前累计收到的 fd 总数
     */
    /**
     * 加 synchronized（修"写固件串口失败"）。
     *
     * <h3>为什么必须加</h3>
     * 这个方法会改三个共享状态：{@code count}、{@code masters[]}、{@code slotStart[]}/{@code slotCount[]}。
     * 而桥线程（LzSerialBridge.writeToFirmware → pty.write）同时也在读它们。
     *
     * <p>实测故障形态（16:45:36）：
     * <pre>
     *   屏1 的 fd 已作废（固件重启），累计剩 0 路    ← resetSlot 把 count 清零
     *   屏0 收到 4 个 PTY master fd（累计 4）        ← 同时另一线程在收
     *   connectPty(dual=true) -> 累计 4 个 fd
     *   ...
     *   桥：写固件串口失败                            ← 桥读到的是中间态
     * </pre>
     * 而此刻 /proc/&lt;apppid&gt;/fd 里有 8 个 /dev/ptmx 全是可写的（本鲸逐个 write 验证过）。
     * ⇒ 不是 fd 坏了，是**桥在数组正被改动的瞬间去写**，取到了错的下标或 null。
     *
     * <p>原来只有 {@link #resetSlot} 是 synchronized，光和它互斥不够 ——
     * 收 fd 的过程中（重试循环里反复调用本方法）桥照样能读到一个"半更新"的数组。
     * 三个方法用同一把锁（本对象），状态才是一致的。
     */
    public synchronized int receiveFrom(String sockPath, int slot) {
        // 改：不再用"一辈子只收一次"的 gotSlot。
        //   那是当初为了防重试循环把同一批 fd 塞好几遍，但它带来的副作用更大：
        //   固件重启会换一批**新的** PTY，而 gotSlot 还是 true → 永远不去收新 fd（桥写死路）。
        //   现在按"这一屏当前有没有活着的 fd"判断：
        //     · 有 → 说明还连着，不重复收（这正是防重复）；
        //     · 没有（从没收到过 / 刚被 reset / 刚被判失效）→ 收。
        //   判据从"曾经收过"变成"此刻有没有"，重启/切换后自然就会重新收。
        if (slot < 0 || slot >= gotSlot.length) return count;
        if (gotSlot[slot] && slotCount[slot] > 0) return count;

        LocalSocket s = null;
        try {
            s = new LocalSocket(LocalSocket.SOCKET_STREAM);
            // FILESYSTEM 命名空间 = 按文件路径连（垫片就是用文件路径 bind 的）
            s.connect(new LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM));

            // 垫片先发一个字节告诉我们"有几个 fd"；读它同时把连接建立起来
            InputStream in = s.getInputStream();
            int want = in.read();
            android.util.Log.i(TAG, "屏" + slot + " 垫片说有 " + want + " 个 fd");

            // LocalSocket 内建的 fd 接收 —— 专门收 SCM_RIGHTS 传来的描述符
            FileDescriptor[] fds = s.getAncillaryFileDescriptors();
            if (fds == null || fds.length == 0) {
                android.util.Log.w(TAG, "屏" + slot + " getAncillaryFileDescriptors 返回空");
                return count;
            }
            // 追加，不清零 —— 前面那块屏收到的 fd 要留着
            int before = count;
            for (int i = 0; i < fds.length && count < MAX; i++) {
                if (fds[i] == null) continue;
                masters[count++] = fds[i];
            }
            gotSlot[slot] = true;
            // 记住这块屏的 fd 落在哪一段 —— 固件重启时要按这段作废（见 resetSlot）
            slotStart[slot] = before;
            slotCount[slot] = count - before;
            android.util.Log.i(TAG, "屏" + slot + " 收到 " + (count - before)
                    + " 个 PTY master fd（累计 " + count + "）");
            return count;

        } catch (Throwable t) {
            // 这块屏的固件可能还没起来（socket 还不存在）→ 调用方会重试
            android.util.Log.i(TAG, "屏" + slot + " 暂时收不到 fd: " + t);
            return count;
        } finally {
            // ⚠ 不能关 LocalSocket —— 关掉可能连带把收到的 fd 一起关掉。
            //   这里只是不去 close，让它随进程存活（连接本身也不再需要）。
        }
    }

    /** 这一屏当前有没有活着的 fd（给"重启后重收"判断用）。 */
    public synchronized boolean slotHasFds(int slot) {
        return slot >= 0 && slot < gotSlot.length && gotSlot[slot] && slotCount[slot] > 0;
    }

    /**
     * **判某一路 fd 失效**（）：桥往它写失败 / 读回出错时调用。
     *
     * 为什么需要：固件重启后，旧 master fd 的对端（pts）已经随进程消失。
     * 这种 fd 有的环境下 write 会**成功返回**（静默丢帧，最难查），有的会报错。
     * 无论哪种，只要桥报错一次，就必须把这一路丢掉 —— 否则桥会一直对着死路写，
     * 而界面/日志上看不出任何毛病（这次"传新线路没接受"就是这个形状）。
     *
     * 丢掉之后，下一次 {@link LzRuntime#connectPty(boolean)} 会重新去垫片收 fd
     * （因为 gotSlot/slotCount 已经清掉）。
     */
    public synchronized void invalidate(int idx) {
        if (idx < 0 || idx >= count) return;
        FileDescriptor fd = masters[idx];
        if (fd != null) { try { closeFd(fd); } catch (Throwable ignore) {} }
        dropLegacyStreams(idx);   // 流缓存必须同步丢（否则下次会复用已关 fd 的流）
        // 紧凑化：把后面的往前挪，并修正各屏的起点/个数
        for (int i = idx; i < count - 1; i++) masters[i] = masters[i + 1];
        masters[count - 1] = null;
        count--;
        for (int slot = 0; slot < slotStart.length; slot++) {
            int st = slotStart[slot], n = slotCount[slot];
            if (st < 0) continue;
            if (idx < st) { slotStart[slot] = st - 1; }
            else if (idx < st + n) {
                slotCount[slot] = n - 1;
                slotStart[slot] = (slotCount[slot] == 0) ? -1 : st;
                if (slotCount[slot] == 0) gotSlot[slot] = false;
            }
        }
        android.util.Log.w(TAG, "第 " + idx + " 路 PTY fd 已判失效并丢弃，剩 " + count + " 路");
    }

    /** 兼容旧签名（只收前屏）。 */
    public int receive(String sockPath) {
        return receiveFrom(sockPath, 0);
    }

    // ========================================================================
    //  写帧 / 读回读字节
    // ========================================================================

    /**
     * 往第 i 路 master 写一帧（和 socat 的"写的一端"等价）。返回写入字节数，失败 -1。
     *
     * <p>加 synchronized：见 {@link #receiveFrom} 的说明。
     * 不加的话，桥判断"这一路有 fd"之后、真正 write 之前，
     * 收 fd 的线程 / resetSlot 可能已经把数组改了 —— 写到的就是错的位置或已关闭的 fd。
     */
    public synchronized int write(int i, byte[] data) {
        FileDescriptor fd = master(i);
        if (fd == null) {
            android.util.Log.w(TAG, "写 PTY[" + i + "]: fd 为 null（i=" + i + ", count=" + count + "）");
            return -1;
        }
        if (data == null || data.length == 0) return -1;
        // 先看这个 FileDescriptor 是不是已经被 close 过。
        //   背景：invalidate() 里会 Os.close(fd)，但固件重启后 App 会收到**新**的一批 fd；
        //   如果数组里还残留着"已 close 的对象"，Os.write 会抛 EBADF 或返回 -1，
        //   而且因为 fd 号可能被系统复用，**表面上看起来像是"写成功了但数据没到"**。
        //   这里先判掉，并且**不把它当普通写失败去 invalidate**（否则会误杀好的 fd）。
        if (!isValid(fd)) {
            android.util.Log.w(TAG, "写 PTY[" + i + "]: 该 FileDescriptor 已失效（被 close 过？）");
            return -1;
        }
        try {
            int off = 0;
            int eintrRetry = 0;
            while (off < data.length) {
                int w;
                try {
                    w = writeFd(i, fd, data, off, data.length - off);
                } catch (java.io.InterruptedIOException ie) {
                    // 实测定位的根因：写 PTY 被信号打断（EINTR）抛 InterruptedIOException。
                    //
                    //   原来这里直接 return -1，于是 LzSerialBridge 把它当成"这一路 fd 死了"，
                    //   调 invalidate(idx) 把 fd 扔掉并前移下标，然后又 i-- 重试 —— 下一次还是被打断，
                    //   结果**一次请求把整批 fd 全清光**（日志：pty.count()=8 → 0），
                    //   之后桥一直报「写固件串口失败」，直到固件重启重新递 fd 才恢复。
                    //
                    //   正确做法：EINTR 是"这次调用没完成"，不是"这个 fd 坏了"，**重试即可**。
                    //   加个上限防止真的卡死：连续 200 次（约几十毫秒）还打断就认输。
                    if (++eintrRetry > 200) {
                        android.util.Log.w(TAG, "写 PTY[" + i + "]：EINTR 重试 " + eintrRetry + " 次仍失败，放弃本帧");
                        return off > 0 ? off : -1;
                    }
                    continue;   // 不推进 off，原地重试这一块
                }
                if (w <= 0) {
                    android.util.Log.w(TAG, "写 PTY[" + i + "] 返回 " + w
                            + "（已写 " + off + "/" + data.length + " 字节）");
                    return off > 0 ? off : -1;
                }
                off += w;
                eintrRetry = 0;     // 有了进展就重置计数
            }
            return off;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "写 PTY[" + i + "] 异常: " + t);
            return -1;
        }
    }

    /**
     * 判断一个 {@link FileDescriptor} 还有没有底层 fd。
     *
     * <p>用反射读 {@code java.io.FileDescriptor#descriptor}（private int）。
     * Android 9 上没有公开的 {@code valid()}，而这个字段在所有版本里都存在，
     * 反射失败就当作"有效"—— 宁可让它去 write 报错，也不能因为探测失败就误杀好 fd。
     */
    private static final java.lang.reflect.Field FD_FIELD = findFdField();

    private static java.lang.reflect.Field findFdField() {
        try {
            java.lang.reflect.Field f = FileDescriptor.class.getDeclaredField("descriptor");
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isValid(FileDescriptor fd) {
        if (FD_FIELD == null) return true;          // 探测不了 → 不阻断
        try {
            int d = FD_FIELD.getInt(fd);
            return d >= 0;                          // -1 = 已关闭
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 从第 i 路 master 读一段 —— 固件写到串口的数据会出现在这里
     * （对应网页 {@code onScreenRawData} 的"屏回读字节"）。
     *
     * <p>因为现在是真的 tty，读不到数据时<b>会阻塞</b>（tty 语义）；
     * 调用方要在独立线程里跑。
     */
    public int read(int i, byte[] out) {
        FileDescriptor fd = master(i);
        if (fd == null) return -1;
        try {
            return readFd(i, fd, out, 0, out.length);
        } catch (Throwable t) {
            return -1;
        }
    }

    // ==================================================================
    //  Android 4 兼容层（PTY 读写）
    // ==================================================================
    /**
     * 老系统（API &lt; 21，也就是 **Android 4.x**）没有 {@code android.system.Os}，
     * 所以这里做一层兼容：
     * <ul>
     *   <li><b>API ≥ 21</b>：走 {@code Os.read/write}——原路径，一个字节都不改；</li>
     *   <li><b>API &lt; 21</b>：用 {@link java.io.FileInputStream} /
     *       {@link java.io.FileOutputStream} 包同一个 {@link FileDescriptor}。
     *       这两个构造器从 API 1 就有，是 Android 4 上读写 PTY master 唯一可行的办法。</li>
     * </ul>
     *
     * <h3>⚠ 为什么用反射调 Os，而不是直接写 {@code android.system.Os.write}</h3>
     * 直接写的话，Dalvik 在**验证/加载方法**时就要解析 {@code android.system.Os} 这个类；
     * Android 4 上根本没有这个类，会直接 {@code NoClassDefFoundError}——
     * 而且是**加载期**就炸，连 {@code if (SDK_INT >= 21)} 都轮不到执行。
     * 反射把类型引用变成字符串，老系统上那个类永远不会被触碰。
     *
     * <h3>⚠ 为什么必须缓存流对象（不能每次 new）</h3>
     * {@code FileOutputStream} 被 GC 回收时会执行 close —— 而它 close 的是**同一个底层 fd**。
     * 每次写都 new 一个、用完又没人引用，GC 一跑就把 PTY master 关掉了，
     * 表现是"跑一会儿突然写不进去、固件再也收不到数据"，而且日志上看不出原因。
     * 所以按路号缓存，只在 {@link #invalidate(int)} 时清空。
     */
    private static final java.lang.reflect.Method M_WRITE, M_READ, M_CLOSE;
    /** 反射是否拿到了 Os —— 拿不到就是老系统（Android 4），走流回退。 */
    private static final boolean HAS_OS;

    static {
        java.lang.reflect.Method w = null, r = null, c = null;
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            try {
                Class<?> os = Class.forName("android.system.Os");
                w = os.getMethod("write", FileDescriptor.class, byte[].class, int.class, int.class);
                r = os.getMethod("read", FileDescriptor.class, byte[].class, int.class, int.class);
                c = os.getMethod("close", FileDescriptor.class);
            } catch (Throwable ignored) {
                // 拿不到就按老系统处理
            }
        }
        M_WRITE = w; M_READ = r; M_CLOSE = c;
        HAS_OS = (w != null && r != null);
        // 一行诊断：出问题时一眼能看出走的是哪条路（Android 4 = false）
        android.util.Log.i("LzPty", "PTY 兼容层：HAS_OS=" + HAS_OS
                + "（SDK " + android.os.Build.VERSION.SDK_INT + "）"
                + (HAS_OS ? " → 用 android.system.Os" : " → 用 FileInputStream/FileOutputStream"));
    }

    private final java.io.FileInputStream[] legacyIn = new java.io.FileInputStream[MAX];
    private final java.io.FileOutputStream[] legacyOut = new java.io.FileOutputStream[MAX];

    private int writeFd(int i, FileDescriptor fd, byte[] data, int off, int len) throws java.io.IOException {
        if (HAS_OS) {
            try {
                Object r = M_WRITE.invoke(null, fd, data, Integer.valueOf(off), Integer.valueOf(len));
                return ((Integer) r).intValue();
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw asIoException(e.getCause());
            } catch (Throwable t) {
                throw new java.io.IOException(String.valueOf(t));
            }
        }
        java.io.FileOutputStream os = (i >= 0 && i < MAX) ? legacyOut[i] : null;
        if (os == null) {
            os = new java.io.FileOutputStream(fd);
            if (i >= 0 && i < MAX) legacyOut[i] = os;
        }
        os.write(data, off, len);
        return len;
    }

    private int readFd(int i, FileDescriptor fd, byte[] buf, int off, int len) throws java.io.IOException {
        if (HAS_OS) {
            try {
                Object r = M_READ.invoke(null, fd, buf, Integer.valueOf(off), Integer.valueOf(len));
                return ((Integer) r).intValue();
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw asIoException(e.getCause());
            } catch (Throwable t) {
                throw new java.io.IOException(String.valueOf(t));
            }
        }
        java.io.FileInputStream in = (i >= 0 && i < MAX) ? legacyIn[i] : null;
        if (in == null) {
            in = new java.io.FileInputStream(fd);
            if (i >= 0 && i < MAX) legacyIn[i] = in;
        }
        return in.read(buf, off, len);   // -1 = EOF
    }

    /**
     * 把反射里掏出来的底层异常转成 IOException。
     *
     * <p>关键：{@code Os.write/read} 被信号打断时抛的是
     * {@code ErrnoException(EINTR)}（不是 IOException）。原代码靠
     * catch {@code InterruptedIOException} 做 EINTR 重试 —— 这里必须把 EINTR
     * **还原成 InterruptedIOException**，否则上层会把它当"这一路 fd 死了"而误杀。
     */
    private static java.io.IOException asIoException(Throwable cause) {
        if (cause instanceof java.io.IOException) return (java.io.IOException) cause;
        String msg = String.valueOf(cause);
        String cls = cause == null ? "" : cause.getClass().getName();
        if (msg.contains("EINTR") || msg.contains("Interrupted")
                || cls.contains("Interrupted")) {
            return new java.io.InterruptedIOException("PTY 读写被信号打断: " + msg);
        }
        return new java.io.IOException(msg);
    }

    /** 清掉某一路缓存的流对象（fd 要关了/换了，缓存必须同步丢）。 */
    private void dropLegacyStreams(int i) {
        if (i < 0 || i >= MAX) return;
        legacyIn[i] = null;
        legacyOut[i] = null;
    }

    /** 关一个 fd —— 老系统没有 Os.close，用 ParcelFileDescriptor 兜。 */
    private static void closeFd(FileDescriptor fd) {
        if (fd == null) return;
        if (M_CLOSE != null) {
            try {
                M_CLOSE.invoke(null, fd);
                return;
            } catch (Throwable ignored) {
                // 落到 ParcelFileDescriptor
            }
        }
        try {
            // API 1 起就有：包一层再 close
            int n = fdIntOf(fd);
            if (n >= 0) {
                android.os.ParcelFileDescriptor pfd =
                        android.os.ParcelFileDescriptor.adoptFd(n);
                if (pfd != null) pfd.close();
            }
        } catch (Throwable ignore) {
        }
    }

    /** 反射取 FileDescriptor 里的 int fd（和 {@link #isValid} 用的是同一套）。 */
    private static int fdIntOf(FileDescriptor fd) {
        try {
            java.lang.reflect.Field f = findFdField();
            if (f == null) return -1;
            return f.getInt(fd);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 第 `disp` 块屏的 PTY 递送 socket 路径。
     *
     * <h3>必须按屏分开（修「双屏时侧屏收不到任何帧」）</h3>
     * 原来两块屏用**同一个路径** {@code lzpty.sock}。而两个固件是**两个进程**、
     * 各自跑一份垫片，垫片建 socket 前会先探一下"这个路径上有没有活着的 socket"，
     * 有就复用（那是防"后来者把先来者的 socket 顶掉"的机制）。于是：
     * <pre>
     *   前屏垫片: bind lzpty.sock ✓ → 递出 2 个 fd（ttymxc1/ttymxc3）✓
     *   侧屏垫片: 探到 lzpty.sock 活着 → 复用它 → 自己的 2 个 fd（ttymxc2/ttymxc4）
     *             **永远递不出去** ✗
     * </pre>
     * 桥于是只拿到前屏那 2 路，往 pts/0、pts/1 写 —— **侧屏一个字节都收不到**
     * （症状就是"双屏时只有一块屏动"）。
     *
     * 按屏分开路径之后，两个垫片各 bind 自己的 socket，互不干扰；
     * App 连两次就能把 4 个 fd 收全。
     *
     * @param disp 0 = 前屏(QP)，1 = 侧屏(CP)
     */
    public static String defaultSockPath(java.io.File privateTmpDir, int disp) {
        String name = (disp == 0) ? "lzpty.sock" : "lzpty.cp.sock";
        return new java.io.File(privateTmpDir, name).getAbsolutePath();
    }

    /** 兼容旧调用（默认前屏）。 */
    public static String defaultSockPath(java.io.File privateTmpDir) {
        return defaultSockPath(privateTmpDir, 0);
    }
}
