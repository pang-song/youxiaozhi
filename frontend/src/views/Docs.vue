<script setup lang="ts">
import { onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  Download, Refresh, Search, Upload,
} from '@element-plus/icons-vue'
import {
  getDocument, listDocuments, offlineDocument, publishDocument, reparseDocument, uploadDocument,
} from '@/api/knowledge'
import type { DocDetail, DocStatus, DocSummary } from '@/api/types'
import { useAuth } from '@/store/auth'

const { hasRole } = useAuth()

const isEditor = () => hasRole('KB_EDITOR')

// ---------- 列表 ----------
const list = ref<DocSummary[]>([])
const total = ref(0)
const loading = ref(false)
const query = reactive({
  page: 1,
  size: 10,
  status: '' as DocStatus | '',
  keyword: '',
  sort: 'updatedAtDesc' as 'updatedAtDesc' | 'createdAtDesc',
})

async function load() {
  loading.value = true
  try {
    const data = await listDocuments({ ...query })
    list.value = data.list
    total.value = data.total
  } catch {
    /* 统一错误出口已提示 */
  } finally {
    loading.value = false
  }
}

function onSearch() {
  query.page = 1
  load()
}
watch(() => [query.status, query.sort], onSearch)
watch(() => query.page, load)

// ---------- 详情抽屉 ----------
const drawer = ref(false)
const detail = ref<DocDetail | null>(null)
const detailLoading = ref(false)

async function openDetail(row: DocSummary) {
  drawer.value = true
  detailLoading.value = true
  try {
    detail.value = await getDocument(row.id)
  } catch {
    detail.value = null
  } finally {
    detailLoading.value = false
  }
}

// ---------- 状态机操作 ----------
const actingId = ref<number | null>(null)

async function act(row: DocSummary, kind: 'publish' | 'offline' | 'reparse') {
  actingId.value = row.id
  try {
    if (kind === 'publish') await publishDocument(row.id)
    else if (kind === 'offline') await offlineDocument(row.id)
    else await reparseDocument(row.id)
    ElMessage.success(
      kind === 'publish' ? '发布成功' : kind === 'offline' ? '已下线' : '重新解析完成',
    )
    await load()
    if (drawer.value && detail.value?.id === row.id) openDetail(row)
  } catch {
    // 40900 的后端 message 已由统一出口展示（如"文档已是 PUBLISHED，不能重复发布"）
  } finally {
    actingId.value = null
  }
}

// ---------- 上传 ----------
const uploadDialog = ref(false)
const uploadFile = ref<File | null>(null)
const uploadTitle = ref('')
const uploading = ref(false)

function onFileChange(file: { raw: File }) {
  uploadFile.value = file.raw
}

function beforeUpload(raw: File) {
  const name = raw.name.toLowerCase()
  if (!/\.(txt|md|pdf)$/.test(name)) {
    ElMessage.error('仅支持 TXT / MD / PDF 类型')
    return false
  }
  if (raw.size > 20 * 1024 * 1024) {
    ElMessage.error('文件不能超过 20MB')
    return false
  }
  return true
}

async function submitUpload() {
  if (!uploadFile.value) {
    ElMessage.warning('请先选择文件')
    return
  }
  if (!beforeUpload(uploadFile.value)) return
  uploading.value = true
  try {
    const doc = await uploadDocument(uploadFile.value, uploadTitle.value || undefined)
    ElMessage.success(`《${doc.title}》上传成功，状态 ${doc.status}（待发布）`)
    uploadDialog.value = false
    uploadFile.value = null
    uploadTitle.value = ''
    query.page = 1
    await load()
  } catch {
    /* 41300 等已提示 */
  } finally {
    uploading.value = false
  }
}

const statusTag = (s: DocStatus) => (s === 'PUBLISHED'
  ? { label: '已发布', type: 'success' as const }
  : { label: '已下线', type: 'info' as const })

