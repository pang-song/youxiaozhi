#!/usr/bin/env python3
"""语料脱敏：抓取产物入库 / 入库前必须先过这道关。

设计（2026-12-08 决策）：
  - 系统品牌与语料一律不绑定真实校名（"脱敏原则，不提及我校"）
  - 校名 → "我校"（官方文档本就是学校口吻，问答读起来自然）
  - 标识符全部打码：官网域名 / 电话区号 / 邮编 / 备案号 / 详细地址
  - 幂等：替换后不再含源词，重复运行是 no-op；新抓的文件重跑一次即可

原始 URL 与标题保留在 manifest.jsonl（gitignore，仅本地溯源用，不入库）。

用法：
  python3 scripts/anonymize_corpus.py            # 脱敏 data/corpus_school 下全部 .md
  python3 scripts/anonymize_corpus.py --check    # 只扫描报告，不修改；有残留退出码 1
"""
import argparse
import re
import sys
from pathlib import Path

# 预处理（必须最先跑）：剥离解析残留标签 —— 先拼合被标签拆开的文本，再做源词替换
PRE_RE: list[tuple[re.Pattern, str]] = [
    # pandoc 透传的原始 HTML 标签（本语料已验证 0 个代码围栏，剥离安全）
    # 白名单不含 https（markdown 自动链接）和 mailto 形式，避免误伤
    (re.compile(
        r"<*(?:</?(?:colgroup|span|strong|table|tbody|div|tr|td|img|br|col|p|a)"
        r"(?:\s+[^<>]*)?/?>)+"
    ), ""),
    # PDF 播放器占位 div（在标签白名单外，单独处理）
    (re.compile(r'<div[^>]*pdfsrc="[^"]*"[^>]*></div>'), ""),
    (re.compile(r"&nbsp;"), " "),
]

# (模式, 替换) —— 顺序敏感：先长后短
SUBS: list[tuple[str, str]] = [
    ("石河子大学", "我校"),
    ("石河子市", "某市"),
    ("石河子", "某市"),
    ("石大", "我校"),
    ("Shihezi University", "XX University"),
    ("Shihezi", "XX"),
    ("shzu.edu.cn", "demo.edu.cn"),
    ("szhu.edu.cn", "demo.edu.cn"),   # 源站把校域名打错成 szhu，同样泄名
    ("0993", "0XXX"),          # 电话区号
    ("832003", "XXXXXX"),      # 邮编
]

# 正则规则（源词替换之后）
SUBS_RE: list[tuple[re.Pattern, str]] = [
    # 个人数据：邮箱本地名（含人名拼音 / 数字 QQ 号）→ xxx，域名保留
    (re.compile(r"[A-Za-z0-9._%+-]+@"), "xxx@"),
    # 个人数据：手机号中段打码 137****2750（机构参赛代码 18 位不受影响，前后有数字）
    (re.compile(r"(?<!\d)(1[3-9]\d)\d{4}(\d{4})(?!\d)"), r"\1****\2"),
    # 个人数据：QQ 号 → xxx
    (re.compile(r"(?i)((?:QQ|群)\s*[号:：]?\s*)\d{5,12}"), r"\1xxx"),
    (re.compile(r"(?<![A-Za-z0-9.-])shzu(?![A-Za-z0-9-])"), "demo"),   # 裸域名标签
    (re.compile(r"shzu\d+"), "demo+学号"),                             # 登录账号示例（如 shzu20212014234）
    (re.compile(r"新ICP备\d+号"), "ICP备XXXXX号"),
    (re.compile(r"公安机关备案号：\s*\d+"), "公安机关备案号：XX"),
]

# 扫描目标：脱敏后必须为 0（正则版）
SCAN_RE: list[tuple[re.Pattern, str]] = [
    (re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"), "手机号"),
]
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@")

# 扫描目标（纯文本计数）：脱敏后必须为 0
SCAN: list[str] = ["石河子", "石大", "Shihezi", "shzu", "0993", "832003", "新ICP备"]

# 残余提示：不自动改，交设计方决定（涉及正文语义，不能机械替换）
RESIDUAL: list[str] = ["新疆", "兵团"]


def anonymize_text(text: str) -> str:
    for pat, new in PRE_RE:   # 先拼合被标签拆开的文本
        text = pat.sub(new, text)
    for old, new in SUBS:
        text = text.replace(old, new)
    for pat, new in SUBS_RE:
        text = pat.sub(new, text)
    return text


def iter_md(root: Path):
    yield from sorted(root.rglob("*.md"))


def main() -> int:
    ap = argparse.ArgumentParser(description="语料脱敏（幂等）")
    ap.add_argument("--dir", type=Path, default=Path("data/corpus_school"))
    ap.add_argument("--check", action="store_true", help="只扫描，不修改")
    args = ap.parse_args()

    if not args.dir.exists():
        sys.exit(f"目录不存在: {args.dir}")

    files = list(iter_md(args.dir))
    if not files:
        sys.exit(f"{args.dir} 下没有 .md 文件")

    changed = 0
    residual_hits: dict[str, int] = {k: 0 for k in RESIDUAL}
    scan_hits = {k: 0 for k in SCAN}
    scan_hits.update({label: 0 for _, label in SCAN_RE})
    scan_hits["邮箱本地名"] = 0

    for f in files:
        text = f.read_text(encoding="utf-8")
        if args.check:
            cur = text
        else:
            new = anonymize_text(text)
            if new != text:
                f.write_text(new, encoding="utf-8")
                changed += 1
            cur = new
        for k in SCAN:
            scan_hits[k] += cur.count(k)
        for pat, label in SCAN_RE:
            scan_hits[label] += len(pat.findall(cur))
        scan_hits["邮箱本地名"] += sum(1 for m in EMAIL_RE.findall(cur) if m != "xxx@")
        for k in RESIDUAL:
            residual_hits[k] += cur.count(k)

    mode = "检查" if args.check else "脱敏"
    print(f"[{mode}] 文件 {len(files)}，修改 {changed}")
    print("  源词残留（必须为 0）：" + "，".join(f"{k}={v}" for k, v in scan_hits.items()))
    print("  残余提示（不自动改，待定）：" + "，".join(f"{k}={v}" for k, v in residual_hits.items()))

    if any(scan_hits.values()):
        if args.check:
            print("  ✗ 有源词残留 —— 先运行脱敏（去掉 --check）")
        else:
            print("  ✗ 脱敏后仍有残留，检查规则是否覆盖")
        return 1
    print("  ✓ 源词清零")
    return 0


if __name__ == "__main__":
    sys.exit(main())
