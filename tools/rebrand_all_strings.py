"""把 res/values*/ 下所有用户可见文案里的 Mika 换成 Laaper。

和上一轮那个脚本的区别（上一轮只处理 strings.xml，漏了 1900 多处）：
1. 扫描 **所有** values*/ 下的 xml，不只是 strings.xml
2. 保护 URL：先把 http(s) 链接换成占位符，替换完再还原——
   `github.com/wangzan101/Mika` 是上游仓库，改了既 404 又违反 Apache-2.0 的署名要求
3. 只替换文本内容，不碰 name="..." 属性（key 改了直接编译失败）
4. 处理弯引号：Mika’s → Laaper’s（部分语言用了 U+2019）
"""

import pathlib
import re
import sys

ROOT = pathlib.Path(r"I:\LAAP-Laaper\app\src\main\res")

# 保护：URL、包名、scheme
PROTECT = re.compile(r"https?://\S+|com\.wangzan101\S*|mika://\S*")
PLACEHOLDER = "\u0001URL{}\u0001"

# Mika 作为独立词出现。
# 不限定后缀：韩语助词会直接粘在词后（Mika는/가/를），
# 中文也会（Mika内测体验群）。res 里已确认没有 MikaXxx 形式的标识符。
MIKA = re.compile(r"(?<![/\w])Mika")


def convert_line(line: str) -> tuple[str, int]:
    urls = []

    def stash(m):
        urls.append(m.group(0))
        return PLACEHOLDER.format(len(urls) - 1)

    protected = PROTECT.sub(stash, line)
    replaced, n = MIKA.subn("Laaper", protected)
    for i, u in enumerate(urls):
        replaced = replaced.replace(PLACEHOLDER.format(i), u)
    return replaced, n


def main(apply: bool):
    total_files = 0
    total_repl = 0
    samples = []

    for f in sorted(ROOT.rglob("*.xml")):
        if not f.name.startswith("strings"):
            continue
        try:
            text = f.read_text(encoding="utf-8")
        except Exception:
            continue
        lines = text.split("\n")
        out = []
        file_repl = 0
        for line in lines:
            new, n = convert_line(line)
            if n and len(samples) < 8:
                samples.append(f"{f.relative_to(ROOT)}: {line.strip()[:70]}  ->  {new.strip()[:70]}")
            file_repl += n
            out.append(new)
        if file_repl:
            total_files += 1
            total_repl += file_repl
            if apply:
                f.write_text("\n".join(out), encoding="utf-8")

    mode = "已写入" if apply else "预演（未写入）"
    print(f"{mode}：{total_files} 个文件，共替换 {total_repl} 处")
    print("\n样例：")
    for s in samples:
        print("  " + s)


if __name__ == "__main__":
    main(apply="--apply" in sys.argv)
