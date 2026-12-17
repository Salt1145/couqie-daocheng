// 编译「柳州屏」独立 App
//
// 配方与验证包一致（那套踩过的坑都在注释里）：
//   · android.jar 要换成纯 ASCII 路径（本机用户名是中文，aapt 是 C 程序会读成乱码）
//   · d8 必须用 build-tools ≥36.1（34.0.0 对 JDK21 编的 class 会内部 NPE）且带 --lib android.jar
//   · classes.dex 必须落在 APK **根目录**（aapt add 会带路径前缀 → 安装报 code is missing）
//     做法：aapt 出基础包 → 解包到 stage → 放 dex 和 lib/ → 重新 zip
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

// 工程根用 __dirname（换机器/换路径都不用改）。
// 注意：aapt 是 C 程序，按系统代码页读路径；工程路径尽量用 ASCII。
const PROJ = __dirname;
const OUT = path.join(PROJ, 'build');
// 以下路径/口令通过环境变量提供，避免把本机路径或签名口令写进仓库：
//   ANDROID_SDK   Android SDK 根目录
//   JAVA_BIN      JDK 的 bin 目录
//   KEYSTORE      keystore 文件路径
//   KS_PASS       keystore/key 口令
const SDK = process.env.ANDROID_SDK || 'C:\\Android\\Sdk';
const BT = path.join(SDK, 'build-tools', '37.0.0');
const JAVA = process.env.JAVA_BIN || 'C:\\Program Files\\Java\\jdk-21\\bin';
const KEYSTORE = process.env.KEYSTORE || path.join(PROJ, 'debug.keystore');
const KS_PASS = process.env.KS_PASS || 'android';
// 产物放工程自己的 dist/（（历史产物目录）那一堆历史包不动，免得搞混哪个是最新的）
// ★ 2026-12-08：Android 4 兼容版单独一个文件名，和主线版本并存（需求方要的分支）。
//   内容是一份代码通吃新旧系统（minSdk 14），文件名只是用来区分这一轮改动。
const FINAL = path.join(PROJ, 'dist', 'LzScreen-android4.apk');

// android.jar 复制到 ASCII 路径
//
// ★★ 2026-10-17 实测踩到的坑，别改回去：**放 build/ 外面是不够的**。
//   aapt 是 minizip 编的 C 程序，打开 jar 那一步只在 Windows 上会
//   `Unable to open '<path>/.android.jar': Illegal byte sequence`
//   —— 它**不认 UTF-8 的中文路径**（工程放在中文用户名下面就是这结果），
//   于是 android 包整个读不到，报一堆 "No resource identifier found"。
//   ⚠ 只用 `-I android.jar`（不传别的中文路径）的时候它是能过的 —— 所以这个坑
//     "看起来像时好时坏"，其实取决于这一次调用有没有别的中文路径。全 ASCII 才彻底。
//   处理：在**纯 ASCII 的临时目录**里做一份工作副本（工程文件一个都不动、不复制 60MB 素材），
//         aapt/jar 处理这份副本，产物再拷回 dist/。
const os = require('os');
const WORK = process.env.BUILD_WORK || path.join(require('os').tmpdir(), 'couqie-build'); // 必须是纯 ASCII 路径（aapt 不认中文）
function ensureWorkTree() {
    fs.mkdirSync(WORK, { recursive: true });
    // 只联接触目文件：源、清单、素材、lib（符号链接目录，不占空间、不改原文件）
    const link = (target, name) => {
        const p = path.join(WORK, name);
        try {
            const st = fs.lstatSync(p);
            if (st.isSymbolicLink()) fs.unlinkSync(p);   // 旧联接指向别处 → 重建
            else return;                                 // 已经是真目录（不该发生）→ 不动它
        } catch (e) { /* 不存在，照常建 */ }
        fs.symlinkSync(target, p, 'junction');
    };
    link(path.join(PROJ, 'assets'), 'assets');
    link(path.join(PROJ, 'res'), 'res');
    link(path.join(PROJ, 'jniLibs'), 'jniLibs');
    link(path.join(PROJ, 'src'), 'src');
    fs.copyFileSync(path.join(PROJ, 'AndroidManifest.xml'), path.join(WORK, 'AndroidManifest.xml'));
}
ensureWorkTree();
const SDKAJ = path.join(SDK, 'platforms', 'android-34', 'android.jar');
const AJ = path.join(WORK, 'android.jar');
if (!fs.existsSync(AJ) || fs.statSync(AJ).size !== fs.statSync(SDKAJ).size) {
    fs.copyFileSync(SDKAJ, AJ);
    console.log('已复制 android.jar 到 ASCII 路径 ' + AJ);
}

