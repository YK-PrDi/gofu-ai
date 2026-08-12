<script setup>
// 迪士尼/中华元素素材库管理弹窗（08.10 新增：跟"创意素材库"同款交互，用户自己传贴纸素材，
// 不再只能靠命令行脚本导入）。上传时选大组（迪士尼元素/中华元素）+ 填标签名（角色/系列，
// 如"米奇""冰雪奇缘""十二生肖"）；列表按已选组过滤展示，删除即时生效。
// 与 Kaipin.vue 主流程解耦：这里只管理素材，不碰生图逻辑。
import { ref, computed, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '@/api.js'

const open = defineModel({ type: Boolean, default: false })
const emit = defineEmits(['changed'])   // 上传/删除后通知父组件刷新标签列表

const GROUPS = ['迪士尼元素', '中华元素']

const imgUrl = (r) => '/api/gen/img?ref=' + encodeURIComponent(r)

const loading = ref(false)
const uploading = ref(false)
const materials = ref([])
const activeGroup = ref(GROUPS[0])
const uploadTag = ref('')
const uploadProgress = ref('')   // 文件夹批量导入时的逐张进度（几百张时不能让按钮干转）

const count = computed(() => materials.value.length)

async function load() {
  loading.value = true
  try {
    const d = await api.get('/api/disney/list?group=' + encodeURIComponent(activeGroup.value))
    materials.value = d.materials || []
  } catch (e) {
    ElMessage.error('加载素材库失败：' + e.message)
  } finally {
    loading.value = false
  }
}

// 切组重新加载（同一弹窗内切标签页，不用重新打开）
watch(activeGroup, load)

const IMG_RE = /\.(jpe?g|png|webp)$/i

/**
 * 08.12：选**文件夹**上传——每个子目录名直接当标签名，不再手写。
 * 跟 `packaging/import-disney.sh` 的规则一致（那个脚本就是拿 `basename $tag_dir` 当 tag），
 * 也跟导入建品/产品替换选文件夹的做法同源（`webkitRelativePath` 拆路径，见 ImportProduct.vue:68）。
 *
 * 支持两种目录结构，按"图片相对根目录的层数"自动判断，不用用户操心：
 *   选中「迪士尼贴纸_分类」→ 米奇/xx.png、米妮/xx.png     → 标签取 米奇、米妮（父目录名）
 *   选中「米奇」          → xx.png（图片直接躺在根下）    → 标签取 米奇（根目录名本身）
 */
async function pickFolder(e) {
  const all = Array.from(e.target.files || [])
  e.target.value = ''   // 允许重复选同一个文件夹
  const imgs = all.filter((f) => IMG_RE.test(f.name))
  if (!imgs.length) { ElMessage.warning('该文件夹里没有图片（支持 jpg/png/webp）'); return }

  // 按标签分组：路径 段数>2 取倒数第二段(父目录)，否则取第一段(根目录名)
  const byTag = new Map()
  for (const f of imgs) {
    const parts = (f.webkitRelativePath || f.name).split('/')
    const tag = (parts.length > 2 ? parts[parts.length - 2] : parts[0] || '').trim()
    if (!tag) continue
    if (!byTag.has(tag)) byTag.set(tag, [])
    byTag.get(tag).push(f)
  }
  if (!byTag.size) { ElMessage.warning('没能从文件夹名推出标签名，请确认选的是包含图片的目录'); return }

  const names = [...byTag.keys()]
  try {
    await ElMessageBox.confirm(
      `将上传到「${activeGroup.value}」，按文件夹名自动分成 ${names.length} 个标签：\n` +
      names.map((t) => `· ${t}（${byTag.get(t).length} 张）`).join('\n'),
      '确认导入', { type: 'info', confirmButtonText: '开始上传', cancelButtonText: '取消' },
    )
  } catch (_) { return }

  uploading.value = true
  let ok = 0, fail = 0
  try {
    for (const [tag, files] of byTag) {
      for (const f of files) {
        try {
          const form = new FormData()
          form.append('files', f)
          form.append('tag', tag)
          form.append('group', activeGroup.value)
          const d = await api.post('/api/disney/import', form)
          if (d.failed > 0) throw new Error(d.errors?.join(', ') || '上传失败')
          ok++
        } catch (err) {
          fail++
          console.warn('[迪士尼素材库] 上传失败', tag, f.name, err.message)
        }
      }
      uploadProgress.value = `已传 ${ok + fail}/${imgs.length} 张…`
    }
  } finally {
    uploading.value = false
    uploadProgress.value = ''
  }
  ElMessage[fail ? 'warning' : 'success'](
    `导入完成：${names.length} 个标签，成功${ok}张${fail ? `，失败${fail}张` : ''}`)
  await load()
  emit('changed')
}

/** 手动填标签上传单批散图（保留原有能力：手上只有几张零散图、不想专门建文件夹时用）。 */
async function pickFiles(e) {
  const files = Array.from(e.target.files || [])
  if (!files.length) return
  if (!uploadTag.value.trim()) { ElMessage.warning('请先填写标签名（如"米奇"/"十二生肖"）再上传'); e.target.value = ''; return }
  uploading.value = true
  let ok = 0, fail = 0
  for (const f of files) {
    try {
      const form = new FormData()
      form.append('files', f)
      form.append('tag', uploadTag.value.trim())
      form.append('group', activeGroup.value)
      const d = await api.post('/api/disney/import', form)
      if (d.failed > 0) throw new Error(d.errors?.join(', ') || '上传失败')
      ok++
    } catch (err) {
      fail++
      console.warn('[迪士尼素材库] 上传失败', f.name, err.message)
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
    await api.request(`/api/disney/${m.id}`, { method: 'DELETE' })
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
  <el-dialog v-model="open" title="迪士尼/中华元素素材库管理" width="760px" @open="onOpen">
    <el-radio-group v-model="activeGroup" size="small" class="mb12">
      <el-radio-button v-for="g in GROUPS" :key="g" :value="g">{{ g }}</el-radio-button>
    </el-radio-group>
    <div class="head">
      <span class="count">当前组共 {{ count }} 个素材</span>
      <!-- 主路径：选文件夹，子目录名自动当标签，不用手写 -->
      <el-button type="primary" size="small" :loading="uploading" @click="$refs.folderInput.click()">
        + 选文件夹导入到「{{ activeGroup }}」
      </el-button>
      <input ref="folderInput" type="file" webkitdirectory multiple style="display:none" @change="pickFolder" />
      <span v-if="uploadProgress" class="prog">{{ uploadProgress }}</span>
      <span class="hint">子文件夹名 = 标签名（如 迪士尼贴纸_分类/米奇/*.png → 标签「米奇」）</span>
    </div>
    <!-- 次要路径：手上只有几张散图、不想专门建文件夹时用 -->
    <el-collapse class="mb12">
      <el-collapse-item title="或：手填标签名上传散图" name="manual">
        <div class="head" style="margin-bottom:0">
          <el-input v-model="uploadTag" placeholder="标签名（如「米奇」「十二生肖」）" size="small" style="width:220px" />
          <el-button size="small" :loading="uploading" :disabled="!uploadTag.trim()" @click="$refs.fileInput.click()">
            选图片上传（可多选）
          </el-button>
          <input ref="fileInput" type="file" accept="image/*" multiple style="display:none" @change="pickFiles" />
        </div>
      </el-collapse-item>
    </el-collapse>
    <div v-loading="loading" class="grid">
      <div v-if="!loading && !materials.length" class="empty">
        「{{ activeGroup }}」组暂无素材。点上方「选文件夹导入」，子文件夹名会自动变成标签名。
      </div>
      <div v-for="m in materials" :key="m.id" class="cell">
        <el-image :src="imgUrl(m.signedUrl)" fit="cover" loading="lazy" />
        <span class="tag-badge">{{ m.tag }}</span>
        <el-button class="del" size="small" circle @click="remove(m)">✕</el-button>
      </div>
    </div>
    <template #footer>
      <el-button @click="open = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.mb12 { margin-bottom: 12px; }
.head { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; flex-wrap: wrap; }
.count { font-size: 13px; color: #606266; }
.hint { font-size: 12px; color: #909399; }
.prog { font-size: 12px; color: #409eff; }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(110px, 1fr)); gap: 8px; max-height: 50vh; overflow-y: auto; padding: 4px; }
.empty { grid-column: 1 / -1; text-align: center; color: #909399; font-size: 13px; padding: 40px 0; }
.cell { position: relative; border-radius: 6px; overflow: hidden; aspect-ratio: 1; background: #fafafa; }
.cell .el-image { width: 100%; height: 100%; }
.tag-badge { position: absolute; left: 0; right: 0; bottom: 0; background: rgba(0,0,0,.55); color: #fff; font-size: 11px; padding: 2px 4px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; text-align: center; }
.del { position: absolute; top: 2px; right: 2px; padding: 0; width: 20px; height: 20px; }
</style>