onMounted(load)
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="toolbar">
        <span class="page-title">文档管理</span>
        <el-select v-model="query.status" placeholder="状态" clearable style="width: 130px">
          <el-option label="全部状态" value="" />
          <el-option label="已发布" value="PUBLISHED" />
          <el-option label="已下线" value="OFFLINE" />
        </el-select>
        <el-select v-model="query.sort" style="width: 170px">
          <el-option label="按更新时间降序" value="updatedAtDesc" />
          <el-option label="按创建时间降序" value="createdAtDesc" />
        </el-select>
        <el-input
          v-model="query.keyword"
          placeholder="按标题搜索"
          clearable
          style="width: 220px"
          :prefix-icon="Search"
          @keyup.enter="onSearch"
          @clear="onSearch"
        />
        <el-button type="primary" :icon="Search" @click="onSearch">查询</el-button>
        <el-button :icon="Refresh" circle @click="load" />
        <div class="spacer" />
        <el-button v-if="isEditor()" type="success" :icon="Upload" @click="uploadDialog = true">
          上传文档
        </el-button>
      </div>
    </template>

    <el-table v-loading="loading" :data="list" stripe @row-click="openDetail" class="doc-table">
      <el-table-column prop="id" label="ID" width="70" />
      <el-table-column prop="title" label="标题" min-width="220" show-overflow-tooltip />
      <el-table-column prop="sourceType" label="类型" width="80" align="center" />
      <el-table-column label="状态" width="90" align="center">
        <template #default="{ row }">
          <el-tag :type="statusTag(row.status).type" size="small" effect="plain">
            {{ statusTag(row.status).label }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="chunkCount" label="分块数" width="80" align="center" />
      <el-table-column prop="businessCategory" label="业务域" width="130" show-overflow-tooltip>
        <template #default="{ row }">{{ row.businessCategory || '—' }}</template>
      </el-table-column>
      <el-table-column prop="publishedAt" label="发布时间" width="110">
        <template #default="{ row }">{{ row.publishedAt || '—' }}</template>
      </el-table-column>
      <el-table-column prop="updatedAt" label="更新时间" width="160">
        <template #default="{ row }">{{ (row.updatedAt || '').replace('T', ' ') }}</template>
      </el-table-column>
      <el-table-column v-if="isEditor()" label="操作" width="230" align="center" fixed="right">
        <template #default="{ row }">
          <el-button
            v-if="row.status === 'OFFLINE'"
            size="small"
            type="success"
            :loading="actingId === row.id"
            @click.stop="act(row, 'publish')"
          >发布</el-button>
          <el-button
            v-else
            size="small"
            type="warning"
            :loading="actingId === row.id"
            @click.stop="act(row, 'offline')"
          >下线</el-button>
          <el-button
            size="small"
            :loading="actingId === row.id"
            @click.stop="act(row, 'reparse')"
          >重解析</el-button>
          <el-button size="small" link type="primary" @click.stop="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty description="暂无文档" :image-size="80" />
      </template>
    </el-table>

    <div class="pager">
      <span class="total">共 {{ total }} 篇</span>
      <el-pagination
        v-model:current-page="query.page"
        :page-size="query.size"
        :total="total"
        layout="prev, pager, next"
        background
      />
    </div>

    <!-- 详情抽屉 -->
    <el-drawer v-model="drawer" title="文档详情" size="440px">
      <div v-loading="detailLoading">
        <template v-if="detail">
          <el-descriptions :column="1" border size="small">
            <el-descriptions-item label="标题">{{ detail.title }}</el-descriptions-item>
            <el-descriptions-item label="状态">
              <el-tag :type="statusTag(detail.status).type" size="small">
                {{ statusTag(detail.status).label }}
              </el-tag>
            </el-descriptions-item>
            <el-descriptions-item label="类型">{{ detail.sourceType }}</el-descriptions-item>
            <el-descriptions-item label="分块数（chunk）">{{ detail.chunkCount }}</el-descriptions-item>
            <el-descriptions-item label="业务域">{{ detail.businessCategory || '—' }}</el-descriptions-item>
            <el-descriptions-item label="业务点">{{ detail.businessPoint || '—' }}</el-descriptions-item>
            <el-descriptions-item label="适用期间">{{ detail.effectivePeriod || '—' }}</el-descriptions-item>
            <el-descriptions-item label="发布时间">{{ detail.publishedAt || '—' }}</el-descriptions-item>
            <el-descriptions-item label="上传者">{{ detail.uploader || '—' }}</el-descriptions-item>
            <el-descriptions-item label="创建时间">{{ detail.createdAt || '—' }}</el-descriptions-item>
            <el-descriptions-item label="更新时间">{{ detail.updatedAt || '—' }}</el-descriptions-item>
            <el-descriptions-item label="来源 URL">
              <a v-if="detail.sourceUrl" :href="detail.sourceUrl" target="_blank" rel="noopener">
                {{ detail.sourceUrl }}
              </a>
              <span v-else>—</span>
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.parseError" label="解析错误">
              <el-tag type="danger" size="small">{{ detail.parseError }}</el-tag>
            </el-descriptions-item>
          </el-descriptions>
          <div v-if="isEditor()" class="drawer-actions">
            <el-button
              v-if="detail.status === 'OFFLINE'"
              type="success"
              :loading="actingId === detail.id"
              @click="act(detail, 'publish')"
            >发布</el-button>
            <el-button
              v-else
              type="warning"
              :loading="actingId === detail.id"
              @click="act(detail, 'offline')"
            >下线</el-button>
            <el-button
              :loading="actingId === detail.id"
              @click="act(detail, 'reparse')"
            >重新解析</el-button>
          </div>
        </template>
      </div>
    </el-drawer>

    <!-- 上传对话框 -->
    <el-dialog v-model="uploadDialog" title="上传文档" width="460px">
      <el-form label-width="80px">
        <el-form-item label="标题">
          <el-input v-model="uploadTitle" placeholder="留空则取文件名" />
        </el-form-item>
        <el-form-item label="文件" required>
          <el-upload
            :auto-upload="false"
            :limit="1"
            :on-change="onFileChange"
            :on-remove="() => (uploadFile = null)"
            accept=".txt,.md,.pdf"
          >
            <el-button :icon="Download">选择文件</el-button>
            <template #tip>
              <div class="tip">支持 TXT / MD / PDF，不超过 20MB</div>
            </template>
          </el-upload>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="uploadDialog = false">取消</el-button>
        <el-button type="primary" :loading="uploading" @click="submitUpload">上传</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.page-title {
  font-weight: 600;
  font-size: 15px;
  margin-right: 6px;
}
.spacer {
  flex: 1;
}
.doc-table {
  cursor: pointer;
}
.pager {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 14px;
  margin-top: 14px;
}
.total {
  color: #909399;
  font-size: 13px;
}
.drawer-actions {
  margin-top: 16px;
  display: flex;
  gap: 10px;
}
.tip {
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}
</style>
