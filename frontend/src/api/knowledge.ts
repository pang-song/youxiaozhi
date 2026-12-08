import { http } from './request'
import type { DocDetail, DocStatus, DocSummary, PageResult } from './types'

export type DocQuery = {
  page?: number
  size?: number
  status?: DocStatus | ''
  keyword?: string
  sort?: 'updatedAtDesc' | 'createdAtDesc'
}

export function listDocuments(params: DocQuery) {
  return http.get<PageResult<DocSummary>>('/api/knowledge/documents', params)
}

export function getDocument(id: number) {
  return http.get<DocDetail>(`/api/knowledge/documents/${id}`)
}

export function uploadDocument(file: File, title?: string) {
  const fd = new FormData()
  fd.append('file', file)
  if (title) fd.append('title', title)
  return http.post<{ id: number; title: string; sourceType: string; status: string; chunkCount: number; parseError: string | null }>(
    '/api/knowledge/documents',
    fd,
  )
}

export function publishDocument(id: number) {
  return http.post<{ id: number; status: string }>(`/api/knowledge/documents/${id}/publish`)
}

export function offlineDocument(id: number) {
  return http.post<{ id: number; status: string }>(`/api/knowledge/documents/${id}/offline`)
}

export function reparseDocument(id: number) {
  return http.post<{ id: number; chunkCount: number; status: string }>(`/api/knowledge/documents/${id}/reparse`)
}
