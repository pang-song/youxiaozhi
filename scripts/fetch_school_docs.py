#!/usr/bin/env python3
"""抓取高校官网公开「业务流程 / 规章制度 / 服务指南」页面 → Markdown 语料。

语料源站点不写死在代码里（脱敏原则）：
  - 实际栏目配置从 `data/corpus_school/sources.local.json` 读取（gitignore，不入库）
  - 仓库只提供 `scripts/sources.example.json` 占位示例

纪律（不可违反）：
  - 只抓无需登录的公开页面；不碰任何登录系统（authserver / OA / 一站式服务大厅）
  - 排除含个人数据的公示 / 名单类页面
  - 每次请求间隔 >= DELAY 秒，礼貌抓取，可断点续跑（按 manifest 去重）
  - 抓取产物本地存储，入库前必须先过 scripts/anonymize_corpus.py 脱敏

仅用 Python 标准库；HTML→Markdown 用 pandoc，PDF 文本用 pdftotext。
用法：
  python3 scripts/fetch_school_docs.py --dry-run          # 只统计列表页
  python3 scripts/fetch_school_docs.py --only jwc_bsznxs  # 只抓一栏验证
  python3 scripts/fetch_school_docs.py                    # 全量
"""
import argparse
import json
import re
import subprocess
import sys
import time
import urllib.parse
from datetime import date
from pathlib import Path

DELAY = 1.0          # 请求间隔（秒）
MAX_LIST_PAGES = 12  # 单栏目最多翻页数（安全阀）
TIMEOUT = 20
UA = "KnowCache-CourseDemo/1.0 (course RAG corpus, local demo, polite crawler)"
OUT = Path("data/corpus_school")
MANIFEST = OUT / "manifest.jsonl"
SOURCES = OUT / "sources.local.json"

# 个人数据 / 低价值噪音标题（公示名单、获奖结果等）
NOISE = re.compile(r"公示|名单|获奖|中标|评选结果|比赛结果|拟推荐")

# 栏目配置从 sources.local.json 读取（真实站点地址不进仓库，脱敏）
# 结构: {"allowed_hosts": [...], "columns": [[目录名, 基址, 列表路径, 中文栏目名], ...]}
COLUMNS: list = []
ALLOWED_HOSTS: set = set()


def load_sources(path: Path) -> None:
    global COLUMNS, ALLOWED_HOSTS
    if not path.exists():
        sys.exit(
            f"缺少语料源配置: {path}\n"
            f"请复制 scripts/sources.example.json 到该路径并填入实际站点地址（此文件不入库）"
        )
    cfg = json.loads(path.read_text(encoding="utf-8"))
    COLUMNS = [tuple(c) for c in cfg["columns"]]
    ALLOWED_HOSTS = set(cfg["allowed_hosts"])

last_fetch = [0.0]


def fetch_bytes(url: str) -> bytes:
    """礼貌抓取：限速 + 重试。走 curl（本机验证过 TLS 握手稳定；urllib 会被间歇性掐握手）。"""
    wait = DELAY - (time.time() - last_fetch[0])
    if wait > 0:
        time.sleep(wait)
    last_fetch[0] = time.time()
    last_err = None
    for attempt in range(4):
        r = subprocess.run(
            ["curl", "-sfL", "--compressed", "-m", str(TIMEOUT), "-A", UA, url],
            capture_output=True,
        )
        if r.returncode == 0 and r.stdout:
            return r.stdout
        last_err = f"curl exit {r.returncode}"
        time.sleep(1.5 * (attempt + 1))
    raise RuntimeError(f"fetch failed: {url} ({last_err})")


def fetch(url: str) -> str:
    return fetch_bytes(url).decode("utf-8", errors="replace")


LINK_RE = re.compile(r"<a\b([^>]*)>(.*?)</a>", re.S | re.I)
HREF_RE = re.compile(r"""href=["']([^"']+)["']""", re.I)
TITLE_RE = re.compile(r"""title=["']([^"']+)["']""", re.I)
ALL_PAGES_RE = re.compile(r"all_pages[\">]+\s*(\d+)")


