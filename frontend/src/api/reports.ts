import { http } from './request'
import type { KnowledgeUsage, ModelUsage } from './types'

export function knowledgeUsage(days = 7) {
  return http.get<KnowledgeUsage>('/api/reports/knowledge-usage', { days })
}

export function modelUsage(days = 7) {
  return http.get<ModelUsage>('/api/reports/model-usage', { days })
}
