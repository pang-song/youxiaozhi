<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  ChatDotRound, Plus, Refresh, SwitchButton, MagicStick, Tickets,
} from '@element-plus/icons-vue'
import {
  createSession, feedback, handoff, listMessages, listSessions, sendMessage, takeover,
} from '@/api/chat'
import { createTicket } from '@/api/tickets'
import type { ChatMessage, ChatSession, SessionStatus, TicketPriority } from '@/api/types'
import { useAuth } from '@/store/auth'

const { state, hasRole } = useAuth()

// ---------- 会话列表 ----------
const sessions = ref<ChatSession[]>([])
const statusFilter = ref<SessionStatus | ''>('')
const total = ref(0)
const loadingSessions = ref(false)

const statusTag: Record<SessionStatus, { label: string; type: 'success' | 'warning' | 'primary' | 'info' }> = {
  ACTIVE: { label: '进行中', type: 'success' },
  WAITING_HUMAN: { label: '待接管', type: 'warning' },
  HUMAN_ACTIVE: { label: '人工中', type: 'primary' },
  CLOSED: { label: '已结束', type: 'info' },
}

const isAgentView = computed(() => hasRole('AGENT'))

async function loadSessions() {
  loadingSessions.value = true
  try {
    const data = await listSessions({ status: statusFilter.value, page: 1, size: 50 })
    sessions.value = data.list
    total.value = data.total
  } catch {
    // 统一错误出口已提示
  } finally {
    loadingSessions.value = false
  }
}

async function onNewSession() {
  try {
    const s = await createSession()
    ElMessage.success('已创建新会话')
    await loadSessions()
    openSession(s.id)
  } catch {
    /* 40300 等已提示 */
  }
}

// ---------- 消息流 ----------
const currentId = ref<number | null>(null)
const current = computed(() => sessions.value.find((s) => s.id === currentId.value) ?? null)
const messages = ref<ChatMessage[]>([])
const loadingMessages = ref(false)
const flowRef = ref<HTMLElement | null>(null)
const canViewMessages = computed(() => state.user?.role !== 'KB_EDITOR')
/** 消息加载序号：丢弃过期的列表响应，防止晚到的重载覆盖已发送的消息（竞态防护） */
let msgSeqReq = 0

const canSend = computed(() => {
  if (!current.value || !state.user) return false
  if (current.value.status === 'CLOSED') return false
  const role = state.user.role
  if (role === 'USER') return current.value.ownerId === state.user.id && current.value.status !== 'WAITING_HUMAN'
  if (role === 'AGENT') return current.value.status === 'HUMAN_ACTIVE'
  return false
})

const sendHint = computed(() => {
  if (!current.value) return '请选择或新建一个会话'
  if (current.value.status === 'CLOSED') return '会话已结束'
  if (state.user?.role === 'USER' && current.value.status === 'WAITING_HUMAN') return '已转人工，等待客服接管'
  if (state.user?.role === 'AGENT' && current.value.status !== 'HUMAN_ACTIVE') return '接管会话后可代为回复'
  if (!canViewMessages.value) return '当前角色无权查看会话消息'
  return ''
})

async function openSession(id: number) {
  currentId.value = id
  if (!canViewMessages.value) {
    messages.value = []
    return
  }
  const seq = ++msgSeqReq
  loadingMessages.value = true
  try {
    const data = await listMessages(id)
    if (seq !== msgSeqReq) return // 已有更新的加载/发送，丢弃过期响应
    messages.value = data.list
    scrollToBottom()
  } catch {
    if (seq === msgSeqReq) messages.value = []
  } finally {
    loadingMessages.value = false
  }
}

function scrollToBottom() {
  nextTick(() => {
    flowRef.value?.scrollTo({ top: flowRef.value.scrollHeight, behavior: 'smooth' })
  })
}

// ---------- 提问 ----------
const input = ref('')
const sending = ref(false)

