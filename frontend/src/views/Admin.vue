<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Search } from '@element-plus/icons-vue'
import { getFaultInjection, listAuditLogs, listUsers, setFaultInjection } from '@/api/admin'
import type { AdminUser, AuditLog, FaultType, Role } from '@/api/types'

// ---------- 演示账号（种子数据：5 角色，密码统一 demo1234） ----------
const accounts = [
  { username: 'admin01', nickname: '系统管理员', role: 'ADMIN', desc: '全部权限、审计与故障注入' },
  { username: 'editor01', nickname: '知识库编辑', role: 'KB_EDITOR', desc: '文档上传 / 发布 / 下线 / 重解析' },
  { username: 'agent01', nickname: '客服坐席', role: 'AGENT', desc: '待接管队列、人工回复、工单流转' },
  { username: 'user01', nickname: '学生用户', role: 'USER', desc: '问答、反馈、转人工、提工单' },
  { username: 'supervisor01', nickname: '质检主管', role: 'SUPERVISOR', desc: '数据看板、工单流转（全部）' },
]

// ---------- 审计日志 ----------
const logs = ref<AuditLog[]>([])
const total = ref(0)
const loading = ref(false)
const query = reactive({ action: '', page: 1, size: 15 })

async function loadLogs() {
  loading.value = true
  try {
    const data = await listAuditLogs({ ...query })
    logs.value = data.list
    total.value = data.total
  } catch {
    /* 统一错误出口已提示 */
  } finally {
    loading.value = false
  }
}

function searchLogs() {
  query.page = 1
  loadLogs()
}

// ---------- 用户列表（契约 v1.1 / F15：GET /api/admin/users，只读） ----------
const users = ref<AdminUser[]>([])
const usersTotal = ref(0)
const usersLoading = ref(false)
const usersQuery = reactive({ page: 1, size: 10, role: '' as Role | '' })

async function loadUsers() {
  usersLoading.value = true
  try {
    const data = await listUsers({ ...usersQuery })
    users.value = data.list
    usersTotal.value = data.total
  } catch {
    /* 统一错误出口已提示 */
  } finally {
    usersLoading.value = false
  }
}

function searchUsers() {
  usersQuery.page = 1
  loadUsers()
}

const roleTagType = (r: Role): 'danger' | 'warning' | 'primary' | 'success' | 'info' => ({
  ADMIN: 'danger', KB_EDITOR: 'warning', AGENT: 'primary', USER: 'info', SUPERVISOR: 'success',
} as const)[r] ?? 'info'

// ---------- 故障注入 ----------
const FAULT_OPTIONS: { value: FaultType; label: string; desc: string }[] = [
  { value: 'LLM_TIMEOUT', label: 'LLM 超时', desc: '触发超时→重试→抽取式降级链路' },
  { value: 'LLM_ERROR', label: 'LLM 报错', desc: '模型调用直接失败，返回 50310' },
  { value: 'RETRIEVAL_EMPTY', label: '检索为空', desc: '无召回→兜底话术+转人工' },
  { value: 'LLM_SLOW', label: 'LLM 变慢', desc: '响应显著变慢，演示耗时治理' },
]
const fault = ref<FaultType>('LLM_TIMEOUT')
const faultEnabled = ref(false)
const faultLoading = ref(false)

async function loadFault() {
  try {
    const s = await getFaultInjection()
    // GET 在无故障时返回 { fault: null, enabled: false }，保留当前单选项
    if (s.fault) fault.value = s.fault
    faultEnabled.value = s.enabled
  } catch {
    /* 无 GET 时忽略 */
  }
}

async function applyFault() {
  faultLoading.value = true
  try {
    const s = await setFaultInjection(fault.value, faultEnabled.value)
    faultEnabled.value = s.enabled
    ElMessage.success(
      s.enabled ? `已开启故障注入：${s.fault}（重启后端即恢复）` : `已关闭故障注入：${s.fault}`,
    )
    await loadFault()
    loadLogs()
  } catch {
    /* 已提示 */
  } finally {
    faultLoading.value = false
  }
}