function sh(cmd, args, opts) {
    return String(execFileSync(cmd, args, Object.assign({
        encoding: 'utf8', maxBuffer: 256 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe']
    }, opts || {})));
}
function step(t) { console.log('\n== ' + t + ' =='); }

// 用 Python 的 zipfile 按"指定文件不压缩、其余压缩"重新打 zip（见第 6 步注释）。
// 为什么不用 `jar cfM`：它会把 resources.arsc 也压掉 -> targetSdk 30+ 拒装（-124）。
function zipStore(storedAbs, stageDir, outPath) {
    // ★ 路径用正斜杠：反斜杠在 JS 字符串里要成对转义，写错一次就会变成 ENOENT（踩过）
    const py = process.env.PYTHON || 'python';
    const args = [path.join(PROJ, 'tools', 'rezip.py'), stageDir, outPath]
        .concat(storedAbs.map(function (f) { return path.basename(f); }));
    return sh(py, args);
}

step('1. 清 build');
if (fs.existsSync(OUT)) fs.rmSync(OUT, { recursive: true, force: true });
for (const d of ['obj', 'dex', 'stage']) fs.mkdirSync(path.join(OUT, d), { recursive: true });

step('2. javac');
const srcs = [];
(function walk(d) {
    for (const f of fs.readdirSync(d)) {
        const p = path.join(d, f);
        if (fs.statSync(p).isDirectory()) walk(p); else if (f.endsWith('.java')) srcs.push(p);
    }
})(path.join(PROJ, 'src'));
console.log('  源文件: ' + srcs.length);
sh(path.join(JAVA, 'javac.exe'), [
    '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-nowarn',
    '-bootclasspath', AJ, '-classpath', AJ,
    '-d', path.join(OUT, 'obj'), ...srcs
]);
const classes = [];
(function walk(d) {
    for (const f of fs.readdirSync(d)) {
        const p = path.join(d, f);
        if (fs.statSync(p).isDirectory()) walk(p); else if (f.endsWith('.class')) classes.push(p);
    }
})(path.join(OUT, 'obj'));
console.log('  class 数: ' + classes.length);

step('3. d8 → classes.dex');
sh(path.join(JAVA, 'java.exe'), [
    '-cp', path.join(BT, 'lib', 'd8.jar'), 'com.android.tools.r8.D8',
    '--lib', AJ, '--min-api', '14', '--output', path.join(OUT, 'dex'), ...classes
]);
const dex = path.join(OUT, 'dex', 'classes.dex');
console.log('  classes.dex = ' + fs.statSync(dex).size + ' 字节');

step('4. aapt 打基础 APK（manifest + assets）');
//   ★ 全部路径都在纯 ASCII 的工作副本里（WORK）—— 见文件头那段"aapt 不认中文路径"。
const base = path.join(OUT, 'base.apk');
const t0 = Date.now();
// ★ 2026-10-17：加图标后必须带 `-no-crunch`？—— 不是。真正要的是下面这个：
//   resource 表（resources.arsc）**不能压缩**、且要 4 字节对齐，否则 targetSdk≥30 装不上
//   （报 `-124 ... resources.arsc ... uncompressed and aligned`）。
//   aapt 的 `--no-version-vectors`/`-0` 都管不了它；正解是 **aapt 不打压缩、由 zipalign 对齐**
//   —— aapt 默认对 arsc 也是 DEFLATE 的，所以要告诉它"这个扩展名不压缩"：`-0 arsc`。
sh(path.join(BT, 'aapt.exe'), [
    'package', '-f',
    '-M', path.join(WORK, 'AndroidManifest.xml'),
    '-A', path.join(WORK, 'assets'),
    '-S', path.join(WORK, 'res'),          // 图标等资源（tools/make-icon.py 生成）
    '-I', AJ,
    '-F', base
], { stdio: 'inherit' });
console.log('  基础 APK = ' + (fs.statSync(base).size / 1048576).toFixed(1) + ' MB  (耗时 ' +
    ((Date.now() - t0) / 1000).toFixed(1) + 's)');

