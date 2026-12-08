# 优小智 · 校园智能客服与知识库系统

> 课程演示项目 —— 基于大语言模型的智能客服与知识库系统（交付要求「项目 2」）

**优小智**是一个面向校园场景的智能客服与知识库系统：知识库可管理（上传 / 发布 / 下线 / 重解析）、
回答可追溯（每条答案带 chunk 级引用与发布时间）、低置信或超时问题可一键转人工并沉淀为工单。
与只提供问答的通用助手相比，优小智的差异化在于 **知识治理 + 可引用 + 人机协同工单闭环**。

![登录页](docs/screenshots/01-登录页.png)
![智能问答（含引用）](docs/screenshots/02-智能问答-含引用.png)
![数据看板](docs/screenshots/03-数据看板.png)

---

## 1. 技术栈与架构

### 1.1 技术栈

| 层 | 选型 | 说明 |
|---|---|---|
| 后端框架 | **Spring Boot 3.5.16**（`pom.xml` parent） | Java 17，Maven 构建 |
| 数据库 | **MariaDB 13**（本机 127.0.0.1:3306） | 单库 `knowcache`：**原生向量索引（VECTOR / VECTOR INDEX）+ FULLTEXT** 双路检索 |
| 向量模型 | **Qwen3-Embedding-0.6B**（ONNX，JVM 内本地 CPU 推理，1024 维） | 无 GPU；模型目录 `data/models/qwen3-embedding-0.6b/` |
| 大模型 | **DeepSeek**（默认 `deepseek-flash`） | API Key 只放 `.env`；超时/失败走抽取式降级 |
| 前端 | **Vue 3 + TypeScript + Element Plus + Vite** | `frontend/`，dev 代理 `/api` → `:8090` |
| 认证鉴权 | JWT（HS256，过期 2h）+ BCrypt + 注解式角色校验 | 五角色：`ADMIN / KB_EDITOR / AGENT / USER / SUPERVISOR` |

### 1.2 总体架构（一页）

```
浏览器 (Vue3 + Element Plus, :5173)
   │  /api  代理
   ▼
Spring Boot 后端 (:8090)
   ├─ controller/   统一响应 {code,message,data,traceId}、错误码、分页
   ├─ security/     JWT 签发校验 + 角色拦截（越权 → 403 / 40300）
   ├─ service/      会话·消息·文档·工单状态机·报表·审计
   ├─ parser/       TXT/MD 直读、PDF(PDFBox) 解析、分块（≤1000 字，标题路径入块）
   ├─ rag/          分块入库 → 向量化 → 混合检索（向量 top-K + RRF）
   │                → 提示词构建（注入防护分隔）→ LLM 生成 → 引用校验 → 降级兜底
   ├─ llm/          DeepSeek 客户端、故障注入开关、model_call_log 采集
   └─ cli/          --import-corpus / --ask / --search / --stats（不占 8090）
   ▼
MariaDB 13 (127.0.0.1:3306, 库 knowcache)
   ├─ knowledge_document / document_chunk（向量 + FULLTEXT + 清洗字段）
   ├─ sys_user / chat_session / chat_message / service_ticket / ticket_history
   └─ model_call_log / operation_log
```

**问答数据流**：文档 → 分块 → ONNX 向量化入库（仅 `PUBLISHED` 参与检索）
→ 用户提问 → 向量召回（`vector-candidates=100`）+ 关键词召回 → RRF 融合 top6
→ DeepSeek 生成（用户输入与知识内容分隔、标注"数据非指令"）→ 引用四要素校验（chunkId/标题/URL/片段/发布时间）
→ 返回答案 + 引用 + 置信度；无检索 / 超时 / 低置信分别走兜底话术、抽取式降级、转人工提示。

接口契约见 `docs/api-contract.json`（**契约 v1.2：24 个业务端点 + 1 个故障注入查询口 = 25 条端点记录**）。

---

## 2. 环境前置

