-- KnowCache schema（W2a）：9 张表 + 幂等扩展 + D6 种子账号。
-- 约束（契约 schema_requirements_for_w2a）：
--   * 全脚本幂等可重复执行（CREATE TABLE IF NOT EXISTS / ADD COLUMN IF NOT EXISTS / 可重复的 MODIFY / INSERT IGNORE），
--     可被 spring.sql.init.mode=always 每次启动执行。
--   * document_chunk 结构、search_text 列与 FULLTEXT ft_chunk_search 保持不动（D8 用户 WIP，不得回退）。

-- ---------------------------------------------------------------------------
-- 1. knowledge_document（已有表，做幂等扩展）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS knowledge_document (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  title             VARCHAR(512) NOT NULL,
  source_type       VARCHAR(32)  NOT NULL,
  source_key        VARCHAR(255) NOT NULL,
  status            VARCHAR(16)  NOT NULL DEFAULT 'OFFLINE',
  chunk_count       INT          NOT NULL DEFAULT 0,
  -- W2a 契约新增字段（schema_requirements_for_w2a.knowledge_document_additions）
  source_url        VARCHAR(1024) NULL,
  published_at      DATE          NULL,
  business_category VARCHAR(64)   NULL,
  business_point    VARCHAR(64)   NULL,
  effective_period  VARCHAR(32)   NULL,
  parse_error       VARCHAR(512)  NULL,
  uploader_id       BIGINT        NULL,
  created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_document_source (source_key),
  KEY idx_document_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 老库升级：逐列 IF NOT EXISTS，重复执行是 no-op（MariaDB 支持 ADD COLUMN IF NOT EXISTS）。
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS source_url        VARCHAR(1024) NULL;
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS published_at      DATE          NULL;
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS business_category VARCHAR(64)   NULL;
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS business_point    VARCHAR(64)   NULL;
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS effective_period  VARCHAR(32)   NULL;
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS parse_error       VARCHAR(512)  NULL;
ALTER TABLE knowledge_document ADD COLUMN IF NOT EXISTS uploader_id       BIGINT        NULL;

-- status 默认值改 'OFFLINE'（新建默认待发布，便于演示状态机）。
-- MODIFY 无 IF NOT EXISTS 但语义幂等：重复执行结果相同、不报错。
ALTER TABLE knowledge_document
  MODIFY status VARCHAR(16) NOT NULL DEFAULT 'OFFLINE';

-- ---------------------------------------------------------------------------
-- 2. document_chunk（既有结构原样保留：search_text + FULLTEXT ft_chunk_search 为 D8 落地）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS document_chunk (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  doc_id       BIGINT       NOT NULL,
  seq          INT          NOT NULL,
  source_key   VARCHAR(512) NULL,
  heading      VARCHAR(512) NULL,
  page_title   VARCHAR(512) NULL,
  content      MEDIUMTEXT   NOT NULL,
  search_text  MEDIUMTEXT   NULL,
  source_url   VARCHAR(1024) NULL,
  anchor       VARCHAR(255) NULL,
  published    TINYINT      NOT NULL DEFAULT 1,
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  embedding    VECTOR(1024) NOT NULL,
  UNIQUE KEY uk_chunk_doc_seq (doc_id, seq),
  UNIQUE KEY uk_chunk_source (source_key),
  KEY idx_chunk_doc (doc_id),
  VECTOR INDEX (embedding) M=16 DISTANCE=cosine,
  -- 关键词索引必须覆盖 page_title + heading：命令名往往只出现在标题里。
  FULLTEXT KEY ft_chunk_search (search_text)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 3. sys_user（F01/F02 登录与五角色）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS sys_user (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  username   VARCHAR(64)  NOT NULL,
  password   VARCHAR(100) NOT NULL, -- BCrypt（$2a$...，长度 60）
  nickname   VARCHAR(64)  NULL,
  role       VARCHAR(16)  NOT NULL, -- ADMIN / KB_EDITOR / AGENT / USER / SUPERVISOR
  enabled    TINYINT      NOT NULL DEFAULT 1,
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_user_username (username),
  KEY idx_user_role (role)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 4. chat_session（F06/F09 会话与人工接管）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS chat_session (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  title      VARCHAR(255) NULL,
  owner_id   BIGINT       NOT NULL,
  agent_id   BIGINT       NULL,
  status     VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE', -- ACTIVE/WAITING_HUMAN/HUMAN_ACTIVE/CLOSED
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_session_status (status),
  KEY idx_session_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 5. chat_message（F06 引用、F11 反馈、F07 降级标记）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS chat_message (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id    BIGINT       NOT NULL,
  sender        VARCHAR(16)  NOT NULL, -- USER/ASSISTANT/SYSTEM/AGENT
  content       MEDIUMTEXT   NOT NULL,
  citations     JSON         NULL,
  confidence    VARCHAR(8)   NULL,
  need_human    TINYINT      NOT NULL DEFAULT 0,
  degraded      TINYINT      NOT NULL DEFAULT 0,
  rating        VARCHAR(4)   NULL,     -- UP/DOWN
  latency_ms    INT          NULL,
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_msg_session (session_id, id),
  KEY idx_msg_rating (rating)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 6. service_ticket（F10 工单）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS service_ticket (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id  BIGINT       NULL,
  title       VARCHAR(255) NOT NULL,
  content     TEXT         NULL,
  category    VARCHAR(64)  NULL,
  priority    VARCHAR(8)   NOT NULL DEFAULT 'MEDIUM', -- LOW/MEDIUM/HIGH/URGENT
  status      VARCHAR(16)  NOT NULL DEFAULT 'OPEN',   -- OPEN/ASSIGNED/RESOLVED/CLOSED/REJECTED
  creator_id  BIGINT       NOT NULL,
  assignee_id BIGINT       NULL,
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_ticket_status (status),
  KEY idx_ticket_creator (creator_id),
  KEY idx_ticket_assignee (assignee_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 7. ticket_history（F10 状态流转全留痕）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS ticket_history (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  ticket_id   BIGINT       NOT NULL,
  from_status VARCHAR(16)  NULL,
  to_status   VARCHAR(16)  NOT NULL,
  operator_id BIGINT       NOT NULL,
  remark      VARCHAR(255) NULL,
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_th_ticket (ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 8. model_call_log（D1 费用监控 / F12 报表数据源）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS model_call_log (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  scene             VARCHAR(32)  NOT NULL,
  model             VARCHAR(64)  NULL,
  prompt_tokens     INT          NULL,
  completion_tokens INT          NULL,
  duration_ms       INT          NULL,
  success           TINYINT      NULL,
  error             VARCHAR(512) NULL,
  trace_id          VARCHAR(64)  NULL,
  created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_mcl_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- 9. operation_log（F13 审计）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS operation_log (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  operator_id   BIGINT       NULL,
  operator_name VARCHAR(64)  NULL,
  action        VARCHAR(64)  NOT NULL,
  target_type   VARCHAR(64)  NULL,
  target_id     VARCHAR(64)  NULL,
  detail        VARCHAR(512) NULL,
  trace_id      VARCHAR(64)  NULL,
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_ol_action (action),
  KEY idx_ol_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- ---------------------------------------------------------------------------
-- D6 种子账号：5 角色各 1，密码统一 demo1234（BCrypt，spring-security-crypto 现场生成一次）。
-- INSERT IGNORE 依赖 uk_user_username，重复执行不产生重复行。
-- ---------------------------------------------------------------------------
INSERT IGNORE INTO sys_user (username, password, nickname, role, enabled) VALUES
  ('admin01',      '$2a$10$dZnfSqDlHqr/fraiT6gUJe6BmHaE1MTZpK.EktZPjqNQe4tU4c6Nq', '系统管理员', 'ADMIN',      1),
  ('editor01',     '$2a$10$dZnfSqDlHqr/fraiT6gUJe6BmHaE1MTZpK.EktZPjqNQe4tU4c6Nq', '知识库编辑', 'KB_EDITOR',  1),
  ('agent01',      '$2a$10$dZnfSqDlHqr/fraiT6gUJe6BmHaE1MTZpK.EktZPjqNQe4tU4c6Nq', '客服坐席',   'AGENT',      1),
  ('user01',       '$2a$10$dZnfSqDlHqr/fraiT6gUJe6BmHaE1MTZpK.EktZPjqNQe4tU4c6Nq', '学生用户',   'USER',       1),
  ('supervisor01', '$2a$10$dZnfSqDlHqr/fraiT6gUJe6BmHaE1MTZpK.EktZPjqNQe4tU4c6Nq', '质检主管',   'SUPERVISOR', 1);

-- ===========================================================================
-- DEMO_SEED_F14_BEGIN
-- F14 演示数据种子（幂等）：历史会话 / 消息 / 工单 / 流转 / 审计。
--
-- 幂等机制：INSERT IGNORE + **显式固定主键**（这 5 张表除主键外没有唯一键，
--   幂等完全靠主键冲突被 IGNORE 掉；固定 ID 段因此是硬要求）。
--   连续执行 N 次行数不变。
-- 固定 ID 段（刻意避开自增段，当前各表最大 id 远小于这些值）：
--   chat_session 9001-9003 / chat_message 9100+ / service_ticket 9201-9203 /
--   ticket_history 9250+ / operation_log 9301+。
--   关于 AUTO_INCREMENT：MariaDB 允许显式插入大于当前计数器的 id，
--   插入后计数器被抬到 9004/9103/9204/9256/9308 并**不回退**——
--   既不会与本段冲突，也不会与后续业务自增冲突，无需手动 ALTER。
-- 账号 id 取自 sys_user 实测：admin01=1 / editor01=2 / agent01=3 / user01=4 /
--   supervisor01=5（owner/creator/agent/assignee/operator 均按此写死）。
-- citations 一律 NULL：chunk id 会随语料重导入变化，绝不编造引用。
-- 不 seed model_call_log：N08 要求指标来自真实调用（W2b 正在真实写入）。
-- ===========================================================================

-- --- 3 个历史会话（owner = user01=4）--------------------------------------
INSERT IGNORE INTO chat_session (id, title, owner_id, agent_id, status, created_at, updated_at) VALUES
  (9001, '转专业需要什么条件？',        4, NULL, 'ACTIVE',        '2026-12-05 09:15:00', '2026-12-05 09:18:00'),
  (9002, '重修报名时间与流程',          4, NULL, 'WAITING_HUMAN', '2026-12-06 14:05:00', '2026-12-06 14:08:00'),
  (9003, '中英文成绩单盖章能否加急',    4, 3,    'HUMAN_ACTIVE',  '2026-12-07 10:40:00', '2026-12-07 11:02:00');

-- --- 消息（9100+；citations 全 NULL，confidence/need_human/degraded 按场景填）--
-- 9001：一问一答 + 👍（报表 satisfaction 分子）
INSERT IGNORE INTO chat_message (id, session_id, sender, content, citations, confidence, need_human, degraded, rating, latency_ms, created_at) VALUES
  (9100, 9001, 'USER',      '转专业需要什么条件？', NULL, NULL, 0, 0, NULL, NULL, '2026-12-05 09:15:10'),
  (9101, 9001, 'ASSISTANT', '根据现行管理办法，申请转专业一般需同时满足：1）在校期间遵守校纪校规，无违纪处分记录；2）已修课程无不及格记录，必修课平均成绩位于本专业前列（通常为前 30%，以当年接收计划为准）；3）通过接收学院组织的考核（笔试＋面试）；4）在每学年规定窗口期内提交申请，每人限报一个接收专业。名额以教务部门当年公布的计划为准，建议先确认目标专业的体检与科类限制。', NULL, 'high', 0, 0, 'UP', 8600, '2026-12-05 09:15:22');

-- 9002：低置信 → 转人工留痕（演示脚本⑤「AGENT 队列/接管」直接用）
INSERT IGNORE INTO chat_message (id, session_id, sender, content, citations, confidence, need_human, degraded, rating, latency_ms, created_at) VALUES
  (9110, 9002, 'USER',      '重修报名什么时候开始？我已经错过正常报名窗口了还能补报吗？', NULL, NULL, 0, 0, NULL, NULL, '2026-12-06 14:05:12'),
  (9111, 9002, 'ASSISTANT', '根据检索到的资料，重修报名通常与学期选课同步进行，由学生在选课系统内自主确认。但资料中没有覆盖“错过窗口后能否补报”的可靠依据，我不确定补报的受理条件与截止时间，建议转人工客服核实后再答复你。', NULL, 'low', 1, 0, NULL, 9200, '2026-12-06 14:05:26'),
  (9112, 9002, 'SYSTEM',    '已转人工：会话已进入人工客服队列，坐席将尽快接管，请稍候。', NULL, NULL, 0, 0, NULL, NULL, '2026-12-06 14:05:28');

-- 9003：人工代回（AGENT）+ 👎（报表 satisfaction 分母）
INSERT IGNORE INTO chat_message (id, session_id, sender, content, citations, confidence, need_human, degraded, rating, latency_ms, created_at) VALUES
  (9120, 9003, 'USER',      '成绩单盖章能加急吗？我下午就要交材料。', NULL, NULL, 0, 0, NULL, NULL, '2026-12-07 10:40:08'),
  (9121, 9003, 'ASSISTANT', '资料中提到成绩单盖章需到办事窗口办理，但没有检索到关于“加急”时限的明确规定，我无法确认今天下午能否取件。', NULL, 'medium', 1, 0, 'DOWN', 7400, '2026-12-07 10:40:20'),
  (9122, 9003, 'AGENT',     '同学你好，我是客服坐席。加急件可以办：本人携带学生证与院系介绍信到办事窗口提交，材料齐全当日即可出件；如需他人代办，还要附上委托书与你的证件复印件。我已把你的情况登记成工单跟进，取件前会在这里提醒你。', NULL, NULL, 0, 0, NULL, NULL, '2026-12-07 11:02:00');

-- --- 3 个工单（creator = user01=4）------------------------------------------
INSERT IGNORE INTO service_ticket (id, session_id, title, content, category, priority, status, creator_id, assignee_id, created_at, updated_at) VALUES
  (9201, 9001, '转专业申请材料补交',   '用户已提交转专业申请，缺少必修课成绩单原件，咨询补交方式与截止时间。',                 '学籍异动',   'HIGH',   'OPEN',      4, NULL, '2026-12-05 09:20:00', '2026-12-05 09:20:00'),
  (9202, 9002, '重修报名补报咨询',     '用户错过重修正常报名窗口，咨询能否补报及所需材料，需按考试口径核实。',               '考试与等级考', 'MEDIUM', 'ASSIGNED',  4, 3,    '2026-12-06 14:10:00', '2026-12-06 14:22:00'),
  (9203, 9003, '中英文成绩单盖章进度', '用户咨询中英文成绩单盖章能否加急办理，已答复当日可取并约定取件提醒。',               '成绩与认定', 'LOW',    'RESOLVED',  4, 3,    '2026-12-07 10:50:00', '2026-12-07 11:25:00');

-- --- 工单流转留痕（9250+；含 null→OPEN 创建与各自到当前状态的全链路）--------
INSERT IGNORE INTO ticket_history (id, ticket_id, from_status, to_status, operator_id, remark, created_at) VALUES
  (9250, 9201, NULL,     'OPEN',      4, '用户从会话一键转工单创建',        '2026-12-05 09:20:00'),
  (9251, 9202, NULL,     'OPEN',      4, '用户从会话一键转工单创建',        '2026-12-06 14:10:00'),
  (9252, 9202, 'OPEN',    'ASSIGNED',  3, '坐席认领，按考试报名口径核实',    '2026-12-06 14:22:00'),
  (9253, 9203, NULL,     'OPEN',      4, '用户从会话一键转工单创建',        '2026-12-07 10:50:00'),
  (9254, 9203, 'OPEN',    'ASSIGNED',  3, '坐席认领并联系办事窗口',          '2026-12-07 10:55:00'),
  (9255, 9203, 'ASSIGNED','RESOLVED',  3, '已答复办理时效，用户确认可取件',  '2026-12-07 11:25:00');

-- --- 审计（9301+；LOGIN / TICKET_STATUS_CHANGE，让审计页开箱有内容）---------
INSERT IGNORE INTO operation_log (id, operator_id, operator_name, action, target_type, target_id, detail, trace_id, created_at) VALUES
  (9301, 4, 'user01',       'LOGIN',               'sys_user',      '4',   '登录成功',                                    'seed-f14-9301', '2026-12-05 09:12:00'),
  (9302, 3, 'agent01',      'LOGIN',               'sys_user',      '3',   '登录成功',                                    'seed-f14-9302', '2026-12-06 14:02:00'),
  (9303, 1, 'admin01',      'LOGIN',               'sys_user',      '1',   '登录成功',                                    'seed-f14-9303', '2026-12-07 08:30:00'),
  (9304, 3, 'agent01',      'TICKET_STATUS_CHANGE', 'service_ticket', '9202', 'OPEN → ASSIGNED（操作人 agent01）',           'seed-f14-9304', '2026-12-06 14:22:00'),
  (9305, 3, 'agent01',      'TICKET_STATUS_CHANGE', 'service_ticket', '9203', 'OPEN → ASSIGNED（操作人 agent01）',           'seed-f14-9305', '2026-12-07 10:55:00'),
  (9306, 3, 'agent01',      'TICKET_STATUS_CHANGE', 'service_ticket', '9203', 'ASSIGNED → RESOLVED（操作人 agent01）',       'seed-f14-9306', '2026-12-07 11:25:00'),
  (9307, 5, 'supervisor01', 'LOGIN',               'sys_user',      '5',   '登录成功',                                    'seed-f14-9307', '2026-12-07 11:40:00');
-- DEMO_SEED_F14_END
