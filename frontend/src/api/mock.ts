/**
 * mock 数据层 —— 严格按 docs/api-contract.json 的 response 示例造数。
 * 仅当 src/api/config.ts 的 USE_MOCK=true 时被 request.ts 分发。
 * 含轻量状态机：文档发布/下线、工单流转、会话接管、故障注入，非法流转返回 40900。
 */
import type { ApiEnvelope, FaultType, Role, TicketStatus } from './types'

const delay = (ms: number) => new Promise((r) => setTimeout(r, ms))

// ---------------- 账号（与后端 seed 5 角色账号对齐，密码统一 demo1234） ----------------
interface MockUser {
  id: number
  username: string
  nickname: string
  role: Role
}
const USERS: MockUser[] = [
  { id: 1, username: 'admin01', nickname: '系统管理员', role: 'ADMIN' },
  { id: 2, username: 'editor01', nickname: '知识库编辑', role: 'KB_EDITOR' },
  { id: 12, username: 'user01', nickname: '学生甲', role: 'USER' },
  { id: 31, username: 'agent01', nickname: '客服专员', role: 'AGENT' },
  { id: 5, username: 'supervisor01', nickname: '质检主管', role: 'SUPERVISOR' },
]
const PASSWORD = 'demo1234'

// ---------------- 文档 ----------------
interface MockDoc {
  id: number
  title: string
  sourceType: 'TXT' | 'MD' | 'PDF'
  status: 'PUBLISHED' | 'OFFLINE'
  chunkCount: number
  businessCategory: string | null
  businessPoint: string | null
  effectivePeriod: string | null
  sourceUrl: string | null
  publishedAt: string | null
  uploader: string | null
  parseError: string | null
  createdAt: string
  updatedAt: string
}

let docSeq = 110
const DOCS: MockDoc[] = [
  mkDoc(1, '普通本科转专业管理办法', 'MD', 'PUBLISHED', 12, '学籍与转专业', '转专业条件', '2025-2026学年', '2025-06-01'),
  mkDoc(2, '外语免修管理办法', 'PDF', 'PUBLISHED', 9, '选课与课程', '免修认定', '2025-2026学年', '2024-09-01'),
  mkDoc(3, '选课与补退选操作指南', 'MD', 'PUBLISHED', 15, '选课与课程', '补退选', '2025-2026学年第二学期', '2026-02-15'),
  mkDoc(4, '校园卡挂失与补办流程', 'TXT', 'PUBLISHED', 6, '校园卡与后勤', '挂失补办', '长期有效', '2025-11-03'),
  mkDoc(5, '图书馆借阅规则', 'MD', 'PUBLISHED', 11, '图书馆服务', '借阅期限', '长期有效', '2025-09-10'),
  mkDoc(6, '四六级考试报名与放音安排', 'PDF', 'PUBLISHED', 8, '考试与成绩', '考务安排', '2026年上半年', '2026-03-20'),
  mkDoc(7, '学生请假与考勤规定', 'TXT', 'PUBLISHED', 7, '请假与考勤', '请假流程', '长期有效', '2025-09-01'),
  mkDoc(8, '教室借用流程（旧版）', 'MD', 'OFFLINE', 5, '行政与证明', '场地借用', '2024-2025学年', '2024-05-01'),
  mkDoc(9, '就业协议签订说明', 'TXT', 'OFFLINE', 0, '就业与实习', '协议签订', '2026届', null),
]

function mkDoc(
  id: number, title: string, sourceType: MockDoc['sourceType'], status: MockDoc['status'],
  chunkCount: number, businessCategory: string, businessPoint: string,
  effectivePeriod: string, publishedAt: string | null,
): MockDoc {
  return {
    id, title, sourceType, status, chunkCount,
    businessCategory, businessPoint, effectivePeriod,
    sourceUrl: `https://jwc.demo.edu.cn/info/${id}.htm`,
    publishedAt, uploader: 'editor01', parseError: null,
    createdAt: '2026-11-20T10:00:00', updatedAt: '2026-12-08T19:30:00',
  }
}

// ---------------- 会话 / 消息 ----------------
type SessionStatus = 'ACTIVE' | 'WAITING_HUMAN' | 'HUMAN_ACTIVE' | 'CLOSED'
interface MockSession {
  id: number
  title: string
  status: SessionStatus
  ownerId: number
  ownerName: string
  agentId: number | null
  agentName: string | null
  updatedAt: string
  createdAt: string
}
interface MockCitation {
  chunkId: number
  docId: number
  title: string
  heading: string
  snippet: string
  url: string | null
  publishedAt: string | null
  score: number
}
interface MockMessage {
  id: number
  role: 'USER' | 'ASSISTANT' | 'AGENT' | 'SYSTEM'
  content: string
  citations: MockCitation[]
  confidence: 'high' | 'low' | null
  needHuman: boolean
  degraded: boolean
  rating: 'UP' | 'DOWN' | null
  createdAt: string
}

