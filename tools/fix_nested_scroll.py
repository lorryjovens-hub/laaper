"""修掉「PageScaffold 里再套一层 verticalScroll」导致的崩溃。

PageScaffold 内部已经有一层 `Column(Modifier.weight(1f).verticalScroll(...))`，
再套一层会让内层被测量成无限高度，Compose 直接抛
IllegalStateException: Vertically scrollable component was measured with an
infinity maximum height constraints。

做法：删掉内层的 `Column(Modifier.verticalScroll(rememberScrollState())) { ... }` 包裹，
把里面的内容提到 PageScaffold 的 content 里，同时删掉不再用的 import。
"""

import pathlib
import re

ROOT = pathlib.Path(r"I:\LAAP-Laaper\app\src\main\java\com\wangzan101\mika")

TARGETS = [
    "ui/hardware/HardwareScreen.kt",
    "ui/remote/LaapRemoteScreen.kt",
    "ui/AccountScreen.kt",
]

WRAPPER = re.compile(
    r"\n(\s*)Column\(Modifier\.verticalScroll\(rememberScrollState\(\)\)\) \{\n"
)

for rel in TARGETS:
    p = ROOT / rel
    if not p.exists():
        print("找不到:", rel)
        continue
    text = p.read_text(encoding="utf-8")
    m = WRAPPER.search(text)
    if not m:
        print("未命中包裹:", rel)
        continue

    indent = m.group(1)
    start = m.start()
    inner_start = m.end()

    # 从内层开始处向后找到与之配对的右花括号
    depth = 1
    i = inner_start
    while i < len(text) and depth > 0:
        c = text[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
        i += 1
    if depth != 0:
        print("括号不配:", rel)
        continue

    inner = text[inner_start : i - 1]           # 内层内容
    rest = text[i:]

    # 内容整体左移一个缩进层级（4 空格）
    dedented = []
    for line in inner.split("\n"):
        if line.startswith(indent + "    "):
            dedented.append(line[4:])
        elif line.strip() == "":
            dedented.append("")
        else:
            dedented.append(line)
    body = "\n".join(dedented)

    text = text[:start] + "\n" + body + rest

    # 删掉不再使用的 import
    text = text.replace("import androidx.compose.foundation.rememberScrollState\n", "")
    text = text.replace("import androidx.compose.foundation.verticalScroll\n", "")

    p.write_text(text, encoding="utf-8")
    print("已修:", rel)

print("\n完成")
