import { http } from './request'
import type { AdminUser, AuditLog, FaultState, FaultType, PageResult } from './types'

export function listAuditLogs(params: { action?: string; page?: number; size?: number }) {
  return http.get<PageResult<AuditLog>>('/api/admin/audit-logs', params)
}

/** 契约 v1.1（F15）：用户列表，ADMIN 只读，可按 role 筛选 */
export function listUsers(params: { page?: number; size?: number; role?: string }) {
  return http.get<PageResult<AdminUser>>('/api/admin/users', params)
}

export function getFaultInjection() {
  return http.get<FaultState>('/api/admin/fault-injection')
}

export function setFaultInjection(fault: FaultType, enabled: boolean) {
  return http.post<FaultState>('/api/admin/fault-injection', { fault, enabled })
}
