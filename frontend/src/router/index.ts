import { createRouter, createWebHashHistory } from 'vue-router'
import type { RouteRecordRaw } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuth } from '@/store/auth'
import type { Role } from '@/api/types'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/Login.vue'),
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    component: () => import('@/layout/MainLayout.vue'),
    redirect: '/chat',
    children: [
      { path: 'chat', name: 'chat', component: () => import('@/views/Chat.vue'), meta: { title: '智能问答' } },
      { path: 'docs', name: 'docs', component: () => import('@/views/Docs.vue'), meta: { title: '文档管理' } },
      { path: 'tickets', name: 'tickets', component: () => import('@/views/Tickets.vue'), meta: { title: '工单台', roles: ['ADMIN', 'AGENT', 'USER', 'SUPERVISOR'] as Role[] } },
      {
        path: 'dashboard',
        name: 'dashboard',
        component: () => import('@/views/Dashboard.vue'),
        meta: { title: '数据看板', roles: ['SUPERVISOR', 'ADMIN'] as Role[] },
      },
      {
        path: 'admin',
        name: 'admin',
        component: () => import('@/views/Admin.vue'),
        meta: { title: '管理页', roles: ['ADMIN'] as Role[] },
      },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/chat' },
]

const router = createRouter({
  history: createWebHashHistory(),
  routes,
})

router.beforeEach((to) => {
  const { isLoggedIn, state } = useAuth()
  const isPublic = !!to.meta.public

  if (!isPublic && !isLoggedIn.value) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if (isPublic && isLoggedIn.value && to.name === 'login') {
    return '/chat'
  }
  const roles = to.meta.roles as Role[] | undefined
  if (roles && state.user && !roles.includes(state.user.role)) {
    ElMessage.warning('无权限访问该页面')
    return '/chat'
  }
  return true
})

export default router
