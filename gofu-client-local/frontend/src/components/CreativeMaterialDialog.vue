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

// 市调链接抓图：读详情图最后一张（尺寸图），没有则第一张 SKU 图。需买家登录态（PDD 详情页强制登录）
const grabUrl = ref('')
const grabbing = ref(false)
const grabLog = ref('')
const loggedIn = ref(false)

const count = computed(() => materials.value.length)

const SOURCE_TEXT = { detail_last: '详情图末张', sku_first: '首张SKU图', dom_last: '页面末张图' }

async function checkLogin() {
  try {
    const d = await api.get('/api/creative-grab/state')
    loggedIn.value = !!d.loggedIn
  } catch (e) { loggedIn.value = false }
}

async function doLogin() {
  try {
    const d = await api.post('/api/creative-grab/login', {})
    ElMessage.info(d.message || '已打开浏览器')
    // 轮询等登录完成（用户在浏览器里操作，最长等 5 分钟）
    for (let i = 0; i < 100; i++) {
      await new Promise((r) => setTimeout(r, 3000))
      await checkLogin()
      if (loggedIn.value) { ElMessage.success('买家号登录成功，现在可以抓图了'); return }
    }
  } catch (e) {
    ElMessage.error('打开登录窗口失败：' + e.message)
  }
}

async function doGrab() {
  // 支持一次贴多条（换行/空格分隔），市调常是批量
  const urls = grabUrl.value.split(/[\s\n]+/).map((s) => s.trim()).filter((s) => /^https?:\/\//.test(s))
  if (!urls.length) { ElMessage.warning('请填入商品链接（http/https 开头）'); return }

  grabbing.value = true
  let ok = 0, fail = 0
  for (let i = 0; i < urls.length; i++) {
    grabLog.value = `抓取中 ${i + 1}/${urls.length}…（要开浏览器渲染，单条约 30~60 秒）`
    try {
      const d = await api.post('/api/creative-grab/by-url', { url: urls[i], note: uploadNote.value.trim() || undefined })
      if (d.needLogin) {
        loggedIn.value = false
        ElMessage.error('买家登录态失效，请先点「登录买家号」')
        break
      }
      if (!d.ok) throw new Error(d.error || '抓图失败')
      ok++
      grabLog.value = `${i + 1}/${urls.length} 成功：${SOURCE_TEXT[d.source] || d.source}${d.goodsName ? ' — ' + d.goodsName.slice(0, 24) : ''}`
    } catch (e) {
      fail++
      grabLog.value = `${i + 1}/${urls.length} 失败：${e.message}`
      console.warn('[市调抓图] 失败', urls[i], e.message)
    }
  }
  grabbing.value = false
  if (ok) { grabUrl.value = ''; await load(); emit('changed') }
  if (ok || fail) ElMessage[fail ? 'warning' : 'success'](`抓图完成：成功${ok}条${fail ? `，失败${fail}条` : ''}`)
}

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
function onOpen() { load(); checkLogin() }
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

    <div class="grab">
      <div class="grab-row">
        <el-input
          v-model="grabUrl"
          type="textarea"
          :rows="2"
          resize="none"
          placeholder="粘贴市调商品链接，一行一条。自动取详情图最后一张（尺寸图），没有则取第一张 SKU 图"
        />
        <el-button type="success" :loading="grabbing" @click="doGrab">链接抓图入库</el-button>
      </div>
      <div class="grab-tip">
        <el-tag v-if="loggedIn" type="success" size="small" effect="plain">买家号已登录</el-tag>
        <template v-else>
          <el-tag type="warning" size="small" effect="plain">未登录买家号</el-tag>
          <el-button link type="primary" size="small" @click="doLogin">登录买家号</el-button>
          <span class="muted">拼多多详情页强制登录，首次需在弹出的浏览器里登一次，之后长期复用</span>
        </template>
        <span v-if="grabLog" class="muted">{{ grabLog }}</span>
      </div>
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
.grab { border: 1px solid #ebeef5; border-radius: 6px; padding: 10px; margin-bottom: 12px; background: #fafcff; }
.grab-row { display: flex; gap: 10px; align-items: flex-start; }
.grab-row .el-textarea { flex: 1; }
.grab-tip { display: flex; align-items: center; gap: 8px; margin-top: 8px; flex-wrap: wrap; }
.muted { font-size: 12px; color: #909399; }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(110px, 1fr)); gap: 8px; max-height: 50vh; overflow-y: auto; padding: 4px; }
.empty { grid-column: 1 / -1; text-align: center; color: #909399; font-size: 13px; padding: 40px 0; }
.cell { position: relative; border-radius: 6px; overflow: hidden; aspect-ratio: 1; background: #fafafa; }
.cell .el-image { width: 100%; height: 100%; }
.note { position: absolute; left: 0; right: 0; bottom: 0; background: rgba(0,0,0,.55); color: #fff; font-size: 11px; padding: 2px 4px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.del { position: absolute; top: 2px; right: 2px; padding: 0; width: 20px; height: 20px; }
</style>