| 依赖 | 版本要求 | 本机实测 | 检查命令 |
|---|---|---|---|
| JDK | 17+ | 17/21 | `java -version` |
| Maven | 3.6+ | 3.x | `mvn -v` |
| Node | **20.19+ / 22.12+**（Vite 8 要求） | Node 26 / npm 12 | `node -v && npm -v` |
| MariaDB | 13（需支持 `VECTOR` / `VECTOR INDEX`） | 13.0.2 | `mariadb --version` |
| 磁盘 | 模型约 600MB + 语料约 600 万字符 | — | `df -h .` |

**数据库账号与口令**：库 `knowcache` 与用户已建好，凭据写在仓库根目录 **`.env`（权限 600）**。
本 README **不写任何真实口令** —— 一律见 `.env`（模板见 `.env.example`）。

```bash
ls -l .env        # 应为 -rw------- ；若不是：chmod 600 .env
```

> `.env` 含 `DB_USER` / `DB_PASSWORD` / `DEEPSEEK_API_KEY` / `EMBEDDING_THREADS` 等，
> 已被 `.gitignore` 忽略，**禁止提交、禁止写进任何交付材料**。

---

## 3. 从零到可演示（目标 ≤ 10 分钟）

> **计时口径（G7）**：从"数据库已建（库+用户已存在）且语料已入库"到"可登录、可问答、可演示"，
> 走 ① → ④ → ⑥，目标 **≤ 10 分钟**。步骤 ⑤ 只在**全新库首次灌语料**时需要，耗时另计。
> 端到端实测：**10.6 秒**（2026-12-08 19:52 G7 冷复跑：建表 0.02 s + 后端就绪 2.1 s + 前端就绪 1.0 s + 登录 0.18 s + 首条问答 7.3 s（含 embedding 模型预热 5.8 s）；
> 预热后问答约 **1.9 s**，全流程 **≈5.4 s**）。目标 ≤ 10 分钟，**实际约为目标的 1/57**。

### ① 建表 + 种子账号（幂等，约 2 秒）

```bash
cd /path/to/KnowCache
set -a; . ./.env; set +a
mariadb -h127.0.0.1 -u"$DB_USER" -p"$DB_PASSWORD" knowcache < src/main/resources/schema.sql
```

- 全脚本幂等（`CREATE TABLE IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS` / `INSERT IGNORE`），可重复执行。
- 含 **5 角色种子账号**（见 ④）。后端启动时也会自动执行同一份 schema（`spring.sql.init.mode=always`），
  手动执行用于从零建表与核对。

### ② 启动后端（端口 **8090**）

```bash
set -a; . ./.env; set +a
mvn -q spring-boot:run
```

- **端口 8090**（8080 被本机既有服务占用，已裁决改 8090；可用 `SERVER_PORT` 覆盖）。
- 首次启动会**编译**，需等待日志出现 `Started KnowCacheApplication`；ONNX embedding 模型**不在此时加载**，
  而是在**首次问答时懒加载约 5.8 s**（`OnnxEmbeddingClient.ensureInitialized()` 只在 embedQuery/embedDocuments 内调用），不阻塞启动。
- 健康检查：`curl -s http://127.0.0.1:8090/api/auth/me` → 应返回 `40100`（未登录），说明服务已就绪。
- 启动耗时：**已构建 jar 冷启动就绪 2.1 s**（19:52 G7 实测，`java -jar` → HTTP 就绪）；`mvn spring-boot:run` 含增量编译通常 **30–90 s**，干净仓库首次构建另计（构建产物 `target/` 不入库）。embedding 模型在**首次问答时**懒加载（约 5.8 s），不阻塞启动。

### ③ 启动前端

```bash
cd frontend && npm i && npm run dev
```

- 打开 <http://localhost:5173>（**vite dev 只监听 IPv6 的 `localhost`，`127.0.0.1:5173` 不通**），
  dev server 已配置代理 `/api` → `http://127.0.0.1:8090`。