async function onSend() {
  const content = input.value.trim()
  if (!content || !currentId.value || sending.value) return
  sending.value = true
  const isAgentSend = state.user?.role === 'AGENT'
  const tempUser: ChatMessage = {
    id: -Date.now(), role: isAgentSend ? 'AGENT' : 'USER', content, citations: [],
    confidence: null, needHuman: false, degraded: false, rating: null,
    createdAt: new Date().toISOString().slice(0, 19),
  }
  messages.value.push(tempUser)
  input.value = ''
  scrollToBottom()
  msgSeqReq++ // 作废仍在途的消息列表响应，避免其覆盖本次发送结果
  try {
    const res = await sendMessage(currentId.value, content)
    messages.value.push({
      id: res.assistantMessage.id,
      role: 'ASSISTANT',
      content: res.assistantMessage.content,
      citations: res.assistantMessage.citations ?? [],
      confidence: res.assistantMessage.confidence ?? null,
      needHuman: res.assistantMessage.needHuman ?? false,
      degraded: res.assistantMessage.degraded ?? false,
      rating: null,
      createdAt: new Date().toISOString().slice(0, 19),
    })
    scrollToBottom()
    loadSessions()
  } catch {
    // 失败时移除乐观插入的用户消息
    messages.value = messages.value.filter((m) => m.id !== tempUser.id)
    input.value = content
  } finally {
    sending.value = false
  }
}

// ---------- 转人工 / 接管 ----------
const acting = ref(false)

async function onHandoff() {
  if (!currentId.value) return
  acting.value = true
  try {
    await handoff(currentId.value)
    ElMessage.success('已转人工，等待客服接管')
    statusFilter.value = '' // 避免筛选条件把已转人工的会话筛掉
    await loadSessions()
  } catch {
    /* 40900 原因已由统一出口展示 */
  } finally {
    acting.value = false
  }
}

async function onTakeover() {
  if (!currentId.value) return
  acting.value = true
  try {
    await takeover(currentId.value)
    ElMessage.success('接管成功，可代为回复')
    statusFilter.value = '' // 接管后会话离开待接管队列，重置筛选保持可见
    await loadSessions()
    await openSession(currentId.value)
  } catch {
    /* 40900 已提示 */
  } finally {
    acting.value = false
  }
}

// ---------- 反馈 ----------
async function onRate(msg: ChatMessage, rating: 'UP' | 'DOWN') {
  try {
    await feedback(msg.id, rating)
    msg.rating = rating
    ElMessage.success(rating === 'UP' ? '感谢您的点赞' : '已记录，我们会改进')
  } catch {
    /* 已提示 */
  }
}

// ---------- 一键转工单 ----------
const ticketDialog = ref(false)
// 业务域 10 词（后端 TicketService.CATEGORIES 唯一词表，缺省取第一个）
const CATEGORIES = [
  '学籍异动', '毕业与学位', '选课与课程', '考试与等级考', '成绩与认定',
  '教室与教材', '实践教学', '规章制度', '综合通知', '学校服务',
]
const ticketForm = reactive({
  title: '',
  category: '学籍异动',
  priority: 'MEDIUM' as TicketPriority,
  content: '',
})
const ticketLoading = ref(false)

function openTicketDialog() {
  const lastUser = [...messages.value].reverse().find((m) => m.role === 'USER')
  ticketForm.title = current.value ? `${current.value.title} 转人工处理` : '会话转工单'
  ticketForm.content = lastUser?.content ?? ''
  ticketDialog.value = true
}

async function submitTicket() {
  if (!ticketForm.title.trim()) {
    ElMessage.warning('请填写工单标题')
    return
  }
  ticketLoading.value = true
  try {
    const t = await createTicket({
      sessionId: currentId.value,
      title: ticketForm.title,
      category: ticketForm.category,
      priority: ticketForm.priority,
      content: ticketForm.content,
    })
    ElMessage.success(`工单 #${t.id} 创建成功（状态 ${t.status}）`)
    ticketDialog.value = false
  } catch {
    /* 已提示 */
  } finally {
    ticketLoading.value = false
  }
}

