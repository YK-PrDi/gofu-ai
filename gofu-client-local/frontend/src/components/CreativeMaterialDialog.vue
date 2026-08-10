<script setup>
// 开品创意素材库管理弹窗（开品部门市调品图，供"素材库随机碰撞"用）。
// 打开时拉列表；上传走批量选图逐张 POST；删除即时生效。
// 与 Kaipin.vue 主流程解耦：这里只管理素材，不碰生图逻辑。
import { ref, computed } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '@/api.js'

const open = defineModel({ type: Boolean, default: false })
const emit = defineEmits(['changed'])   // 上传/删除后通知父组件刷新素材总数

const imgUrl = (r) => '/api/gen/img?ref=' + encodeURIComponent(r)

const loading = ref(false)
const uploading = ref(false)
const materials = ref([])
const uploadNote = ref('')

const count = computed(() => materials.value.length)

async function load() {
  loading.value = true
  try {
    const d = await api.get('/api/creative-material/list')
    materials.value = d.materials || []
  } catch (e) {
    ElMessage.error('加载素材库失败：' + e.message)
  } finally {
    loading.value = false
  }
}

async function pickFiles(e) {
  const files = Array.from(e.target.files || [])
  if (!files.length) return
  uploading.value = true
  let ok = 0, fail = 0
  for (const f of files) {
    try {
      const form = new FormData()
      form.append('file', f)
      if (uploadNote.value.trim()) form.append('note', uploadNote.value.trim())
      const d = await api.post('/api/creative-material/upload', form)
      if (d.error) throw new Error(d.error)
      ok++
    } catch (err) {
      fail++
      console.warn('[创意素材库] 上传失败', f.name, err.message)
    }
  }
  uploading.value = false
  e.target.value = ''   // 允许重复选同一批文件
  ElMessage[fail ? 'warning' : 'success'](`上传完成：成功${ok}张${fail ? `，失败${fail}张` : ''}`)
  await load()
  emit('changed')
}

async function remove(m) {
  try {
    await ElMessageBox.confirm('删除该素材？', '确认', { type: 'warning' })
  } catch (_) { return }
  try {
    await api.request(`/api/creative-material/${m.id}`, { method: 'DELETE' })
    materials.value = materials.value.filter((x) => x.id !== m.id)
    ElMessage.success('已删除')
    emit('changed')
  } catch (e) {
    ElMessage.error('删除失败：' + e.message)
  }
}

// 弹窗打开即加载（首次和之后每次打开都刷新，素材可能被其它人改过）
function onOpen() { load() }
</script>

<template>
  <el-dialog v-model="open" title="创意素材库管理" width="720px" @open="onOpen">
    <div class="head">
      <span class="count">共 {{ count }} 个素材</span>
      <el-input v-model="uploadNote" placeholder="（可选）本次上传的统一备注，如「某品牌保温杯」" size="small" style="width:280px" />
      <el-button type="primary" size="small" :loading="uploading" @click="$refs.fileInput.click()">
        + 上传素材（可多选）
      </el-button>
      <input ref="fileInput" type="file" accept="image/*" multiple style="display:none" @change="pickFiles" />
    </div>
    <div v-loading="loading" class="grid">
      <div v-if="!loading && !materials.length" class="empty">素材库为空，点上方「+ 上传素材」开始添加</div>
      <div v-for="m in materials" :key="m.id" class="cell">
        <el-image :src="imgUrl(m.signedUrl)" fit="cover" loading="lazy" />
        <span v-if="m.note" class="note" :title="m.note">{{ m.note }}</span>
        <el-button class="del" size="small" circle @click="remove(m)">✕</el-button>
      </div>
    </div>
    <template #footer>
      <el-button @click="open = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.head { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; flex-wrap: wrap; }
.count { font-size: 13px; color: #606266; }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(110px, 1fr)); gap: 8px; max-height: 50vh; overflow-y: auto; padding: 4px; }
.empty { grid-column: 1 / -1; text-align: center; color: #909399; font-size: 13px; padding: 40px 0; }
.cell { position: relative; border-radius: 6px; overflow: hidden; aspect-ratio: 1; background: #fafafa; }
.cell .el-image { width: 100%; height: 100%; }
.note { position: absolute; left: 0; right: 0; bottom: 0; background: rgba(0,0,0,.55); color: #fff; font-size: 11px; padding: 2px 4px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.del { position: absolute; top: 2px; right: 2px; padding: 0; width: 20px; height: 20px; }
</style>