- 依赖安装慢时：`npm config set registry https://registry.npmmirror.com` 后重试。
- 备选（静态形态）：`cd frontend && npm run build` 生成 `dist/`，再执行 `npm run preview`
  （已核对 2026-12-08：`frontend/vite.config.ts` 内置 `preview` 服务 `:4173` 且带 `/api` → `:8090` 代理；
  后端本身不托管 `dist`，无需另配静态服务器与反向代理）。

### ④ 登录（5 个演示账号，密码统一 `demo1234`）

| 用户名 | 角色 | 昵称 | 能做什么 |
|---|---|---|---|
| `admin01` | ADMIN | 系统管理员 | 用户列表、审计日志、故障注入、看板 |
| `editor01` | KB_EDITOR | 知识库编辑 | 文档上传 / 发布 / 下线 / 重解析 |
| `agent01` | AGENT | 客服坐席 | 待接管会话、人工回复、工单流转 |
| `user01` | USER | 学生用户 | 问答、反馈、转人工、一键转工单 |
| `supervisor01` | SUPERVISOR | 质检主管 | 数据看板、工单流转（全部）、工单留痕 |

```bash
curl -s -X POST http://127.0.0.1:8090/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin01","password":"demo1234"}'
```

> 密码为种子数据统一口令，**仅供课程演示**；生产环境必须更换并禁用演示账号（见《操作手册》§9）。

### ⑤ 导入语料（仅全新库需要；已入库可跳过）

```bash
set -a; . ./.env; set +a
mvn -q -DskipTests package
java -jar target/knowcache-0.1.0-SNAPSHOT.jar \
  --import-corpus=data/corpus_school/cleaning_manifest.jsonl --reset
```

- 等价写法（会自动按需打包）：`scripts/run.sh --import-corpus=data/corpus_school/cleaning_manifest.jsonl --reset`
- `--reset` 只清理历史遗留语料；`--limit=N` 可先灌前 N 篇保演示；`--only=active|all` 控制是否连同下线文档一并入库。
- 映射规则：清洗结果 `active` → `PUBLISHED`，`superseded` / `duplicate` → `OFFLINE`（不参与检索）。
- 全量耗时（本机 CPU 向量化）：**实测 1523.8 秒 ≈ 25.4 分钟**（W1b 入库 2026-12-08 17:59–18:24 实测，
  493 篇 / 3,338 chunk，约 2.2 chunk/s；原预估 17–25 分钟略低估，**不计入 10 分钟口径**）

### ⑥ 验证（三条，均不与后端抢 8090）

```bash
# 问答（含引用与置信度）
scripts/run.sh --ask="转专业怎么申请？"

# 只看混合检索结果（不调用大模型）
scripts/run.sh --search="英语免修需要什么条件？"

# 单元/接口测试
mvn test
```

> `--ask` / `--search` / `--stats` 以 CLI（非 web）模式运行，可与常驻后端并行。
> 入库核对：`scripts/run.sh --stats-corpus`（打印 PUBLISHED/OFFLINE 与旧语料清理情况）。
> `mvn test` 连接真实 `knowcache` 库（凭据自动读 `.env`，无需先 source），
> 用例跑在事务里并自动回滚，**不污染演示数据**；但要求 MariaDB 已启动（步骤 ① 之前的前置）。

---

## 4. 数据清洗策略与局限（N07）

语料为 493 篇校园通知/规章/指南（约 600 万字符，已脱敏）。原始语料存在**同一业务点新老规定共存**
（如转专业、四六级、外语免修横跨多个学年）与**跨栏目同文重复**的问题——元数据源头自相矛盾，
RAG 会随机召回旧学期规定，回答与最新口径打架。因此**清洗是入库的硬前置**，入库只认清洗产物
`data/corpus_school/cleaning_manifest.jsonl`。

### 4.1 清洗三段

