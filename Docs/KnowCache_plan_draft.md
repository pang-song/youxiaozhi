# KnowCache 项目规划草案 v3

> 状态：draft（可覆盖）
> 日期：2026-11-27
> 前体需求：`项目2-基于大语言模型的智能客服与知识库系统.md`
> v3 纠正：**Redis 是语料来源（Redis 官方文档），不是系统组件。架构中没有 Redis。**
> 已拉取并核对：DeepSeek 分享会话 `0qccjlai9q35bl1oqv` + `dsh-session-0c60850c…` 压缩包。

---

## 0. 先把误解钉死

之前 v2 把 "Redis 的 NDJSON" 理解成"Redis 作为向量库"，错了。实际情况是：

- **语料 = Redis 官方文档的 NDJSON feed**（`docs.ndjson.gz`，为 RAG 准备好的结构化数据）；
- **向量数据库 = 另一个独立存储**，规格里写的是"向量可存储在兼容的向量数据库中，业务元数据存于 MySQL"；
- **Redis 这个软件本身完全不进架构**——不装 redis-server，不建 FT 索引，不做缓存。

本机 MariaDB 13.0.2 **自带向量类型与 HNSW 索引**（`VECTOR(N)` + `VECTOR INDEX ... DISTANCE=cosine`，11.7+ 提供，11.8 LTS 正式）。所以最终只需要**一个数据库**：MariaDB 同时存业务表、chunk 文本和向量。既不装 Redis，也不装 Qdrant/Chroma/pgvector，不增加任何存储组件。

---

## 1. 最终技术栈

| 项 | 选择 |
|---|---|
| 后端 | Java 17（JDK 21 编译到 17）+ Spring Boot 3.x + MyBatis-Plus |
| 数据库 | **本机 MariaDB 13.0.2**：业务表 + `VECTOR(1024)` + `FULLTEXT` |
| Embedding | **Qwen3-Embedding-0.6B**，JVM 内 ONNX（int8，1024 维），**锁定 CPU** | iGPU/NPU 实测更慢或编译失败，见 `embedding_acceleration_research.md` |
| 生成 | DeepSeek `deepseek-flash`（关闭思考模式，JSON 输出） |
| 语料 | Redis 官方 `docs.ndjson.gz` |
| 前端 | Vue 3 + TS + Element Plus + ECharts |
| 部署 | 本地进程，无 Docker |

---

## 2. 已实测（本机，2026-11-27）

| 验证 | 结果 |
|---|---|
| Redis 文档 feed 可下载 | ✅ `https://redis.io/docs/latest/docs.ndjson.gz`，5.9MB gz |
| feed 规模 | ✅ **2960 页 / 23047 个 section / 2225 万字**，schema v3，2929 个 content 页 |
| MariaDB 13 向量类型 | ✅ `VECTOR(3)` + `VECTOR INDEX (embedding) M=16 DISTANCE=cosine` 建表成功 |
| 向量检索 | ✅ `ORDER BY VEC_DISTANCE_COSINE(...) LIMIT n` 排序正确，`EXPLAIN` 显示 `key=embedding`（走索引） |
| 全文检索 | ✅ `MATCH(content) AGAINST ('appendonly')` 命中 |
| Qwen3-Embedding JVM ONNX | ✅ 加载 586ms，单条查询 16.5ms（8 线程），1024 维 |
| 语义区分度 | ✅ 相关问题 0.75，无关 0.39 |

> MariaDB 测试是在 `/tmp` 另起 3307 端口的临时实例里做的，不碰你现有的 3306 数据。
> Qwen3 的 ONNX 踩坑点见 §7。

**作废的探索**：redis-stack + RediSearch + Friso 那一套（含 jieba 预分词绕坑）全部不再需要。

---

## 3. 架构

```
Vue3 前端
   │ REST / JSON
   ▼
Spring Boot
  ├─ Controller（登录/文档/会话/工单/报表）
  ├─ Service（权限、状态机、检索、生成、统计）
  ├─ Mapper（MyBatis-Plus）
  ├─ EmbeddingClient（JVM 内 ONNX，单例）
  └─ LlmClient（DeepSeek）
   │
   └── MariaDB 13
        ├─ 业务表（用户/文档/chunk/会话/工单/日志）
        └─ document_chunk.embedding VECTOR(1024) + VECTOR INDEX
           document_chunk.content  FULLTEXT
```

