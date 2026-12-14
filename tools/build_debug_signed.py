"""用 debug 签名打 Laaper 的 APK。

## 为什么不用正式签名

手机上现在装着的那一版是 **debug 签名**（当初项目里没有 keystore.properties，
build.gradle 会退回 debug 密钥以保证本地还能出包）。

Android 的规则是「同一个应用标识 + 不同签名 = 拒绝覆盖安装」，
所以只要不卸载，后续每次都得用同一把 debug 钥匙签。
等哪天要迁到 LAAP 正式身份（`laap-release.jks`），那次必须卸载重装——
一次性的事，但不是现在。

## 做法

临时把 `keystore.properties` 移开，让 gradle 退回 debug 签名，编完再挪回来。
用移动而不是改文件内容：改内容一旦中途崩了，下次构建就会静默用错签名，
而「用错签名」的表现是**装不上去**，排查方向会被引向别处。
"""

from __future__ import annotations

import datetime as dt
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(r"D:\LAAP\LAAP-Laaper")
APK_DIR = ROOT / "app" / "build" / "outputs" / "apk" / "release"
KEYPROPS = ROOT / "keystore.properties"
KEYPROPS_OFF = ROOT / "keystore.properties.off"


def version_code() -> int:
    """YYYYMMDDNN，严格递增。手机上已装的是 2026121401，这次得比它大。"""
    today = dt.date.today()
    base = int(today.strftime("%Y%m%d")) * 100
    used = 0
    if APK_DIR.exists():
        for f in APK_DIR.glob("*.apk"):
            name = f.name
            for i in range(1, 100):
                if str(base + i) in name:
                    used = max(used, i)
    return base + used + 1


def main() -> int:
    import argparse
    ap = argparse.ArgumentParser(description="debug 签名打 Laaper APK")
    ap.add_argument("--name", default="", help="versionName（默认 日期-mirror）。发版时要与 tag 一致，如 2026.12.14——"
                                                     "不然装完之后 App 还以为旧版本、又推一次同名更新")
    ap.add_argument("--code", type=int, default=0, help="versionCode（默认自动：当天 时间码 +1）")
    ns = ap.parse_args()
    code = ns.code or version_code()
    name = ns.name or dt.date.today().isoformat() + "-mirror"
    print(f"[build] debug 签名 · versionCode={code} versionName={name}")

    moved = False
    if KEYPROPS.exists():
        shutil.move(str(KEYPROPS), str(KEYPROPS_OFF))
        moved = True
        print("[build] keystore.properties 移开，gradle 会退回 debug 密钥")

    try:
        cmd = ["gradlew.bat", "assembleRelease",
               f"-PciVersionCode={code}", f"-PciVersionName={name}",
               "--console=plain"]
        r = subprocess.run(cmd, cwd=str(ROOT), shell=False)
        if r.returncode != 0:
            print(f"[build] ✗ gradle 返回 {r.returncode}")
            return r.returncode
    finally:
        if moved:
            shutil.move(str(KEYPROPS_OFF), str(KEYPROPS))
            print("[build] keystore.properties 已还原")

    apks = sorted(APK_DIR.glob("*.apk"), key=lambda p: p.stat().st_mtime, reverse=True)
    if not apks:
        print("[build] ✗ 没有产出")
        return 3
    apk = apks[0]
    target = APK_DIR / f"Laaper-{name}-{code}-debug.apk"
    if apk != target:
        if target.exists():
            target.unlink()
        apk.rename(target)
        apk = target
    print(f"[build] ✓ {apk}")
    print(f"[build]   {apk.stat().st_size / 2**20:.1f} MB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