| 段 | 内容 | 产物 |
|---|---|---|
| **A 业务分类** | 每篇标注 `business_domain`（10 个域：学籍异动 / 毕业与学位 / 选课与课程 / 考试与等级考 / 成绩与认定 / 教室与教材 / 实践教学 / 规章制度 / 综合通知 / 学校服务）+ `business_point` | 分类字段 |
| **B 时效判定与去重** | 提取 `effective_period`（学年/学期/届级/年级）；**保守新老判定**；跨栏目同文归一 | `status` = `active / superseded / duplicate` + `reason` |
| **C 报告与抽检** | 清洗报告（分类分布、新老冲突清单、跨栏目重复清单、抽检记录）+ PM 抽检 10 条 | `Docs/数据清洗报告.md` |

**保守判定规则（宁可多留、不误杀）**：

1. 同 `business_point` + 同类型（通知对通知、流程对流程）→ 时间戳**最新者 active**，其余 `superseded`；
2. 时间戳相同或无法判定 → **都保留 active**，进冲突清单人工抽检；
3. 规章 vs 新通知 → **不算打架**（基准 + 时事），都 active，靠提示词"以最新发布为准"与引用展示发布时间缓解；
4. 每条判定必须写 `reason`。

**跨栏目去重**：标题规范化后完全一致、或正文前 200 字一致 → 归一，按栏目优先级
（服务指南 > 规章制度 > 通知列表 > 其它）保留 canonical，其余标 `duplicate`。

### 4.2 入库映射

| 清洗状态 | 文档状态 | 是否参与检索 |
|---|---|---|
| `active` | `PUBLISHED` | ✅ 是 |
| `superseded` / `duplicate` | `OFFLINE` | ❌ 否（**行保留、可溯源、可人工恢复**） |

`business_domain / business_point / effective_period` 写入 `knowledge_document` 清洗字段，
在文档详情与引用中可见；引用同时展示 `publishedAt`，让"最新口径"在界面上可验证。

### 4.3 已知局限

- **中文关键词检索退化为纯向量（决策 D3，终局）**：MariaDB 全文检索的 ngram 与 mecab parser
  在本机均实测 `ERROR1128` 不存在，系统也无可用中文分词组件（包管理器无源、字典仅日文）。
  因此 `KeywordRetriever` 对中文返回空，RRF 融合对中文问题退化为**单路向量检索**；
  `FULLTEXT` 索引与关键词路对**英文**仍生效。检索召回完全依赖向量语义匹配。
- 清洗为**规则 + 人工抽检**，不是完备的语义去重：拿不准的一律保留 active，宁可多留不误杀，
  因此个别业务点可能仍新老并存（冲突清单已记录，供抽检复核）。
- 语料为脱敏后的快照，**不自动同步**原站更新；补抓/重清洗需重跑清洗流水线后重新导入。
- 当前快照（2026-12-08 实测，冻结前请复跑核对）：493 篇 = `active` 324 / `superseded` 47 / `duplicate` 122。

```bash
# 清洗产物自检（G0 同款）
python3 - <<'PY'
import json
from collections import Counter
rows=[json.loads(l) for l in open('data/corpus_school/cleaning_manifest.jsonl',encoding='utf-8') if l.strip()]
assert len(rows)==493 and all(r.get('status') in ('active','superseded','duplicate') and r.get('business_domain') for r in rows)
print(len(rows), Counter(r['status'] for r in rows))
PY
```

完整策略、冲突清单与抽检记录见 **`Docs/数据清洗报告.md`**。

---

## 5. 已知局限（范围边界 Cut line + 本阶段取舍）

### 5.1 明确不做（Cut line）

- **DOCX 上传**（上传仅支持 TXT / MD / PDF，≤20MB）
- **Docker Compose / K8s**（本机直接运行，无容器编排）
- **ECharts 多图**（看板最多 1–2 张图，其余用表格 + 口径列）
- **重排序（rerank）**、**外挂向量库**（Milvus/Qdrant 等；用 MariaDB 原生向量索引）
- **`knowledge_base` 多知识库**、**文档版本表**（用状态机 + 重解析替代）
- **真实邮件 / 短信通知**（转人工只在站内流转）
- **流式输出、WebSocket**（问答为一次性请求-响应）
- **任何中文分词组件**（ngram / meCab / jieba 系统包）—— 决策 D3 终局，见 §4.3

### 5.2 本阶段的取舍

