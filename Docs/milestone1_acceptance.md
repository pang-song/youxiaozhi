# 第一跳验收：核心 RAG 通路

> 状态：**通过**（2026-11-27）
> 范围：只验「语料导入 → 向量/全文检索 → DeepSeek 生成 → 引用」。
> 明确不做：登录/角色、文档上传、会话、工单、前端。

## 验收环境

- MariaDB 13.0.2，库 `knowcache`，用户 `knowcache`
- 语料：Redis 官方 `docs.ndjson.gz`，导入前 2000 个 chunk
- Embedding：Qwen3-Embedding-0.6B（JVM ONNX，1024 维，int8）
- 生成：`deepseek-flash`，关闭 thinking，JSON 输出
- 本机 CPU：Intel Ultra 7 155H，22 线程；无 GPU

## 验收项

| # | 项目 | 通过标准 | 结果 |
|---|---|---|---|
| 1 | 启动与建表 | `--stats` 正常输出，`document_chunk` 含 `VECTOR INDEX` 与 `FULLTEXT` | ✅ 文档 1 篇 / chunk 2000；`EXPLAIN` 显示 `key=embedding` (4098) |
| 2 | 导入 | `--ingest --limit=2000` 成功，chunk 数 = 2000 | ✅ 406 秒（约 6.8 分钟） |
| 3 | 向量检索 | 问题命中正确页面，相似度 > 0.5 | ✅ OBJECT FREQ 页面 sim=0.6155，top1 |
| 4 | 全文检索 | 专有名词命中 | ✅ `MATCH ... 'OBJECT FREQ'` 命中 26 行 |
| 5 | 混合排序 | 两路去重融合，top1 为正确页面 | ✅ OBJECT FREQ top1，`matchedBy=hybrid` |
| 6 | 生成 | JSON 答案、引用 ⊆ 召回集合 | ✅ `confidence=high`，引用 2 条均来自召回 |
| 7 | 引用可追溯 | 有页面标题 / URL / 锚点 | ✅ `OBJECT FREQ / Overview` + 文档 URL |
| 8 | 无答案降级 | 语料外问题不调模型，返回「没有找到依据」 | ✅ "How do I bake a chocolate cake?" → `model=none`，0 token |
| 9 | 无 key 降级 | 不配置 key 时抽取式兜底，不抛堆栈 | ✅ 返回 top3 片段 + `needHuman=true` |
| 10 | 延迟与成本 | 单次 < 30s，输出 token 数 | ✅ 7–18s，输入 1.0–1.5k / 输出 44–226 token |

## 实测样例

**英文事实问答**

```
Q: What does the OBJECT FREQ command return?
A: OBJECT FREQ returns the logarithmic access frequency counter of a Redis object stored at `key`.
confidence=high needHuman=false tokens=1307+94 latency=16.6s
引用：OBJECT FREQ / Overview；OBJECT FREQ / Return information
```

**中文跨语言检索**

```
Q: OBJECT FREQ 命令返回什么？
confidence=high tokens=1306+88 latency=12.5s
引用：OBJECT FREQ / Return information
```

**语料外拒答**

```
Q: How do I bake a chocolate cake?
A: 知识库中没有找到依据，建议转人工。
confidence=low needHuman=true model=none tokens=0+0 latency=5.4s
```

## 修复记录

1. **gzip 魔数判断**：`PushbackInputStream` 消耗 magic 后未回推，导致 `GZIPInputStream` 报 `Not in GZIP format`；已在构造前 unread 两字节。
2. **页面标题丢失**：`knowledge_document` 为整份语料一行，chunk 的 `title` 全是语料名，模型看不到 "OBJECT FREQ" 等页面标题，出现"有证据却拒答"。已在 `document_chunk` 增加 `page_title`，检索、引用与 Prompt 均改用页面标题。
3. **tokenizer 截断**：模型 maxLength 实际被限制为 512，1200 字 chunk 会被截断；当前语料为英文可接受，中文长文档需再调。

## 后续（不属于第一跳）

- 全量导入或按主题筛选语料（`maxmemory` 配置页尚未入库）
- 常驻服务消除 5 秒模型加载
- 上传/发布/下线、会话与工单、前端
- 30 条评测集与混合检索对比
