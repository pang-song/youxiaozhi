import { ElMessage } from 'element-plus'
import { USE_MOCK } from './config'
import { handleMock } from './mock'
import type { ApiEnvelope } from './types'

const TOKEN_KEY = 'yz_token'
const USER_KEY = 'yz_user'

export class ApiError extends Error {
  code: number
  constructor(code: number, message: string) {
    super(message)
    this.code = code
    this.name = 'ApiError'
  }
}

export function getToken(): string | null {
  return localStorage.getItem(TOKEN_KEY)
}

export function setSession(token: string, user: unknown): void {
  localStorage.setItem(TOKEN_KEY, token)
  localStorage.setItem(USER_KEY, JSON.stringify(user))
}

export function clearSession(): void {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
}

export function getStoredUser<T>(): T | null {
  const raw = localStorage.getItem(USER_KEY)
  if (!raw) return null
  try {
    return JSON.parse(raw) as T
  } catch {
    return null
  }
}

function buildQuery(query?: Record<string, unknown>): string {
  if (!query) return ''
  const usp = new URLSearchParams()
  for (const [k, v] of Object.entries(query)) {
    if (v !== undefined && v !== null && v !== '') usp.set(k, String(v))
  }
  const s = usp.toString()
  return s ? `?${s}` : ''
}

/** 40100 → 清会话并回登录页（hash 路由，改 hash 即触发导航，不整页刷新） */
function gotoLogin(): void {
  clearSession()
  if (window.location.hash !== '#/login') {
    window.location.hash = '#/login'
  }
}

/** 统一错误出口：40100 跳登录、40300 提示无权限、其余 message 直接展示（含 40900 后端原因） */
function raise(payload: ApiEnvelope<unknown>): never {
  const code = payload.code
  const msg = payload.message || '请求失败'
  if (code === 40100) {
    ElMessage.error(msg)
    gotoLogin()
  } else if (code === 40300) {
    ElMessage.error(msg || '无权限执行该操作')
  } else {
    // 带上业务码，便于现场直接看到 40900/40000 等契约错误码
    ElMessage.error(`【${code}】${msg}`)
  }
  throw new ApiError(code, msg)
}

export interface RequestOptions {
  query?: Record<string, unknown>
  body?: unknown
  /** GET 时不设置 JSON 头；上传 FormData 时由浏览器自动带 boundary */
  raw?: boolean
}

/**
 * 所有后端请求的唯一入口。
 * mock 模式：直接分发给 src/api/mock.ts；real 模式：fetch + Bearer token + 统一响应解包。
 * 返回 data（成功时），失败时 ElMessage 提示并抛 ApiError。
 */
export async function request<T>(method: string, path: string, opts: RequestOptions = {}): Promise<T> {
  const url = path + buildQuery(opts.query)

  if (USE_MOCK) {
    const payload = await handleMock(method, url, opts.body)
    if (payload.code !== 0) raise(payload as ApiEnvelope<unknown>)
    return payload.data as T
  }

  const headers: Record<string, string> = {}
  const token = getToken()
  if (token) headers['Authorization'] = `Bearer ${token}`

  let bodyInit: BodyInit | undefined
  if (opts.body instanceof FormData) {
    bodyInit = opts.body
  } else if (opts.body !== undefined) {
    headers['Content-Type'] = 'application/json'
    bodyInit = JSON.stringify(opts.body)
  }

  let res: Response
  try {
    res = await fetch(url, { method, headers, body: bodyInit })
  } catch {
    ElMessage.error('网络异常，请确认后端服务已启动')
    throw new ApiError(-1, '网络异常')
  }

  let payload: ApiEnvelope<unknown> | null = null
  try {
    payload = (await res.json()) as ApiEnvelope<unknown>
  } catch {
    payload = null
  }

  if (!payload || typeof payload.code !== 'number') {
    // 后端未按契约返回 JSON（如网关 404/502）
    if (res.status === 401) raise({ code: 40100, message: '未登录或凭证过期', data: null })
    if (res.status === 403) raise({ code: 40300, message: '无权限执行该操作', data: null })
    raise({ code: 50310, message: `服务异常（HTTP ${res.status}）`, data: null })
  }

  if (payload.code !== 0) raise(payload)
  return payload.data as T
}

export const http = {
  get: <T>(path: string, query?: Record<string, unknown>) => request<T>('GET', path, { query }),
  post: <T>(path: string, body?: unknown, query?: Record<string, unknown>) =>
    request<T>('POST', path, { body, query }),
  patch: <T>(path: string, body?: unknown) => request<T>('PATCH', path, { body }),
}