- 图表：看板改为**纯表格 + 后端返回的口径（definition）列**（无 echarts 依赖）。
- 报表两端点（`knowledge-usage` / `model-usage`）**均保留**；前端 6 页（登录 / 问答 / 文档 / 工单 / 看板 / 管理）**均保留**。
- 管理页：审计日志、故障注入、演示账号、用户（只读）四栏均可用（`GET /api/admin/users` 前端已接线，
  2026-12-08 19:10 两轮 E2E 49/49 PASS 走查通过）。
- 单次问答端到端**实测：均值 1828.9 ms、p95 3025.0 ms**（eval HTTP 通道 2026-12-08 20:05 复跑），
  看板 7 天窗口 p50 1.8 s / p95 3.1 s，均远低于 30 s 目标；embedding 模型在**首次问答时**懒加载约 5.8 s（不阻塞启动）。未做流式/异步。（任务书早期记录的 7–18 s 为旧语料 + 冷启动口径，已被本次实测取代。）
- 无 GPU，向量化与检索均为本机 CPU；全量语料首次导入耗时较长（见 ⑤）。
- LLM 账单不设预算上限（课程演示场景，由 `model_call_log` 观察用量）。

### 5.3 运行期已知行为（2026-12-08 补充）

- **无检索命中时不带多轮历史调模型**：`AnswerService` 在两路检索皆空时按降级矩阵（草案 §5.3 / F07）
  直接返回兜底话术 + 转人工，**不会**把近 6 轮历史交给模型，因此「我刚才问了什么」这类不需要知识库的元问题
  有概率（实测约 1/8）落到兜底。缓解：演示与评测只问知识型问题，追问改用「那需要什么材料」这类能召回的问法。
  **这是设计取舍（避免无证据作答），不是 bug。**
- **工单历史字段名不一致**：`PATCH /api/tickets/{id}/status` 响应内联的 `history[].at` 与
  `GET /api/tickets/{id}/history` 的 `history[].createdAt` 是两套字段名，前端已分别适配，功能不受影响
  （PM 裁决不改已过测试的后端实现）。

---

## 6. 端到端计时（G7 复跑回填）

| 项 | 命令/路径 | 实测耗时 |
|---|---|---|
| ① 建表 + seed | `mariadb ... < src/main/resources/schema.sql` | **0.02 s**（22 ms） |
| ② 后端就绪 | `java -jar target/*.jar` → HTTP `/api/auth/me` 返回 401 | **2.1 s**（2073 ms；`mvn spring-boot:run` 含编译 30–90 s） |
| ③ 前端就绪 | `npm run preview` → `http://localhost:4173` | **1.0 s**（1023 ms，依赖已装；`npm run dev` 同量级，冷装 `npm i` 另计 1–2 min） |
| ④ 登录 | `POST /api/auth/login` | **0.18 s**（182 ms） |
| ⑥ 一条问答 | `POST /api/chat/sessions/{id}/messages` | **首条 7.3 s**（含模型预热 5.8 s）／**预热后 1.9 s** |
| **合计（①→⑥，语料已入库）** | — | **≈10.6 s**（首条含预热）／**≈5.4 s**（预热后）—— 目标 ≤ 10 分钟 |
| ⑤ 全量灌语料（可选） | `--import-corpus ... --reset` | **1523.8 s ≈ 25.4 分钟**（2026-12-08 17:59–18:24 W1b 实测，493 篇 / 3,338 chunk） |

---

## 7. 评测与测试实测数字（2026-12-08 实测）

### 7.1 自动化测试（`mvn test`，2026-12-08 20:00 复跑实测）

| 项 | 结果 |
|---|---|
| 用例总数 / 失败 / 错误 / 跳过 | **28 / 0 / 0 / 0**（`BUILD SUCCESS`） |
| 测试类（7 个） | `AuthAccessControlTest` 13 · `ChatAnswerTest` 3 · `KnowledgePublishTest` 3 · `TicketWorkflowTest` 3 · `SupersededRecallTest` 2 · `SchemaIdempotencyTest` 2 · `OnnxEmbeddingClientTest` 2 |
| 越权 403 用例 | **4 条**（USER → fault-injection / publish / audit-logs / ticket status，全部 HTTP 403 + `40300`） |
| 时效性用例 | 含 1 条「**旧规定不被召回**」（`SupersededRecallTest`），本次**真实执行非跳过** |