onMounted(() => {
  loadLogs()
  loadFault()
  loadUsers()
})
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="toolbar">
        <span class="page-title">管理页</span>
        <div class="spacer" />
        <span class="tip">仅 ADMIN 可访问</span>
      </div>
    </template>

    <el-tabs>
      <!-- 审计日志 -->
      <el-tab-pane label="审计日志">
        <div class="log-bar">
          <el-input
            v-model="query.action"
            placeholder="按动作过滤，如 LOGIN / DOCUMENT_PUBLISH"
            clearable
            style="width: 300px"
            :prefix-icon="Search"
            @keyup.enter="searchLogs"
            @clear="searchLogs"
          />
          <el-button type="primary" :icon="Search" @click="searchLogs">查询</el-button>
          <el-button :icon="Refresh" circle @click="loadLogs" />
          <div class="spacer" />
          <span class="tip">共 {{ total }} 条</span>
        </div>
        <el-table v-loading="loading" :data="logs" stripe size="small">
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="operator" label="操作人" width="110" />
          <el-table-column prop="action" label="动作" width="190" show-overflow-tooltip />
          <el-table-column label="对象" width="180" show-overflow-tooltip>
            <template #default="{ row }">
              {{ row.targetType || '—' }}{{ row.targetId ? ' #' + row.targetId : '' }}
            </template>
          </el-table-column>
          <el-table-column prop="detail" label="详情" min-width="220" show-overflow-tooltip>
            <template #default="{ row }">{{ row.detail || '—' }}</template>
          </el-table-column>
          <el-table-column prop="createdAt" label="时间" width="160">
            <template #default="{ row }">{{ (row.createdAt || '').replace('T', ' ') }}</template>
          </el-table-column>
          <template #empty>
            <el-empty description="暂无审计记录" :image-size="70" />
          </template>
        </el-table>
        <div class="pager">
          <el-pagination
            v-model:current-page="query.page"
            :page-size="query.size"
            :total="total"
            layout="prev, pager, next"
            background
            @current-change="loadLogs"
          />
        </div>
      </el-tab-pane>

      <!-- 用户列表（契约 v1.1 / F15） -->
      <el-tab-pane label="用户">
        <div class="log-bar">
          <el-select
            v-model="usersQuery.role"
            placeholder="按角色筛选"
            clearable
            style="width: 190px"
            @change="searchUsers"
          >
            <el-option label="全部角色" value="" />
            <el-option label="ADMIN" value="ADMIN" />
            <el-option label="KB_EDITOR" value="KB_EDITOR" />
            <el-option label="AGENT" value="AGENT" />
            <el-option label="USER" value="USER" />
            <el-option label="SUPERVISOR" value="SUPERVISOR" />
          </el-select>
          <el-button type="primary" :icon="Search" @click="searchUsers">查询</el-button>
          <el-button :icon="Refresh" circle @click="loadUsers" />
          <div class="spacer" />
          <span class="tip">共 {{ usersTotal }} 个账号（只读，不提供增删改）</span>
        </div>
        <el-table v-loading="usersLoading" :data="users" stripe size="small">
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="username" label="用户名" width="140" />
          <el-table-column prop="nickname" label="昵称" width="150" />
          <el-table-column label="角色" width="140">
            <template #default="{ row }">
              <el-tag size="small" :type="roleTagType(row.role)">{{ row.role }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="90" align="center">
            <template #default="{ row }">
              <el-tag size="small" effect="plain" :type="row.enabled ? 'success' : 'danger'">
                {{ row.enabled ? '启用' : '禁用' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="创建时间" width="170">
            <template #default="{ row }">{{ (row.createdAt || '').replace('T', ' ') }}</template>
          </el-table-column>
          <template #empty>
            <el-empty description="暂无用户" :image-size="70" />
          </template>
        </el-table>
        <div class="pager">
          <el-pagination
            v-model:current-page="usersQuery.page"
            :page-size="usersQuery.size"
            :total="usersTotal"
            layout="prev, pager, next"
            background
            @current-change="loadUsers"
          />
        </div>
      </el-tab-pane>

      <!-- 故障注入 -->
      <el-tab-pane label="故障注入">
        <el-alert
          class="fault-alert"
          type="warning"
          :closable="false"
          show-icon
          title="演示开关（F07）：状态存于后端内存，重启即关闭；同一时刻仅一个故障生效"
        />
        <div class="fault-box">
          <el-radio-group v-model="fault" class="fault-radios">
            <el-radio v-for="o in FAULT_OPTIONS" :key="o.value" :value="o.value" border>
              {{ o.label }}
            </el-radio>
          </el-radio-group>
          <div class="fault-desc">
            说明：{{ FAULT_OPTIONS.find((o) => o.value === fault)?.desc }}
          </div>
          <div class="fault-actions">
            <el-switch v-model="faultEnabled" active-text="启用" inactive-text="关闭" />
            <el-button type="primary" :loading="faultLoading" @click="applyFault">
              应用
            </el-button>
            <el-tag :type="faultEnabled ? 'danger' : 'success'" size="small">
              当前状态：{{ faultEnabled ? `已启用 ${fault}` : '未启用' }}
            </el-tag>
          </div>
        </div>
      </el-tab-pane>

      <!-- 演示账号 -->
      <el-tab-pane label="演示账号">
        <el-table :data="accounts" stripe size="small" border>
          <el-table-column prop="username" label="用户名" width="130" />
          <el-table-column prop="nickname" label="昵称" width="130" />
          <el-table-column label="角色" width="150">
            <template #default="{ row }">
              <el-tag size="small" effect="plain">{{ row.role }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="desc" label="权限说明" min-width="260" />
          <el-table-column label="密码" width="120">
            <template #default>demo1234</template>
          </el-table-column>
        </el-table>
        <div class="tip pad">与后端 schema.sql 种子数据保持一致（5 角色幂等插入）。</div>
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
}
.page-title {
  font-weight: 600;
  font-size: 15px;
}
.spacer {
  flex: 1;
}
.tip {
  color: #909399;
  font-size: 12px;
}
.pad {
  margin-top: 10px;
}
.log-bar {
  display: flex;
  gap: 10px;
  align-items: center;
  margin-bottom: 12px;
}
.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}
.fault-alert {
  margin-bottom: 14px;
}
.fault-box {
  padding: 8px 4px;
}
.fault-radios {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}
.fault-desc {
  color: #606266;
  font-size: 13px;
  margin: 12px 0;
}
.fault-actions {
  display: flex;
  align-items: center;
  gap: 16px;
}
</style>
