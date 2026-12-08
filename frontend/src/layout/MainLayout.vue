<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ChatDotRound, Document, Tickets, DataAnalysis, Setting } from '@element-plus/icons-vue'
import { useAuth } from '@/store/auth'
import type { Role } from '@/api/types'

const route = useRoute()
const router = useRouter()
const { state, logout, hasRole } = useAuth()

interface MenuItem {
  path: string
  label: string
  icon: unknown
  roles?: Role[]
}

const menus: MenuItem[] = [
  { path: '/chat', label: '智能问答', icon: ChatDotRound },
  { path: '/docs', label: '文档管理', icon: Document },
  { path: '/tickets', label: '工单台', icon: Tickets, roles: ['ADMIN', 'AGENT', 'USER', 'SUPERVISOR'] },
  { path: '/dashboard', label: '数据看板', icon: DataAnalysis, roles: ['SUPERVISOR', 'ADMIN'] },
  { path: '/admin', label: '管理页', icon: Setting, roles: ['ADMIN'] },
]

const visibleMenus = computed(() =>
  menus.filter((m) => !m.roles || hasRole(...m.roles)),
)

const roleLabel: Record<string, string> = {
  ADMIN: '系统管理员',
  KB_EDITOR: '知识库编辑',
  AGENT: '人工坐席',
  USER: '终端用户',
  SUPERVISOR: '质检主管',
}

function onLogout() {
  logout()
  router.push('/login')
}
</script>

<template>
  <el-container class="layout">
    <el-header class="header" height="60px">
      <div class="brand">
        <span class="logo">优小智</span>
        <span class="sub">校园智能客服</span>
      </div>
      <el-menu
        mode="horizontal"
        router
        :default-active="route.path"
        class="nav"
        :ellipsis="false"
        background-color="#ffffff"
        text-color="#303133"
        active-text-color="#409eff"
      >
        <el-menu-item v-for="m in visibleMenus" :key="m.path" :index="m.path">
          <el-icon><component :is="m.icon" /></el-icon>
          <span>{{ m.label }}</span>
        </el-menu-item>
      </el-menu>
      <div class="user">
        <el-tag size="small" effect="plain">{{ roleLabel[state.user?.role ?? 'USER'] }}</el-tag>
        <span class="nickname">{{ state.user?.nickname || state.user?.username }}</span>
        <el-button link type="primary" @click="onLogout">退出登录</el-button>
      </div>
    </el-header>
    <el-main class="main">
      <router-view />
    </el-main>
  </el-container>
</template>

<style scoped>
.layout {
  height: 100%;
}
.header {
  display: flex;
  align-items: center;
  background: #fff;
  border-bottom: 1px solid #e4e7ed;
  padding: 0 20px;
  gap: 24px;
}
.brand {
  display: flex;
  align-items: baseline;
  gap: 8px;
  white-space: nowrap;
}
.logo {
  font-size: 20px;
  font-weight: 700;
  color: #409eff;
}
.sub {
  font-size: 12px;
  color: #909399;
}
.nav {
  flex: 1;
  border-bottom: none;
}
.user {
  display: flex;
  align-items: center;
  gap: 10px;
  white-space: nowrap;
}
.nickname {
  color: #606266;
  font-size: 14px;
}
.main {
  padding: 16px 20px;
  overflow: auto;
}
</style>
