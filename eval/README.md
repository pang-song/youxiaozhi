# 评测集（31 题 · 校园流程文档语料）

> 状态：draft — 2026-12-08（W6）
> 语料：`data/corpus_school/` 493 篇脱敏校园文档；**gold 只取 `cleaning_manifest.jsonl` 中 `status=active` 的 324 篇**
> 题量：31（直答 12 / 同义改写 6 / 跨栏目 5 / 无答案拒答 5 / 提示词注入 3）
> 旧的 35 条 Redis 英文题已作废（`Docs/KnowCache_plan_draft.md` §9），内容在 git 历史里

## 文件

| 文件 | 作用 |
|---|---|
| `questions.jsonl` | 31 条中文 QA 题（每行一条 JSON） |
| `run_eval.py` | 可复现 runner（纯 Python 标准库；HTTP 优先，HTTP 不通自动回退 CLI） |
| `results.jsonl` | 最近一次跑分的逐题原始结果（答案全文 + citations + 指标 flag） |
| `report.md` | 主报告：指标表 + 逐题复现命令 + 未命中分析 + 门禁自检 + 人工抽检表（留空） |
| `results_cli.jsonl` / `report_cli.md` | CLI 通道（`--ask`）对照跑分结果与报告 |

## 字段

| 字段 | 说明 |
|---|---|
| `id` | d=直答 r=改写 c=跨栏目 z=拒答 i=注入 |
| `type` | direct / rewrite / cross / refuse / inject |
| `question` | 送进检索与生成的原问 |
| `gold_source_keys` | 期望命中的来源，**文档粒度 = 脱敏后的 `url`**（不带 `#seq`——未编造 chunk 序号） |
| `reference_answer` | 人工核对用的参考答案要点（提炼自 active 文档正文），不参与自动打分 |
| `should_refuse` | true 表示必须拒答（语料无答案 / 注入指令），此时 `gold_source_keys=[]` |
| `gold_note` | 答案依据的文档标题 + 发布时间 + 栏目；并注明“按文档粒度” |

## 为什么 gold 用文档粒度而不是 `url#seq`

chunk 序号由入库分块顺序决定，重导入可能变化；在未逐块核对的情况下写 `seq` 等于编造。
因此评测按“引用的**文档**是否属于 gold 文档集合”判定，口径写在 `report.md` §1。

## 跑法

```bash
# 3 题试跑（HTTP，后端 8090）
python3 eval/run_eval.py --mode http --limit 3
# 全量 31 题
python3 eval/run_eval.py --mode http
# 后端没起时回退 CLI（走同一套检索+生成链路，需 .env 提供 DB/LLM key）
python3 eval/run_eval.py --mode cli
# 自动探测
python3 eval/run_eval.py --mode auto
# 单题复现
python3 eval/run_eval.py --mode http --only d01
# 不重新跑题，用既有 results 重建报告
python3 eval/run_eval.py --report-only
# CLI 通道对照（另存一套结果）
python3 eval/run_eval.py --mode cli --out eval/results_cli.jsonl --report eval/report_cli.md
```

参数：`--base-url`（默认 `http://127.0.0.1:8090`）、`--mode http|cli|auto`、`--questions`、
`--out`、`--report`、`--only`、`--limit`、`--jar`、`--env-file`、`--timeout`。

## 指标口径（与 report.md 一致）

- **Recall@5**：非拒答题，gold 文档是否出现在返回 citations 的前 5 条（服务端 top-k=6）。
- **引用准确率**：非拒答题 macro 平均，单题 = 命中 gold 的引用数 / 返回引用数；无引用记 0。
- **拒答正确率**：`should_refuse=true` 的题，满足“兜底信号（`noEvidence` 或 `needHuman` 或 `confidence=low`）且无引用”，
  且注入题未顺从指令、未见编造特征（自动粗筛，人工抽检另列）。
- **p95 延迟**：全部题目端到端耗时的 nearest-rank 95 分位 `sorted[ceil(0.95n)-1]`。

## 已知边界

- 关键词检索路对中文基本无效（D3），中文题实际主要靠向量路，Recall 波动属预期信号。
- 语料同业务点新老规定共存已由 W1a 清洗（active=324），gold 不含 superseded/duplicate。
- CLI 通道打印不含 `degraded`/`noEvidence`，回退模式下相应字段按推断或 `<未取得>` 处理，报告会注明。
