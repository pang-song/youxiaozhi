import { http, setSession } from './request'
import type { LoginResult, LoginUser } from './types'

/** 登录成功后写入本地会话（token + user），返回登录结果供 store 同步状态 */
export async function login(username: string, password: string): Promise<LoginResult> {
  const data = await http.post<LoginResult>('/api/auth/login', { username, password })
  setSession(data.token, data.user)
  return data
}

export function fetchMe(): Promise<LoginUser> {
  return http.get<LoginUser>('/api/auth/me')
}
