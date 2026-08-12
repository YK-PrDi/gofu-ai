<script setup>
import { ref, computed } from 'vue'

// 贴纸标签两级级联（组 › 标签），交互与视觉完全仿 CascadeCategory.vue：
// 点击框 → 弹窗 → 左右两列点选 + 顶部搜索。08.12 替换掉原来 Kaipin.vue 里那两个并排的
// el-select（选组 → 手动清空 → 再选标签），用户反馈"希望像品类一样有一个级联选择器"。
//
// 与品类级联的差异：品类树是编译期常量（categories.js），这里的组/标签来自
// /api/disney/tags-by-group 运行时拉取，故树由父组件用 groups 传入，本组件不自己发请求。
// 标签是叶子（只有两级），所以点第二列即选定。

const props = defineProps({
  // { "迪士尼元素": [{tag,count},...], "中华元素": [...] }
  groups: { type: Object, default: () => ({}) },
})
// v-model 绑标签名（字符串，与原 kpStore.selectedTag 的形状保持一致，父组件其余逻辑不用改）
const model = defineModel({ type: String, default: '' })

const open = ref(false)
const kw = ref('')
const selGroup = ref('')   // 弹窗内临时选中的组（未点标签前不写回 model）

const groupNames = computed(() => Object.keys(props.groups))
const tagsInSel = computed(() => props.groups[selGroup.value] || [])

// 反查某标签属于哪个组，用于回显"迪士尼元素 › 米奇"这个完整路径
const groupOfTag = computed(() => {
  for (const [g, list] of Object.entries(props.groups))
    if ((list || []).some((t) => t.tag === model.value)) return g
  return ''
})
const display = computed(() => {
  if (!model.value) return ''
  const g = groupOfTag.value
  return g ? `${g} › ${model.value}` : model.value
})

// 搜索：跨组平铺所有标签，命中组名或标签名都算（品类级联是拼完整路径再 includes，这里同理）
const searchResults = computed(() => {
  const k = kw.value.trim()
  if (!k) return []
  const out = []
  for (const [g, list] of Object.entries(props.groups))
    for (const t of list || [])
      if (`${g}>${t.tag}`.includes(k)) out.push({ group: g, ...t })
  return out.slice(0, 50)
})

function toggle() {
  open.value = !open.value
  // 打开时定位到当前值所在的组；没选过就落在第一组，避免右列空着让人以为坏了
  if (open.value) {
    kw.value = ''
    selGroup.value = groupOfTag.value || groupNames.value[0] || ''
  }
}
function pickTag(tag) { model.value = tag; open.value = false }
function clear() { model.value = ''; open.value = false }
</script>

<template>
  <div class="casc-wrap">
    <div class="casc-box" :class="{ placeholder: !model }" @click="toggle">
      {{ display || '不使用贴纸（点击选择）' }}
      <span v-if="model" class="clear" title="清空" @click.stop="clear">✕</span>
    </div>
    <el-dialog v-model="open" title="选择贴纸标签" width="640px" append-to-body>
      <el-input v-model="kw" placeholder="搜索标签关键词（如 米奇/生肖）" clearable style="margin-bottom:12px" />
      <!-- 搜索结果 -->
      <div v-if="kw.trim()" class="search-list">
        <div v-if="!searchResults.length" class="empty">无匹配标签</div>
        <div v-for="r in searchResults" :key="r.group + '/' + r.tag" class="search-row" @click="pickTag(r.tag)">
          {{ r.group }} › {{ r.tag }}<span class="cnt">{{ r.count }} 张</span>
        </div>
      </div>
      <!-- 两列级联：组 → 标签 -->
      <div v-else class="cols">
        <div class="col">
          <div v-if="!groupNames.length" class="empty">暂无素材，请先在「素材库管理」里导入</div>
          <div
            v-for="g in groupNames" :key="g"
            class="node" :class="{ active: selGroup === g }"
            @click="selGroup = g"
          >
            {{ g }}<span class="arr">›</span>
          </div>
        </div>
        <div class="col">
          <div v-if="selGroup && !tagsInSel.length" class="empty">「{{ selGroup }}」组暂无素材</div>
          <div
            v-for="t in tagsInSel" :key="t.tag"
            class="node leaf" :class="{ active: model === t.tag }"
            @click="pickTag(t.tag)"
          >
            {{ t.tag }}<span class="cnt">{{ t.count }} 张</span>
          </div>
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="clear">不使用贴纸</el-button>
        <el-button size="small" @click="open = false">取消</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.casc-box { border: 1px solid #dcdfe6; border-radius: 4px; padding: 6px 10px; cursor: pointer; background: #fff; font-size: 13px; display: flex; justify-content: space-between; align-items: center; gap: 6px; }
.casc-box:hover { border-color: #c0c4cc; }
.casc-box.placeholder { color: #c0c4cc; }
.casc-box .clear { color: #c0c4cc; font-size: 12px; }
.casc-box .clear:hover { color: #f56c6c; }
.cols { display: flex; gap: 8px; max-height: 50vh; }
.col { flex: 1; overflow-y: auto; border: 1px solid #ebeef5; border-radius: 4px; min-width: 0; }
.node { padding: 7px 10px; cursor: pointer; font-size: 13px; display: flex; justify-content: space-between; align-items: center; gap: 6px; }
.node:hover { background: #f5f7fa; }
.node.active { background: #ecf5ff; color: #409eff; }
.node .arr { color: #c0c4cc; }
.cnt { color: #909399; font-size: 12px; flex-shrink: 0; }
.search-list { max-height: 50vh; overflow-y: auto; }
.search-row { padding: 8px 10px; cursor: pointer; font-size: 13px; border-radius: 4px; display: flex; justify-content: space-between; align-items: center; }
.search-row:hover { background: #ecf5ff; color: #409eff; }
.empty { color: #909399; text-align: center; padding: 24px; font-size: 13px; }
</style>