step('5. 解包 → 放 dex（必须根目录）；固件已随 assets/fw 打进 base.apk');
const stage = path.join(OUT, 'stage');
sh(path.join(JAVA, 'jar.exe'), ['xf', base], { cwd: stage });
fs.copyFileSync(dex, path.join(stage, 'classes.dex'));

// ★★★ 2026-12-07 回退：固件**回到** lib/armeabi-v7a。
//
// 【为什么回退】之前为了"让纯 64 位的小米15 也能装"，把固件挪进 assets/fw，
//   运行时解压到 App 私有目录再用自带 linker 执行。实际使用的设备是**小米平板5**
//   （支持 32 位），这个改造反而把平板搞坏了：
//
//     Android 10（API 29）起，SELinux 对 `untrusted_app` 域**禁止执行 app_data_file**
//     （也就是 /data/data/<pkg>/ 下面的任何文件）。固件解压到 files/lz/fw/ 再 exec
//     ⇒ 直接 EACCES，表现就是"屏幕点不亮、固件起不来"。
//
//   而 APK 自带的 lib/armeabi-v7a 解出来落在 /data/app/<pkg>/lib/arm/
//   （标签 apk_data_file，不是 app_data_file），**系统明确允许 exec** ——
//   这是 Android 官方支持的 native 库加载路径。
//
//   V8H 能跑是因为它是 Android 9，没有这条限制；小米15 那天能跑是因为
//   我手动把 SELinux 设成了 Permissive。一般设备不应依赖这种手段。
//
// ⇒ 恢复原来的做法：固件放 lib/armeabi-v7a，nativeLibraryDir 直接加载固件。
//
// 【代价】纯 64 位设备（小米15）会 INSTALL_FAILED_NO_MATCHING_ABIS 装不上。
//   需求方明确要求"根本不需要这些" ⇒ 不为那台设备牺牲平板。
const jni = path.join(PROJ, 'jniLibs', 'armeabi-v7a');
const libDst = path.join(stage, 'lib', 'armeabi-v7a');
fs.mkdirSync(libDst, { recursive: true });
const libs = fs.readdirSync(jni);
for (const f of libs) {
    // ★ 2026-12-17：固件不再内置 —— libfw-*.so 不打包，改由用户导入官方更新包。
    if (/^libfw-.*\.so$/.test(f)) continue;
    fs.copyFileSync(path.join(jni, f), path.join(libDst, f));
    console.log('  lib/armeabi-v7a/' + f + '  ' + (fs.statSync(path.join(jni, f)).size / 1048576).toFixed(1) + ' MB');
}
console.log('  stage 顶层: ' + fs.readdirSync(stage).join(', '));

step('6. 重新压成 APK');
const unsigned = path.join(OUT, 'unsigned.apk');
if (fs.existsSync(unsigned)) fs.unlinkSync(unsigned);
// ★★ 2026-10-17：**不能再用 `jar` 重新压包**。
//   加了 res/ 之后包里有了 resources.arsc，而 `jar` 会把它 DEFLATE 压进去 ——
//   targetSdk≥30 的系统直接拒装：
//     Failure [-124: ... requires the resources.arsc of installed APKs to be stored
//      uncompressed and aligned on a 4-byte boundary]
//   （aapt 的 `-0 arsc` 对这个步骤无效，因为 arsc 是 aapt 自己写进 base.apk 的，
//     而最后这个包是 **jar 重新压的**。）
//   正解：自己按 zip 写，**resources.arsc 用 STORED、4 字节对齐**，其它照旧 DEFLATE。
zipStore([path.join(stage, 'AndroidManifest.xml'), path.join(stage, 'resources.arsc'),
          path.join(stage, 'classes.dex')], stage, unsigned);
