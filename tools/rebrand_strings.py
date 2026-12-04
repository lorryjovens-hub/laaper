#!/usr/bin/env python3
"""
品牌字符串替换工具：把「指代本应用」的 Mika 字面量换成 Laaper。

为什么不能全局 sed：
  - `MikaType` / `MikaLinks` / `MikaIcons` 是**标识符**，替换会编译失败
  - 日志 TAG（"MikaShell"）、keystore 别名、线程名属于内部标识，改了没收益还有风险
所以只匹配**引号内、且 Mika 后面不是标识符字符**的位置。

用法：
  python tools/rebrand_strings.py            # 预演（不改文件）
  python tools/rebrand_strings.py --apply     # 真改
"""
import re
import sys
import pathlib

ROOT = pathlib.Path(__file__).resolve().parent.parent

# 只放「这里的 Mika 指代本应用」的文件。日志/内部标识不在此列。
TARGETS = [
    r"app/src/main/java/com/wangzan101/mika/ui/AboutScreen.kt",
    r"app/src/main/java/com/wangzan101/mika/ui/ChatCopy.kt",
    r"app/src/main/java/com/wangzan101/mika/ui/ChatDrawer.kt",
    r"app/src/main/java/com/wangzan101/mika/ui/LicensesScreen.kt",
    r"app/src/main/java/com/wangzan101/mika/task/TaskService.kt",
    r"app/src/main/java/com/wangzan101/mika/task/RemoteTaskHub.kt",
    r"app/src/main/java/com/wangzan101/mika/selfcheck/AndroidSelfCheck.kt",
    r"core/src/main/kotlin/com/wangzan101/mika/core/run/Channel.kt",
    r"core/src/main/kotlin/com/wangzan101/mika/core/selfcheck/SelfCheckReport.kt",
    r"core/src/main/kotlin/com/wangzan101/mika/core/mcp/McpRpc.kt",
    r"core/src/main/kotlin/com/wangzan101/mika/core/oauth/OpenRouterAuth.kt",
    r"core/src/main/kotlin/com/wangzan101/mika/core/chatgpt/ChatGptAuth.kt",
    r"core/src/main/kotlin/com/wangzan101/mika/core/adb/AdbIdentity.kt",
]

# 引号内、Mika 后不接标识符字符
PATTERN = re.compile(r'(["\'])Mika\b')

# 替换后不许出现的标识符（防误伤）
FORBIDDEN = ["LaaperType", "LaaperLinks", "LaaperIcons", "LaaperApp", "LaaperAccess"]

# 这些行即使命中也不改（上游许可证条目必须保留 Mika 字样）
SKIP_LINE_MARKERS = ["Licenses.ENTRIES", "mika 命令与技能脚本"]


def main() -> int:
    apply = "--apply" in sys.argv
    total = 0
    for rel in TARGETS:
        path = ROOT / rel
        if not path.exists():
            print(f"  [跳过] {rel} 不存在")
            continue
        text = path.read_text(encoding="utf-8")

        hits = 0
        out_lines = []
        for line in text.splitlines(keepends=True):
            if any(m in line for m in SKIP_LINE_MARKERS):
                out_lines.append(line)
                continue
            new_line, n = PATTERN.subn(lambda m: m.group(1) + "Laaper", line)
            hits += n
            out_lines.append(new_line)

        if hits == 0:
            print(f"  [无命中] {path.name}")
            continue

        new_text = "".join(out_lines)
        for ident in FORBIDDEN:
            if ident in new_text:
                print(f"  [危险] {path.name} 会产出 {ident}，已中止该文件")
                break
        else:
            total += hits
            print(f"  {'[改]' if apply else '[预演]'} {path.name}: {hits} 处")
            if apply:
                path.write_text(new_text, encoding="utf-8")

    print(f"\n合计 {total} 处")
    if not apply:
        print("预演模式，未写入。加 --apply 真正执行。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
