// W3 冒烟：直接驱动 src/api/mock.ts，验证登录/角色/文档状态机/工单状态机/问答链路
// 运行：esbuild 打包为 node 产物后执行（不入库，仅本地验证）
import { handleMock } from '../src/api/mock'

declare const process: { exit(code?: number): never }

const store = new Map<string, string>()
;(globalThis as any).localStorage = {
  getItem: (k: string) => store.get(k) ?? null,
  setItem: (k: string, v: string) => void store.set(k, v),
  removeItem: (k: string) => void store.delete(k),
}

let pass = 0
let failCount = 0
function check(name: string, cond: boolean, extra?: unknown) {
  if (cond) {
    pass++
    console.log(`  ok  ${name}`)
  } else {
    failCount++
    console.log(`FAIL  ${name}`, extra ?? '')
  }
}
const call = (m: string, p: string, b?: unknown) => handleMock(m, p, b)

async function main() {
  // 1. 登录
  const bad = await call('POST', '/api/auth/login', { username: 'admin01', password: 'wrong' })
  check('登录失败 → 40100', bad.code === 40100, bad)
  const login = await call('POST', '/api/auth/login', { username: 'admin01', password: 'demo1234' })
  check('管理员登录成功', login.code === 0 && (login.data as any).user.role === 'ADMIN', login)
  store.set('yz_token', (login.data as any).token)

  // 2. me
  const me = await call('GET', '/api/auth/me')
  check('auth/me 返回 ADMIN', (me.data as any)?.role === 'ADMIN', me)

  // 3. 文档列表 + 筛选
  const docs = await call('GET', '/api/knowledge/documents?page=1&size=10')
  check('文档列表分页结构', docs.code === 0 && typeof (docs.data as any).total === 'number' && Array.isArray((docs.data as any).list), docs)
  const offlineDocs = await call('GET', '/api/knowledge/documents?status=OFFLINE')
  check('状态筛选 OFFLINE 全部命中', (offlineDocs.data as any).list.every((d: any) => d.status === 'OFFLINE'), offlineDocs)
  const kw = await call('GET', '/api/knowledge/documents?keyword=转专业')
  check('标题搜索命中', (kw.data as any).list.length >= 1, kw)

  // 4. 文档状态机（发布/下线/重解析按契约仅 KB_EDITOR）
  store.set('yz_token', 'mock.editor01.KB_EDITOR')
  const pub = await call('POST', '/api/knowledge/documents/8/publish')
  check('OFFLINE→PUBLISHED 发布', pub.code === 0 && (pub.data as any).status === 'PUBLISHED', pub)
  const pubAgain = await call('POST', '/api/knowledge/documents/8/publish')
  check('重复发布 → 40900', pubAgain.code === 40900, pubAgain)
  const off = await call('POST', '/api/knowledge/documents/8/offline')
  check('PUBLISHED→OFFLINE 下线', off.code === 0, off)
  const offAgain = await call('POST', '/api/knowledge/documents/8/offline')
  check('重复下线 → 40900', offAgain.code === 40900, offAgain)
  const reparse = await call('POST', '/api/knowledge/documents/8/reparse')
  check('重解析返回 chunkCount', reparse.code === 0 && typeof (reparse.data as any).chunkCount === 'number', reparse)
  const doc404 = await call('GET', '/api/knowledge/documents/99999')
  check('文档不存在 → 40400', doc404.code === 40400, doc404)

  // 5. 角色矩阵：USER 访问管理端点 → 40300
  store.set('yz_token', 'mock.user01.USER')
  const deny = await call('GET', '/api/admin/audit-logs')
  check('USER 查审计日志 → 40300', deny.code === 40300, deny)
  const denyDoc = await call('POST', '/api/knowledge/documents/1/publish')
  check('USER 发布文档 → 40300', denyDoc.code === 40300, denyDoc)

  // 6. USER 问答链路
  store.set('yz_token', 'mock.user01.USER')
  const sess = await call('POST', '/api/chat/sessions')
  const sid = (sess.data as any).id
  check('新建会话 ACTIVE', sess.code === 0 && (sess.data as any).status === 'ACTIVE', sess)
  const ask = await call('POST', `/api/chat/sessions/${sid}/messages`, { content: '英语免修需要什么条件？' })
  const am = (ask.data as any).assistantMessage
  check('提问返回引用四要素', ask.code === 0 && am.citations.length >= 1
    && am.citations[0].title && am.citations[0].url && am.citations[0].snippet && am.citations[0].publishedAt, ask)
  check('置信度 high 且非降级', am.confidence === 'high' && am.degraded === false, am)

  // 无检索 → 兜底 + needHuman
  const ask2 = await call('POST', `/api/chat/sessions/${sid}/messages`, { content: '今天食堂吃什么' })
  const am2 = (ask2.data as any).assistantMessage
  check('无检索 → 兜底话术 + needHuman', am2.needHuman === true && am2.citations.length === 0, am2)

  // 转人工状态机
  const ho = await call('POST', `/api/chat/sessions/${sid}/handoff`)
  check('ACTIVE→WAITING_HUMAN 转人工', ho.code === 0 && (ho.data as any).status === 'WAITING_HUMAN', ho)
  const ho2 = await call('POST', `/api/chat/sessions/${sid}/handoff`)
  check('非 ACTIVE 转人工 → 40900', ho2.code === 40900, ho2)

  // 7. AGENT 接管
  store.set('yz_token', 'mock.agent01.AGENT')
  const tk = await call('POST', `/api/chat/sessions/${sid}/takeover`)
  check('AGENT 接管 WAITING_HUMAN', tk.code === 0 && (tk.data as any).status === 'HUMAN_ACTIVE', tk)
  const tk2 = await call('POST', `/api/chat/sessions/${sid}/takeover`)
  check('重复接管 → 40900', tk2.code === 40900, tk2)
  const agentMsg = await call('POST', `/api/chat/sessions/${sid}/messages`, { content: '您好，我来为您处理' })
  check('AGENT 人工回复', agentMsg.code === 0, agentMsg)
  const queue = await call('GET', '/api/chat/sessions?status=WAITING_HUMAN')
  check('待接管队列可筛出', (queue.data as any).list.every((s: any) => s.status === 'WAITING_HUMAN'), queue)

  // 8. 工单状态机
  store.set('yz_token', 'mock.user01.USER')
  const tkCreate = await call('POST', '/api/tickets', {
    title: '转专业咨询未解决', category: '学籍与转专业', priority: 'HIGH', content: 'x', sessionId: sid,
  })
  const tid = (tkCreate.data as any).id
  check('创建工单 OPEN', tkCreate.code === 0 && (tkCreate.data as any).status === 'OPEN', tkCreate)

  store.set('yz_token', 'mock.agent01.AGENT')
  const t1 = await call('PATCH', `/api/tickets/${tid}/status`, { targetStatus: 'ASSIGNED' })
  check('OPEN→ASSIGNED', t1.code === 0 && (t1.data as any).status === 'ASSIGNED' && (t1.data as any).history.length >= 2, t1)
  const badFlow = await call('PATCH', `/api/tickets/${tid}/status`, { targetStatus: 'CLOSED' })
  check('ASSIGNED→CLOSED 非法 → 40900', badFlow.code === 40900, badFlow)
  const t2 = await call('PATCH', `/api/tickets/${tid}/status`, { targetStatus: 'RESOLVED' })
  check('ASSIGNED→RESOLVED', t2.code === 0, t2)
  const t3 = await call('PATCH', `/api/tickets/${tid}/status`, { targetStatus: 'CLOSED' })
  check('RESOLVED→CLOSED', t3.code === 0, t3)
  const t4 = await call('PATCH', `/api/tickets/${tid}/status`, { targetStatus: 'ASSIGNED' })
  check('CLOSED 后非法流转 → 40900', t4.code === 40900, t4)

  // USER 不能流转工单
  store.set('yz_token', 'mock.user01.USER')
  const tDeny = await call('PATCH', '/api/tickets/701/status', { targetStatus: 'ASSIGNED' })
  check('USER 流转工单 → 40300', tDeny.code === 40300, tDeny)

  // 9. 报表（口径必须随响应返回）
  store.set('yz_token', 'mock.super01.SUPERVISOR')
  const ku = await call('GET', '/api/reports/knowledge-usage?days=7')
  check('knowledge-usage 含 definition', ku.code === 0 && !!(ku.data as any).definition.citationHitRate, ku)
  const mu = await call('GET', '/api/reports/model-usage?days=7')
  check('model-usage 含 definition', mu.code === 0 && !!(mu.data as any).definition.p50Ms, mu)

  // 10. ADMIN 审计 + 故障注入
  store.set('yz_token', 'mock.admin01.ADMIN')
  const logs = await call('GET', '/api/admin/audit-logs?page=1&size=10')
  check('审计日志分页', logs.code === 0 && Array.isArray((logs.data as any).list), logs)
  const fi = await call('POST', '/api/admin/fault-injection', { fault: 'RETRIEVAL_EMPTY', enabled: true })
  check('开启故障注入', fi.code === 0 && (fi.data as any).enabled === true, fi)
  const badFault = await call('POST', '/api/admin/fault-injection', { fault: 'NOPE', enabled: true })
  check('非法故障类型 → 40000', badFault.code === 40000, badFault)

  // 故障生效：无检索兜底
  store.set('yz_token', 'mock.user01.USER')
  const sess2 = await call('POST', '/api/chat/sessions')
  const sid2 = (sess2.data as any).id
  const askF = await call('POST', `/api/chat/sessions/${sid2}/messages`, { content: '英语免修需要什么条件？' })
  const amF = (askF.data as any).assistantMessage
  check('RETRIEVAL_EMPTY 生效 → needHuman', amF.needHuman === true && amF.citations.length === 0, amF)

  // 关闭故障
  store.set('yz_token', 'mock.admin01.ADMIN')
  const fiOff = await call('POST', '/api/admin/fault-injection', { fault: 'RETRIEVAL_EMPTY', enabled: false })
  check('关闭故障注入', fiOff.code === 0 && (fiOff.data as any).enabled === false, fiOff)

  // 11. 未登录 → 40100
  store.delete('yz_token')
  const noAuth = await call('GET', '/api/chat/sessions')
  check('未登录 → 40100', noAuth.code === 40100, noAuth)

  // 12. 上传类型校验（41300）
  store.set('yz_token', 'mock.editor01.KB_EDITOR')
  const fd = new FormData()
  fd.append('file', new File(['x'], 'bad.docx'))
  const up = await call('POST', '/api/knowledge/documents', fd)
  check('DOCX 上传 → 41300', up.code === 41300, up)

  console.log(`\n结果: ${pass} 通过, ${failCount} 失败`)
  if (failCount > 0) process.exit(1)
}

main().catch((e) => {
  console.error(e)
  process.exit(1)
})
