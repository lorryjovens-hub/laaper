#!/usr/bin/env python3
"""
生成 Laaper 的启动图标前景图。

设计约束（来自 LAAP 品牌规范与 Android adaptive-icon 规范）:
  - 画布 1254x1254（与上游同尺寸，drawable-nodpi 单一尺寸由系统缩放）
  - 黑底白图：上游原图是 RGB 黑底，Logo.kt / WelcomeScreen / AboutScreen 都拿它当普通 Image 用，
    保持不透明黑底才能在深浅主题下都显示一致
  - 字标等比缩放居中，宽度占 64%（adaptive icon 安全区约中心 66%，留余量）
  - **绝不横向拉伸**：LAAP 字标是 1086:371 的横向图形，只能等比

用法:
  python tools/make_laaper_icon.py
"""
from pathlib import Path
from PIL import Image

CANVAS = 1254
MARK_WIDTH_RATIO = 0.64          # 内容占画布宽度的比例
BG = (0, 0, 0, 255)              # 黑底（与 adaptive icon 背景一致）

ROOT = Path(__file__).resolve().parent.parent
MARK = Path(r"D:\LAAP\brand\logo-mark.png")
OUT = ROOT / "app" / "src" / "main" / "res" / "drawable-nodpi" / "mika_launcher_art.png"

def main() -> None:
    if not MARK.exists():
        raise SystemExit(f"找不到 LAAP 字标：{MARK}")

    mark = Image.open(MARK).convert("RGBA")
    w, h = mark.size

    target_w = int(CANVAS * MARK_WIDTH_RATIO)
    target_h = round(h * target_w / w)                 # 等比，绝不变形
    mark = mark.resize((target_w, target_h), Image.LANCZOS)

    canvas = Image.new("RGBA", (CANVAS, CANVAS), BG)
    canvas.alpha_composite(mark, ((CANVAS - target_w) // 2, (CANVAS - target_h) // 2))

    OUT.parent.mkdir(parents=True, exist_ok=True)
    backup = ROOT / "tools" / "upstream-assets" / "mika_launcher_art.upstream.png"
    if OUT.exists() and not backup.exists():
        OUT.replace(backup)
        print(f"已备份上游原图 -> {backup.name}")

    canvas.convert("RGB").save(OUT, "PNG", optimize=True)
    print(f"已生成 {OUT}")
    print(f"  画布 {CANVAS}x{CANVAS}  字标 {target_w}x{target_h}（比例 {target_w/target_h:.3f}，原始 {w/h:.3f}）")
    print(f"  体积 {OUT.stat().st_size / 1024:.0f} KB")

if __name__ == "__main__":
    main()

