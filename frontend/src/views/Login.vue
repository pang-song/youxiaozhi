<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { login } from '@/api/auth'
import { useAuth } from '@/store/auth'

const router = useRouter()
const route = useRoute()
const { setAuth } = useAuth()

const form = reactive({ username: '', password: '' })
const loading = ref(false)

const demoAccounts = [
  { username: 'admin01', label: '管理员' },
  { username: 'editor01', label: '知识库编辑' },
  { username: 'user01', label: '普通用户' },
  { username: 'agent01', label: '客服专员' },
  { username: 'supervisor01', label: '质检主管' },
]

function fill(u: string) {
  form.username = u
  form.password = 'demo1234'
}

async function onSubmit() {
  if (!form.username || !form.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    const data = await login(form.username, form.password)
    setAuth(data.token, data.user)
    ElMessage.success(`欢迎，${data.user.nickname}`)
    const redirect = (route.query.redirect as string) || '/chat'
    router.push(redirect)
  } catch {
    // 错误提示已由 request 统一出口处理
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <el-card class="login-card">
      <div class="title">
        <div class="brand">优小智</div>
        <div class="sub">校园智能客服系统</div>
      </div>
      <el-form :model="form" size="large" @submit.prevent="onSubmit">
        <el-form-item>
          <el-input v-model="form.username" placeholder="用户名" :prefix-icon="User" clearable />
        </el-form-item>
        <el-form-item>
          <el-input
            v-model="form.password"
            type="password"
            placeholder="密码"
            :prefix-icon="Lock"
            show-password
            @keyup.enter="onSubmit"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" class="btn" :loading="loading" @click="onSubmit">登 录</el-button>
        </el-form-item>
      </el-form>
      <el-divider>演示账号（密码 demo1234）</el-divider>
      <div class="accounts">
        <el-button v-for="a in demoAccounts" :key="a.username" size="small" @click="fill(a.username)">
          {{ a.label }}
        </el-button>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.login-page {
  height: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #e8f1ff 0%, #f5f7fa 100%);
}
.login-card {
  width: 380px;
  padding: 8px 12px 4px;
}
.title {
  text-align: center;
  margin-bottom: 20px;
}
.brand {
  font-size: 30px;
  font-weight: 700;
  color: #409eff;
  letter-spacing: 4px;
}
.sub {
  font-size: 14px;
  color: #909399;
  margin-top: 6px;
}
.btn {
  width: 100%;
}
.accounts {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  justify-content: center;
  padding-bottom: 12px;
}
</style>