const SESSIONS: MockSession[] = [
  { id: 501, title: '转专业咨询未解决', status: 'WAITING_HUMAN', ownerId: 12, ownerName: '学生甲', agentId: null, agentName: null, updatedAt: '2026-12-08T20:10:00', createdAt: '2026-12-08T20:02:00' },
  { id: 502, title: '英语免修条件咨询', status: 'ACTIVE', ownerId: 12, ownerName: '学生甲', agentId: null, agentName: null, updatedAt: '2026-12-08T19:45:00', createdAt: '2026-12-08T19:40:00' },
  { id: 503, title: '校园卡挂失进度', status: 'HUMAN_ACTIVE', ownerId: 12, ownerName: '学生甲', agentId: 31, agentName: '客服专员', updatedAt: '2026-12-08T19:20:00', createdAt: '2026-12-08T19:05:00' },
  { id: 504, title: '图书馆借阅规则', status: 'CLOSED', ownerId: 12, ownerName: '学生甲', agentId: 31, agentName: '客服专员', updatedAt: '2026-12-07T15:00:00', createdAt: '2026-12-07T14:50:00' },
  { id: 505, title: '补退选时间疑问', status: 'WAITING_HUMAN', ownerId: 13, ownerName: '学生乙', agentId: null, agentName: null, updatedAt: '2026-12-08T20:15:00', createdAt: '2026-12-08T20:12:00' },
]

function cite(docId: number, chunkId: number, heading: string, snippet: string, score: number): MockCitation {
  const doc = DOCS.find((d) => d.id === docId)!
  return { chunkId, docId, title: doc.title, heading, snippet, url: doc.sourceUrl, publishedAt: doc.publishedAt, score }
}