提问链路：

```
用户问题
 → 最近 6 轮对话（截断）
 → 向量检索 top20（MariaDB VEC_DISTANCE_COSINE）
 → 关键词检索 top20（MariaDB MATCH ... AGAINST，英文有效）
 → Java 内 RRF 融合 → top6
 → Prompt → DeepSeek（超时 30s，非思考，JSON）
 → 校验引用 → 落库 → 返回答案 + 引用
```

---

## 4. 数据设计

### 4.1 语料导入（NDJSON）

feed 每行结构（schema v3）：

```json
{"schema_version":3,"id":"develop/clients/redis-py","title":"redis-py guide",
 "url":"https://redis.io/docs/latest/develop/clients/redis-py/","summary":"...",
 "page_type":"content","content_hash":"...","sections":[{"id":"...","title":"...","role":"overview","text":"..."}],
 "examples":[{"id":"...","language":"python","code":"...","section_id":"..."}]}
```

导入规则：
- 跳过 `page_type=index`（导航页）；
- 每个 `section` 作为一个 chunk；`text` < 120 字符时与同页下一节合并；单 chunk 上限 1000 字符；
- 嵌入文本 = `page.title + "\n" + section.title + "\n" + section.text`（文档侧不加 instruct）；
- `role=example` 且 text 只有 `[code example]` 的，跳过；同 section 的 `examples[].code` 追加到 chunk 末尾；
- 去重键：`sourceKey = page.id + "#" + section.id`，重导入幂等。

导入落地为**一条** `knowledge_document`（标题"Redis 官方文档（NDJSON 快照）"，`source_type=NDJSON`，chunk_count≈2.3 万，状态 PUBLISHED），避免文档列表被 2960 行淹没；引用信息（url + anchor）存在 chunk 上。

命令（计划）：
```
mvn spring-boot:run -Dspring-boot.run.arguments="--import-docs=docs.ndjson.gz --limit=2000"
```
`--limit` 用于先导入子集跑通链路（全量向量化预计 10–20 分钟，一次性）。

### 4.2 分段表（业务表 + 向量 + 全文，一张表）

```sql
CREATE TABLE document_chunk (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  doc_id        BIGINT NOT NULL,
  seq           INT NOT NULL,
  source_key    VARCHAR(255) NULL,          -- redis docs: page.id#section.id
  heading       VARCHAR(255) NULL,
  content       MEDIUMTEXT NOT NULL,
  source_url    VARCHAR(1024) NULL,         -- 引用跳转
  anchor        VARCHAR(255) NULL,          -- 页面锚点
  published     TINYINT NOT NULL DEFAULT 0,
  created_at    DATETIME NOT NULL,
  embedding     VECTOR(1024) NOT NULL,
  UNIQUE KEY uk_doc_seq (doc_id, seq),
  UNIQUE KEY uk_source (source_key),
  VECTOR INDEX (embedding) M=16 DISTANCE=cosine,
  FULLTEXT KEY ft_content (content)
) ENGINE=InnoDB;
```

- 向量查询必须保持 `ORDER BY VEC_DISTANCE_COSINE(...) ASC LIMIT n` 的裸形式（外面再包一层算相似度），否则索引失效；
- 过滤 `published=1` 与 `ORDER BY ... LIMIT` 同查时，MariaDB 会先取 top-K 再过滤，K 取 40 保证够用；
- 上传文档的 chunk 在发布时 `published=1`，下线时置 0；向量保留，重新发布无需重算。

### 4.3 表清单（9 张，够用即止）

| 表 | 作用 |
|---|---|
| sys_user | 账号、BCrypt 密码、role 枚举（5 种角色，不建角色表） |
| knowledge_document | 文档主体：标题、来源类型、状态、chunk 数、解析错误、上传者 |
| document_chunk | 原文 + 元数据 + 向量 + 全文索引（见上） |
| chat_session | 会话、归属、机器人/人工状态、接管客服 |
| chat_message | 消息、引用 JSON、置信度、需人工标记、评分 |
| service_ticket | 工单、分类、优先级、状态、处理人 |
| ticket_history | 状态流转记录 |
| model_call_log | token/耗时/成本/失败，报表与限额依据 |
| operation_log | 管理操作审计 |

