package com.couqie.daocheng;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 官方更新包导入器。
 *
 * <h3>要解决的什么</h3>
 * 这个 App 不再内置固件。固件从用户导入的「官方更新包」里来。
 * 官方包是一个压缩包（rar/zip 解出来的目录结构），里面长这样：
 * <pre>
 *   liuzhou/system/pic-liuzhou388          ← 固件程序（ELF，ARM32，入口 0x8000）
 *   liuzhou/system/config.txt
 *   liuzhou/system/picture/*.png
 *   liuzhou/sd/picture/、liuzhou/sd/video/
 * </pre>
 *
 * <h3>Android 4 兼容的压缩包读取</h3>
 * Android 没有原生的 rar 解压。所以这里只认 **zip**（现代 rar 也能转 zip 后导入），
 * 并且用 Java 自带的 {@link ZipInputStream}，不引入任何第三方库。
 *用户如果拿到的是 .rar，可以用系统的解压工具先解出来再选文件夹——或者本 App 接受
 * 已经解开的目录（通过「导入文件夹」路径）。
 *
 * <h3>安全与边界</h3>
 * <ul>
 *   <li>只解压到 App 私有目录 {@code <root>/fw/<id>/}，绝不写到外部卡；</li>
 *   <li>防 zip slip：任何含 {@code ..} 或绝对路径的条目直接丢弃；</li>
 *   <li>只保留真正需要的文件（设备程序、system/picture、config、音频等），
 *       不认识的（如 .ko 驱动）也留着——官方包里本来就是给这固件配套的；</li>
 *   <li>ID 只用 ASCII，避免 armel 固件在 GBK 路径下读不着。</li>
 * </ul>
 */
public final class FwImporter {

    private static final String TAG = "FwImporter";

    private FwImporter() {}

    /** 固件程序文件名由固件代号推出：388 → pic-liuzhou388。 */
    public static String firmwareFileName(String id) {
        if (id == null) return "";
        String s = id.trim();
        if (s.startsWith("pic-")) return s;
        // 只接受数字（388）或字母（jiading / pudong）
        return "pic-liuzhou" + s;
    }

    /** 导入结果清单。 */
    public static final class Result {
        public String id;            // 固件代号，例如 388
        public File dir;             // 落盘目录 <root>/fw/<id>
        public File program;         // 固件程序文件
        public int files = 0;        // 写入的文件数
    }

