import { reactive, computed } from 'vue'
import { clearSession, getStoredUser, getToken, setSession } from '@/api/request'
import type { LoginUser, Role } from '@/api/types'

interface AuthState {
  token: string | null
  user: LoginUser | null
}

const state = reactive<AuthState>({
  token: getToken(),
  user: getStoredUser<LoginUser>(),
})

export function useAuth() {
  const isLoggedIn = computed(() => !!state.token)
  const role = computed<Role | null>(() => state.user?.role ?? null)

  function setAuth(token: string, user: LoginUser) {
    setSession(token, user)
    state.token = token
    state.user = user
  }

  function logout() {
    clearSession()
    state.token = null
    state.user = null
    window.location.hash = '#/login'
  }

  function hasRole(...roles: Role[]): boolean {
    return !!state.user && roles.includes(state.user.role)
  }

  return { state, isLoggedIn, role, setAuth, logout, hasRole }
}
