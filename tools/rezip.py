# 按"指定文件 STORED（不压缩）、其余文件压缩"重新打 zip —— 给 APK 用
#
# 为什么必须自己打：`jar cfM` 会把 resources.arsc 也 DEFLATE 压缩，
# 而 targetSdk>=30 的系统要求它 **不压缩 + 4 字节对齐**，否则拒装（-124）。
# 这里只保证"不压缩"；4 字节对齐交给后面 zipalign。
#
# 用法：python tools/rezip.py <解包目录> <输出.apk> <必须不压缩的文件名...>
import os
import sys
import zipfile


def main():
    src, out = sys.argv[1], sys.argv[2]
    stored = set(sys.argv[3:])
    # 先按 zip 规范要求的顺序把条目排好：META-INF 放最后（无所谓，但 Android 习惯如此）
    entries = []
    for root, _, files in os.walk(src):
        for f in files:
            full = os.path.join(root, f)
            rel = os.path.relpath(full, src).replace(os.sep, '/')   # 用 os.sep，别在源码里写反斜杠
            entries.append((rel, full))
    with zipfile.ZipFile(out, 'w', allowZip64=True) as z:
        for rel, full in entries:
            ct = zipfile.ZIP_STORED if rel in stored else zipfile.ZIP_DEFLATED
            zi = zipfile.ZipInfo.from_file(full, rel)
            zi.compress_type = ct
            with open(full, 'rb') as fh:
                z.writestr(zi, fh.read())
    print('  rezip: %d 个条目（其中不压缩 %d 个）→ %s' % (len(entries), len(stored), out))


if __name__ == '__main__':
    main()
