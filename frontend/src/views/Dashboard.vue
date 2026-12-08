<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { knowledgeUsage, modelUsage } from '@/api/reports'
import type { KnowledgeUsage, ModelUsage } from '@/api/types'

const days = ref(7)
const ku = ref<KnowledgeUsage | null>(null)
const mu = ref<ModelUsage | null>(null)
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const [a, b] = await Promise.all([knowledgeUsage(days.value), modelUsage(days.value)])
    ku.value = a
    mu.value = b
  } catch {
    /* 统一错误出口已提示 */
  } finally {
    loading.value = false
  }
}

const pct = (v: number) => `${(v * 100).toFixed(1)}%`
const sec = (ms: number) => `${(ms / 1000).toFixed(1)} s`

onMounted(load)
</script>

<template>
  <div v-loading="loading" class="dash">
    <div class="toolbar">
      <span class="page-title">数据看板</span>
      <el-radio-group v-model="days" size="small" @change="load">
        <el-radio-button :value="7">近 7 天</el-radio-button>
        <el-radio-button :value="30">近 30 天</el-radio-button>
      </el-radio-group>
      <el-button :icon="Refresh" circle size="small" @click="load" />
      <span class="note">所有数字来自后端真实统计（model_call_log / chat_message），口径见各卡片说明</span>
    </div>

    <el-row :gutter="16">
      <!-- 知识使用 -->
      <el-col :span="12">
        <el-card shadow="never" class="card">
          <template #header>
            <div class="card-head">
              <span>知识库使用情况</span>
              <el-tag size="small" effect="plain">近 {{ ku?.periodDays ?? days }} 天</el-tag>
            </div>
          </template>
          <el-table v-if="ku" :data="[
            { name: '问答量', value: ku.qaTotal, def: ku.definition.qaTotal || '问答总条数' },
            { name: '引用命中率', value: pct(ku.citationHitRate), def: ku.definition.citationHitRate },
            { name: '无答案率', value: pct(ku.noAnswerRate), def: ku.definition.noAnswerRate },
            { name: '满意度', value: pct(ku.satisfaction), def: ku.definition.satisfaction },
            { name: '平均响应时间', value: sec(ku.avgResponseMs), def: ku.definition.avgResponseMs },
          ]" size="small" border>            <el-table-column prop="name" label="指标" width="130" />
            <el-table-column prop="value" label="数值" width="110" align="right" />
            <el-table-column label="口径（后端 definition）">
              <template #default="{ row }">
                <span class="def">{{ row.def || '—' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-col>

      <!-- 模型使用 -->
      <el-col :span="12">
        <el-card shadow="never" class="card">
          <template #header>
            <div class="card-head">
              <span>模型调用情况</span>
              <el-tag size="small" effect="plain">近 {{ mu?.periodDays ?? days }} 天</el-tag>
            </div>
          </template>
          <el-table v-if="mu" :data="[
            { name: '调用次数', value: mu.calls, def: mu.definition.calls || 'model_call_log 记录条数' },
            { name: '失败次数', value: mu.failures, def: mu.definition.failures || 'success=0 的记录数' },
            { name: 'p50 耗时', value: sec(mu.p50Ms), def: mu.definition.p50Ms },
            { name: 'p95 耗时', value: sec(mu.p95Ms), def: mu.definition.p95Ms || mu.definition.p50Ms },
            { name: 'prompt tokens', value: mu.promptTokens.toLocaleString(), def: mu.definition.promptTokens || 'prompt_tokens 求和' },
            { name: 'completion tokens', value: mu.completionTokens.toLocaleString(), def: mu.definition.completionTokens || 'completion_tokens 求和' },
            { name: '估算费用（元）', value: mu.estimatedCost.toFixed(2), def: mu.definition.estimatedCost },
          ]" size="small" border>
            <el-table-column prop="name" label="指标" width="140" />
            <el-table-column prop="value" label="数值" width="120" align="right" />
            <el-table-column label="口径（后端 definition）">
              <template #default="{ row }">
                <span class="def">{{ row.def || '—' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
}
.page-title {
  font-weight: 600;
  font-size: 15px;
}
.note {
  color: #909399;
  font-size: 12px;
}
.card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-weight: 600;
}
.def {
  color: #909399;
  font-size: 12px;
  line-height: 1.5;
}
</style>