onMounted(loadSessions)
watch(statusFilter, loadSessions)
</script>

<template>
  <el-container class="chat">
    <!-- 左：会话列表 -->
    <el-aside class="aside" width="300px">
      <div class="aside-head">
        <el-select v-model="statusFilter" placeholder="状态筛选" clearable style="width: 150px">
          <el-option label="全部状态" value="" />
          <el-option label="进行中" value="ACTIVE" />
          <el-option label="待接管" value="WAITING_HUMAN" />
          <el-option label="人工中" value="HUMAN_ACTIVE" />
          <el-option label="已结束" value="CLOSED" />
        </el-select>
        <el-button v-if="hasRole('USER')" type="primary" :icon="Plus" @click="onNewSession">新会话</el-button>
        <el-button v-else :icon="Refresh" circle @click="loadSessions" />
      </div>

      <el-radio-group v-if="isAgentView" v-model="statusFilter" size="small" class="queue-switch">
        <el-radio-button value="">全部</el-radio-button>
        <el-radio-button value="WAITING_HUMAN">待接管队列</el-radio-button>
        <el-radio-button value="HUMAN_ACTIVE">人工中</el-radio-button>
      </el-radio-group>

      <div v-loading="loadingSessions" class="session-list">
        <div
          v-for="s in sessions"
          :key="s.id"
          class="session-item"
          :class="{ active: s.id === currentId }"
          @click="openSession(s.id)"
        >
          <div class="row1">
            <span class="stitle">#{{ s.id }} {{ s.title }}</span>
            <el-tag :type="statusTag[s.status].type" size="small" effect="plain">
              {{ statusTag[s.status].label }}
            </el-tag>
          </div>
          <div class="row2">
            <span>{{ s.ownerName }}</span>
            <span v-if="s.messageCount != null">{{ s.messageCount }} 条</span>
            <span>{{ (s.updatedAt ?? '').replace('T', ' ').slice(5, 16) }}</span>
          </div>
        </div>
        <el-empty v-if="!loadingSessions && sessions.length === 0" description="暂无会话" :image-size="60" />
      </div>
      <div class="aside-foot">共 {{ total }} 个会话</div>
    </el-aside>

    <!-- 右：消息流 -->
    <el-container class="right">
      <div class="msg-head">
        <template v-if="current">
          <span class="mt">{{ current.title }}</span>
          <el-tag :type="statusTag[current.status].type" size="small">{{ statusTag[current.status].label }}</el-tag>
          <el-tag v-if="current.agentName" size="small" effect="plain">客服：{{ current.agentName }}</el-tag>
        </template>
        <span v-else class="mt">选择一个会话开始</span>
        <div class="head-actions">
          <el-button
            v-if="current && hasRole('USER') && current.status === 'ACTIVE'"
            size="small"
            :icon="SwitchButton"
            :loading="acting"
            @click="onHandoff"
          >
            转人工
          </el-button>
          <el-button
            v-if="current && isAgentView && current.status === 'WAITING_HUMAN'"
            size="small"
            type="warning"
            :loading="acting"
            @click="onTakeover"
          >
            接管会话
          </el-button>
          <el-button
            v-if="current && current.status !== 'CLOSED' && hasRole('USER')"
            size="small"
            :icon="Tickets"
            @click="openTicketDialog"
          >
            一键转工单
          </el-button>
        </div>
      </div>

      <div ref="flowRef" v-loading="loadingMessages" class="msg-flow">
        <el-empty v-if="!loadingMessages && messages.length === 0" description="暂无消息，向优小智提个问题吧" />
        <div
          v-for="m in messages"
          :key="m.id"
          class="msg-row"
          :class="m.role === 'USER' ? 'mine' : 'theirs'"
        >
          <div class="bubble">
            <div class="meta">
              <span class="who">{{ m.role === 'USER' ? '我' : m.role === 'AGENT' ? (current?.agentName || '人工客服') : '优小智' }}</span>
              <span class="time">{{ (m.createdAt ?? '').replace('T', ' ').slice(5, 16) }}</span>
              <el-tag v-if="m.degraded" size="small" type="info" effect="plain">降级回答</el-tag>
            </div>
            <div class="content">{{ m.content }}</div>

            <template v-if="m.role === 'ASSISTANT'">
              <el-alert
                v-if="m.confidence === 'low'"
                class="conf-alert"
                type="warning"
                :closable="false"
                show-icon
                title="置信度较低：答案仅供参考，请以官方最新口径为准"
              />
              <el-alert
                v-if="m.needHuman"
                class="conf-alert"
                type="warning"
                :closable="false"
                show-icon
                title="未能给出可靠答案，建议转人工处理"
              />

              <div v-if="m.citations && m.citations.length" class="cites">
                <div class="cites-title">参考依据（{{ m.citations.length }}）</div>
                <a
                  v-for="c in m.citations"
                  :key="c.chunkId"
                  class="cite-card"
                  :href="c.url || '#'"
                  target="_blank"
                  rel="noopener noreferrer"
                >
                  <div class="cite-head">
                    <el-icon><ChatDotRound /></el-icon>
                    <span class="cite-title">{{ c.title }}</span>
                    <el-tag size="small" effect="plain">{{ c.publishedAt ?? '发布时间未知' }}</el-tag>
                  </div>
                  <div v-if="c.heading" class="cite-heading">{{ c.heading }}</div>
                  <div class="cite-snippet">{{ c.snippet }}</div>
                  <div class="cite-url">{{ c.url || '暂无来源链接' }} ↗</div>
                </a>
              </div>

              <div v-if="hasRole('USER')" class="rate">
                <el-button
                  link :type="m.rating === 'UP' ? 'primary' : 'info'"
                  size="small"
                  @click="onRate(m, 'UP')"
                >👍 有用</el-button>
                <el-button
                  link :type="m.rating === 'DOWN' ? 'danger' : 'info'"
                  size="small"
                  @click="onRate(m, 'DOWN')"
                >👎 无用</el-button>
              </div>
            </template>
          </div>
        </div>
      </div>

      <div class="input-bar">
        <div v-if="sendHint" class="hint">{{ sendHint }}</div>
        <div class="input-row">
          <el-input
            v-model="input"
            type="textarea"
            :rows="2"
            :disabled="!canSend || sending"
            placeholder="输入你的问题，Enter 发送，Shift+Enter 换行"
            @keydown.enter.exact.prevent="onSend"
          />
          <el-button
            type="primary"
            :icon="MagicStick"
            :loading="sending"
            :disabled="!canSend"
            class="send-btn"
            @click="onSend"
          >
            发送
          </el-button>
        </div>
      </div>
    </el-container>

    <!-- 一键转工单 -->
    <el-dialog v-model="ticketDialog" title="一键转工单" width="480px">
      <el-form :model="ticketForm" label-width="80px">
        <el-form-item label="标题" required>
          <el-input v-model="ticketForm.title" maxlength="100" show-word-limit />
        </el-form-item>
        <el-form-item label="分类">
          <el-select v-model="ticketForm.category" style="width: 100%">
            <el-option v-for="c in CATEGORIES" :key="c" :label="c" :value="c" />
          </el-select>
        </el-form-item>
        <el-form-item label="优先级">
          <el-radio-group v-model="ticketForm.priority">
            <el-radio-button value="LOW">低</el-radio-button>
            <el-radio-button value="MEDIUM">中</el-radio-button>
            <el-radio-button value="HIGH">高</el-radio-button>
            <el-radio-button value="URGENT">紧急</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="ticketForm.content" type="textarea" :rows="4" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ticketDialog = false">取消</el-button>
        <el-button type="primary" :loading="ticketLoading" @click="submitTicket">创建工单</el-button>
      </template>
    </el-dialog>
  </el-container>