def parse_list(page_html: str, base: str) -> tuple[list[tuple[str, str]], int]:
    """提取 (文章URL, 标题) 和总页数。标题取 title 属性，缺省用锚点内文本。"""
    items = []
    for m in LINK_RE.finditer(page_html):
        attrs, inner = m.group(1), m.group(2)
        h = HREF_RE.search(attrs)
        if not h:
            continue
        url = urllib.parse.urljoin(base, h.group(1))
        if not url.endswith("/page.htm"):
            continue
        if urllib.parse.urlparse(url).hostname not in ALLOWED_HOSTS:
            continue
        t = TITLE_RE.search(attrs)
        title = t.group(1) if t else re.sub(r"<[^>]+>|\s+", " ", inner).strip()
        title = title.strip()
        if title:
            items.append((url, title))
    pm = ALL_PAGES_RE.search(page_html)
    pages = min(int(pm.group(1)), MAX_LIST_PAGES) if pm else 1
    return items, max(pages, 1)


def list_page_url(col_url: str, k: int) -> str:
    return col_url if k == 1 else col_url.replace("list.htm", f"list{k}.htm")


def slug_of(url: str) -> str:
    m = re.search(r"/(\d{4})/(\d{4})/(c\d+a\d+)/page\.htm$", urllib.parse.urlparse(url).path)
    if m:
        return f"{m.group(1)}_{m.group(2)}_{m.group(3)}"
    return re.sub(r"[^a-zA-Z0-9]+", "_", urllib.parse.urlparse(url).path).strip("_")[-60:]


def extract_article(page_html: str, fallback_title: str, url: str) -> tuple[str, str, str, list[str]]:
    """返回 (标题, 发布时间, 正文HTML, PDF列表)。"""
    seg_m = re.search(r"(?s)<div\b[^>]*class=[\"']article[\"'][^>]*>.*?<!--End\|\|content-->", page_html)
    seg = seg_m.group(0) if seg_m else page_html
    tm = re.search(r'<h1 class="arti_title">([^<]*)</h1>', seg)
    title = (tm.group(1).strip() if tm else "") or fallback_title
    pm = re.search(r"发布时间：\s*([\d.\-/]+)", seg)
    published = pm.group(1).strip() if pm else ""
    em = re.search(r'(?s)<div\b[^>]*class=["\']entry["\'][^>]*>(.*)$', seg)
    body = em.group(1) if em else seg
    pdfs = [urllib.parse.urljoin(url, p) for p in re.findall(r'pdfsrc="([^"]+\.pdf)"', body, re.I)]
    return title, published, body, pdfs


def html_to_md(body_html: str) -> str:
    body_html = re.sub(r"(?s)<script\b.*?</script>|<style\b.*?</style>", "", body_html)
    body_html = re.sub(r'<div[^>]*pdfsrc="[^"]*"[^>]*></div>', "", body_html)  # PDF 播放器占位，正文用 pdftotext
    r = subprocess.run(
        ["pandoc", "-f", "html", "-t", "gfm", "--wrap=none"],
        input=body_html, capture_output=True, text=True, timeout=60,
    )
    md = r.stdout
    md = re.sub(r"!\[\]\([^)]*\)", "", md)          # 去掉纯装饰图片引用
    # 清理 pandoc 透传的原始 HTML 标签（白名单，不含自动链接 https / mailto）
    md = re.sub(
        r"<*(?:</?(?:colgroup|span|strong|table|tbody|div|tr|td|img|br|col|p|a)"
        r"(?:\s+[^<>]*)?/?>)+",
        "", md,
    )
    md = re.sub(r"&nbsp;", " ", md)
    md = re.sub(r"\n{3,}", "\n\n", md).strip()
    return md


def pdf_to_text(pdf_url: str, slug: str, pdf_dir: Path) -> str:
    try:
        raw = fetch_bytes(pdf_url)
        pdf_dir.mkdir(parents=True, exist_ok=True)
        p = pdf_dir / (re.sub(r"[^a-zA-Z0-9]+", "_", pdf_url.split("/")[-1]) or f"{slug}.pdf")
        p.write_bytes(raw)
        r = subprocess.run(["pdftotext", "-layout", str(p), "-"], capture_output=True, text=True, timeout=60)
        return re.sub(r"\n{3,}", "\n\n", r.stdout).strip()
    except Exception as e:  # noqa: BLE001
        return f"（PDF 提取失败：{e}）"


def load_done() -> dict[str, dict]:
    done = {}
    if MANIFEST.exists():
        for line in MANIFEST.read_text(encoding="utf-8").splitlines():
            if line.strip():
                try:
                    rec = json.loads(line)
                    done[rec["slug"]] = rec
                except json.JSONDecodeError:
                    continue
    return done