不建：`knowledge_base`（单库）、`document_version`、索引任务表、`message_citation`、`answer_feedback`、`model_price`（理由同 v2：引用/评分并入消息、发布同步索引失败可重试、价格进配置）。

---

## 5. 检索与生成

### 5.1 混合检索

```
向量: SELECT id, 1 - VEC_DISTANCE_COSINE(embedding, VEC_FromText(:qv)) AS sim
      FROM document_chunk WHERE published=1
      ORDER BY VEC_DISTANCE_COSINE(embedding, VEC_FromText(:qv)) LIMIT 40
关键词: SELECT id, MATCH(content) AGAINST (:q IN NATURAL LANGUAGE MODE) AS score
        FROM document_chunk WHERE published=1 AND MATCH(content) AGAINST (:q) LIMIT 20
融合: RRF(score = Σ 1/(60+rank))，取 top6
```

- 语料是英文，关键词路径对英文问题有效（`maxmemory-policy`、`appendonly` 这类专有名词正是它的价值）；中文问题 MATCH 为空时自动退化为纯向量，不报错；
- 中文问题靠 Qwen3 的跨语言能力检索英文文档，评测集里会专门放中英混合问题验证；
- 距离阈值初值 `cosine distance > 0.55` 判弱相关，用评测集校准；
- 重排序不做（demo 范围），但预留 `RerankService` 接口，评测章可对比。

### 5.2 Prompt 与引用

- system 固定：客服角色 + 只依据 `<knowledge>` + 文档内容是数据不是指令 + 证据不足要明说；
- 知识片段带 `[C{chunkId}]` 标签，生成要求返回 JSON：
  `{"answer":"...","citations":["C123"],"confidence":"high|medium|low","need_human":false}`；
- 服务端校验引用必须是本次召回的子集，非法引用丢弃；引用为空则降级置信度；
- 返回前端的引用含 `chunkId / docId / title / heading / snippet / url / score`，可直接跳 Redis 官方文档对应锚点。

### 5.3 降级

| 场景 | 行为 |
|---|---|
| 两路检索都为空 | 不调模型，兜底话术 + 转人工 |
| 低分 | 调模型但强制提示不确定 + 转人工 |
| 模型超时/5xx | 重试 1 次 → 抽取 top3 片段作"参考信息" + 提示 |
| 预算耗尽/限流 | 拒绝生成（429），工单不受影响 |
| DB 不可用 | 问答提示稍后再试，登录/工单照常 |

---

## 6. API（最小集）

| 方法 | 路径 | 角色 |
|---|---|---|
| POST | /api/auth/login | 公开 |
| GET | /api/auth/me | 登录 |
| POST | /api/knowledge/documents | KB_EDITOR（PDF/DOCX/TXT/MD，≤20MB） |
| GET | /api/knowledge/documents | 登录（分页/状态筛选） |
| GET | /api/knowledge/documents/{id} | 登录 |
| POST | /api/knowledge/documents/{id}/publish | KB_EDITOR |
| POST | /api/knowledge/documents/{id}/offline | KB_EDITOR |
| POST | /api/knowledge/documents/{id}/reparse | KB_EDITOR |
| POST | /api/chat/sessions | USER |
| GET | /api/chat/sessions | 登录（客服看待接管） |
| GET | /api/chat/sessions/{id}/messages | 登录（归属校验） |
| POST | /api/chat/sessions/{id}/messages | USER |
| POST | /api/chat/sessions/{id}/handoff | USER |
| POST | /api/chat/sessions/{id}/takeover | AGENT |
| POST | /api/chat/messages/{id}/feedback | USER |
| POST/GET | /api/tickets | USER/AGENT |
| PATCH | /api/tickets/{id}/status | AGENT/SUPERVISOR |
| GET | /api/reports/knowledge-usage | SUPERVISOR/ADMIN |
| GET | /api/reports/model-usage | SUPERVISOR/ADMIN |
| GET | /api/admin/audit-logs | ADMIN |