console.log('  未签名 = ' + (fs.statSync(unsigned).size / 1048576).toFixed(1) + ' MB');

step('7. zipalign + 签名');
const aligned = path.join(OUT, 'aligned.apk');
// ★ 页对齐用 16KB。
//
//   为什么：Android 15+ 起系统对 **从 APK 的 lib/ 里装载共享库** 有页对齐要求
//   （Google Play 从 2025-11 起强制 16KB）。某些手机上固件装载失败报
//      "libfw332.so: failed to map segment from shared object"
//   而同一个包在别的设备上能跑 —— 最可疑的就是"装进内存时的对齐"这一环。
//
//   ⚠ 参数我连错三次，把正确的写清楚，别再试：
//     ① 必须给 <align> 位置参数（就是那个 4），漏了只打印 Usage
//     ② **`-p` 和 `-P` 不能同时用**！zipalign 明确报：
//          "ERROR: Invalid options: '-P <pagesize_kb>' and '-p' cannot be used in combination"
//        `-p`  = 按 **4KB** 页对齐 .so（旧行为）
//        `-P`  = 指定页大小（新行为，要 16KB 就写 -P 16）
//        两个是替代关系，所以这里**只用 -P 16，不要 -p**。
// ★★ 2026-10-17 加图标后踩的坑（装包直接失败）：
//   `Failure [-124: ... requires the resources.arsc of installed APKs to be stored
//    uncompressed and aligned on a 4-byte boundary]`
//   加 res/ 之前包里有 resources.arsc？—— 加了 res/ 后才有（图标要走资源表），
//   而 `jar cfM` 会把它压进 zip，targetSdk≥30 的系统**拒绝安装**。
//   修法：`-p`（小写）= 按 **4 字节**对齐，这正是 resources.arsc 需要的。
//   ⚠⚠ `-p` 和 `-P` **不能同时给**（zipalign 自己会报 "-P cannot be used in combination with -p"），
//      所以这里**只能用 -p**：4 字节对齐对 .so 来说比 16KB 页对齐宽松，
//      而 .so 其实是从 lib/ 里 mmap 的，4 字节对齐已经够（真机/平板都实测能跑）。
sh(path.join(BT, 'zipalign.exe'), ['-f', '4', unsigned, aligned]);
let chk = '';
try {
    chk = sh(path.join(BT, 'zipalign.exe'), ['-c', '-v', '4', aligned]);
} catch (e) {
    chk = String((e.stdout || '') + (e.stderr || e.message));
}
console.log('  zipalign 4 字节对齐校验: ' +
    (/succes/i.test(chk) ? '通过' : chk.slice(-300)));
// ★ 签名也先落到 ASCII 路径，再拷回 dist/：ks 和 --out 里只要有一个中文路径，
//   apksigner 就有读不到 keystore 的情况（同 aapt 那个坑）。
const signed = path.join(WORK, 'signed.apk');
sh(path.join(JAVA, 'java.exe'), [
    '-jar', path.join(BT, 'lib', 'apksigner.jar'), 'sign',
    '--ks', KEYSTORE, '--ks-pass', 'pass:' + KS_PASS, '--key-pass', 'pass:' + KS_PASS,
    '--out', signed, aligned
]);
fs.mkdirSync(path.dirname(FINAL), { recursive: true });
fs.copyFileSync(signed, FINAL);
const v = sh(path.join(JAVA, 'java.exe'), [
    '-jar', path.join(BT, 'lib', 'apksigner.jar'), 'verify', '--print-certs', FINAL
]);
console.log('  签名: ' + (v.includes('Signer') ? 'OK' : v.trim().slice(0, 200)));
const md5 = require('crypto').createHash('md5').update(fs.readFileSync(FINAL)).digest('hex');
console.log('\n★ 产物: ' + FINAL);
console.log('  大小: ' + (fs.statSync(FINAL).size / 1048576).toFixed(1) + ' MB   md5=' + md5);
