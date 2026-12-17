# 生成 App 图标（res/mipmap-*/ic_launcher.png）—— 用企鹅图。
# 企鹅形象为 Linux 吉祥物 Tux（Larry Ewing 用 GIMP 创作），按作者授权可自由使用
# （有人问起时署名 Larry Ewing 与 GIMP）。
# 输入：tools/icon_penguin.png（工程内相对路径）
# 用法：python tools/make-icon.py
import os
from PIL import Image, ImageDraw

PROJ = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SIZES = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
SRC_PENGUIN = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'icon_penguin.png')


def draw(size):
    """放大企鹅图并居中放在圆角白底方块上。"""
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    r = int(size * 0.18)
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=(255, 255, 255, 255))
    src = Image.open(SRC_PENGUIN).convert('RGBA')
    k = min(size * 0.82 / src.width, size * 0.82 / src.height)
    w, h = max(1, int(src.width * k)), max(1, int(src.height * k))
    big = src.resize((w, h), Image.LANCZOS)
    img.paste(big, ((size - w) // 2, (size - h) // 2), big)
    return img


def main():
    for dpi, px in SIZES.items():
        out = os.path.join(PROJ, 'res', 'mipmap-' + dpi, 'ic_launcher.png')
        os.makedirs(os.path.dirname(out), exist_ok=True)
        draw(px).save(out)
        print(out)


if __name__ == '__main__':
    main()