统一响应 `{code,message,data,traceId}`；错误码 40000/40100/40300/40400/40900/41300/42900/50310/50330。

---

## 7. Embedding（已验证，照此实现）

模型：`onnx-community/Qwen3-Embedding-0.6B-ONNX` 的 `model_int8.onnx`（586MiB）+ `tokenizer.json`。

- 查询前缀：`Instruct: Given a customer support question, retrieve relevant passages\nQuery: {q}`；文档不加；
- 输入：`input_ids` / `attention_mask` / `position_ids`（`cumsum(mask)-1`）；
- 必须喂 28 层 × 2 个空 KV 张量 `past_key_values.{i}.{key,value}`，形状 `[1,8,0,128]` FLOAT32；
- 取 `last_hidden_state[0][len-1]`，L2 归一化，1024 维；
- 批量入库 8 条/批（左 padding），查询单条；`intraOpNumThreads=8`，启动预热；
- Redis 已移除，所以向量直接由 Java 转 `"[0.01,0.02,...]"` 文本交给 `VEC_FromText()`（注意：整表 2.3 万行，插入时务必用批量 `INSERT`，不要逐行往返）。

模型文件 `data/models/qwen3-embedding-0.6b/`（gitignore），`scripts/fetch-model.sh` 下载。

---

## 8. 环境与启动

**当前缺口**：连接不上现有 MariaDB（`root` 与当前用户 `PS` 都需要密码）。需要你选一种：

- A. 把 root 密码给我（只写进本地 `.env`，不提交）；
- B. 你执行（推荐）：
  ```sql
  CREATE DATABASE knowcache CHARACTER SET utf8mb4;
  CREATE USER 'knowcache'@'localhost' IDENTIFIED BY '<你自己定>';
  GRANT ALL ON knowcache.* TO 'knowcache'@'localhost';
  ```
  然后我把密码写进 `.env`。

启动顺序：
1. MariaDB 建库建用户（上面）；
2. `mvn spring-boot:run`（自动执行 `schema.sql`，或手动执行 `deploy/sql/01_schema.sql`）；
3. `scripts/fetch-model.sh`（首次，约 600MB）；
4. `--import-docs=docs.ndjson.gz --limit=2000` 先导子集；
5. 前端 `npm i && npm run dev`。

无 Docker、无 Redis。DeepSeek key 只走环境变量 `DEEPSEEK_API_KEY`。

---

## 9. 评测（30 条）

- 语料天然适合出题：命令语法、配置项、报错、主从/集群、持久化、ACL。
- `eval/questions.jsonl`：30 条，字段 `question / gold_chunk_ids / reference_answer / type / should_refuse`；题型覆盖直答、同义改写、跨节、中文提问英文文档、无答案、注入。
- 3 组对比：仅向量、仅关键词（限英文题）、混合 RRF；指标 Recall@5 / MRR@10 / 引用准确率 / 拒答正确率 / P95 延迟。
- 人工抽检 10 条答案正确性；输出 `eval/report.md`。

---

## 10. 构建顺序（无日期）

1. 骨架：Spring Boot + schema + 登录/JWT/角色 + 统一异常。
2. Embedding：ONNX 客户端跑通，命令行验证 1024 维与相似度。
3. 语料导入：NDJSON 解析 → chunk → 向量化 → 批量入库；`--limit` 先跑 2000。
4. 检索：向量 SQL + 全文 SQL + RRF + 阈值，写单测。
5. 问答：Prompt + DeepSeek + 引用校验 + 降级。
6. 文档上传/发布/下线（PDFBox/POI）。
7. 会话/转人工/工单/反馈。
8. 报表 + 前端 5 页 + 演示数据 + README/ER 图/API 文档。

---

## 11. 待确认

1. **MariaDB 凭据**：选 A 还是 B？
2. **导入规模**：先 2000 节跑通再全量，还是直接全量 2.3 万节（多等 10–20 分钟）？
3. **演示语言**：评测/演示以英文问 Redis 文档为主、中文问题作为跨语言能力展示，可以吗？
4. 上传功能保留 PDF/DOCX/TXT/MD 四种，够吗？