let msgSeq = 9100
const MESSAGES: Record<number, MockMessage[]> = {
  501: [
    { id: 9001, role: 'USER', content: '转专业需要什么条件？', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T20:02:00' },
    {
      id: 9002, role: 'ASSISTANT',
      content: '根据《普通本科转专业管理办法》，申请转专业一般需满足成绩排名与考核要求，具体条件以教务部门最新口径为准。',
      citations: [cite(1, 123, '第三章 条件', '学生第一学年平均成绩排名位于本专业前 30%，且无违纪记录，可提出转专业申请……', 0.83)],
      confidence: 'low', needHuman: true, degraded: false, rating: null, createdAt: '2026-12-08T20:03:00',
    },
    { id: 9003, role: 'USER', content: '我排名 28%，能报吗？', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T20:05:00' },
    {
      id: 9004, role: 'ASSISTANT',
      content: '该问题涉及名额与学院考核细则，我无法给出确定结论，已为您转接人工客服。',
      citations: [], confidence: 'low', needHuman: true, degraded: false, rating: null, createdAt: '2026-12-08T20:05:30',
    },
  ],
  502: [
    { id: 9010, role: 'USER', content: '英语免修需要什么条件？', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T19:40:00' },
    {
      id: 9011, role: 'ASSISTANT',
      content: '根据《外语免修管理办法》，达到规定考试成绩标准的学生可在开学两周内提交免修申请，经审核通过后予以免修。',
      citations: [cite(2, 456, '第二章 认定标准', 'CET-6 达到规定分数或雅思/托福达到相应标准的，可申请免修大学外语课程……', 0.77)],
      confidence: 'high', needHuman: false, degraded: false, rating: 'UP', createdAt: '2026-12-08T19:40:20',
    },
  ],
  503: [
    { id: 9020, role: 'USER', content: '校园卡丢了怎么补办？', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T19:05:00' },
    {
      id: 9021, role: 'ASSISTANT',
      content: '校园卡挂失后可持有效证件到服务中心办理补卡，工本费按标准收取。',
      citations: [cite(4, 78, '补办流程', '挂失生效后，本人携带有效证件前往校园卡服务中心办理补卡……', 0.86)],
      confidence: 'high', needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T19:05:15',
    },
    { id: 9022, role: 'AGENT', content: '您好，我是客服专员，已为您加急处理，预计一个工作日完成。', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T19:20:00' },
  ],
  504: [
    { id: 9030, role: 'USER', content: '图书馆一次最多借几本？', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-07T14:50:00' },
    {
      id: 9031, role: 'ASSISTANT',
      content: '根据《图书馆借阅规则》，本科生每次可借阅图书若干册，借期 30 天，可续借一次。',
      citations: [cite(5, 91, '借阅册数', '本科生每人每次可借阅图书 8 册，借期 30 天……', 0.88)],
      confidence: 'high', needHuman: false, degraded: false, rating: 'UP', createdAt: '2026-12-07T14:50:18',
    },
  ],
  505: [
    { id: 9040, role: 'USER', content: '补退选什么时候截止？', citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: '2026-12-08T20:12:00' },
    {
      id: 9041, role: 'ASSISTANT',
      content: '补退选时间以教务系统当学期通知为准，建议尽快在截止前完成操作。',
      citations: [cite(3, 101, '时间安排', '补退选阶段一般在开学第 2 周开放，第 3 周截止……', 0.72)],
      confidence: 'low', needHuman: true, degraded: false, rating: null, createdAt: '2026-12-08T20:12:20',
    },
  ],
}

// ---------------- 工单 ----------------
interface MockTicket {
  id: number
  title: string
  category: string
  priority: 'LOW' | 'MEDIUM' | 'HIGH' | 'URGENT'
  status: TicketStatus
  assigneeId: number | null
  creatorId: number
  sessionId: number | null
  content: string
  createdAt: string
  updatedAt: string
  history: { from: string | null; to: string; operator: string; at: string }[]
}

let ticketSeq = 706
const TICKETS: MockTicket[] = [
  mkTicket(701, '转专业咨询未解决', '学籍与转专业', 'HIGH', 'OPEN', null, 12, 501, '排名28%能否报考需人工确认', '2026-12-08T20:06:00'),
  mkTicket(702, '校园卡补办进度查询', '校园卡与后勤', 'MEDIUM', 'ASSIGNED', 31, 12, 503, '补卡超过一天未收到通知', '2026-12-08T19:30:00'),
  mkTicket(703, '补退选系统报错', '选课与课程', 'URGENT', 'RESOLVED', 31, 12, null, '补退选页面提交失败', '2026-12-07T10:00:00'),
  mkTicket(704, '借阅册数咨询', '图书馆服务', 'LOW', 'CLOSED', 31, 12, 504, '已解答', '2026-12-06T09:00:00'),
  mkTicket(705, '重复报修宿舍空调', '宿舍与生活', 'MEDIUM', 'REJECTED', null, 13, null, '重复提交', '2026-12-05T14:00:00'),
]

function mkTicket(
  id: number, title: string, category: string, priority: MockTicket['priority'],
  status: TicketStatus, assigneeId: number | null, creatorId: number,
  sessionId: number | null, content: string, createdAt: string,
): MockTicket {
  return {
    id, title, category, priority, status, assigneeId, creatorId, sessionId, content,
    createdAt, updatedAt: createdAt,
    history: [{ from: null, to: 'OPEN', operator: '系统', at: createdAt }],
  }
}

// ---------------- 审计日志 / 故障注入 ----------------
interface MockAudit {
  id: number
  operator: string
  action: string
  targetType: string | null
  targetId: string | null
  detail: string | null
  createdAt: string
}
let auditSeq = 100
const AUDITS: MockAudit[] = [
  mkAudit('admin01', 'LOGIN', 'sys_user', '1', '登录成功'),
  mkAudit('editor01', 'DOCUMENT_PUBLISH', 'knowledge_document', '1', '发布《普通本科转专业管理办法》'),
  mkAudit('editor01', 'DOCUMENT_OFFLINE', 'knowledge_document', '8', '下线《教室借用流程（旧版）》'),
  mkAudit('agent01', 'SESSION_TAKEOVER', 'chat_session', '503', '接管会话：校园卡挂失进度'),
  mkAudit('agent01', 'TICKET_STATUS_CHANGE', 'service_ticket', '702', 'OPEN → ASSIGNED'),
  mkAudit('agent01', 'TICKET_STATUS_CHANGE', 'service_ticket', '703', 'ASSIGNED → RESOLVED'),
  mkAudit('user01', 'LOGIN', 'sys_user', '12', '登录成功'),
  mkAudit('admin01', 'FAULT_INJECTION', 'fault', 'LLM_TIMEOUT', '开启故障注入'),
  mkAudit('editor01', 'DOCUMENT_REPARSE', 'knowledge_document', '3', '重新解析，chunk 重建 15'),
  mkAudit('supervisor01', 'LOGIN', 'sys_user', '5', '登录成功'),
]

function mkAudit(operator: string, action: string, targetType: string, targetId: string, detail: string): MockAudit {
  auditSeq += 1
  return { id: auditSeq, operator, action, targetType, targetId, detail, createdAt: '2026-12-08T18:00:00' }
}

const FAULTS: Record<FaultType, boolean> = {
  LLM_TIMEOUT: false,
  LLM_ERROR: false,
  RETRIEVAL_EMPTY: false,
  LLM_SLOW: false,
}

// ---------------- 工具 ----------------
function ok<T>(data: T): ApiEnvelope<T> {
  return { code: 0, message: 'ok', data, traceId: 'mock-' + Math.random().toString(16).slice(2, 10) }
}
function fail<T>(code: number, message: string): ApiEnvelope<T> {
  return { code, message, data: null as unknown as T, traceId: 'mock-' + Math.random().toString(16).slice(2, 10) }
}
function paginate<T>(list: T[], page: number, size: number) {
  const start = (page - 1) * size
  return { total: list.length, list: list.slice(start, start + size) }
}
function currentUser(): MockUser | null {
  const raw = localStorage.getItem('yz_token')
  if (!raw) return null
  const parts = raw.split('.')
  return USERS.find((u) => u.username === parts[1]) ?? null
}
function requireLogin(): MockUser | ApiEnvelope<never> {
  const u = currentUser()
  if (!u) return fail(40100, '未登录或凭证过期')
  return u
}
function requireRole(...roles: Role[]): MockUser | ApiEnvelope<never> {
  const r = requireLogin()
  if ('code' in r) return r
  if (!roles.includes(r.role)) return fail(40300, '越权：当前角色无权执行该操作')
  return r
}
function isUser(v: MockUser | ApiEnvelope<never>): v is MockUser {
  return !('code' in v)
}

const KEYWORD_MAP: { kw: string[]; docId: number }[] = [
  { kw: ['转专业'], docId: 1 },
  { kw: ['免修', '外语', '英语'], docId: 2 },
  { kw: ['选课', '补退选', '退选'], docId: 3 },
  { kw: ['校园卡', '挂失', '补办'], docId: 4 },
  { kw: ['图书馆', '借阅', '借书'], docId: 5 },
  { kw: ['四六级', '考试', '报名', '放音'], docId: 6 },
  { kw: ['请假', '考勤'], docId: 7 },
]

function pickDoc(text: string): number | null {
  for (const m of KEYWORD_MAP) if (m.kw.some((k) => text.includes(k))) return m.docId
  return null
}

function buildAssistantReply(sessionId: number, text: string): MockMessage {
  const docId = pickDoc(text)
  const now = new Date().toISOString().slice(0, 19)
  const base: MockMessage = {
    id: ++msgSeq, role: 'ASSISTANT', content: '', citations: [],
    confidence: 'high', needHuman: false, degraded: false, rating: null, createdAt: now,
  }

  if (FAULTS.LLM_ERROR) return base // 上层直接返回 50310，不会用到
  if (FAULTS.RETRIEVAL_EMPTY || docId === null) {
    base.content = '抱歉，我在知识库中没有找到可靠依据，无法给出准确答案。已为您记录该问题，可转接人工客服继续处理。'
    base.confidence = 'low'
    base.needHuman = true
    return base
  }
  const doc = DOCS.find((d) => d.id === docId)!
  base.citations = [
    cite(doc.id, 1000 + doc.id, '正文', `关于「${text.slice(0, 18)}」的相关规定，详见文档正文说明……`, 0.81),
  ]
  base.content = `根据《${doc.title}》的相关规定：${doc.businessPoint ? `围绕「${doc.businessPoint}」业务点，` : ''}具体办理口径请以文档发布时间 ${doc.publishedAt ?? '—'} 的最新说明为准。如需进一步协助，可转人工。`
  if (FAULTS.LLM_TIMEOUT) {
    base.degraded = true
    base.confidence = 'low'
    base.content = '（模型超时，已降级为抽取式回答）' + base.content
  }
  return base
}

// ---------------- mock 状态持久化（localStorage，刷新/重开不丢；F5 演示友好） ----------------
const MOCK_STATE_KEY = 'yz_mock_state_v1'

function persist(): void {
  try {
    localStorage.setItem(
      MOCK_STATE_KEY,
      JSON.stringify({
        docs: DOCS,
        sessions: SESSIONS,
        messages: MESSAGES,
        tickets: TICKETS,
        audits: AUDITS,
        faults: FAULTS,
        seq: { docSeq, ticketSeq, msgSeq, auditSeq },
      }),
    )
  } catch {
    /* 存储不可用时忽略：mock 仅影响演示数据 */
  }
}

function hydrate(): void {
  try {
    const raw = localStorage.getItem(MOCK_STATE_KEY)
    if (!raw) return
    const s = JSON.parse(raw)
    if (Array.isArray(s.docs)) DOCS.splice(0, DOCS.length, ...s.docs)
    if (Array.isArray(s.sessions)) SESSIONS.splice(0, SESSIONS.length, ...s.sessions)
    if (s.messages && typeof s.messages === 'object') {
      for (const k of Object.keys(MESSAGES)) delete MESSAGES[Number(k)]
      Object.assign(MESSAGES, s.messages)
    }
    if (Array.isArray(s.tickets)) TICKETS.splice(0, TICKETS.length, ...s.tickets)
    if (Array.isArray(s.audits)) AUDITS.splice(0, AUDITS.length, ...s.audits)
    if (s.faults) Object.assign(FAULTS, s.faults)
    if (s.seq) {
      docSeq = s.seq.docSeq ?? docSeq
      ticketSeq = s.seq.ticketSeq ?? ticketSeq
      msgSeq = s.seq.msgSeq ?? msgSeq
      auditSeq = s.seq.auditSeq ?? auditSeq
    }
  } catch {
    /* 脏数据直接忽略，回退种子数据 */
  }
}

hydrate()

// ---------------- 路由分发 ----------------
export async function handleMock(method: string, url: string, body?: unknown): Promise<ApiEnvelope<unknown>> {
  const payload = await route(method, url, body)
  if (method !== 'GET') persist()
  return payload
}

async function route(method: string, url: string, body?: unknown): Promise<ApiEnvelope<unknown>> {
  const [path, qs] = url.split('?')
  const q = new URLSearchParams(qs ?? '')
  const num = (k: string, def: number) => parseInt(q.get(k) ?? String(def), 10) || def

  // 故障注入：LLM_SLOW 拉长问答耗时
  const isAsk = method === 'POST' && /^\/api\/chat\/sessions\/\d+\/messages$/.test(path)
  if (isAsk && FAULTS.LLM_SLOW) await delay(2500)
  else await delay(180)

  // ---- auth ----
  if (method === 'POST' && path === '/api/auth/login') {
    const b = body as { username?: string; password?: string }
    const user = USERS.find((u) => u.username === b?.username)
    if (!user || b?.password !== PASSWORD) return fail(40100, '用户名或密码错误')
    AUDITS.unshift(mkAudit(user.username, 'LOGIN', 'sys_user', String(user.id), '登录成功'))
    return ok({
      token: `mock.${user.username}.${user.role}`,
      expiresIn: 7200,
      user: { id: user.id, username: user.username, nickname: user.nickname, role: user.role },
    })
  }
  if (method === 'GET' && path === '/api/auth/me') {
    const u = requireLogin()
    if (!isUser(u)) return u
    return ok({ id: u.id, username: u.username, nickname: u.nickname, role: u.role })
  }

  // ---- knowledge ----
  if (path.startsWith('/api/knowledge/documents')) {
    const rest = path.slice('/api/knowledge/documents'.length)
    const idMatch = rest.match(/^\/(\d+)(\/publish|\/offline|\/reparse)?$/)

    if (method === 'GET' && rest === '') {
      const u = requireLogin()
      if (!isUser(u)) return u
      let list = [...DOCS]
      const status = q.get('status')
      if (status) list = list.filter((d) => d.status === status)
      const keyword = q.get('keyword')
      if (keyword) list = list.filter((d) => d.title.includes(keyword))
      const sort = q.get('sort') ?? 'updatedAtDesc'
      if (sort === 'createdAtDesc') list.sort((a, b) => b.createdAt.localeCompare(a.createdAt))
      else list.sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
      return ok(paginate(list.map(toDocSummary), num('page', 1), num('size', 20)))
    }

    if (method === 'POST' && rest === '') {
      const u = requireRole('KB_EDITOR')
      if (!isUser(u)) return u
      const fd = body as FormData
      const file = fd?.get('file') as File | null
      if (!file) return fail(40000, '文件不能为空')
      const name = file.name.toLowerCase()
      if (!/\.(txt|md|pdf)$/.test(name)) return fail(41300, '仅支持 TXT / MD / PDF 类型')
      if (file.size > 20 * 1024 * 1024) return fail(41300, '文件不能超过 20MB')
      const title = (fd.get('title') as string) || file.name
      const sourceType = (name.endsWith('.pdf') ? 'PDF' : name.endsWith('.md') ? 'MD' : 'TXT') as MockDoc['sourceType']
      docSeq += 1
      const doc: MockDoc = {
        id: docSeq, title, sourceType, status: 'OFFLINE', chunkCount: 0,
        businessCategory: null, businessPoint: null, effectivePeriod: null,
        sourceUrl: null, publishedAt: null, uploader: u.username, parseError: null,
        createdAt: nowStr(), updatedAt: nowStr(),
      }
      DOCS.unshift(doc)
      AUDITS.unshift(mkAudit(u.username, 'DOCUMENT_CREATE', 'knowledge_document', String(doc.id), `上传《${title}》`))
      return ok({ id: doc.id, title, sourceType, status: doc.status, chunkCount: 0, parseError: null })
    }

    if (idMatch) {
      const id = parseInt(idMatch[1], 10)
      const doc = DOCS.find((d) => d.id === id)
      if (!doc) return fail(40400, '文档不存在')
      const action = idMatch[2]

      if (method === 'GET' && !action) {
        const u = requireLogin()
        if (!isUser(u)) return u
        return ok(doc)
      }
      if (method === 'POST' && action) {
        const u = requireRole('KB_EDITOR')
        if (!isUser(u)) return u
        if (action === '/publish') {
          if (doc.status === 'PUBLISHED') return fail(40900, '状态机非法流转：文档已是 PUBLISHED，不能重复发布')
          doc.status = 'PUBLISHED'
          doc.chunkCount = doc.chunkCount || 6
          doc.publishedAt = doc.publishedAt ?? nowStr().slice(0, 10)
        } else if (action === '/offline') {
          if (doc.status === 'OFFLINE') return fail(40900, '状态机非法流转：文档已是 OFFLINE，不能重复下线')
          doc.status = 'OFFLINE'
        } else if (action === '/reparse') {
          if (doc.parseError) doc.parseError = null
          doc.chunkCount = Math.max(1, doc.chunkCount + 1)
        }
        doc.updatedAt = nowStr()
        AUDITS.unshift(mkAudit(u.username, `DOCUMENT_${action.slice(1).toUpperCase()}`, 'knowledge_document', String(doc.id), `《${doc.title}》 → ${doc.status}`))
        if (action === '/reparse') return ok({ id: doc.id, chunkCount: doc.chunkCount, status: doc.status })
        return ok({ id: doc.id, status: doc.status })
      }
    }
    return fail(40400, '接口不存在')
  }

  // ---- chat ----
  if (method === 'POST' && path === '/api/chat/sessions') {
    const u = requireRole('USER')
    if (!isUser(u)) return u
    const id = 5000 + SESSIONS.length + Math.floor(Math.random() * 90)
    const s: MockSession = {
      id, title: '新会话', status: 'ACTIVE', ownerId: u.id, ownerName: u.nickname,
      agentId: null, agentName: null, updatedAt: nowStr(), createdAt: nowStr(),
    }
    SESSIONS.unshift(s)
    MESSAGES[id] = []
    return ok({ id, title: s.title, status: s.status, createdAt: s.createdAt })
  }

  if (method === 'GET' && path === '/api/chat/sessions') {
    const u = requireLogin()
    if (!isUser(u)) return u
    let list = [...SESSIONS]
    if (u.role === 'USER') list = list.filter((s) => s.ownerId === u.id)
    const status = q.get('status')
    if (status) list = list.filter((s) => s.status === status)
    list.sort((a, b) => b.updatedAt.localeCompare(a.updatedAt))
    const paged = paginate(list, num('page', 1), num('size', 20))
    return ok({
      total: paged.total,
      list: paged.list.map((s) => ({
        ...s, messageCount: (MESSAGES[s.id] ?? []).length,
      })),
    })
  }

  const sessMatch = path.match(/^\/api\/chat\/sessions\/(\d+)(\/messages|\/handoff|\/takeover)?$/)
  if (sessMatch) {
    const id = parseInt(sessMatch[1], 10)
    const session = SESSIONS.find((s) => s.id === id)
    if (!session) return fail(40400, '会话不存在')
    const action = sessMatch[2]

    if (method === 'GET' && action === '/messages') {
      const u = requireLogin()
      if (!isUser(u)) return u
      const owned = session.ownerId === u.id
      const overseer = u.role === 'AGENT' || u.role === 'ADMIN' || u.role === 'SUPERVISOR'
      if (!owned && !overseer) return fail(40300, '越权：无法查看他人会话')
      const paged = paginate(MESSAGES[id] ?? [], num('page', 1), num('size', 50))
      return ok(paged)
    }

    if (method === 'POST' && action === '/messages') {
      const u = requireLogin()
      if (!isUser(u)) return u
      const b = body as { content?: string }
      const content = (b?.content ?? '').trim()
      if (!content) return fail(40000, '问题内容不能为空')
      const isOwner = session.ownerId === u.id && u.role === 'USER'
      const isAgentOnDuty = u.role === 'AGENT' && session.status === 'HUMAN_ACTIVE'
      if (!isOwner && !isAgentOnDuty) return fail(40300, '越权：仅会话归属人或值班客服可发送消息')

      const userMsg: MockMessage = {
        id: ++msgSeq, role: isAgentOnDuty ? 'AGENT' : 'USER', content,
        citations: [], confidence: null, needHuman: false, degraded: false, rating: null, createdAt: nowStr(),
      }
      MESSAGES[id] = MESSAGES[id] ?? []
      MESSAGES[id].push(userMsg)
      session.updatedAt = nowStr()

      if (FAULTS.LLM_ERROR) return fail(50310, '模型服务不可用（故障注入 LLM_ERROR）')

      const assistant = buildAssistantReply(id, content)
      MESSAGES[id].push(assistant)
      session.status = assistant.needHuman && session.status === 'ACTIVE' ? session.status : session.status
      return ok({
        userMessage: { id: userMsg.id, content: userMsg.content },
        assistantMessage: {
          id: assistant.id, content: assistant.content, citations: assistant.citations,
          confidence: assistant.confidence, needHuman: assistant.needHuman, degraded: assistant.degraded,
        },
      })
    }

    if (method === 'POST' && action === '/handoff') {
      const u = requireRole('USER')
      if (!isUser(u)) return u
      if (session.ownerId !== u.id) return fail(40300, '越权：非本人会话')
      if (session.status !== 'ACTIVE') return fail(40900, `状态机非法流转：当前 ${session.status}，仅 ACTIVE 可转人工`)
      session.status = 'WAITING_HUMAN'
      session.updatedAt = nowStr()
      return ok({ id: session.id, status: session.status })
    }

    if (method === 'POST' && action === '/takeover') {
      const u = requireRole('AGENT')
      if (!isUser(u)) return u
      if (session.status !== 'WAITING_HUMAN') return fail(40900, `状态机非法流转：当前 ${session.status}，仅 WAITING_HUMAN 可接管`)
      if (session.agentId && session.agentId !== u.id) return fail(40900, '该会话已被其他客服接管')
      session.status = 'HUMAN_ACTIVE'
      session.agentId = u.id
      session.agentName = u.nickname
      session.updatedAt = nowStr()
      AUDITS.unshift(mkAudit(u.username, 'SESSION_TAKEOVER', 'chat_session', String(session.id), `接管会话：${session.title}`))
      return ok({ id: session.id, status: session.status, agentId: u.id, agentName: u.nickname })
    }
  }

  const fbMatch = path.match(/^\/api\/chat\/messages\/(\d+)\/feedback$/)
  if (method === 'POST' && fbMatch) {
    const u = requireRole('USER')
    if (!isUser(u)) return u
    const id = parseInt(fbMatch[1], 10)
    const b = body as { rating?: string }
    if (b?.rating !== 'UP' && b?.rating !== 'DOWN') return fail(40000, 'rating 必须为 UP 或 DOWN')
    for (const list of Object.values(MESSAGES)) {
      const m = list.find((x) => x.id === id)
      if (m) {
        if (m.role !== 'ASSISTANT') return fail(40000, '仅可对智能助手消息评价')
        m.rating = b.rating
        return ok({ id: m.id, rating: m.rating })
      }
    }
    return fail(40400, '消息不存在')
  }

  // ---- tickets ----
  if (method === 'POST' && path === '/api/tickets') {
    const u = requireRole('USER')
    if (!isUser(u)) return u
    const b = body as { title?: string; category?: string; priority?: string; content?: string; sessionId?: number }
    if (!b?.title) return fail(40000, '工单标题不能为空')
    ticketSeq += 1
    const t: MockTicket = {
      id: ticketSeq, title: b.title, category: b.category ?? '其他',
      priority: (b.priority as MockTicket['priority']) ?? 'MEDIUM',
      status: 'OPEN', assigneeId: null, creatorId: u.id, sessionId: b.sessionId ?? null,
      content: b.content ?? '', createdAt: nowStr(), updatedAt: nowStr(),
      history: [{ from: null, to: 'OPEN', operator: u.nickname, at: nowStr() }],
    }
    TICKETS.unshift(t)
    return ok({ id: t.id, status: t.status, category: t.category, priority: t.priority, createdAt: t.createdAt })
  }

  if (method === 'GET' && path === '/api/tickets') {
    const u = requireLogin()
    if (!isUser(u)) return u
    let list = [...TICKETS]
    if (u.role === 'USER') list = list.filter((t) => t.creatorId === u.id)
    const status = q.get('status')
    if (status) list = list.filter((t) => t.status === status)
    const priority = q.get('priority')
    if (priority) list = list.filter((t) => t.priority === priority)
    const category = q.get('category')
    if (category) list = list.filter((t) => t.category === category)
    list.sort((a, b) => b.createdAt.localeCompare(a.createdAt))
    return ok(paginate(list, num('page', 1), num('size', 20)))
  }

  const tkMatch = path.match(/^\/api\/tickets\/(\d+)\/status$/)
  if (method === 'PATCH' && tkMatch) {
    const u = requireRole('AGENT', 'SUPERVISOR')
    if (!isUser(u)) return u
    const id = parseInt(tkMatch[1], 10)
    const t = TICKETS.find((x) => x.id === id)
    if (!t) return fail(40400, '工单不存在')
    const target = (body as { targetStatus?: string })?.targetStatus as TicketStatus
    const legal: Record<TicketStatus, TicketStatus[]> = {
      OPEN: ['ASSIGNED', 'REJECTED'],
      ASSIGNED: ['RESOLVED', 'REJECTED'],
      RESOLVED: ['CLOSED'],
      CLOSED: [],
      REJECTED: [],
    }
    if (!target || !legal[t.status].includes(target)) {
      return fail(40900, `状态机非法流转：${t.status} → ${target ?? '?'} 不被允许（合法去向：${legal[t.status].join('/') || '无'}）`)
    }
    const from = t.status
    t.status = target
    if (target === 'ASSIGNED') t.assigneeId = u.id
    t.updatedAt = nowStr()
    const entry = { from, to: target, operator: u.nickname, at: nowStr() }
    t.history.push(entry)
    AUDITS.unshift(mkAudit(u.username, 'TICKET_STATUS_CHANGE', 'service_ticket', String(t.id), `${from} → ${target}`))
    return ok({ id: t.id, status: t.status, history: t.history })
  }

  // ---- reports ----
  if (method === 'GET' && path === '/api/reports/knowledge-usage') {
    const u = requireRole('SUPERVISOR', 'ADMIN')
    if (!isUser(u)) return u
    const days = num('days', 7)
    return ok({
      periodDays: days,
      qaTotal: 128 * (days === 7 ? 1 : 4),
      citationHitRate: 0.91,
      noAnswerRate: 0.06,
      satisfaction: 0.87,
      avgResponseMs: 8420,
      definition: {
        citationHitRate: 'assistant 消息 citations 非空数 / assistant 消息总数',
        noAnswerRate: 'degraded 或 citations 为空的问答数 / 问答总数',
        satisfaction: 'UP / (UP+DOWN)',
        avgResponseMs: 'chat 问答端到端耗时均值(model_call_log)',
      },
    })
  }
  if (method === 'GET' && path === '/api/reports/model-usage') {
    const u = requireRole('SUPERVISOR', 'ADMIN')
    if (!isUser(u)) return u
    const days = num('days', 7)
    return ok({
      periodDays: days,
      calls: 130 * (days === 7 ? 1 : 4),
      p50Ms: 6200,
      p95Ms: 15400,
      promptTokens: 210000,
      completionTokens: 46000,
      estimatedCost: 0.31,
      failures: 2,
      definition: {
        p50Ms: 'model_call_log.duration_ms 分位',
        estimatedCost: '按 application.yml 配置单价 × token 估算',
      },
    })
  }

  // ---- admin ----
  if (method === 'GET' && path === '/api/admin/audit-logs') {
    const u = requireRole('ADMIN')
    if (!isUser(u)) return u
    let list = [...AUDITS]
    const action = q.get('action')
    if (action) list = list.filter((a) => a.action.includes(action))
    return ok(paginate(list, num('page', 1), num('size', 20)))
  }
  if (path === '/api/admin/fault-injection') {
    if (method === 'GET') {
      const u = requireRole('ADMIN')
      if (!isUser(u)) return u
      const active = (Object.keys(FAULTS) as FaultType[]).filter((k) => FAULTS[k])
      return ok({ fault: active[0] ?? 'LLM_TIMEOUT', enabled: active.length > 0 })
    }
    if (method === 'POST') {
      const u = requireRole('ADMIN')
      if (!isUser(u)) return u
      const b = body as { fault?: FaultType; enabled?: boolean }
      if (!b?.fault || !(b.fault in FAULTS)) return fail(40000, 'fault 必须为 LLM_TIMEOUT / LLM_ERROR / RETRIEVAL_EMPTY / LLM_SLOW 之一')
      // 同一时刻只允许一个故障生效（演示语义：四选一）
      for (const k of Object.keys(FAULTS) as FaultType[]) FAULTS[k] = false
      FAULTS[b.fault] = !!b.enabled
      AUDITS.unshift(mkAudit(u.username, 'FAULT_INJECTION', 'fault', b.fault, b.enabled ? '开启故障注入' : '关闭故障注入'))
      return ok({ fault: b.fault, enabled: !!b.enabled })
    }
  }

  return fail(40400, `mock 未实现的接口：${method} ${path}`)
}

function nowStr(): string {
  return new Date().toISOString().slice(0, 19)
}
function toDocSummary(d: MockDoc) {
  const { uploader: _u, parseError: _p, createdAt: _c, ...rest } = d
  return rest
}
