#!/usr/bin/env python3
"""多语言资源检查（只用标准库）。

默认：检查 values / values-b+zh+Hans / values-b+zh+Hant 的 strings*.xml，key 集合和占位符一致。
  --prefix P          只查 key 以 P 开头的
  --scan-kotlin [路径...]  列出 Kotlin 里含汉字的字符串字面量（跳过注释），默认扫 app/src/main/java
  --used 文件...        列出文件里引用的 R.string.x / R.plurals.x 中默认 values 里不存在的 key
"""
import os, re, sys, glob
import xml.etree.ElementTree as ET

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
RES = os.path.join(ROOT, "app/src/main/res")
LANGS = ["values", "values-b+zh+Hans", "values-b+zh+Hant"]
PH = re.compile(r"%(?:\d+\$)?[sdfxXc]|%%")
CJK = re.compile(r"[㐀-䶿一-鿿豈-﫿぀-ヿ]")


def text_of(el):
    return "".join(el.itertext())


def load(lang, errors):
    strings, plurals = {}, {}
    for f in sorted(glob.glob(os.path.join(RES, lang, "strings*.xml"))):
        try:
            root = ET.parse(f).getroot()
        except ET.ParseError as e:
            errors.append(f"{os.path.relpath(f, ROOT)}: XML 解析失败：{e}")
            continue
        for el in root:
            name = el.get("name")
            if el.tag == "string":
                strings[name] = text_of(el)
            elif el.tag == "plurals":
                plurals[name] = {i.get("quantity"): text_of(i) for i in el.iter("item")}
    return strings, plurals


def phs(s):
    return sorted(m for m in PH.findall(s) if m != "%%")


def check(prefix):
    errors = []
    data = {l: load(l, errors) for l in LANGS}
    ok = lambda k: k.startswith(prefix)
    base_s, base_p = data["values"]
    for lang in LANGS[1:]:
        s, p = data[lang]
        for kind, b, o in (("string", base_s, s), ("plurals", base_p, p)):
            for k in sorted(k for k in set(b) | set(o) if ok(k)):
                if k not in o:
                    errors.append(f"{lang}: 缺少 {kind} {k}")
                elif k not in b:
                    errors.append(f"{lang}: 多出 {kind} {k}（默认 values 里没有）")
        for k in sorted(k for k in base_s if ok(k) and k in s):
            if phs(base_s[k]) != phs(s[k]):
                errors.append(f"{lang}: {k} 占位符不一致 {phs(base_s[k])} vs {phs(s[k])}")
        for k in sorted(k for k in base_p if ok(k) and k in p):
            bs = {x for v in base_p[k].values() for x in phs(v)}
            for q, v in p[k].items():
                if set(phs(v)) - bs:
                    errors.append(f"{lang}: {k}[{q}] 占位符多于默认")
    # 默认语言里的 plurals 每个 item 的占位符集合应相同；中文只能写 other
    for lang in LANGS[1:]:
        for k, d in data[lang][1].items():
            if ok(k) and set(d) != {"other"}:
                errors.append(f"{lang}: plurals {k} 只应写 quantity=\"other\"")
    return errors


def strip_comments_and_strings(src):
    """逐行扫，返回 [(行号, 字面量内容)]，跳过 // 和 /* */ 注释（含 KDoc）。"""
    res = []
    i, n, line = 0, len(src), 1
    while i < n:
        c = src[i]
        if c == "\n":
            line += 1; i += 1
        elif src.startswith("//", i):
            while i < n and src[i] != "\n": i += 1
        elif src.startswith("/*", i):
            depth = 1; i += 2
            while i < n and depth:
                if src.startswith("/*", i): depth += 1; i += 2
                elif src.startswith("*/", i): depth -= 1; i += 2
                else:
                    if src[i] == "\n": line += 1
                    i += 1
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j
            body = src[i + 3:j]
            res.append((line, body))
            line += body.count("\n"); i = j + 3
        elif c == '"':
            j = i + 1
            while j < n and src[j] != '"' and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            res.append((line, src[i + 1:j])); i = j + 1
        elif c == "'":
            j = i + 1
            while j < n and src[j] != "'" and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            i = j + 1
        else:
            i += 1
    return res


def scan_kotlin(paths):
    files = []
    for p in paths or [os.path.join(ROOT, "app/src/main/java")]:
        if os.path.isdir(p):
            for d, _, fs in os.walk(p):
                files += [os.path.join(d, f) for f in fs if f.endswith(".kt")]
        else:
            files.append(p)
    count = 0
    for f in sorted(files):
        for line, body in strip_comments_and_strings(open(f, encoding="utf-8").read()):
            if CJK.search(body):
                print(f"{os.path.relpath(f, ROOT)}:{line}:{body.strip().splitlines()[0] if body.strip() else body}")
                count += 1
    print(f"共 {count} 处", file=sys.stderr)
    return 0


def used(files):
    errors = []
    s, p = load("values", errors)
    bad = 0
    for f in files:
        src = open(f, encoding="utf-8").read()
        for m in re.finditer(r"\bR\.(string|plurals)\.([A-Za-z0-9_]+)", src):
            kind, k = m.groups()
            if k not in (s if kind == "string" else p):
                line = src.count("\n", 0, m.start()) + 1
                print(f"{f}:{line}:R.{kind}.{k} 在默认 values 里不存在"); bad += 1
    return 1 if bad else 0


def main(argv):
    if "--scan-kotlin" in argv:
        return scan_kotlin(argv[argv.index("--scan-kotlin") + 1:])
    if "--used" in argv:
        return used(argv[argv.index("--used") + 1:])
    prefix = argv[argv.index("--prefix") + 1] if "--prefix" in argv else ""
    errors = check(prefix)
    for e in errors:
        print(e)
    if errors:
        print(f"{len(errors)} 个问题"); return 1
    print("多语言资源检查通过"); return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
