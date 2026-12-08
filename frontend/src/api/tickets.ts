import { http } from './request'
import type { CreateTicketInput, PageResult, Ticket, TicketHistoryEntry, TicketPatchResult, TicketStatus } from './types'

export type TicketQuery = {
  status?: TicketStatus | ''
  priority?: string
  category?: string
  page?: number
  size?: number
}

export function listTickets(params: TicketQuery) {
  return http.get<PageResult<Ticket>>('/api/tickets', params)
}

export function createTicket(input: CreateTicketInput) {
  return http.post<{ id: number; status: string; category: string; priority: string; createdAt: string }>(
    '/api/tickets',
    input,
  )
}

export function patchTicketStatus(id: number, targetStatus: TicketStatus) {
  return http.patch<TicketPatchResult>(`/api/tickets/${id}/status`, { targetStatus })
}

/** 契约 v1.1：GET /api/tickets/{id}/history（完整留痕，时间字段为 createdAt） */
export function fetchTicketHistory(id: number) {
  return http.get<TicketHistoryEntry[]>(`/api/tickets/${id}/history`)
}
