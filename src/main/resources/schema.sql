-- KnowCache 第一跳 schema：只保留 RAG 通路需要的两张表。
-- 业务表（用户/会话/工单/日志）在后续里程碑补充。

CREATE TABLE IF NOT EXISTS knowledge_document (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  title        VARCHAR(512) NOT NULL,
  source_type  VARCHAR(32)  NOT NULL,
  source_key   VARCHAR(255) NOT NULL,
  status       VARCHAR(16)  NOT NULL DEFAULT 'PUBLISHED',
  chunk_count  INT          NOT NULL DEFAULT 0,
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_document_source (source_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS document_chunk (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  doc_id       BIGINT       NOT NULL,
  seq          INT          NOT NULL,
  source_key   VARCHAR(512) NULL,
  heading      VARCHAR(512) NULL,
  page_title   VARCHAR(512) NULL,
  content      MEDIUMTEXT   NOT NULL,
  source_url   VARCHAR(1024) NULL,
  anchor       VARCHAR(255) NULL,
  published    TINYINT      NOT NULL DEFAULT 1,
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  embedding    VECTOR(1024) NOT NULL,
  UNIQUE KEY uk_chunk_doc_seq (doc_id, seq),
  UNIQUE KEY uk_chunk_source (source_key),
  KEY idx_chunk_doc (doc_id),
  VECTOR INDEX (embedding) M=16 DISTANCE=cosine,
  FULLTEXT KEY ft_chunk_content (content)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
