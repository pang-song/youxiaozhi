# KnowCache

基于 MariaDB 原生向量检索的 RAG 智能客服 demo。语料使用 **Redis 官方文档的 NDJSON feed**（Redis 只是语料来源，不是系统组件）。

## 当前阶段：第一跳（核心 RAG 通路）

```
Redis 文档 NDJSON
   → 解析 / 分段 / 合并
   → Qwen3-Embedding-0.6B（JVM 内 ONNX，1024 维）
   → MariaDB document_chunk（VECTOR INDEX + FULLTEXT）
   → 向量 top40 + 全文 top20 → RRF 融合 → top6
   → DeepSeek deepseek-flash（关闭 thinking，JSON 输出）
   → 答案 + 引用（chunk / 页面标题 / URL）
```

暂不包含：登录鉴权、文档上传、会话、工单、前端页面。

## 依赖

- JDK 17+（本机 JDK 21）
- Maven 3.10+
- MariaDB 13（需支持 `VECTOR` / `VECTOR INDEX`）
- 约 600MB 磁盘放模型

## 初始化

```bash
cp .env.example .env
# 填入 DB_PASSWORD / DEEPSEEK_API_KEY
chmod 600 .env

scripts/fetch-model.sh     # Qwen3-Embedding-0.6B int8 ONNX
scripts/fetch-docs.sh      # Redis 官方文档 docs.ndjson.gz（约 6MB）
```

数据库（root 执行一次）：

```sql
CREATE DATABASE knowcache CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'knowcache'@'localhost' IDENTIFIED BY '...';
GRANT ALL PRIVILEGES ON knowcache.* TO 'knowcache'@'localhost';
```

表结构在应用启动时由 `src/main/resources/schema.sql` 自动创建。

## 使用

```bash
# 导入前 2000 个 chunk（约 7 分钟，本机 CPU）
scripts/run.sh --ingest --limit=2000 --reset

# 查看入库量
scripts/run.sh --stats

# 检索调试（不调用模型）
scripts/run.sh --search="What does the OBJECT FREQ command return?"
scripts/run.sh --search-vector="..."
scripts/run.sh --search-keyword="..."

# 问答
scripts/run.sh --ask="What does the OBJECT FREQ command return?"
scripts/run.sh --ask="OBJECT FREQ 命令返回什么？"
```

## 配置

| 变量 | 默认 | 说明 |
|---|---|---|
| `DB_USER` / `DB_PASSWORD` | knowcache / 空 | 数据库账号 |
| `DEEPSEEK_API_KEY` | 空 | 为空时走抽取式降级 |
| `DEEPSEEK_MODEL` | deepseek-flash | |
| `EMBEDDING_MODEL_DIR` | data/models/qwen3-embedding-0.6b | |
| `EMBEDDING_THREADS` | 8 | ONNX intra-op 线程 |

检索参数在 `src/main/resources/application.yml` 的 `knowcache.rag` 下（topK、候选数、相似度阈值）。

## 已知限制

- 当前只导入了 2000 个 chunk（命令文档 A–J 段），`maxmemory` 等配置页尚未入库；全量约 2.3 万 chunk，本机约 70–80 分钟。
- 语料是英文；中文提问依赖 Qwen3 跨语言检索，全文检索路径对中文为空属预期。
- 第一跳使用 `JdbcTemplate`，后续里程碑再引入 MyBatis-Plus / Spring Security / 前端。
- 单次问答实测 7–18 秒（模型加载约 5 秒；常驻服务后可消除）。