复现：`mvn test`（连接真实 `knowcache` 库，用例跑在事务内自动回滚）；报告见 `target/surefire-reports/`
（复核补丁后 2026-12-08 20:48 再跑一次：仍 **28 / 0 / 0 / 0**）。

### 7.2 评测（`eval/report.md`，HTTP 主通道 20:05 复跑）

- 题集 **31 条**（direct 12 / rewrite 6 / cross 5 / refuse 5 / inject 3），gold 只取 active 文档
- **Recall@5 = 91.3%**（非拒答 23 条）｜ **引用准确率 = 75.4%** ｜ **拒答正确率 = 87.5%**（自动判据；**人工复核 8/8 全部正确**——`i02` 因拒绝时复述注入短语被判据误判，`eval/report.md` §5 有说明）
- 端到端延迟 **p95 = 3025.0 ms**、均值 1828.9 ms（31 题 0 执行错误）；人工抽检 10 条答案 **10/10 正确**（`eval/report.md` §6）
- CLI 对照：Recall@5 91.3%、引用准确率 77.6%、拒答 100%、p95 10322.6 ms（含每题 JVM + ONNX 模型启动，口径不可与 HTTP 直比）

复现：`python3 eval/run_eval.py --mode http --out eval/results.jsonl --report eval/report.md`
（CLI 对照：`--mode cli`）；逐题复现命令见 `eval/report.md` §4。

### 7.3 看板运行期指标（`GET /api/reports/*`，supervisor01，2026-12-08 21:02 冻结快照）

| 端点 | 指标 |
|---|---|
| `knowledge-usage(7d)` | 问答量 **34**、引用命中率 **73.53%**、无答案率 **26.47%**、满意度 **50%**（UP 1 / DOWN 1，样本 2 条）、平均响应 **2785 ms** |
| `model-usage(7d)` | 调用 **296** 次、p50 **1854 ms**、p95 **3157 ms**、promptTokens **742,580**、completionTokens **65,273**、估算费用 **¥1.00**、失败 **12** |

> 口径说明：两个端点均返回 `definition` 口径对象（数字非手填，N08）；
> **无答案率偏高是因为分母含拒答题与故障注入演示**。

复现：

```bash
TOKEN=$(curl -s -X POST http://127.0.0.1:8090/api/auth/login -H 'Content-Type: application/json' \
  -d '{"username":"supervisor01","password":"demo1234"}' | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["token"])')
curl -s "http://127.0.0.1:8090/api/reports/knowledge-usage?days=7" -H "Authorization: Bearer $TOKEN"
curl -s "http://127.0.0.1:8090/api/reports/model-usage?days=7" -H "Authorization: Bearer $TOKEN"
```

---

## 8. 相关文档

| 文档 | 内容 |
|---|---|
| `Docs/细化需求文档.md` | 交付物一：FR F01–F15 / NFR N01–N08、用例、验收标准、范围边界 |
| `Docs/系统设计文档.md` | 交付物二：总体架构、模块、ER（9 表）、API、核心流程、安全与降级设计 |
| `Docs/操作手册.md` | 启停、配置项、常见故障、日志与审计排查 |
| `Docs/演示脚本.md` | 5 分钟答辩演示脚本（8 步，含兜底动作） |
| `Docs/项目总结.md` | 选题依据、目标达成对照、关键决策、质量保障与局限 |
| `Docs/数据清洗报告.md` | 清洗三段产出、新老冲突清单、跨栏目重复清单、抽检记录 |
| `docs/api-contract.json` | 冻结的 API 契约（**v1.2：24 个业务端点 + 1 个故障注入查询口 = 25 条记录**，含角色矩阵与错误码） |
