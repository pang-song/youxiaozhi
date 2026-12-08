import { http } from './request'
import type { AskResult, ChatMessage, ChatSession, PageResult, SessionStatus } from './types'

export function listSessions(params: { status?: SessionStatus | ''; page?: number; size?: number }) {
  return http.get<PageResult<ChatSession>>('/api/chat/sessions', params)
}

export function createSession() {
  return http.post<ChatSession>('/api/chat/sessions')
}

export function listMessages(sessionId: number, page = 1, size = 50) {
  return http.get<PageResult<ChatMessage>>(`/api/chat/sessions/${sessionId}/messages`, { page, size })
}

export function sendMessage(sessionId: number, content: string) {
  return http.post<AskResult>(`/api/chat/sessions/${sessionId}/messages`, { content })
}

export function handoff(sessionId: number) {
  return http.post<{ id: number; status: string }>(`/api/chat/sessions/${sessionId}/handoff`)
}

export function takeover(sessionId: number) {
  return http.post<{ id: number; status: string; agentId: number; agentName: string }>(
    `/api/chat/sessions/${sessionId}/takeover`,
  )
}

export function feedback(messageId: number, rating: 'UP' | 'DOWN') {
  return http.post<{ id: number; rating: 'UP' | 'DOWN' }>(`/api/chat/messages/${messageId}/feedback`, { rating })
}