</template>

<style scoped>
.chat {
  height: calc(100vh - 92px);
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  overflow: hidden;
}
.aside {
  border-right: 1px solid #ebeef5;
  display: flex;
  flex-direction: column;
  background: #fafbfc;
}
.aside-head {
  display: flex;
  gap: 8px;
  padding: 12px;
  border-bottom: 1px solid #ebeef5;
}
.queue-switch {
  padding: 8px 12px 0;
}
.session-list {
  flex: 1;
  overflow: auto;
  padding: 8px;
}
.session-item {
  padding: 10px 12px;
  border-radius: 6px;
  cursor: pointer;
  margin-bottom: 4px;
}
.session-item:hover {
  background: #eef2f8;
}
.session-item.active {
  background: #e8f1ff;
}
.row1 {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
}
.stitle {
  font-size: 14px;
  color: #303133;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.row2 {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: #909399;
  margin-top: 4px;
}
.aside-foot {
  padding: 8px;
  text-align: center;
  font-size: 12px;
  color: #c0c4cc;
  border-top: 1px solid #ebeef5;
}
.right {
  flex-direction: column;
}
.msg-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  border-bottom: 1px solid #ebeef5;
}
.mt {
  font-weight: 600;
  color: #303133;
}
.head-actions {
  margin-left: auto;
  display: flex;
  gap: 8px;
}
.msg-flow {
  flex: 1;
  overflow: auto;
  padding: 16px;
  background: #f7f9fc;
}
.msg-row {
  display: flex;
  margin-bottom: 14px;
}
.msg-row.mine {
  justify-content: flex-end;
}
.bubble {
  max-width: 72%;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 8px;
  padding: 10px 12px;
}
.mine .bubble {
  background: #ecf5ff;
  border-color: #d9ecff;
}
.meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 6px;
}
.who {
  font-size: 12px;
  font-weight: 600;
  color: #409eff;
}
.time {
  font-size: 11px;
  color: #c0c4cc;
}
.content {
  font-size: 14px;
  color: #303133;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
.conf-alert {
  margin-top: 8px;
}
.cites {
  margin-top: 10px;
  border-top: 1px dashed #dcdfe6;
  padding-top: 8px;
}
.cites-title {
  font-size: 12px;
  color: #909399;
  margin-bottom: 6px;
}
.cite-card {
  display: block;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
  padding: 8px 10px;
  margin-bottom: 6px;
  text-decoration: none;
  background: #fafcff;
  transition: all 0.15s;
}
.cite-card:hover {
  border-color: #409eff;
  box-shadow: 0 2px 8px rgba(64, 158, 255, 0.15);
}
.cite-head {
  display: flex;
  align-items: center;
  gap: 6px;
  color: #409eff;
}
.cite-title {
  font-size: 13px;
  font-weight: 600;
  color: #303133;
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cite-heading {
  font-size: 12px;
  color: #909399;
  margin-top: 4px;
}
.cite-snippet {
  font-size: 12px;
  color: #606266;
  margin-top: 4px;
  line-height: 1.5;
}
.cite-url {
  font-size: 11px;
  color: #409eff;
  margin-top: 4px;
  word-break: break-all;
}
.rate {
  margin-top: 6px;
  display: flex;
  gap: 4px;
}
.input-bar {
  border-top: 1px solid #ebeef5;
  padding: 10px 16px;
  background: #fff;
}
.hint {
  font-size: 12px;
  color: #e6a23c;
  margin-bottom: 6px;
}
.input-row {
  display: flex;
  gap: 10px;
  align-items: flex-end;
}
.send-btn {
  height: 40px;
}
</style>