    /**
     * 从 zip 文件导入。
     *
     * @param ctx      Android Context
     * @param rootFile App 私有运行根（LzRuntime.root()）
     * @param zipFile用户选的更新包（.zip）
     * @return 导入结果；找不到固件程序就抛异常
     */
    public static Result importZip(Context ctx, File rootFile, File zipFile) throws IOException {
        Result r = new Result();
        File tmpDir = new File(rootFile, "fw/.import-tmp");
        deleteTree(tmpDir);

        ZipInputStream zin = new ZipInputStream(new FileInputStream(zipFile));
        try {
            byte[] buf = new byte[65536];
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                if (name.startsWith("/") || name.contains("..")) continue;   // zip slip 防护
                // 只保留官方包里有意义的部分：
                //   system/pic-*、system/config.txt、system/picture/**、system/**（字体等）
                //   sd/picture/**、sd/video/**
                String norm = normalize(name);
                if (norm == null) continue;
                File dst = new File(tmpDir, norm);
                File par = dst.getParentFile();
                if (par != null) par.mkdirs();
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    int n;
                    while ((n = zin.read(buf)) > 0) out.write(buf, 0, n);
                } finally {
                    out.close();
                }
                r.files++;
                zin.closeEntry();
            }
        } finally {
            try { zin.close(); } catch (Throwable ignored) {}
        }

        // 找出固件程序：pic-liuzhou388 或 pic-liuzhou332 等
        File program = findFirmwareProgram(tmpDir);
        if (program == null) {
            deleteTree(tmpDir);
            throw new IOException("这个更新包里没有找到固件程序（pic-liuzhou* / pic-*）");
        }

        // 从程序名推断固件代号
        String base = program.getName().toLowerCase(Locale.ROOT);
        String id = base.startsWith("pic-liuzhou") ? base.substring("pic-liuzhou".length())
                : (base.length() > 4 ? base.substring(4) : base);
        // 去掉扩展名
        int dot = id.indexOf('.');
        if (dot >= 0) id = id.substring(0, dot);
        if (id.length() == 0) id = "imported";

        r.id = id;
        r.dir = new File(new File(rootFile, "fw"), id);
        deleteTree(r.dir);
        r.dir.mkdirs();

        // 把包里的内容搬进正式目录：只保留 system/ 和 sd/ 两棵子树，
        // 这样代码里统一按 <dir>/system/... 和 <dir>/sd/... 访问，不受包里前缀层数影响
        File sysSrc = findSubdir(tmpDir, "system");
        if (sysSrc != null) copyTree(sysSrc, new File(r.dir, "system"));
        File sdSrc = findSubdir(tmpDir, "sd");
        if (sdSrc != null) copyTree(sdSrc, new File(r.dir, "sd"));

        r.program = findFirmwareProgram(r.dir);
        if (r.program == null) {
            deleteTree(r.dir);
            throw new IOException("导入后找不到固件程序");
        }
        // 记下程序在目录树里的相对路径，启动时直接用（不靠名字推导，避免型号命名不一致）
        try {
            String rel = r.program.getAbsolutePath().substring(r.dir.getAbsolutePath().length() + 1)
                    .replace('\\', '/');
            File meta = new File(r.dir, "fw.meta");
            FileOutputStream fo = new FileOutputStream(meta);
            fo.write(rel.getBytes("UTF-8"));
            fo.close();
        } catch (Throwable t) {
            Log.w(TAG, "写 fw.meta 失败（退回按名字推导）: " + t);
        }
        deleteTree(tmpDir);
        Log.i(TAG, "已导入固件 " + id + "：" + r.files + " 个文件，程序="
                + r.program.getAbsolutePath());
        return r;
    }

    /** 读 fw.meta 里记的程序相对路径；没有就按规范名找。 */
    public static String programRel(File rootFile, String id) {
        File dir = new File(new File(rootFile, "fw"), id);
        File meta = new File(dir, "fw.meta");
        if (meta.isFile()) {
            try {
                FileInputStream fi = new FileInputStream(meta);
                byte[] b = new byte[(int) Math.min(512, meta.length())];
                int n = fi.read(b);
                fi.close();
                if (n > 0) return new String(b, 0, n, "UTF-8").trim();
            } catch (Throwable ignored) {}
        }
        return firmwareFileName(id);
    }

    /**
     * 把 zip 路径规整成「要保留的相对路径」；返回 null 表示丢弃。
     *
     * <p>官方包结构可能有一层或多层前缀（如 {@code liuzhou/system/...} 或
     * {@code a/liuzhou/system/...}），这里统一从 {@code system/} 或 {@code sd/}
     * 开始保留，其余（Windows 垃圾、图标缓存等）丢掉。
     */
    private static String normalize(String path) {
        String p = path;
        String lower = p.toLowerCase(Locale.ROOT);
        int as = lower.indexOf("system/");
        int ad = lower.indexOf("sd/");
        int cut = -1;
        if (as >= 0 && (ad < 0 || as < ad)) cut = as;
        else if (ad >= 0) cut = ad;
        if (cut >= 0) return p.substring(cut);
        // 顶层文件（少量）也留
        return p.indexOf('/') < 0 ? p : null;
    }

    /** 在目录树里找名为 name 的目录（任意层级）。 */
    private static File findSubdir(File dir, String name) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (k.isDirectory() && k.getName().equalsIgnoreCase(name)) return k;
            if (k.isDirectory()) {
                File r = findSubdir(k, name);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** 在目录树里找固件程序（名字形如 pic-liuzhou388 或 pic-liuzhou332 的文件）。 */
    private static File findFirmwareProgram(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (k.isDirectory()) {
                File r = findFirmwareProgram(k);
                if (r != null) return r;
            } else {
                String n = k.getName().toLowerCase(Locale.ROOT);
                if (n.startsWith("pic-liuzhou") && !n.endsWith(".txt")) return k;
            }
        }
        return null;
    }

    private static void copyTree(File src, File dst) throws IOException {
        if (src.isFile()) {
            File par = dst.getParentFile();
            if (par != null) par.mkdirs();
            InputStream in = new FileInputStream(src);
            OutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Throwable ignored) {}
                try { out.close(); } catch (Throwable ignored) {}
            }
            return;
        }
        File[] kids = src.listFiles();
        if (kids == null) return;
        dst.mkdirs();
        for (File k : kids) copyTree(k, new File(dst, k.getName()));
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    /** 列出已经导入的固件 ID（<root>/fw/* 下有 pic-* 程序）。 */
    public static List<String> listInstalled(File rootFile) {
        List<String> out = new ArrayList<String>();
        File fwRoot = new File(rootFile, "fw");
        File[] kids = fwRoot.listFiles();
        if (kids == null) return out;
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            String n = k.getName();
            if (n.startsWith(".")) continue;
            if (findFirmwareProgram(k) != null) out.add(n);
        }
        return out;
    }
}
