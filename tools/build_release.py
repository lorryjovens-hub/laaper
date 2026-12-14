"""构建 Laaper 发布版 APK。

## 为什么要有这个脚本

直接用 `gradlew.bat assembleRelease` 在三种 shell 里都会出问题：

- Git bash：缺 `cygpath`，gradlew 的 shell 版起不来
- PowerShell：`-PciVersionName=2026.12.14` 里的点被当成属性访问，
  版本名被切成 `2026` 和 `.12.14`，Gradle 报 `Task '.12.14' not found`
- cmd /c 加引号：参数又被吃掉，只起了一个交互式 cmd

真正稳的办法只有一种：**用参数数组起子进程**，不经过任何 shell 解析。
这就是这个脚本存在的全部理由。

## versionCode 规则

`YYYYMMDDNN`：年月日 + 当天第几次。必须严格递增，否则覆盖安装会被系统拒
（「应用未安装」通常就是它）。默认取今天，自动避开已有的更大值。
"""

from __future__ import annotations

import argparse
import datetime as dt
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APK_DIR = ROOT / "app" / "build" / "outputs" / "apk" / "release"
GRADLE = ROOT / "gradlew.bat"


def _version_code(tag: str = "") -> tuple[int, str]:
    """算一个比上次更大的 versionCode，同时给出人读的 versionName。"""
    today = dt.date.today()
    base = int(today.strftime("%Y%m%d")) * 100
    day = today.isoformat()

    # 扫已有的 apk，看看今天已经发过几次
    used = 0
    if APK_DIR.exists():
        for f in APK_DIR.glob("*.apk"):
            m = re.search(r"(\d{8})(\d{2})", f.name)
            if m and m.group(1) == today.strftime("%Y%m%d"):
                used = max(used, int(m.group(2)))
    code = base + used + 1
    name = f"{day}" if not tag else f"{day}-{tag}"
    return code, name


def main() -> int:
    ap = argparse.ArgumentParser(description="构建 Laaper 发布版 APK")
    ap.add_argument("--code", type=int, default=0, help="直接指定 versionCode")
    ap.add_argument("--name", default="", help="versionName，默认用日期")
    ap.add_argument("--tag", default="", help="versionName 后缀，如 executor")
    ap.add_argument("--clean", action="store_true", help="先 clean")
    args = ap.parse_args()

    code, name = _version_code(args.tag)
    if args.code:
        code = args.code
    if args.name:
        name = args.name

    print(f"[build] versionCode={code}  versionName={name}")

    if not (ROOT / "keystore.properties").exists():
        print("[build] ✗ 没有 keystore.properties —— 会退回 debug 签名，"
              "装到已有安装上会失败。先配好再发。")
        return 2

    cmd = [str(GRADLE), "assembleRelease",
           f"-PciVersionCode={code}", f"-PciVersionName={name}",
           "--console=plain"]
    if args.clean:
        cmd.insert(1, "clean")

    # shell=False + 列表参数：一条路径，不经过任何解析层。
    r = subprocess.run(cmd, cwd=str(ROOT), shell=False)
    if r.returncode != 0:
        print(f"[build] ✗ gradle 返回 {r.returncode}")
        return r.returncode

    apks = sorted(APK_DIR.glob("*.apk"), key=lambda p: p.stat().st_mtime, reverse=True)
    if not apks:
        print(f"[build] ✗ 构建成功但 {APK_DIR} 里没有 apk")
        return 3

    apk = apks[0]
    # 带版本号重新命名：安装包里看不出是哪个版本，事后没法分辨
    target = APK_DIR / f"Laaper-{name}-{code}.apk"
    if apk != target:
        if target.exists():
            target.unlink()
        apk.rename(target)
        apk = target

    size_mb = apk.stat().st_size / (1024 * 1024)
    print(f"[build] ✓ {apk}")
    print(f"[build]   {size_mb:.1f} MB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