def main() -> int:
    global DELAY
    ap = argparse.ArgumentParser(description="抓取高校公开流程语料")
    ap.add_argument("--dry-run", action="store_true", help="只抓列表页统计，不抓文章")
    ap.add_argument("--only", help="只跑指定栏目目录名，如 jwc_bsznxs")
    ap.add_argument("--delay", type=float, default=DELAY)
    ap.add_argument("--sources", type=Path, default=SOURCES, help="栏目配置 JSON（默认 data/corpus_school/sources.local.json）")
    args = ap.parse_args()

    DELAY = args.delay
    load_sources(args.sources)

    OUT.mkdir(parents=True, exist_ok=True)
    done = load_done()
    stats = {"ok": 0, "thin": 0, "noise": 0, "error": 0, "dup": 0, "chars": 0}

    with MANIFEST.open("a", encoding="utf-8") as mf:
        for colslug, base, path, colname in COLUMNS:
            if args.only and colslug != args.only:
                continue
            col_url = base + path
            try:
                page = fetch(list_page_url(col_url, 1))
            except Exception as e:  # noqa: BLE001
                print(f"[list-error] {colslug}: {e}", file=sys.stderr)
                continue
            items, npages = parse_list(page, base)
            for k in range(2, npages + 1):
                try:
                    more, _ = parse_list(fetch(list_page_url(col_url, k)), base)
                    items.extend(more)
                except Exception as e:  # noqa: BLE001
                    print(f"[list-error] {colslug} p{k}: {e}", file=sys.stderr)
            # 去重（保持顺序）
            seen, uniq = set(), []
            for u, t in items:
                if u not in seen:
                    seen.add(u)
                    uniq.append((u, t))
            if args.dry_run:
                n_noise = sum(1 for _, t in uniq if NOISE.search(t))
                print(f"{colslug:16s} {colname:14s} pages={npages:2d} links={len(uniq):3d} noise={n_noise}")
                continue

            col_dir = OUT / colslug
            col_dir.mkdir(parents=True, exist_ok=True)
            n_new = 0
            for url, ltitle in uniq:
                slug = slug_of(url)
                if slug in done:
                    stats["dup"] += 1
                    continue
                if NOISE.search(ltitle):
                    stats["noise"] += 1
                    done[slug] = {"slug": slug, "status": "noise"}
                    mf.write(json.dumps(done[slug], ensure_ascii=False) + "\n")
                    continue
                try:
                    page_html = fetch(url)
                    title, published, body, pdfs = extract_article(page_html, ltitle, url)
                    md = html_to_md(body)
                    pdf_text = ""
                    if pdfs:
                        parts = [pdf_to_text(p, slug, OUT / "_pdf") for p in pdfs]
                        pdf_text = "\n\n".join(p for p in parts if p)
                    full_md = md + ("\n\n" + pdf_text if pdf_text else "")
                    status = "ok" if len(full_md.strip()) >= 80 else "thin"
                    header = (
                        "---\n"
                        f"title: {json.dumps(title, ensure_ascii=False)}\n"
                        f"url: {json.dumps(url, ensure_ascii=False)}\n"
                        f"column: {json.dumps(colname, ensure_ascii=False)}\n"
                        f"site: {base.split('//')[1]}\n"
                        f"published: {published}\n"
                        f"fetched: {date.today().isoformat()}\n"
                        f"pdfs: {json.dumps(pdfs, ensure_ascii=False)}\n"
                        "---\n\n"
                    )
                    out_path = col_dir / f"{slug}.md"
                    out_path.write_text(header + f"# {title}\n\n" + full_md + "\n", encoding="utf-8")
                    rec = {"slug": slug, "status": status, "url": url, "title": title,
                           "column": colname, "file": str(out_path), "chars": len(full_md)}
                    done[slug] = rec
                    mf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    mf.flush()
                    stats[status] += 1
                    stats["chars"] += len(full_md)
                    n_new += 1
                except Exception as e:  # noqa: BLE001
                    stats["error"] += 1
                    rec = {"slug": slug, "status": "error", "url": url, "err": str(e)[:200]}
                    done[slug] = rec
                    mf.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    print(f"[error] {url}: {e}", file=sys.stderr)
            print(f"{colslug:16s} {colname:14s} new={n_new}")

    total = sum(v for k, v in stats.items() if k != "chars")
    print(f"\n完成：新增 {stats['ok'] + stats['thin']}（ok={stats['ok']} thin={stats['thin']}），"
          f"跳过噪音 {stats['noise']}，重复 {stats['dup']}，错误 {stats['error']}，"
          f"累计文本 {stats['chars']} 字")
    return 0


if __name__ == "__main__":
    sys.exit(main())
