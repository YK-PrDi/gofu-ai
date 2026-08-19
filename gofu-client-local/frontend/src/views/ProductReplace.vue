<script setup>
// 【权宜模块·产品替换】独立页面,不复用 ImportProduct.vue,便于后续生图质量起来后整体删除。
// 流程A(单商品):选文件夹(白底+N张参考图) → 抽卡 → 人工筛6 → step2(详情图+SKU图) → 上新。
// 流程B(批量):选「店铺/商品」两级根目录 → 解析分组+店铺精确匹配 → 逐商品顺序走流程A(筛图停等人工)。
import { reactive, computed, ref, onMounted } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '@/api.js'
import { useContextStore } from '@/stores/context.js'
import { useSettingsStore } from '@/stores/settings.js'
import { useStoresStore } from '@/stores/stores-mgmt.js'
import { useProductReplaceStore } from '@/stores/product-replace.js'
import { useImageDownload } from '@/composables/useImageDownload.js'
import { useGen } from '@/composables/useGen.js'

const ctxStore = useContextStore()
const settings = useSettingsStore()
const storesStore = useStoresStore()
const prStore = useProductReplaceStore()
const { downloadMany, downloading } = useImageDownload()
// 08.12：只借 useGen 的定价能力（gen.profitRate + recalcPrice→fillCostAndPrice），
// 不用它的生图编排——产品替换有自己的抽卡链。跟单品页④面板用的是同一套算价，口径一致。
const { gen, recalcPrice } = useGen()

const imgUrl = (r) => '/api/gen/img?ref=' + encodeURIComponent(r)

// -------------------- 模式: 单商品 vs 批量 --------------------
const mode = ref('single')  // 'single' | 'batch'

// -------------------- 单商品状态（切页不丢的字段挂 prStore，其余局部）--------------------
// M21：detail/sku 现在是"换主体抽卡"的参考图输入(不是直传终稿)，与白底/参考图同样走文件夹关键词识别。
const st = reactive({
  white: [], refs: [], detail: [], sku: [], running: false, chaining: false,
  detailRunning: false, skuRunning: false,
})
// 本页 context(经 ctxStore 归属登记,别页 load 顶不掉本页预览)
const pageCtx = computed(() => ctxStore.currentFor('product-replace'))
// 筛选区读抽卡全集快照:/pick 覆写 mainImages 后仍完整,链路失败还能重选
const gachaImages = computed(() => prStore.gachaImages)
// 成品预览读 context 实况(选定主图 → 详情图 → SKU 图,随 step2 流式刷入)
// 08.15：主图那格改「本地勾选态优先」。原来直接读 visual.mainImages，而抽卡全集与筛选结果
//   **共用这一个字段**，`/pick` 只在点「确认并全自动上新」时才发 → 用户勾选前看到的是全集 100 张
//   (看着像"没筛就出成品")，勾完仍是全集(看着像"筛了没反应")。两个现象同一个原因。
//   改成：有勾选就渲染勾选的那几张(即时反馈，不必等 /pick)；没勾选则为空，由模板出空态提示。
//   `/pick` 之后 mainImages 已是筛选结果，此时本地 picked 与它一致，读哪个都对。
const pickedMains = computed(() => {
  const all = (pageCtx.value?.visual?.mainImages || []).filter(Boolean)
  const picked = prStore.picked || []
  if (!picked.length) return []
  // 只保留仍在 context 里的(抽卡重跑后旧 key 会失效)；/pick 后 all 已是筛选结果，交集即它本身
  const inAll = picked.filter((k) => all.includes(k))
  return inAll.length ? inAll : picked
})
const detailImages = computed(() => (pageCtx.value?.visual?.detailImages || []).filter(Boolean))
const skuItems = computed(() => {
  const stc = pageCtx.value?.structure
  return (stc?.plans?.[stc.selectedPlanIndex || 0]?.items || []).filter((it) => it.imgDir)
})
const busy = computed(() => st.running || st.chaining)

// -------------------- 批量状态 --------------------
const batch = reactive({ items: [], curIdx: -1, running: false })
const batchCurItem = computed(() => batch.curIdx >= 0 ? batch.items[batch.curIdx] : null)
const batchGachaImages = computed(() => batchCurItem.value?.gachaImages || [])

// 大图预览列表提到 computed 各算一次。原来写在 v-for 的 :preview-src-list 里，
// 每个格子每次渲染都重算一遍全量数组——抽卡 100 张就是每次 tick 一万次 encodeURIComponent，
// 而抽卡期间轮询每 1.5~2.5s 一跳，页面会明显卡。
const gachaPreview = computed(() => gachaImages.value.map(imgUrl))
const batchGachaPreview = computed(() => batchGachaImages.value.map(imgUrl))
const mainsPreview = computed(() => pickedMains.value.map(imgUrl))
const detailsPreview = computed(() => detailImages.value.map(imgUrl))
const skuPreview = computed(() => skuItems.value.map((x) => imgUrl(x.imgDir)))

// 抽卡全集快照:直接拉 context 取已出的图写进 target。
// 不经 ctxStore —— 批量并行时多个商品各自轮询,谁都不该顶掉用户正在看的那行预览。
// 传 ctx 可复用已拉到的快照,省一次请求。
async function snapGacha(target, contextId, ctx = null) {
  if (!contextId) return
  try {
    const c = ctx || await api.get('/api/context/' + contextId)
    const imgs = (c?.visual?.mainImages || []).filter(Boolean)
    if (imgs.length) target.gachaImages = imgs
  } catch (_) {}
}

// -------------------- 切页恢复 --------------------
onMounted(async () => {
  // 单商品：切页回来把本页 context 重新调回 current(否则被别页顶掉,成品预览空)
  const ownId = ctxStore.ownedId('product-replace') || prStore.contextId
  if (ownId) {
    try { await ctxStore.adopt('product-replace', ownId) } catch (_) {}
  }
  // 批量：从 store 恢复元数据（base64 已丢，pending 行白底/参考需重新解析）
  if (prStore.batchItems.length) {
    batch.items = prStore.batchItems.map((item) => ({
      ...item, white: [], refs: [], detail: [], sku: [],
      // 抽卡还没起跑的行,图片 base64 随刷新丢了 → 必须重新解析才能跑
      needReparse: item.status === 'pending',
    }))
    batch.curIdx = prStore.batchCurIdx
    if (batch.curIdx >= 0 && batch.items[batch.curIdx]?.contextId) {
      try { await ctxStore.adopt('product-replace', batch.items[batch.curIdx].contextId) } catch (_) {}
    }
  }
})

function fileToB64(f) {
  return new Promise((resolve) => {
    const rd = new FileReader()
    rd.onload = () => resolve(String(rd.result).split(',')[1] || '')
    rd.readAsDataURL(f)
  })
}

// M21：从文件名提尺寸(如 "30cm.jpg"→"30cm")，跟云端 extractSize 同一套规则，保证前后端 sizeKey 口径一致。
// 08.11：裸数字兜底(原 /(?<!\d)(\d{2,3})(?!\d)/)删掉——它把文件名里任何2~3位数字都当尺寸，
// 微信截图名"微信图片_20260717163649_1334_16.png"会被截出"163"/"16"这类假尺寸(08.09 记的"44cm"同源)，
// 假尺寸再拿去 matchWhiteForItem 匹配白底图必然落空，比老实返回 null 更难排查。
// 现在只认显式带 CM/厘米 的写法；提不到就返回 null，由调用方走「未知」兜底 + 云端按序回退。
function extractSizeKey(name) {
  if (!name) return null
  const m = name.match(/(\d{2,3})\s*(?:CM|cm|厘米)/)
  if (m) return m[1] + 'cm'
  // 08.15 补层数档位：菜板架/锅盖架这类**按层数而非厘米数分档**的品类，编码里压根没有 cm。
  //   实测 `GF-小熊菜板架-一层-奶白.jpg` 三张白底图全落 '未知' → groupSkuBySize 合成一组 →
  //   后端 matchWhiteForItem('未知','未知') 两条路全不命中 → 按序回退只取第 1 张 →
  //   三个规格只有一个是对的（08.15 用户实测）。
  //   cm 优先于层数：两者都有时 cm 更精确（后端也是按 token 匹配文件名）。
  const lv = name.match(/(单层|双层|多层|[一二三四五六七八九十]层|\d{1,2}\s*层)/)
  if (lv) return lv[1].replace(/\s+/g, '')
  // 裸数字只在它**构成整个主文件名**时才认(如 "30.jpg"/"40.png")：时间戳/流水号绝不会单独成名，
  // 所以这条既保住"30.jpg"这种合法简写，又不会把 "..._1334_16.png" 里的片段当尺寸。
  const bare = name.replace(/\.[^.]+$/, '').trim().match(/^(\d{2,3})$/)
  return bare ? bare[1] + 'cm' : null
}

// M21：把 st.sku(平铺的sku参考图文件列表)按文件名尺寸分组，供 /start-sku 用。提不到尺寸的文件归入 '未知'。
// 08.09：真实尺寸清单单独提一份(不受"构图统一"合并影响)，供 skuRefsForGenerateLayout 映射用。
function realSizeKeys(files) {
  return [...new Set(files.map((f) => extractSizeKey(f.name) || '未知'))]
}
function groupSkuBySize(files) {
  const map = new Map()
  for (const f of files) {
    const key = extractSizeKey(f.name) || '未知'
    if (!map.has(key)) map.set(key, [])
    map.get(key).push(f)
  }
  return [...map.entries()].map(([sizeKey, refs]) => ({ sizeKey, refs }))
}
// 08.09：挂钩类"构图统一"——同一模具不同长度只需1张图。勾选后把全部尺寸的参考图合并成单组只跑1次抽卡。
// sizeKey 仍取第一个真实尺寸(供后端 matchWhiteForItem 按尺寸匹配到一张真实白底图作构图参考，
// 不能瞎传占位字符串——那样匹配不到白底图会被后端跳过)；displayLabel 单独标"统一构图"给人看；
// realSizes 记全部真实尺寸，供选中后映射回每个尺寸(见 skuRefsForGenerateLayout)。
// ⚠️ 尺寸清单必须从 whiteFiles(白底图，命名规范如 30cm.jpg)提取，不能从 skuFiles 提——
// SKU参考图命名往往不规范(导出UUID)，从它提尺寸会得到假尺寸(08.09 实测踩过：GF-红色移动挂钩
// sku图是UUID文件名，提出"21cm/44cm"这种巧合数字，跟白底图的30/40/50/60cm对不上)。
function groupSkuUnified(skuFiles, whiteFiles) {
  if (!skuFiles.length) return []
  const sizes = realSizeKeys(whiteFiles && whiteFiles.length ? whiteFiles : skuFiles)
  return [{ sizeKey: sizes[0], displayLabel: '统一构图', refs: skuFiles, realSizes: sizes }]
}

// 08.13：架类**强制不合并**，每个规格各出一张。
//   ① docs「三、待实现」第4条早有结论：挂钩类"变体"(30/40/60cm)是同一模具纯尺寸缩放，可复用一张；
//      架类"变体"(二层/三层、二层带珠)多是**结构性差异**，一张图套所有规格会展示出错误层数/高度。
//   ② 08.12 实测把这条从"不建议"变成"必须禁止"：底栏现在会印真实尺寸，而尺寸识别**能区分**
//      同款不同高（实测小熊 300mm、小熊带珠 250mm 都读对了）。构图统一会把两个规格并成一组、
//      只用第1张白底图出图，那张印着 300mm 的图会被映射到 250mm 那个规格上 —— 规格图标错尺寸
//      属虚假宣传，比构图不统一严重得多。
//   ③ 开关本身保留给挂钩类用（那边确实能省一批额度），只是对架类无效。
function shelfLikeCategory(cat) {
  const s = String(cat || '')
  return /架|锅盖|置物|沥水|刀架|杯架|调料/.test(s)
}
/** 是否真正启用构图统一：用户勾了 且 不是架类。UI 上也据此给出说明。 */
function unifiedActive() {
  return !!prStore.skuUnified && !shelfLikeCategory(prStore.recognizedCategory || prStore.folderName)
}

// -------------------- 单商品: 选文件夹 --------------------
function pickFolder() {
  const inp = document.createElement('input')
  inp.type = 'file'; inp.multiple = true; inp.webkitdirectory = true
  inp.onchange = () => processSingleFiles([...inp.files])
  inp.click()
}

// 单商品选层校验+白底/参考归类(复用白底/参考关键字判定逻辑)。详情/sku 子目录可选:
// 有则直传复用(跳过 AI 详情图/SKU图生成),无则维持现状全 AI 生成。
async function processSingleFiles(files) {
  const imgs = files.filter((f) => f.type && f.type.startsWith('image/'))
  if (!imgs.length) { prStore.msg = '该文件夹没有图片'; prStore.msgType = 'err'; return }
  const white = [], refs = [], detail = [], sku = []
  const productPaths = new Set()
  for (const f of imgs) {
    const parts = (f.webkitRelativePath || f.name).split('/')
    const dir = (parts.length >= 2 ? parts[parts.length - 2] : '').toLowerCase()
    const isWhite = dir.includes('白底') || dir.includes('white')
    const isRef = dir.includes('参考') || dir.includes('ref')
    const isDetail = dir.includes('详情') || dir.includes('detail')
    const isSku = dir.includes('sku') || dir.includes('款式') || dir.includes('颜色')
    if (!isWhite && !isRef && !isDetail && !isSku) continue
    const b64 = await fileToB64(f)
    const ext = f.name.toLowerCase().endsWith('.png') ? 'png' : 'jpg'
    const rec = { name: parts[parts.length - 1], b64, ext }
    if (isWhite) white.push(rec)
    else if (isRef) refs.push(rec)
    else if (isDetail) detail.push(rec)
    else sku.push(rec)
    productPaths.add(parts.slice(0, parts.length - 2).join('/'))
  }
  if (productPaths.size > 1) {
    st.white = []; st.refs = []; st.detail = []; st.sku = []
    prStore.msg = `❌ 选到的文件夹里有 ${productPaths.size} 个不同商品(检测到多组「白底/参考」子目录),会把不同商品的图混在一起。请选到单个商品的文件夹（如「花洒喷头-GF-112-银色花洒」），不要选店铺层或更外层。`
    prStore.msgType = 'err'; return
  }
  const productPath = [...productPaths][0] || (imgs[0].webkitRelativePath || '').split('/')[0] || ''
  prStore.folderName = productPath.split('/').pop() || ''
  st.white = white; st.refs = refs; st.detail = detail; st.sku = sku
  if (!white.length || !refs.length) {
    prStore.msg = `❌ 结构不完整（白底${white.length}·参考${refs.length}）。商品文件夹内需含名字带「白底」的子目录(放1张或多张产品白底图) + 名字带「参考」的子目录(放N张构图参考图)。`
    prStore.msgType = 'err'; return
  }
  const warns = []
  // 08.16（4.6）：纯替换模式只要图、不走上新，命名无所谓，不该拿"反推会不准"去烦用户。
  if (!prStore.replaceOnly && !prStore.folderName.includes('-'))
    warns.push(`文件夹名「${prStore.folderName}」没按「品类-主件名」命名（缺"-"），品类/SKU反推会不准。`)
  if (!prStore.count) prStore.count = 100
  const perWhiteApprox = Math.floor(prStore.count / white.length)
  const extra = (detail.length ? `·详情图参考${detail.length}张(可换主体抽卡)` : '') + (sku.length ? `·SKU图参考${sku.length}张(可换主体抽卡)` : '')
  prStore.msg = `✓ 已读「${prStore.folderName}」（白底${white.length}张 × 参考${refs.length}张${extra}）。${warns.join(' ')}`
    + (white.length > 1 ? `${white.length} 张白底各自出图，约每张白底分到 ${perWhiteApprox} 张。` : '')
    + `点「开始抽卡」凑${prStore.count}张。`
  prStore.msgType = warns.length ? 'err' : 'ok'
}

// -------------------- 批量: 选根目录 --------------------
function pickBatchFolder() {
  const inp = document.createElement('input')
  inp.type = 'file'; inp.multiple = true; inp.webkitdirectory = true
  inp.onchange = () => parseBatchFiles([...inp.files])
  inp.click()
}

// 解析两级结构: 根/店铺名/商品名/白底图|参考图/文件。详情/sku 子目录可选,同单商品模式语义。
async function parseBatchFiles(files) {
  const imgs = files.filter((f) => f.type && f.type.startsWith('image/'))
  if (!imgs.length) { ElMessage.error('选中的文件夹里没有图片'); return }
  // 按 (店铺名, 商品名) 分组
  const map = new Map()  // key='shopName///productName'
  for (const f of imgs) {
    const parts = (f.webkitRelativePath || f.name).split('/')
    if (parts.length < 5) continue   // 根/店铺/商品/子目录/文件 至少5层
    const shopName = parts[1]
    const productName = parts[2]
    const subDir = parts[3].toLowerCase()
    const isWhite = subDir.includes('白底') || subDir.includes('white')
    const isRef = subDir.includes('参考') || subDir.includes('ref')
    const isDetail = subDir.includes('详情') || subDir.includes('detail')
    const isSku = subDir.includes('sku') || subDir.includes('款式') || subDir.includes('颜色')
    if (!isWhite && !isRef && !isDetail && !isSku) continue
    const key = shopName + '///' + productName
    if (!map.has(key)) map.set(key, { shopName, productName, white: [], refs: [], detail: [], sku: [] })
    const g = map.get(key)
    const b64 = await fileToB64(f)
    const ext = f.name.toLowerCase().endsWith('.png') ? 'png' : 'jpg'
    const rec = { name: parts[parts.length - 1], b64, ext }
    if (isWhite) g.white.push(rec)
    else if (isRef) g.refs.push(rec)
    else if (isDetail) g.detail.push(rec)
    else g.sku.push(rec)
  }
  if (!map.size) {
    ElMessage.error('未检测到「店铺/商品/白底图|参考图」两级结构。请确认文件夹层级：根目录下第1层=店铺名，第2层=商品名，第3层=白底图/参考图子目录。')
    return
  }
  await storesStore.loadStores()
  const items = []
  for (const [, g] of map) {
    let status = 'pending', profile = '', warnReason = ''
    const matched = storesStore.list.filter((s) => s.name === g.shopName)
    if (matched.length === 0) { status = 'warn'; warnReason = `未找到同名店铺「${g.shopName}」——请核对店铺管理页登记名是否完全一致，改好后重新解析` }
    else if (matched.length > 1) { status = 'warn'; warnReason = `匹配到 ${matched.length} 个同名店铺「${g.shopName}」——请在店铺管理页确保名称唯一后重新解析` }
    else if (!matched[0].loggedIn) { status = 'warn'; warnReason = `店铺「${g.shopName}」未登录——请先在店铺管理页登录后重新解析` }
    else { profile = matched[0].profile }
    if (!g.white.length || !g.refs.length) { status = 'warn'; warnReason = `结构不完整（白底${g.white.length}·参考${g.refs.length}）——请检查文件夹内是否有「白底图」「参考图」子目录` }
    items.push({ shopName: g.shopName, productName: g.productName, white: g.white, refs: g.refs, detail: g.detail, sku: g.sku,
                 status, profile, warnReason, contextId: '', cloudTaskId: '',
                 pct: 0, phase: '', gachaDone: false, picked: [], gachaImages: [], chainLog: '',
                 needReparse: false,
                 // 08.12：详情图/SKU图换主体抽卡在批量模式落地（原来只有单商品有，批量一律走
                 // runStep2 的AI二次生成）。状态按"商品行 × 三条链"管，故每行各带一套；
                 // 命名与单商品的 prStore.detailXxx / skuXxx 对齐，便于对照。
                 detailCloudTaskId: '', detailPct: 0, detailPhase: '', detailGachaDone: false,
                 detailPicked: [], detailGachaImages: [], detailMsg: '',
                 skuCloudTaskId: '', skuPct: 0, skuPhase: '', skuGachaDone: false,
                 skuPicked: {}, skuGachaImages: {}, skuMsg: '' })
  }
  batch.items = items
  batch.curIdx = -1
  batch.running = false
  // 持久化元数据到 store（base64 不存）
  prStore.batchItems = items.map(({ white, refs, ...rest }) => ({ ...rest, refsCount: refs.length, whiteCount: white.length }))
  prStore.batchCurIdx = -1
  const pending = items.filter((x) => x.status === 'pending').length
  const warned = items.filter((x) => x.status === 'warn').length
  if (warned > 0) ElMessage.warning(`解析完成：${items.length} 个商品，其中 ${warned} 个有警告（橙色项请按提示修正后重新解析），${pending} 个待处理`)
  else ElMessage.success(`解析完成：${items.length} 个商品，全部待处理，可点「开始批量」`)
}

// 批量启动：并行对所有 pending 商品同时抽卡，抽完各自进 waiting-pick 等用户筛图
async function startBatch() {
  if (batch.running) return
  // needReparse 行的图片 base64 已随刷新丢失,跑必失败,排除在外
  const pendingIdxs = batch.items.map((x, i) => (x.status === 'pending' && !x.needReparse) ? i : -1).filter((i) => i >= 0)
  if (!pendingIdxs.length) {
    const warned = batch.items.filter((x) => x.status === 'warn').length
    const stale = batch.items.filter((x) => x.needReparse).length
    if (stale > 0) ElMessage.warning(`有 ${stale} 个商品的图片数据已随页面刷新丢失，请重新选根目录解析后再跑`)
    else ElMessage.warning(warned > 0 ? `没有待处理商品，有 ${warned} 个警告项需先按提示修正后重新解析` : '没有待处理的商品了')
    return
  }
  batch.running = true
  // 并行启动所有 pending 商品抽卡，不等待完成
  Promise.all(pendingIdxs.map((idx) => runBatchItem(idx))).then(() => {
    batch.running = false
    const done = batch.items.filter((x) => x.status === 'done').length
    const failed = batch.items.filter((x) => x.status === 'failed').length
    const waiting = batch.items.filter((x) => x.status === 'waiting-pick').length
    if (waiting > 0) ElMessage.success(`抽卡全部完成，${waiting} 个商品等待筛图`)
    else ElMessage.success(`批量全部跑完：成功 ${done}，失败 ${failed}`)
  })
}

// 对单个批量商品跑抽卡(自动)，抽完进 waiting-pick
async function runBatchItem(idx) {
  const item = batch.items[idx]
  if (!item) return
  item.status = 'running-gacha'; item.pct = 0; item.phase = '启动中…'; item.chainLog = ''
  try {
    const started = await api.post('/api/product-replace/start', {
      folderName: item.productName, white: item.white, refs: item.refs, count: prStore.count || 100,
    })
    if (started.error) throw new Error(started.error)
    const info = await pollBatchStart(idx, started.replaceId)
    if (!info.contextId || !info.cloudTaskId) throw new Error('未返回 contextId/cloudTaskId')
    item.contextId = info.contextId
    item.cloudTaskId = info.cloudTaskId
    item.recognized = info.recognized || null
    prStore.syncBatchItem(idx, item)
    // 08.12：编码反推为空 → 后面 generate-layout 必定出 0 方案（同 ⑨-1 的前置校验，
    // 后端已在生图前拦，这里只是万一拦漏时别继续往下白跑）
    if (!item.recognized?.skus?.length) throw new Error('快麦未反推到商品编码，SKU方案必定生成失败，已中断')
    // 08.12：拿到 contextId 就并行拉起详情图/SKU图两条链（与单商品 startGacha 同款做法：
    // 三条链各自独立跑、互不等待）。不 await，让它们和主图抽卡同时进行。
    if (item.detail?.length) runBatchDetailGacha(idx)
    if (item.sku?.length) runBatchSkuGacha(idx)
    await pollBatchGacha(idx, info.cloudTaskId)
    item.status = 'waiting-pick'
    item.phase = `抽卡完成，请勾选最多 ${item.refs.length || item.refsCount} 张后点「确认并上新」。`
    prStore.syncBatchItem(idx, item)
    // 自动切换筛图面板到第一个完成的商品
    if (batch.curIdx < 0 || !['waiting-pick', 'running-list'].includes(batch.items[batch.curIdx]?.status)) {
      await selectBatchItem(idx)
    }
  } catch (e) {
    item.status = 'failed'; item.phase = '抽卡失败：' + e.message
  }
}

// -------------------- 08.12：批量模式的详情图/SKU图换主体抽卡 --------------------
// 与单商品同一套端点（start-detail / start-sku / pick-detail），差别只在状态写 item 而非 prStore
// ——批量要按"商品行 × 三条链"管进度，不能共用单商品那份全局态。
// 轮询逻辑与 pollDetailStart/pollDetailGacha 同构，但那两个函数硬绑 prStore，故这里单写一份
// 参数化版本（不是复制粘贴：状态目标由入参决定，两条链共用同一个 pollStart）。

/** 通用 start 轮询：进度写进 item 的指定字段（pctKey/phaseKey），done 后返回 payload。 */
async function pollBatchReplaceStart(idx, replaceId, pctKey, phaseKey) {
  const item = batch.items[idx]
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/product-replace/progress/' + replaceId) } catch (_) { continue }
    if (!batch.items[idx]) return null            // 行被重新解析掉了，别再写死值
    item[pctKey] = Math.min(t.pct || 0, 60); item[phaseKey] = t.phase || '处理中…'
    if (t.done) { if (t.error) throw new Error(t.error); return t }
  }
}

async function runBatchDetailGacha(idx) {
  const item = batch.items[idx]
  if (!item?.detail?.length || !item.contextId) return
  item.detailGachaDone = false; item.detailPicked = []; item.detailGachaImages = []
  item.detailPct = 0; item.detailPhase = '启动中…'; item.detailMsg = ''
  try {
    const started = await api.post('/api/product-replace/start-detail', {
      contextId: item.contextId, refs: item.detail, count: prStore.detailCount,
    })
    if (started.error) throw new Error(started.error)
    if (!started.replaceId) throw new Error('未返回 replaceId')
    const info = await pollBatchReplaceStart(idx, started.replaceId, 'detailPct', 'detailPhase')
    if (!info) return
    if (!info.cloudTaskId) throw new Error('详情图抽卡启动未返回 cloudTaskId')
    item.detailCloudTaskId = info.cloudTaskId
    while (true) {
      await new Promise((r) => setTimeout(r, 1200))
      let t
      try { t = await api.get('/api/flow/task/' + info.cloudTaskId) } catch (_) { continue }
      if (!batch.items[idx]) return
      const done = t.progress || 0, total = t.total || prStore.detailCount
      const succ = t.successCount ?? 0
      item.detailPct = 60 + Math.round(38 * done / Math.max(1, total))
      item.detailPhase = `详情图 已尝试${done}/${total}(成功${succ})…`
        + (done > 0 && succ === 0 ? ' ⚠ 全部失败,请检查生图服务/账户余额' : '')
      await snapBatchDetail(idx)
      if (t.status === 'done' || t.status === 'error') {
        if (t.status === 'error') throw new Error(t.error || `云端生图失败（成功${succ}张）`)
        await snapBatchDetail(idx)
        item.detailPct = 100; item.detailGachaDone = true
        item.detailMsg = `✓ 详情图抽卡完成，共 ${item.detailGachaImages.length} 张，请勾选。`
        break
      }
    }
  } catch (e) {
    item.detailMsg = '详情图抽卡失败：' + e.message
  } finally {
    prStore.syncBatchItem(idx, item)
  }
}

/** 详情图候选池从该行自己的 context 读（不能读 ctxStore.current——它只指向当前选中那一行）。 */
async function snapBatchDetail(idx) {
  const item = batch.items[idx]
  if (!item?.contextId) return
  try {
    const c = await api.get('/api/context/' + item.contextId)
    const imgs = (c?.visual?.detailImages || []).filter(Boolean)
    if (imgs.length) item.detailGachaImages = imgs
  } catch (_) {}
}

async function runBatchSkuGacha(idx) {
  const item = batch.items[idx]
  if (!item?.sku?.length || !item.contextId) return
  item.skuGachaDone = false; item.skuPicked = {}; item.skuGachaImages = {}
  item.skuPct = 0; item.skuPhase = '启动中…'; item.skuMsg = ''
  try {
    // 分组规则与单商品一致（构图统一开关也复用同一个 prStore.skuUnified，它是全局偏好而非单行状态）
    const groups = unifiedActive()
      ? groupSkuUnified(item.sku, item.white)
      : groupSkuBySize(item.sku)
    if (!groups.length) throw new Error('SKU参考图分组为空')
    const started = await api.post('/api/product-replace/start-sku', {
      contextId: item.contextId, count: prStore.skuCount,
      groups: groups.map((g) => ({ sizeKey: g.sizeKey, refs: g.refs })),
    })
    if (started.error) throw new Error(started.error)
    if (!started.replaceId) throw new Error('未返回 replaceId')
    const info = await pollBatchReplaceStart(idx, started.replaceId, 'skuPct', 'skuPhase')
    if (!info) return
    if (!info.cloudTaskId) throw new Error('SKU图抽卡启动未返回 cloudTaskId')
    item.skuCloudTaskId = info.cloudTaskId
    while (true) {
      await new Promise((r) => setTimeout(r, 1200))
      let t
      try { t = await api.get('/api/flow/task/' + info.cloudTaskId) } catch (_) { continue }
      if (!batch.items[idx]) return
      const done = t.progress || 0, total = t.total || 0
      const succ = t.successCount ?? 0
      item.skuPct = 60 + Math.round(38 * done / Math.max(1, total))
      item.skuPhase = `SKU图 已尝试${done}/${total}(成功${succ})…`
        + (done > 0 && succ === 0 ? ' ⚠ 全部失败,请检查生图服务/账户余额' : '')
      if (t.extra) item.skuGachaImages = t.extra
      if (t.status === 'done' || t.status === 'error') {
        if (t.status === 'error') throw new Error(t.error || `云端生图失败（成功${succ}张）`)
        if (t.extra) item.skuGachaImages = t.extra
        item.skuPct = 100; item.skuGachaDone = true
        // 云端 results 里的提示（白底图按序回退、某张参考图缺席）同单商品一并带出，最多5条
        const notes = (t.results || []).map((r) => r && r.message).filter(Boolean).slice(0, 5)
        item.skuMsg = '✓ SKU图抽卡完成，请每个尺寸勾选1张。'
          + (notes.length ? '\n⚠ ' + notes.join('\n⚠ ') : '')
        break
      }
    }
  } catch (e) {
    item.skuMsg = 'SKU图抽卡失败：' + e.message
  } finally {
    prStore.syncBatchItem(idx, item)
  }
}

// 切换当前筛图商品：加载该商品的 context 到 ctxStore
async function selectBatchItem(idx) {
  const item = batch.items[idx]
  if (!item) return
  batch.curIdx = idx
  prStore.batchCurIdx = idx
  if (item.contextId) {
    try { await ctxStore.adopt('product-replace', item.contextId) } catch (_) {}
  }
}

async function pollBatchStart(idx, replaceId) {
  const item = batch.items[idx]
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/product-replace/progress/' + replaceId) } catch (_) { continue }
    item.pct = Math.min(t.pct || 0, 60); item.phase = t.phase || '处理中…'
    if (t.done) { if (t.error) throw new Error(t.error); return t }
  }
}

async function pollBatchGacha(idx, taskId) {
  const item = batch.items[idx]
  while (true) {
    // 08.03 #1/#3:同单商品,2500→1200ms,让首张落地后尽快显示
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/flow/task/' + taskId) } catch (_) { continue }
    const done = t.progress || 0, total = t.total || prStore.count
    item.pct = 60 + Math.round(38 * done / Math.max(1, total))
    // 07.31: progress只是已尝试数,跟成功数脱钩(欠费/超时时全部失败也照样跑到接近total)。
    const succ = t.successCount ?? 0
    item.phase = `抽卡替换中 已尝试${done}/${total}(成功${succ})…` + (done > 0 && succ === 0 ? ' ⚠ 全部失败,请检查生图服务/账户余额' : '')
    // 每行独立快照(不经 ctxStore,并行的多个商品互不干扰),筛选区边生边出
    await snapGacha(item, item.contextId)
    if (t.status === 'done' || t.status === 'error') {
      if (t.status === 'error') throw new Error(t.error || `云端生图失败（已尝试${done}/${total}张，成功${succ}张）——若账户欠费请充值 api.linapi.net`)
      await snapGacha(item, item.contextId)   // 收尾补齐最后几张
      prStore.syncBatchItem(idx, item)
      item.pct = 100; item.gachaDone = true; return
    }
  }
}

function toggleBatch(key) {
  const item = batchCurItem.value; if (!item) return
  const maxPick = item.refs.length || item.refsCount || 6
  const i = item.picked.indexOf(key)
  if (i >= 0) item.picked.splice(i, 1)
  else {
    if (item.picked.length >= maxPick) { ElMessage.warning(`最多选 ${maxPick} 张（与参考图张数一致）`); return }
    item.picked.push(key)
  }
  prStore.syncBatchItem(batch.curIdx, item)   // 勾选落盘,刷新/切页不丢
}
const isBatchPicked = (key) => batchCurItem.value?.picked.includes(key) ?? false

// 08.12：批量的详情图/SKU图勾选（与单商品 toggleDetail / pickSku 同语义，只是落在 item 上）
function toggleBatchDetail(key) {
  const item = batchCurItem.value; if (!item) return
  const maxPick = item.detail?.length || 6
  const i = item.detailPicked.indexOf(key)
  if (i >= 0) item.detailPicked.splice(i, 1)
  else {
    if (item.detailPicked.length >= maxPick) { ElMessage.warning(`最多选 ${maxPick} 张（与详情图参考图张数一致）`); return }
    item.detailPicked.push(key)
  }
  prStore.syncBatchItem(batch.curIdx, item)
}
const isBatchDetailPicked = (key) => batchCurItem.value?.detailPicked?.includes(key) ?? false
const batchDetailPreview = computed(() => (batchCurItem.value?.detailGachaImages || []).map(imgUrl))

function pickBatchSku(sizeKey, key) {
  const item = batchCurItem.value; if (!item) return
  item.skuPicked = { ...item.skuPicked, [sizeKey]: key }
  prStore.syncBatchItem(batch.curIdx, item)
}
const isBatchSkuPicked = (sizeKey, key) => batchCurItem.value?.skuPicked?.[sizeKey] === key
function batchSkuPreviewFor(sizeKey) {
  return (batchCurItem.value?.skuGachaImages?.[sizeKey] || []).map(imgUrl)
}
/** 当前批量行的 SKU 分组（与单商品 skuGroups 同规则，数据源换成该行的 sku/white）。 */
const batchSkuGroups = computed(() => {
  const item = batchCurItem.value
  if (!item?.sku?.length) return []
  return unifiedActive() ? groupSkuUnified(item.sku, item.white) : groupSkuBySize(item.sku)
})

async function confirmBatchAndList() {
  const item = batchCurItem.value; if (!item) return
  if (!item.picked.length) { ElMessage.warning('请先勾选主图'); return }
  // 08.12：同单商品的前置校验。批量场景更该拦——一个商品在 step2 之后才失败，
  // 白烧的是这一整个商品的详情图+SKU图额度，而这条失败在识别段就已注定。
  if (!item.recognized?.skus?.length) {
    item.status = 'failed'
    item.chainLog = '✗ 快麦未反推到商品编码，生成不出SKU方案，已在生图前跳过（未消耗 step2 额度）。请在快麦ERP补齐编码/白底图。'
    prStore.syncBatchItem(batch.curIdx, item)
    return
  }
  item.status = 'running-list'; item.chainLog = ''
  const idx = batch.curIdx
  const log = (msg) => { item.chainLog = msg }
  try {
    // 08.12：详情图/SKU图换主体抽卡已在批量模式落地（原来这里注释写"暂只在单商品实现、批量沿用
    // 全AI生成"，现已接上同一套端点）。三个参数与单商品 confirmAndList 一一对应。
    // 注意批量**不传 pausePricing**：人工核价会弹面板卡住，一个商品卡住整批就堵死了。
    await doChain({ contextId: item.contextId, pickedKeys: item.picked, storeProfile: item.profile,
      folderName: item.productName, recognized: item.recognized, log,
      // 分组按 item 自己算，不用 batchSkuGroups（那个依赖"当前选中行"，虽然此刻一致，
      // 但耦合选中态会在将来支持"批量一键确认全部行"时悄悄错行）
      skuRefs: skuRefsFrom(
        unifiedActive() ? groupSkuUnified(item.sku || [], item.white || []) : groupSkuBySize(item.sku || []),
        item.skuPicked),
      hadDetailRefs: item.detailGachaDone && (item.detailPicked?.length || 0) > 0,
      detailPickedKeys: item.detailPicked || [] })
    item.status = 'done'; item.chainLog = (item.chainLog || '') + '\n✓ 全自动完成。'
  } catch (e) {
    item.status = 'failed'; item.chainLog = (item.chainLog || '') + '\n✗ 失败：' + e.message
  }
  prStore.syncBatchItem(idx, item)
  // 自动切到下一个 waiting-pick 商品（如果有）
  const nextIdx = batch.items.findIndex((x, i) => i !== batch.curIdx && x.status === 'waiting-pick')
  if (nextIdx >= 0) await selectBatchItem(nextIdx)
  else {
    const done = batch.items.filter((x) => x.status === 'done').length
    const failed = batch.items.filter((x) => x.status === 'failed').length
    if (batch.items.every((x) => ['done', 'failed', 'warn', 'skipped'].includes(x.status)))
      ElMessage.success(`批量全部跑完：成功 ${done}，失败 ${failed}`)
  }
}

// -------------------- 共用抽卡链(单商品版) --------------------
function pickFolder2() { pickFolder() }   // alias，template 里用

async function startGacha() {
  if (!st.white.length || !st.refs.length) return
  st.running = true; prStore.gachaDone = false; prStore.picked = []; prStore.gachaImages = []; prStore.cloudTaskId = ''
  prStore.refsCount = st.refs.length   // 快照:抽卡完成后 refs 可能被清,用快照保住上限数字
  prStore.pct = 0; prStore.phase = '启动中…'; prStore.msg = ''; prStore.msgType = ''
  try {
    const started = await api.post('/api/product-replace/start', {
      folderName: prStore.folderName, white: st.white, refs: st.refs, count: prStore.count,
      replaceOnly: !!prStore.replaceOnly,   // 08.16(4.6)：纯替换=不校验品类/编码，只出图
    })
    if (started.error) throw new Error(started.error)
    if (!started.replaceId) throw new Error('未返回 replaceId')
    const info = await pollStart(started.replaceId)
    if (!info.contextId || !info.cloudTaskId) throw new Error('抽卡启动未返回 contextId/cloudTaskId')
    prStore.recognizedCategory = info.recognized?.category || ''
    prStore.recognizedProductName = info.recognized?.productName || ''
    prStore.recognizedSkus = info.recognized?.skus || []

    // 08.12：兜底提示。真正的拦截在后端 ProductReplaceService.startAsync（识别完、调云端抽卡**之前**
    // 就抛错），因为云端抽卡是在 pg.done=true 之前启动的——前端拿到识别结果时图早在烧了，
    // 在前端拦一点额度都省不下来。这里只是万一后端拦漏时给个明确说法，不声称省了额度。
    // 08.16(4.6)：纯替换模式下"没编码"是预期的（用户就没打算上新），不能再当错误抛——
    // 后端已降级为警告，前端跟着放行，否则图抽完了却在这里报错，白烧一批。
    if (!prStore.recognizedSkus.length && !prStore.replaceOnly) {
      const w = (info.recognized?.warnings || []).filter(Boolean)
      throw new Error('快麦未反推到任何商品编码，SKU方案必定生成失败。'
        + '请在快麦ERP补齐该商品的白底图/编码后重试，或到单品页手动选品上新。'
        + (w.length ? '\n识别阶段提示：' + w.join('；') : ''))
    }
    // 识别段自己报的警告（如"快麦缺白底图的编码：…"）此前从不展示，只躺在后端日志里。
    // 它不一定致命（编码在但缺白底图仍能出方案），故只提示不中断。
    const recWarns = (info.recognized?.warnings || []).filter(Boolean)
    if (recWarns.length) {
      prStore.msg = '⚠ 识别阶段提示（不影响本次抽卡，但可能影响后续上新）：\n· ' + recWarns.join('\n· ')
      prStore.msgType = 'warn'
    }
    await ctxStore.adopt('product-replace', info.contextId)
    prStore.cloudTaskId = info.cloudTaskId
    prStore.contextId = info.contextId
    // 08.09：主图 contextId 拿到手就自动并行拉起详情图/SKU图抽卡(有参考图才拉)，
    // 不等用户再手动点——三条链各自独立跑，互不阻塞，只是不用人在中间点两次了。
    if (st.detail.length) startDetailGacha()
    if (st.sku.length) startSkuGacha()
    await pollCloudGacha(info.cloudTaskId)
  } catch (e) {
    prStore.msg = '抽卡失败：' + e.message; prStore.msgType = 'err'
  } finally {
    st.running = false
  }
}

async function pollStart(replaceId) {
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/product-replace/progress/' + replaceId) } catch (_) { continue }
    prStore.pct = Math.min(t.pct || 0, 60); prStore.phase = t.phase || '处理中…'
    if (t.done) { if (t.error) throw new Error(t.error); return t }
  }
}

async function pollCloudGacha(taskId) {
  while (true) {
    // 08.03 #1/#3:2500ms→1200ms。首张落地后要让用户尽快看到,轮询太慢会显得"图出了但界面没动"。
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/flow/task/' + taskId) } catch (_) { continue }
    const done = t.progress || 0, total = t.total || prStore.count
    prStore.pct = 60 + Math.round(38 * done / Math.max(1, total))
    const succ = t.successCount ?? 0
    prStore.phase = `抽卡替换中 已尝试${done}/${total}(成功${succ})…` + (done > 0 && succ === 0 ? ' ⚠ 全部失败,请检查生图服务/账户余额' : '')
    // 本页还持有 current 就顺带刷 ctxStore(复用同一份快照,不多打一次请求);
    // 切走了只更新全集快照,不去顶别页的 current。
    if (prStore.contextId) {
      if (ctxStore.origin === 'product-replace') {
        try { await ctxStore.load(prStore.contextId) } catch (_) {}
        await snapGacha(prStore, prStore.contextId, ctxStore.current)
      } else {
        await snapGacha(prStore, prStore.contextId)
      }
    }
    if (t.status === 'done' || t.status === 'error') {
      if (t.status === 'error') throw new Error(t.error || `云端生图失败（已尝试${done}/${total}张，成功${succ}张）——若账户欠费请充值 api.linapi.net`)
      await snapGacha(prStore, prStore.contextId)   // 收尾补齐最后几张
      prStore.pct = 100; prStore.gachaDone = true
      prStore.msg = `✓ 抽卡完成，共 ${prStore.gachaImages.length} 张。请勾选后点「确认并全自动上新」。`
      prStore.msgType = 'ok'; return
    }
  }
}

async function cancelGacha() {
  if (!prStore.cloudTaskId) return
  try { await api.post('/api/flow/cancel/' + prStore.cloudTaskId, {}) } catch (_) {}
  prStore.msg = '已请求停止抽卡。'; prStore.msgType = ''
}

function toggle(key) {
  const maxPick = prStore.refsCount || st.refs.length
  const i = prStore.picked.indexOf(key)
  if (i >= 0) prStore.picked.splice(i, 1)
  else {
    if (prStore.picked.length >= maxPick) { ElMessage.warning(`最多选 ${maxPick} 张（与参考图张数一致）`); return }
    prStore.picked.push(key)
  }
}
const isPicked = (key) => prStore.picked.includes(key)

// -------------------- M21：详情图换主体抽卡(独立面板，与主图并行，互不等待) --------------------
async function startDetailGacha() {
  if (!st.detail.length) return
  if (!prStore.contextId) { ElMessage.warning('请先完成①主图抽卡启动(需先建立商品档案)'); return }
  st.detailRunning = true
  prStore.detailGachaDone = false; prStore.detailPicked = []; prStore.detailGachaImages = []; prStore.detailCloudTaskId = ''
  prStore.detailPct = 0; prStore.detailPhase = '启动中…'; prStore.detailMsg = ''; prStore.detailMsgType = ''
  try {
    const started = await api.post('/api/product-replace/start-detail', {
      contextId: prStore.contextId, refs: st.detail, count: prStore.detailCount,
    })
    if (started.error) throw new Error(started.error)
    if (!started.replaceId) throw new Error('未返回 replaceId')
    const info = await pollDetailStart(started.replaceId)
    if (!info.cloudTaskId) throw new Error('详情图抽卡启动未返回 cloudTaskId')
    prStore.detailCloudTaskId = info.cloudTaskId
    await pollDetailGacha(info.cloudTaskId)
  } catch (e) {
    prStore.detailMsg = '详情图抽卡失败：' + e.message; prStore.detailMsgType = 'err'
  } finally {
    st.detailRunning = false
  }
}

async function pollDetailStart(replaceId) {
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/product-replace/progress/' + replaceId) } catch (_) { continue }
    prStore.detailPct = Math.min(t.pct || 0, 60); prStore.detailPhase = t.phase || '处理中…'
    if (t.done) { if (t.error) throw new Error(t.error); return t }
  }
}

async function pollDetailGacha(taskId) {
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/flow/task/' + taskId) } catch (_) { continue }
    const done = t.progress || 0, total = t.total || prStore.detailCount
    prStore.detailPct = 60 + Math.round(38 * done / Math.max(1, total))
    const succ = t.successCount ?? 0
    prStore.detailPhase = `抽卡替换中 已尝试${done}/${total}(成功${succ})…` + (done > 0 && succ === 0 ? ' ⚠ 全部失败,请检查生图服务/账户余额' : '')
    await snapDetailGacha()
    if (t.status === 'done' || t.status === 'error') {
      if (t.status === 'error') throw new Error(t.error || `云端生图失败（已尝试${done}/${total}张，成功${succ}张）`)
      await snapDetailGacha()
      prStore.detailPct = 100; prStore.detailGachaDone = true
      prStore.detailMsg = `✓ 详情图抽卡完成，共 ${prStore.detailGachaImages.length} 张。请勾选后确认。`; prStore.detailMsgType = 'ok'
      return
    }
  }
}

// 候选池快照：详情图候选写在 context.visual.detailImages(建 context 阶段拿到的 contextId)
async function snapDetailGacha() {
  if (!prStore.contextId) return
  try {
    const c = await api.get('/api/context/' + prStore.contextId)
    const imgs = (c?.visual?.detailImages || []).filter(Boolean)
    if (imgs.length) prStore.detailGachaImages = imgs
  } catch (_) {}
}

function toggleDetail(key) {
  const maxPick = st.detail.length
  const i = prStore.detailPicked.indexOf(key)
  if (i >= 0) prStore.detailPicked.splice(i, 1)
  else {
    if (prStore.detailPicked.length >= maxPick) { ElMessage.warning(`最多选 ${maxPick} 张（与详情图参考图张数一致）`); return }
    prStore.detailPicked.push(key)
  }
}
const isDetailPicked = (key) => prStore.detailPicked.includes(key)
const detailGachaPreview = computed(() => prStore.detailGachaImages.map(imgUrl))

// -------------------- 08.12：人工核价（对齐单品页④SKU方案/定价面板）--------------------
// 产品替换原本是"筛完图 → 全自动冲到上新"，中途没有改价机会，是唯一不能人工定价的模式。
// 现在在链路中间开一个暂停点：勾了开关就停在这里，等用户改完价点确认再继续。
// 用 Promise + 保存 resolve 的方式挂起 async 链（比轮询 flag 简单，且天然支持"取消上新"）。
const pricingPause = reactive({ waiting: false, resolve: null, reject: null })

// 定价面板的数据源：本页自己 adopt 的 context（不用 ctxStore.contextId，它可能被别页顶掉）
const prCtx = computed(() => ctxStore.currentFor('product-replace'))
const prPlans = computed(() => prCtx.value?.structure?.plans || [])
const prPlanIdx = computed({
  get: () => prCtx.value?.structure?.selectedPlanIndex || 0,
  set: (i) => { if (prCtx.value?.structure) prCtx.value.structure.selectedPlanIndex = i },
})
const prItems = computed(() => prPlans.value[prPlanIdx.value]?.items || [])
const prZeroCount = computed(() => prItems.value.filter((x) => !(x.groupPrice > 0)).length)
const fmtPrice = (v) => (Number(v) || 0).toFixed(2)

function waitPricingConfirm() {
  return new Promise((resolve, reject) => {
    pricingPause.waiting = true
    pricingPause.resolve = resolve
    pricingPause.reject = reject
  })
}
function endPause() { pricingPause.waiting = false; pricingPause.resolve = null; pricingPause.reject = null }

/**
 * 改价即锁——与单品页 onPriceEdit 完全同一套约定，两个标记都要打：
 * ① `it.__edited`：前端重算的护栏。`useGen.fillOnePlan` 回填时判的是这个
 *   （`if (pd.skus[i] && !it.__edited)`），不设它点「按此重算」会把人工价冲掉。
 * ② `ctx.lockedFields`：跨端的人工锁定字段，后端再生成时据此不覆盖。
 * 只设 ② 不设 ① 是我第一版的错——那样"按此重算"照样会覆盖人工价。
 */
function onPrPriceEdit(idx) {
  const ctx = prCtx.value
  if (!ctx) return
  const it = prItems.value[idx]
  if (it) it.__edited = true
  if (!ctx.lockedFields) ctx.lockedFields = []
  const f = `plans[${prPlanIdx.value}].items[${idx}].groupPrice`
  if (!ctx.lockedFields.includes(f)) ctx.lockedFields.push(f)
}

async function prRecalcPrice() {
  try {
    await recalcPrice()
    ElMessage.success('已按当前利润率重算（人工改过的价保持不变）')
  } catch (e) {
    ElMessage.error('重算失败：' + (e.message || e))
  }
}

function confirmPricing() {
  if (prZeroCount.value > 0) {
    ElMessage.warning(`还有 ${prZeroCount.value} 个 SKU 价格为 0（多为快麦缺进价），请先填价或点「按此重算」`)
    return
  }
  const r = pricingPause.resolve
  endPause()
  r && r()
}
function cancelPricing() {
  const r = pricingPause.reject
  endPause()
  r && r(new Error('已取消上新（方案与定价已生成，可到单品页手动上新）'))
}

// -------------------- M21：SKU图换主体抽卡(按尺寸分组，独立面板) --------------------
// 08.09：勾选"构图统一"(挂钩类同模具不同长度)时合并成单组只跑1次抽卡，否则按尺寸各自独立跑。
// 尺寸清单从白底图(st.white)取，SKU参考图命名常不规范，别从它提尺寸(见 groupSkuUnified 注释)。
const skuGroups = computed(() => unifiedActive() ? groupSkuUnified(st.sku, st.white) : groupSkuBySize(st.sku))

/**
 * 08.15：**渲染用**分组 —— 抽完卡后以**后端实际返回的 sizeKey** 为准。
 *
 * 起因（用户实测）：日志显示 `分组「未知-2」白底图干净 → 走代码贴图路`、"2 个规格走代码贴图"，
 * 但前端 SKU 面板显示「尺寸『未知』（已选 0 / 1，共 0 张）」—— 图生出来了却渲染不出来。
 *
 * 真因：后端 `FlowController:384` 在「架类禁用构图统一」拆组时把 sizeKey **改了名**
 * （`未知` → `未知-1/-2/-3`，注释说明是"避免多组同名把 extra 候选池互相覆盖"），
 * 于是 `task.extra` 的键是 `未知-1/-2/-3`；而前端 `skuGroups` 仍按本地 `st.sku` 算出单个 `未知`，
 * 模板取 `skuGachaImages['未知']` → undefined → 共 0 张。**前后端 sizeKey 口径不一致。**
 *
 * 修法：候选池非空时直接用它的键当分组（后端才是权威 —— 拆组、按白底图分派都在它那边做），
 * 本地 skuGroups 只在抽卡前用于占位/发起请求。这样后端怎么拆，前端就怎么显示，不必两边同步命名规则。
 */
const skuRenderGroups = computed(() => {
  const keys = Object.keys(prStore.skuGachaImages || {})
  if (!keys.length) return skuGroups.value          // 还没抽卡 → 用本地分组占位
  const local = skuGroups.value
  // 构图统一时本地组带 displayLabel/realSizes（模板要用），键一致就沿用本地那份
  if (local.length === keys.length && local.every((g) => keys.includes(g.sizeKey))) return local
  return keys.map((sizeKey) => ({ sizeKey, refs: [] }))
})

async function startSkuGacha() {
  if (!st.sku.length) return
  if (!prStore.contextId) { ElMessage.warning('请先完成①主图抽卡启动(需先建立商品档案)'); return }
  st.skuRunning = true
  prStore.skuGachaDone = false; prStore.skuPicked = {}; prStore.skuGachaImages = {}; prStore.skuCloudTaskId = ''
  prStore.skuPct = 0; prStore.skuPhase = '启动中…'; prStore.skuMsg = ''; prStore.skuMsgType = ''
  try {
    const groups = skuGroups.value.map((g) => ({ sizeKey: g.sizeKey, refs: g.refs }))
    const started = await api.post('/api/product-replace/start-sku', {
      contextId: prStore.contextId, groups, count: prStore.skuCount,
    })
    if (started.error) throw new Error(started.error)
    if (!started.replaceId) throw new Error('未返回 replaceId')
    const info = await pollSkuStart(started.replaceId)
    if (!info.cloudTaskId) throw new Error('SKU图抽卡启动未返回 cloudTaskId')
    prStore.skuCloudTaskId = info.cloudTaskId
    await pollSkuGacha(info.cloudTaskId)
  } catch (e) {
    prStore.skuMsg = 'SKU图抽卡失败：' + e.message; prStore.skuMsgType = 'err'
  } finally {
    st.skuRunning = false
  }
}

async function pollSkuStart(replaceId) {
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/product-replace/progress/' + replaceId) } catch (_) { continue }
    prStore.skuPct = Math.min(t.pct || 0, 60); prStore.skuPhase = t.phase || '处理中…'
    if (t.done) { if (t.error) throw new Error(t.error); return t }
  }
}

async function pollSkuGacha(taskId) {
  while (true) {
    await new Promise((r) => setTimeout(r, 1200))
    let t
    try { t = await api.get('/api/flow/task/' + taskId) } catch (_) { continue }
    const done = t.progress || 0, total = t.total || 0
    prStore.skuPct = 60 + Math.round(38 * done / Math.max(1, total))
    const succ = t.successCount ?? 0
    prStore.skuPhase = `抽卡替换中 已尝试${done}/${total}(成功${succ})…` + (done > 0 && succ === 0 ? ' ⚠ 全部失败,请检查生图服务/账户余额' : '')
    if (t.extra) prStore.skuGachaImages = t.extra   // { sizeKey: [候选图key,...] }，按尺寸分组
    if (t.status === 'done' || t.status === 'error') {
      if (t.status === 'error') throw new Error(t.error || `云端生图失败（已尝试${done}/${total}张，成功${succ}张）`)
      if (t.extra) prStore.skuGachaImages = t.extra
      prStore.skuPct = 100; prStore.skuGachaDone = true
      // 08.11：云端 results 里的提示此前从不渲染(只看 phase)，导致"某张参考图缺席""白底图按序回退"
      // 这类需要人工核对的情况用户完全看不到，只躺在云端日志里。有提示就跟成功文案一起显示。
      // results 里既有"分组跳过/白底图回退/某张参考图缺席"这类需要人工核对的结论，也有逐张的
      // "第N张替换失败"——后者 20 张失败就是 20 条，全铺出来会把提示区刷爆。只展示前 5 条，
      // 其余折成计数；逐张失败本就有进度里的"成功X张"可看，不必条条列出。
      const notes = (t.results || []).map((r) => r && r.message).filter(Boolean)
      const shown = notes.slice(0, 5)
      prStore.skuMsg = '✓ SKU图抽卡完成，请每个尺寸勾选1张后确认。'
        + (shown.length ? '\n⚠ ' + shown.join('\n⚠ ') : '')
        + (notes.length > shown.length ? `\n…另有 ${notes.length - shown.length} 条提示，详见云端日志` : '')
      prStore.skuMsgType = notes.length ? 'warn' : 'ok'
      return
    }
  }
}

function selectSku(sizeKey, key) {
  prStore.skuPicked = { ...prStore.skuPicked, [sizeKey]: key }
}
const isSkuPicked = (sizeKey, key) => prStore.skuPicked[sizeKey] === key
function skuPreviewFor(sizeKey) {
  return (prStore.skuGachaImages[sizeKey] || []).map(imgUrl)
}

// 把人工筛完的 { sizeKey: 图key } 转成 generate-layout 需要的 sku:[{name,ref}] 格式
// (name 带尺寸标识，复用云端 attach-sku-images 现成的按提取尺寸配对逻辑)
// 08.09："构图统一"模式下 skuPicked 只有1个 key(第一个真实尺寸)，选中的这1张图要展开挂到
// 全部真实尺寸上(同一模具不同长度复用同一张构图，不必每尺寸各出各的)。
// 08.12：抽成纯函数 skuRefsFrom(groups, picked)，单商品与批量共用同一套映射规则
// （原来只有单商品版、且直接读 skuGroups.value/prStore.skuPicked 两个全局态，批量没法用）。
function skuRefsForGenerateLayout() {
  return skuRefsFrom(skuGroups.value, prStore.skuPicked)
}

function skuRefsFrom(groups, picked) {
  if (unifiedActive()) {
    const g = groups?.[0]
    const ref = g && picked?.[g.sizeKey]
    if (!ref || !g.realSizes) return []
    // 08.11：白底图文件名提不到尺寸时 realSizes 只有一个假名"未知"。带着"未知"当尺寸发下去，
    // 云端 attach-sku-images(DualTrackController:163 sizeOf) 同样提不到数字 → 走它的 166 行保护
    // 放弃自动挂图并返回 note，结果一样挂不上，只是错误信息更绕。这里直接不带 name，语义更诚实：
    // 抽卡产物照样进 context 候选池，SKU 图挂到方案 item 上由人工指定或走生成。
    const real = g.realSizes.filter((s) => s && s !== '未知')
    if (!real.length) return [{ ref }]
    return real.map((sizeKey) => ({ name: sizeKey, ref }))
  }
  return Object.entries(picked || {})
    .filter(([, ref]) => ref)
    .map(([sizeKey, ref]) => ({ name: sizeKey, ref }))
}

// -------------------- 确认筛选 → step2(详情+SKU图) → 上新 --------------------
async function confirmAndList() {
  if (prStore.picked.length === 0) { ElMessage.warning('请先勾选主图'); return }
  // 用本页自己的 contextId(不用 ctxStore.contextId —— 它可能被别页顶掉了)
  if (!prStore.contextId) { ElMessage.error('缺 contextId'); return }
  // 08.12 全链前置校验：这条链后面还要烧 step2 的详情图/SKU图，再走真实上新。
  // 把"到上新那一刻才暴露"的致命前提提到这里，避免白烧 step2 再失败。
  if (!prStore.recognizedSkus?.length) {
    ElMessage.error('快麦未反推到商品编码，生成不出SKU方案，无法上新。请先在快麦ERP补齐编码/白底图后重新抽卡。')
    return
  }
  // 目标店铺：空串会让后端回退"单店默认 profile"，多店场景下可能**静默上错店**（比报错更糟，
  // 是之前"确认上新要重登"的真因）。有店铺列表却一个都没登录时，先拦下来。
  if (storesStore.list?.length && !storesStore.targetProfile) {
    ElMessage.error('未选定目标店铺（或没有已登录的店铺）。请到「店铺管理」登录并选好目标店铺，避免上错店。')
    return
  }
  st.chaining = true; prStore.chainLog = ''
  const log = (msg) => { prStore.chainLog = msg }
  try {
    await doChain({ contextId: prStore.contextId, pickedKeys: prStore.picked, storeProfile: storesStore.targetProfile || '', folderName: prStore.folderName, recognized: { category: prStore.recognizedCategory, productName: prStore.recognizedProductName, skus: prStore.recognizedSkus }, log,
      skuRefs: skuRefsForGenerateLayout(), hadDetailRefs: prStore.detailGachaDone && prStore.detailPicked.length > 0,
      detailPickedKeys: prStore.detailPicked,
      pausePricing: prStore.manualPricing })
    prStore.msg = '✓ 全自动完成：抽卡→筛图→详情/SKU图→方案→定价→上新成功。'; prStore.msgType = 'ok'
  } catch (e) {
    // 人工在核价面板点「取消上新」是**主动选择**，不是链路故障，别报红成"失败"
    if (/已取消上新/.test(e.message || '')) {
      prStore.chainLog = '⏸ ' + e.message; prStore.msg = e.message; prStore.msgType = 'warn'
    } else {
      prStore.chainLog = '✗ 失败：' + e.message; prStore.msg = '全自动链失败：' + e.message; prStore.msgType = 'err'
    }
  } finally {
    st.chaining = false
    endPause()   // 异常路径也要收掉暂停态，否则面板会一直挂在那儿
  }
}

// doChain: pick → pick-detail → generate-layout → step2(详情图+SKU图) → from-context
// log 回调写各自的 chainLog，避免批量模式下日志错写到单商品 prStore.chainLog
// skuRefs: SKU图换主体抽卡人工筛完的结果[{name,ref}](非空则按尺寸直挂方案 item,不AI生成)
// hadDetailRefs/detailPickedKeys: 详情图换主体抽卡是否已筛出终稿(是则覆写 detailImages + step2 跳过AI详情图生成)
async function doChain({ contextId, pickedKeys, storeProfile, folderName, recognized, log, skuRefs, hadDetailRefs, detailPickedKeys, pausePricing }) {
  // 1) 筛选覆写
  log('① 覆写选定主图…')
  const p = await api.post('/api/product-replace/pick', { contextId, keys: pickedKeys })
  if (p.error) throw new Error(p.error)

  // 1b) M21：详情图换主体抽卡人工筛完的终稿覆写进 visual.detailImages(有才做)
  if (detailPickedKeys && detailPickedKeys.length) {
    log('①b 覆写选定详情图…')
    const pd = await api.post('/api/product-replace/pick-detail', { contextId, keys: detailPickedKeys })
    if (pd.error) throw new Error(pd.error)
  }

  // 2) 生成布局(SKU方案+AI标题+算价)，sku 非空时按尺寸把参考图直挂到方案 item(不AI生成)
  log('② 生成方案/标题/定价…')
  const rec = recognized || {}
  const started = await api.post('/api/semi-auto/generate-layout', {
    contextId,
    category: rec.category || ctxStore.category || '',
    productName: rec.productName || ctxStore.mainItem || folderName || '',
    skus: rec.skus || [], sku: skuRefs || [],
    planCount: settings.settings.defaultPlanCount || 1,
    profitRate: 0,
  })
  if (started.error) throw new Error(started.error)
  if (started.importId) {
    const genResult = await pollGen(started.importId, log)
    const skuCount = genResult?.skuPlanCount ?? 0
    if (skuCount === 0) throw new Error('快麦未找到对应商品编码，无法生成SKU方案。请在快麦ERP补充该商品白底图编码后重试，或到单品页手动选品上新。')
  }
  await ctxStore.adopt('product-replace', contextId)

  // 2.5) 08.12：人工核价暂停点。此前这条链从"生成定价"直接冲到"上新"，中间没有任何介入机会，
  // 产品替换成了唯一不能人工调价的模式（单品上新有④SKU方案/定价面板可改拼单价+重算）。
  // 勾了「上新前人工核价」就在这里停住，等用户在下方定价面板改完点「确认价格，继续上新」。
  // 批量模式不传 pausePricing（弹一次卡一个商品，整批会堵死），保持原有全自动行为。
  if (pausePricing) {
    log('②b 已生成方案与定价，等待人工核价…')
    await waitPricingConfirm()
    log('②b 价格已确认，继续…')
  }

  // 3) step2: 补生详情图(已直传详情图参考则跳过,避免被清空重生) + 逐SKU专属图(已挂图的会被 skuOnlyMissing 跳过)
  log('③ 生成详情图 + SKU图…')
  const planIdx = ctxStore.current?.structure?.selectedPlanIndex || 0
  const d2 = await api.post('/api/flow/step2', {
    contextId, planIndex: planIdx,
    accWhiteImages: [], templateId: '',
    genDetail: !hadDetailRefs, genSku: true, skuOnlyMissing: true,
  })
  if (d2.error) throw new Error(d2.error)
  if (!d2.taskId) throw new Error('step2 未返回 taskId')
  await pollStep2(d2.taskId, d2.total || 0, log, contextId)
  await ctxStore.adopt('product-replace', contextId)

  // 4) from-context 上新
  log('④ 上新中…')
  if (settings.settings.confirmBeforeListing && !confirm('将真实提交上新到拼多多，确认继续?')) {
    log('已取消上新（方案/定价已生成，可到单品页手动上新）。'); return
  }
  const d = await api.post('/api/listing/from-context', {
    contextId, planIndex: planIdx, dryRun: false, brand: '', storeProfile: storeProfile || '',
  })
  if (d.error) throw new Error(d.error)
  if (!d.taskId) throw new Error('上新未返回 taskId')
  await pollListing(d.taskId, log, 0)
}

async function pollGen(importId, log) {
  while (true) {
    await new Promise((r) => setTimeout(r, 1500))
    let t
    try { t = await api.get('/api/semi-auto/import-progress/' + importId) } catch (_) { continue }
    log(`② 生成中 ${t.pct || 0}% · ${t.phase || ''}`)
    if (t.done) { if (t.error) throw new Error(t.error); return t.result }
  }
}

async function pollStep2(taskId, total, log, contextId) {
  for (let tries = 0; tries < 1200; tries++) {
    await new Promise((r) => setTimeout(r, 2000))
    let t
    try { t = await api.get('/api/flow/task/' + taskId) } catch (_) { continue }
    log(`③ 详情/SKU图 ${t.progress || 0}/${total || '?'}…`)
    // 成品预览区流式出图:详情/SKU 每出一张就刷进来(本页还持有 current 才刷)
    if (contextId && ctxStore.origin === 'product-replace') {
      try { await ctxStore.load(contextId) } catch (_) {}
    }
    if (t.status === 'done') return
    if (t.status === 'error') throw new Error(t.error || 'step2 失败')
  }
  throw new Error('step2 轮询超时')
}

async function pollListing(taskId, log, tries) {
  if (tries > 1200) { log('✗ 上新轮询超时'); return }
  const t = await api.get('/api/task/' + taskId)
  log('④ 上新日志:\n' + (t.results || []).map((x) => x.message || '').join('\n'))
  const last = [...(t.results || [])].reverse().find((x) => ['captcha', 'done', 'error'].includes(x.type))
  if (t.status === 'running' && last?.type === 'captcha') log('④ 上新日志:\n' + (t.results || []).map((x) => x.message || '').join('\n') + '\n🛑 需人工完成滑块验证，脚本会自动继续')
  if (t.status === 'running') { await new Promise((r) => setTimeout(r, 1500)); return pollListing(taskId, log, tries + 1) }
  if (t.status !== 'done') throw new Error('上新未成功：' + t.status)
}

const statusLabel = (s) => ({ pending: '待处理', warn: '⚠ 警告', 'running-gacha': '抽卡中', 'waiting-pick': '待筛图', 'running-list': '上新中', done: '✓ 成功', failed: '✗ 失败' })[s] || s
const statusType = (s) => ({ pending: '', warn: 'warning', 'running-gacha': 'warning', 'waiting-pick': 'primary', 'running-list': 'warning', done: 'success', failed: 'danger' })[s] || ''
</script>

<template>
  <div class="preplace">
    <h2>产品替换 <span class="tag">权宜·抽卡换品</span></h2>
    <el-alert type="info" :closable="false" show-icon class="intro">
      生图质量的临时手段：传入 <b>1 张或多张产品白底图</b>(多张=多SKU，各自出各自的图) + <b>N 张构图参考图</b>，
      程序对每张参考图只替换其中的产品主体、尽量保留构图，靠抽卡随机性凑满 {{ prStore.count }} 张，
      人工筛 6 张后全自动出方案/定价/详情图/SKU图/上新。<br>
      单商品模式：<b>选到商品层文件夹</b>（内含「白底图」「参考图」两个子目录）。
      批量模式：选含「<b>店铺名/商品名</b>」两层结构的根目录，程序自动分组按顺序跑完。<br>
      可选：再加「<b>详情图</b>」「<b>SKU图</b>」两个子目录放对应的参考图，程序会跟主图一样对它们做"换主体抽卡"
      （只换产品主体、保留场景构图），人工筛完作为终稿，不再走照新主图二次生成的AI；SKU图参考图需按尺寸各放一张
      （文件名带尺寸，如 30cm.jpg）。没有则维持现状全自动生成。
    </el-alert>

    <div class="mode-bar">
      <el-radio-group v-model="mode" :disabled="busy || batch.running" size="small">
        <el-radio-button value="single">单商品</el-radio-button>
        <el-radio-button value="batch">批量</el-radio-button>
      </el-radio-group>
    </div>

    <!-- ===== 单商品模式 ===== -->
    <template v-if="mode === 'single'">
      <el-card class="step">
        <template #header>① 导入 + 抽卡</template>
        <div class="actions">
          <el-button :disabled="busy" @click="pickFolder">📁 选择文件夹</el-button>
          <span class="cnt">
            抽卡张数
            <el-input-number v-model="prStore.count" :min="1" :max="100" :step="1" :value-on-clear="100" :disabled="busy" size="small" controls-position="right" style="width: 110px" />
            <span class="cnt-hint">（自测先用小数如 15，正式凑量用 100）</span>
          </span>
          <el-button type="primary" :disabled="!st.white.length || !st.refs.length || busy" :loading="st.running" @click="startGacha">
            {{ st.running ? '抽卡中…' : `开始抽卡（共 ${prStore.count} 张）` }}
          </el-button>
          <el-button v-if="st.running && prStore.cloudTaskId" @click="cancelGacha">停止</el-button>
          <span v-if="st.detail.length || st.sku.length" class="cnt-hint">
            点击后会一起自动跑{{ st.detail.length ? '详情图' : '' }}{{ st.detail.length && st.sku.length ? '、' : '' }}{{ st.sku.length ? 'SKU图' : '' }}抽卡（各自面板设的张数要先调好）
          </span>
        </div>
        <!-- 08.16(4.6)：区分"只要图"和"要一路上到底"。命名规范本是上新的前提，不该拦住只想换图的人。 -->
        <div class="actions">
          <el-checkbox v-model="prStore.replaceOnly" :disabled="busy">
            仅做产品替换（不上新，无需按「品类-主件名」命名）
          </el-checkbox>
          <span class="cnt-hint">
            勾上后不校验品类/快麦编码，抽完图自己下载即可；<b>不勾</b>则按原样要求命名，好让后面能自动上新。
          </span>
        </div>
        <el-alert v-if="prStore.replaceOnly" type="info" :closable="false" show-icon
          title="纯替换模式：主图/详情图替换不受影响；SKU 图仍需品类前缀（它的代码贴图/按白底拆组/底栏都依赖品类），点 SKU 图抽卡会提示。" />
        <el-progress v-if="st.running || prStore.pct > 0" :percentage="prStore.pct" :status="prStore.gachaDone ? 'success' : ''" />
        <p v-if="prStore.phase" class="phase">{{ prStore.phase }}</p>
        <p v-if="prStore.msg" :class="['msg', prStore.msgType]">{{ prStore.msg }}</p>
      </el-card>

      <!-- ② 筛选主图:抽卡出的全集,边生边筛。点图=开大图,左上复选框=勾选 -->
      <el-card v-if="gachaImages.length || st.running" class="step">
        <template #header>
          ② 筛选主图（已选 {{ prStore.picked.length }} / {{ prStore.refsCount || st.refs.length }}，共 {{ gachaImages.length }} 张）
          <span v-if="st.running" class="gen-hint">· 生成中…</span>
        </template>
        <!-- 08.03 #1/#3:实测首张落地要 40~60 秒(N 张全并发跑,谁都没先完成),这段时间前端只能空着。
             不写清楚就像"卡住/没流式"。写明预期 + 已尝试数,让用户知道在跑。 -->
        <div v-if="!gachaImages.length" class="gen-empty">
          生成中，首张约需 40~60 秒（{{ prStore.count }} 张并行跑，出图后会逐张出现在这里）…
          <span v-if="prStore.phase" style="display:block;margin-top:6px">{{ prStore.phase }}</span>
        </div>
        <div v-else class="grid">
          <div v-for="(m, i) in gachaImages" :key="i" :class="['cell', { on: isPicked(m) }]">
            <el-image :src="imgUrl(m)" fit="cover" loading="lazy" :preview-src-list="gachaPreview"
              :initial-index="i" preview-teleported hide-on-click-modal />
            <el-checkbox class="pickbox" :model-value="isPicked(m)" @click.stop @change="toggle(m)" />
            <span v-if="isPicked(m)" class="badge">{{ prStore.picked.indexOf(m) + 1 }}</span>
          </div>
        </div>
        <div class="actions foot">
          <!-- 08.16(4.6)：纯替换模式不给上新入口——没品类/没编码点下去必在 generate-layout 炸，
               等于换个地方踩同一个坑。只留下载。 -->
          <el-checkbox v-if="!prStore.replaceOnly" v-model="prStore.manualPricing" :disabled="busy" style="margin-right:12px">
            上新前人工核价
            <el-tooltip content="勾选后：生成方案与定价 → 停下来让你改拼单价/调利润率 → 确认后才继续生图并上新。取消勾选则一路全自动，不停。" placement="top">
              <span class="q">?</span>
            </el-tooltip>
          </el-checkbox>
          <el-button v-if="!prStore.replaceOnly" type="success" :disabled="prStore.picked.length === 0 || busy" :loading="st.chaining" @click="confirmAndList">
            {{ st.chaining ? '处理中…' : `确认并全自动上新（${prStore.picked.length} 张）` }}
          </el-button>
          <span v-else class="cnt-hint" style="margin-right:12px">
            纯替换模式：不走上新，筛完直接下载 →
          </span>
          <el-button :disabled="!prStore.picked.length" :loading="downloading"
            @click="downloadMany(prStore.picked, '产品替换-抽卡')">
            下载选中（{{ prStore.picked.length }} 张）
          </el-button>
          <el-button :disabled="!gachaImages.length" :loading="downloading"
            @click="downloadMany(gachaImages, '产品替换-抽卡')">
            下载全部（{{ gachaImages.length }} 张）
          </el-button>
        </div>
        <pre v-if="prStore.chainLog" class="chainlog">{{ prStore.chainLog }}</pre>

        <!-- 08.12 人工核价面板：链路暂停时才出现，字段与单品页④SKU方案/定价一致 -->
        <el-card v-if="pricingPause.waiting" class="pricing-pane" shadow="never">
          <template #header>
            ⏸ 人工核价 · 改完点「确认价格，继续上新」
            <span class="hint-gray">（改过的价会被锁定，点「按此重算」不会覆盖）</span>
          </template>
          <el-tabs v-if="prPlans.length > 1" v-model="prPlanIdx">
            <el-tab-pane v-for="(p, i) in prPlans" :key="i" :label="`方案${i + 1}`" :name="i" />
          </el-tabs>
          <div class="price-bar">
            <span>利润率 {{ Math.round(gen.profitRate * 100) }}%</span>
            <el-slider v-model="gen.profitRate" :min="0.2" :max="0.8" :step="0.01" style="width:200px" />
            <el-button size="small" @click="prRecalcPrice">按此重算</el-button>
            <span v-if="prZeroCount" class="zero-warn">⚠ {{ prZeroCount }} 个 SKU 价格为 0（多为快麦缺进价），请填价或重算</span>
          </div>
          <el-table :data="prItems" size="small" max-height="300">
            <el-table-column label="SKU" prop="skuDisplayName" show-overflow-tooltip />
            <el-table-column label="成本" width="90">
              <template #default="{ row }">{{ fmtPrice(row.cost) }}</template>
            </el-table-column>
            <el-table-column label="拼单价" width="130">
              <template #default="{ row, $index }">
                <el-input v-model.number="row.groupPrice" size="small" @change="onPrPriceEdit($index)" />
              </template>
            </el-table-column>
          </el-table>
          <div class="actions" style="margin-top:10px">
            <el-button type="primary" @click="confirmPricing">确认价格，继续上新</el-button>
            <el-button @click="cancelPricing">取消上新（保留方案与定价）</el-button>
          </div>
        </el-card>
      </el-card>

      <!-- M21：详情图换主体抽卡(可选，有详情图参考图才显示)，与①②并行独立跑，互不等待 -->
      <el-card v-if="st.detail.length" class="step">
        <template #header>
          详情图换主体抽卡（已选 {{ prStore.detailPicked.length }} / {{ st.detail.length }}，共 {{ prStore.detailGachaImages.length }} 张）
          <span v-if="st.detailRunning" class="gen-hint">· 生成中…</span>
        </template>
        <!-- 08.09：不再要单独点开始——①主图抽卡启动后自动一起跑，这里只需设定张数(要在①开始抽卡前调好) -->
        <div class="actions">
          <span class="cnt">
            抽卡张数
            <el-input-number v-model="prStore.detailCount" :min="1" :max="100" :step="1" :value-on-clear="100" :disabled="busy" size="small" controls-position="right" style="width: 110px" />
            <span class="cnt-hint">（跟随①一起自动抽卡，无需单独点开始）</span>
          </span>
          <el-button v-if="prStore.detailMsgType === 'err'" :disabled="st.detailRunning || !prStore.contextId" :loading="st.detailRunning" @click="startDetailGacha">
            重新抽卡
          </el-button>
        </div>
        <el-progress v-if="st.detailRunning || prStore.detailPct > 0" :percentage="prStore.detailPct" :status="prStore.detailGachaDone ? 'success' : ''" />
        <p v-if="prStore.detailPhase" class="phase">{{ prStore.detailPhase }}</p>
        <p v-if="prStore.detailMsg" :class="['msg', prStore.detailMsgType]">{{ prStore.detailMsg }}</p>
        <div v-if="prStore.detailGachaImages.length" class="grid">
          <div v-for="(m, i) in prStore.detailGachaImages" :key="i" :class="['cell', { on: isDetailPicked(m) }]">
            <el-image :src="imgUrl(m)" fit="cover" loading="lazy" :preview-src-list="detailGachaPreview"
              :initial-index="i" preview-teleported hide-on-click-modal />
            <el-checkbox class="pickbox" :model-value="isDetailPicked(m)" @click.stop @change="toggleDetail(m)" />
            <span v-if="isDetailPicked(m)" class="badge">{{ prStore.detailPicked.indexOf(m) + 1 }}</span>
          </div>
        </div>
      </el-card>

      <!-- M21：SKU图换主体抽卡(可选，有SKU图参考图才显示)，按尺寸分组各自独立抽卡+筛1张 -->
      <el-card v-if="st.sku.length" class="step">
        <template #header>
          SKU图换主体抽卡（{{ skuRenderGroups.length }} 个尺寸分组）
          <span v-if="st.skuRunning" class="gen-hint">· 生成中…</span>
        </template>
        <!-- 08.09：挂钩类同模具不同长度，勾选后只需1张构图复用到全部尺寸，不必每尺寸各自抽卡。
             要在①开始抽卡前勾好——①启动后会自动带这批设置一起跑，不再单独点开始。 -->
        <el-checkbox v-model="prStore.skuUnified" :disabled="busy" style="margin-bottom: 8px">
          构图统一（同一模具不同长度，只出1张复用到全部尺寸——适用于挂钩类）
        </el-checkbox>
        <!-- 08.13：架类勾了也不生效，明确告知原因，避免用户以为勾了却没效果是 bug -->
        <div v-if="prStore.skuUnified && !unifiedActive()" class="unified-off">
          ⚠ 当前品类（{{ prStore.recognizedCategory || prStore.folderName || '架类' }}）<b>不套用构图统一</b>，
          仍按每个规格各出一张。原因：架类的“二层/三层/带珠”多是结构性差异而非纯尺寸缩放，
          且底栏会印真实尺寸（同款不同高会被识别成 300mm / 250mm），
          一张图套所有规格会让某个规格标错尺寸。挂钩类勾选仍然有效。
        </div>
        <!-- 08.09：不再要单独点开始——①主图抽卡启动后自动一起跑，这里只需设定张数(要在①开始抽卡前调好) -->
        <div class="actions">
          <span class="cnt">
            每组抽卡张数
            <el-input-number v-model="prStore.skuCount" :min="1" :max="100" :step="1" :value-on-clear="20" :disabled="busy" size="small" controls-position="right" style="width: 110px" />
            <span class="cnt-hint">（跟随①一起自动抽卡，无需单独点开始）</span>
          </span>
          <el-button v-if="prStore.skuMsgType === 'err'" :disabled="st.skuRunning || !prStore.contextId" :loading="st.skuRunning" @click="startSkuGacha">
            重新抽卡
          </el-button>
        </div>
        <el-progress v-if="st.skuRunning || prStore.skuPct > 0" :percentage="prStore.skuPct" :status="prStore.skuGachaDone ? 'success' : ''" />
        <p v-if="prStore.skuPhase" class="phase">{{ prStore.skuPhase }}</p>
        <p v-if="prStore.skuMsg" :class="['msg', prStore.skuMsgType]">{{ prStore.skuMsg }}</p>
        <!-- 08.15 改用 skuRenderGroups：后端拆组后会给 sizeKey 加序号(未知-1/-2)，按本地 skuGroups
             渲染会取不到候选池 → "共 0 张"。见 skuRenderGroups 注释。 -->
        <div v-for="g in skuRenderGroups" :key="g.sizeKey" class="psec">
          <div class="psec-t">{{ g.displayLabel ? `${g.displayLabel}（将复用到：${g.realSizes.join('、')}）` : `尺寸「${g.sizeKey}」` }}
            （已选 {{ prStore.skuPicked[g.sizeKey] ? 1 : 0 }} / 1，
            共 {{ (prStore.skuGachaImages[g.sizeKey] || []).length }} 张）</div>
          <div class="grid">
            <div v-for="(m, i) in (prStore.skuGachaImages[g.sizeKey] || [])" :key="i" :class="['cell', { on: isSkuPicked(g.sizeKey, m) }]">
              <el-image :src="imgUrl(m)" fit="cover" loading="lazy" :preview-src-list="skuPreviewFor(g.sizeKey)"
                :initial-index="i" preview-teleported hide-on-click-modal />
              <el-checkbox class="pickbox" :model-value="isSkuPicked(g.sizeKey, m)" @click.stop @change="selectSku(g.sizeKey, m)" />
            </div>
          </div>
        </div>
      </el-card>

      <!-- ③ 成品预览:确认后才出现。选定主图 → 详情图 → SKU 图,随生成流式刷入 -->
      <!-- 08.15 显示条件补 gachaImages：抽完卡就让 ③ 出现，好把"还没勾选"的空态提示显示出来
           (原来 pickedMains 恒非空所以 ③ 一直在，改成勾选态优先后不补这条 ③ 会整块消失) -->
      <el-card v-if="st.chaining || pickedMains.length || detailImages.length || gachaImages.length" class="step">
        <template #header>③ 成品预览<span v-if="st.chaining" class="gen-hint">· 生成中…</span></template>
        <!-- 上新标题:加标签明示这是要提交到平台的标题 -->
        <div class="ptitle-row">
          <span class="ptitle-l">上新标题</span>
          <span v-if="pageCtx?.visual?.title" class="ptitle">{{ pageCtx.visual.title }}</span>
          <span v-else class="ptitle-empty">未生成（②生成方案/标题时出）</span>
        </div>
        <div v-if="pickedMains.length" class="psec">
          <div class="psec-t">选定主图（{{ pickedMains.length }}）· 点击看大图
            <el-button link type="primary" size="small" :loading="downloading"
              @click="downloadMany(pickedMains, '主图')">下载全部</el-button>
          </div>
          <div class="pgrid">
            <el-image v-for="(m, i) in pickedMains" :key="'m' + i" :src="imgUrl(m)"
              :preview-src-list="mainsPreview" :initial-index="i" fit="contain" preview-teleported hide-on-click-modal />
          </div>
        </div>
        <!-- 08.15：没勾主图时明说"去上面筛"，别让这格空着(空着会被当成没生成/坏了) -->
        <div v-else-if="gachaImages.length" class="psec">
          <div class="psec-t">选定主图（0）</div>
          <el-alert type="info" :closable="false" show-icon
            title="还没勾选主图 —— 请到上方「② 筛选主图」勾选，这里会即时显示你选的那几张。" />
        </div>
        <div v-if="detailImages.length" class="psec">
          <div class="psec-t">详情图（{{ detailImages.length }}）· 点击看大图
            <el-button link type="primary" size="small" :loading="downloading"
              @click="downloadMany(detailImages, '详情图')">下载全部</el-button>
          </div>
          <div class="pgrid">
            <el-image v-for="(d, i) in detailImages" :key="'d' + i" :src="imgUrl(d)"
              :preview-src-list="detailsPreview" :initial-index="i" fit="contain" preview-teleported hide-on-click-modal />
          </div>
        </div>
        <div v-if="skuItems.length" class="psec">
          <div class="psec-t">SKU 图（{{ skuItems.length }}）· 点击看大图
            <el-button link type="primary" size="small" :loading="downloading"
              @click="downloadMany(skuItems.map((x) => x.imgDir), 'SKU图')">下载全部</el-button>
          </div>
          <div class="pgrid">
            <el-image v-for="(it, i) in skuItems" :key="'s' + i" :src="imgUrl(it.imgDir)"
              :preview-src-list="skuPreview" :initial-index="i"
              fit="contain" preview-teleported hide-on-click-modal :title="it.skuDisplayName || it.name" />
          </div>
        </div>
        <div v-if="st.chaining && !pickedMains.length && !detailImages.length" class="gen-empty">等待成品图生成中…</div>
      </el-card>
    </template>

    <!-- ===== 批量模式 ===== -->
    <template v-else>
      <el-card class="step">
        <template #header>① 选根目录 + 解析</template>
        <div class="actions">
          <el-button :disabled="batch.running" @click="pickBatchFolder">📁 选择根目录（店铺/商品两级）</el-button>
          <span class="cnt">
            抽卡张数
            <el-input-number v-model="prStore.count" :min="1" :max="100" :step="1" :value-on-clear="100" :disabled="batch.running" size="small" controls-position="right" style="width: 110px" />
          </span>
          <el-button type="primary" :disabled="!batch.items.some((x) => x.status === 'pending') || batch.running" @click="startBatch">
            {{ batch.running ? '批量运行中…' : '开始批量' }}
          </el-button>
        </div>
        <p class="phase cnt-hint" v-if="batch.items.length">
          共 {{ batch.items.length }} 个商品 · 待处理 {{ batch.items.filter((x) => x.status === 'pending').length }}
          · 警告 {{ batch.items.filter((x) => x.status === 'warn').length }}
          · 完成 {{ batch.items.filter((x) => x.status === 'done').length }}
          · 失败 {{ batch.items.filter((x) => x.status === 'failed').length }}
        </p>
        <div v-if="batch.items.length" class="batch-list">
          <div v-for="(item, i) in batch.items" :key="i"
               :class="['batch-row', item.status, { active: batch.curIdx === i }]"
               :style="item.contextId ? 'cursor:pointer' : ''"
               @click="item.contextId ? selectBatchItem(i) : null">
            <el-tag :type="statusType(item.status)" size="small">{{ statusLabel(item.status) }}</el-tag>
            <span class="bname">{{ item.shopName }} / {{ item.productName }}</span>
            <span class="binfo">白底{{ item.white.length || item.whiteCount || 0 }}·参考{{ item.refs.length || item.refsCount || 0 }}</span>
            <span v-if="item.status === 'waiting-pick' && batch.curIdx !== i" class="bwarn" style="color:#409eff">← 点击筛图</span>
            <span v-if="item.needReparse" class="bwarn">图片数据已随页面刷新丢失，请重新选根目录解析</span>
            <span v-if="item.warnReason" class="bwarn">{{ item.warnReason }}</span>
            <el-progress v-if="['running-gacha','waiting-pick','running-list'].includes(item.status)"
              :percentage="item.pct" :status="item.gachaDone ? 'success' : ''" style="flex:1;max-width:200px" />
          </div>
        </div>
      </el-card>

      <!-- ② 当前商品筛图:抽卡中就能边生边筛。点图=开大图,左上复选框=勾选 -->
      <!-- 08.03 修 #2:done/failed 也要能点回来看(原来只有 running-gacha/waiting-pick/running-list
           三态显示,上新成功后点回该行整个面板消失,回不去) -->
      <el-card v-if="batchCurItem && batchGachaImages.length" class="step">
        <template #header>
          ② 筛选主图 — {{ batchCurItem.shopName }} / {{ batchCurItem.productName }}
          （已选 {{ batchCurItem.picked.length }} / {{ batchCurItem.refs.length || batchCurItem.refsCount || 6 }}，共 {{ batchGachaImages.length }} 张）
          <span v-if="batchCurItem.status === 'running-gacha'" class="gen-hint">· 生成中…</span>
        </template>
        <p class="phase">{{ batchCurItem.phase }}</p>
        <div v-if="!batchGachaImages.length" class="gen-empty">
          生成中，首张约需 40~60 秒（并行跑，出图后会逐张出现在这里）…
        </div>
        <div v-else class="grid">
          <div v-for="(m, i) in batchGachaImages" :key="i" :class="['cell', { on: isBatchPicked(m) }]">
            <el-image :src="imgUrl(m)" fit="cover" loading="lazy" :preview-src-list="batchGachaPreview"
              :initial-index="i" preview-teleported hide-on-click-modal />
            <el-checkbox class="pickbox" :model-value="isBatchPicked(m)" @click.stop @change="toggleBatch(m)" />
            <span v-if="isBatchPicked(m)" class="badge">{{ batchCurItem.picked.indexOf(m) + 1 }}</span>
          </div>
        </div>
        <div class="actions foot">
          <el-button v-if="batchCurItem.status !== 'done'" type="success"
            :disabled="batchCurItem.picked.length === 0 || batchCurItem.status !== 'waiting-pick'"
            :loading="batchCurItem.status === 'running-list'" @click="confirmBatchAndList">
            {{ batchCurItem.status === 'running-list' ? '处理中…' : `确认并上新（${batchCurItem.picked.length} 张）` }}
          </el-button>
          <el-button :disabled="!batchGachaImages.length" :loading="downloading"
            @click="downloadMany(batchCurItem.picked.length ? batchCurItem.picked : batchGachaImages, '批量抽卡')">
            下载{{ batchCurItem.picked.length ? `选中（${batchCurItem.picked.length} 张）` : `全部（${batchGachaImages.length} 张）` }}
          </el-button>
          <span v-if="batchCurItem.status === 'running-gacha'" class="cnt-hint">抽卡还在跑，可先勾选，跑完再点确认</span>
          <span v-if="batchCurItem.status === 'done'" class="cnt-hint" style="color:#67c23a">✓ 该商品已上新完成（下方为成品预览，可回看）</span>
        </div>
        <pre v-if="batchCurItem.chainLog" class="chainlog">{{ batchCurItem.chainLog }}</pre>
      </el-card>

      <!-- 08.12 ②b 批量·详情图换主体抽卡（与单商品同构，独立面板、与主图并行） -->
      <el-card v-if="batchCurItem && (batchCurItem.detail?.length || batchDetailPreview.length)" class="step">
        <template #header>
          ②b 筛选详情图 — {{ batchCurItem.productName }}
          （已选 {{ batchCurItem.detailPicked?.length || 0 }} / {{ batchCurItem.detail?.length || 0 }}，
          共 {{ batchDetailPreview.length }} 张）
        </template>
        <el-progress v-if="batchCurItem.detailPct > 0" :percentage="batchCurItem.detailPct"
          :status="batchCurItem.detailGachaDone ? 'success' : ''" />
        <p v-if="batchCurItem.detailPhase" class="phase">{{ batchCurItem.detailPhase }}</p>
        <div v-if="batchDetailPreview.length" class="grid">
          <div v-for="(m, i) in batchCurItem.detailGachaImages" :key="i"
            :class="['cell', { on: isBatchDetailPicked(m) }]">
            <el-image :src="imgUrl(m)" fit="cover" loading="lazy"
              :preview-src-list="batchDetailPreview" :initial-index="i" />
            <el-checkbox class="pickbox" :model-value="isBatchDetailPicked(m)" @click.stop
              @change="toggleBatchDetail(m)" />
            <span v-if="isBatchDetailPicked(m)" class="badge">{{ batchCurItem.detailPicked.indexOf(m) + 1 }}</span>
          </div>
        </div>
        <p v-if="batchCurItem.detailMsg" :class="['msg', batchCurItem.detailMsg.startsWith('✓') ? 'ok' : 'err']">
          {{ batchCurItem.detailMsg }}
        </p>
      </el-card>

      <!-- 08.12 ②c 批量·SKU图换主体抽卡（按尺寸分组，每组选1张） -->
      <el-card v-if="batchCurItem && (batchCurItem.sku?.length || Object.keys(batchCurItem.skuGachaImages || {}).length)" class="step">
        <template #header>
          ②c 筛选 SKU 图 — {{ batchCurItem.productName }}
          （{{ batchSkuGroups.length }} 个分组，每组选 1 张）
        </template>
        <el-progress v-if="batchCurItem.skuPct > 0" :percentage="batchCurItem.skuPct"
          :status="batchCurItem.skuGachaDone ? 'success' : ''" />
        <p v-if="batchCurItem.skuPhase" class="phase">{{ batchCurItem.skuPhase }}</p>
        <!-- 复用单商品那套 .psec/.psec-t 类名与 el-image 大图预览，视觉一致、不新增样式 -->
        <div v-for="g in batchSkuGroups" :key="g.sizeKey" class="psec">
          <div class="psec-t">
            {{ g.displayLabel ? `${g.displayLabel}（将复用到：${g.realSizes.join('、')}）` : `尺寸「${g.sizeKey}」` }}
            （已选 {{ batchCurItem.skuPicked?.[g.sizeKey] ? 1 : 0 }} / 1，
            共 {{ (batchCurItem.skuGachaImages?.[g.sizeKey] || []).length }} 张）
          </div>
          <div class="grid">
            <div v-for="(m, i) in (batchCurItem.skuGachaImages?.[g.sizeKey] || [])" :key="i"
              :class="['cell', { on: isBatchSkuPicked(g.sizeKey, m) }]">
              <el-image :src="imgUrl(m)" fit="cover" loading="lazy"
                :preview-src-list="batchSkuPreviewFor(g.sizeKey)" :initial-index="i" />
              <el-checkbox class="pickbox" :model-value="isBatchSkuPicked(g.sizeKey, m)" @click.stop
                @change="pickBatchSku(g.sizeKey, m)" />
            </div>
          </div>
        </div>
        <p v-if="batchCurItem.skuMsg" :class="['msg', batchCurItem.skuMsg.startsWith('✓') ? 'warn' : 'err']">
          {{ batchCurItem.skuMsg }}
        </p>
      </el-card>

      <!-- ③ 成品预览:确认上新后出现,与单商品同构 -->
      <el-card v-if="batchCurItem && ['running-list','done'].includes(batchCurItem.status)" class="step">
        <template #header>③ 成品预览 — {{ batchCurItem.productName }}<span v-if="batchCurItem.status === 'running-list'" class="gen-hint">· 生成中…</span></template>
        <!-- 08.03 修 #4:批量模式原来没有上新标题预览(只有单商品模式有) -->
        <div class="ptitle-row">
          <span class="ptitle-l">上新标题</span>
          <span v-if="pageCtx?.visual?.title" class="ptitle">{{ pageCtx.visual.title }}</span>
          <span v-else class="ptitle-empty">未生成（②生成方案/标题时出）</span>
        </div>
        <div v-if="pickedMains.length" class="psec">
          <div class="psec-t">选定主图（{{ pickedMains.length }}）· 点击看大图</div>
          <div class="pgrid">
            <el-image v-for="(m, i) in pickedMains" :key="'bm' + i" :src="imgUrl(m)"
              :preview-src-list="mainsPreview" :initial-index="i" fit="contain" preview-teleported hide-on-click-modal />
          </div>
        </div>
        <div v-if="detailImages.length" class="psec">
          <div class="psec-t">详情图（{{ detailImages.length }}）· 点击看大图</div>
          <div class="pgrid">
            <el-image v-for="(d, i) in detailImages" :key="'bd' + i" :src="imgUrl(d)"
              :preview-src-list="detailsPreview" :initial-index="i" fit="contain" preview-teleported hide-on-click-modal />
          </div>
        </div>
        <div v-if="skuItems.length" class="psec">
          <div class="psec-t">SKU 图（{{ skuItems.length }}）· 点击看大图</div>
          <div class="pgrid">
            <el-image v-for="(it, i) in skuItems" :key="'bs' + i" :src="imgUrl(it.imgDir)"
              :preview-src-list="skuPreview" :initial-index="i"
              fit="contain" preview-teleported hide-on-click-modal :title="it.skuDisplayName || it.name" />
          </div>
        </div>
        <div v-if="!pickedMains.length && !detailImages.length" class="gen-empty">等待成品图生成中…</div>
      </el-card>
    </template>
  </div>
</template>

<style scoped>
.preplace { padding: 16px; }
.tag { font-size: 12px; background: #fdf6ec; color: #e6a23c; padding: 2px 8px; border-radius: 10px; vertical-align: middle; }
.intro { margin: 10px 0 10px; }
.mode-bar { margin-bottom: 14px; }
.step { margin-bottom: 16px; }
.actions { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.actions.foot { margin-top: 12px; }
.cnt { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; color: #606266; }
.cnt-hint { color: #909399; font-size: 12px; }
/* 08.13：架类下"构图统一"失效的说明条 */
.unified-off { background:#fdf6ec; border:1px solid #f5dab1; color:#b88230; border-radius:6px;
  padding:8px 10px; font-size:12px; line-height:1.7; margin:0 0 10px; }
.phase { color: #909399; font-size: 13px; margin: 6px 0 0; }
/* white-space:pre-line —— 抽卡完成时可能追加多条云端提示(每条一行)，<p> 默认会把 \n 挤成一行 */
.msg { margin: 8px 0 0; font-size: 13px; white-space: pre-line; }
.msg.ok { color: #67c23a; }
.msg.err { color: #f56c6c; }
/* 08.11 新增：完成但有需要人工核对的提示(白底图按序回退、某张参考图缺席)，橙色区别于纯成功的绿 */
.msg.warn { color: #e6a23c; }
/* 08.12 人工核价面板：嵌在抽卡卡片内，用橙色边框区别于外层，提示"这里在等你操作" */
.pricing-pane { margin-top: 12px; border: 1px solid #e6a23c; }
.price-bar { display: flex; align-items: center; gap: 12px; margin: 8px 0; flex-wrap: wrap; font-size: 13px; color: #606266; }
.zero-warn { color: #e6a23c; font-size: 12px; }
.hint-gray { font-size: 12px; color: #909399; font-weight: normal; }
.q { display: inline-block; width: 14px; height: 14px; line-height: 14px; text-align: center; border-radius: 50%; background: #c0c4cc; color: #fff; font-size: 11px; margin-left: 4px; cursor: help; }
.grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(120px, 1fr)); gap: 8px; margin-top: 8px; }
/* 点图=开大图(zoom-in),勾选只认左上角复选框 —— 两者不再抢同一次点击 */
.cell { position: relative; cursor: zoom-in; border: 3px solid transparent; border-radius: 6px; overflow: hidden; aspect-ratio: 1; }
.cell.on { border-color: #67c23a; }
.cell .el-image { width: 100%; height: 100%; }
.pickbox { position: absolute; top: 2px; left: 6px; z-index: 2; background: rgba(255,255,255,.85); border-radius: 4px; padding: 0 4px; height: 22px; }
.badge { position: absolute; top: 4px; right: 4px; background: #67c23a; color: #fff; width: 22px; height: 22px; border-radius: 50%; display: flex; align-items: center; justify-content: center; font-size: 13px; font-weight: bold; }
/* 成品预览区(与单品页 SingleProduct 同一套 class 语义) */
.ptitle-row { display: flex; gap: 8px; align-items: baseline; margin-bottom: 12px; padding-bottom: 10px; border-bottom: 1px solid #ebeef5; }
.ptitle-l { flex: 0 0 auto; font-size: 12px; color: #909399; }
.ptitle { font-size: 14px; font-weight: 600; line-height: 1.5; }
.ptitle-empty { font-size: 13px; color: #c0c4cc; }
.psec { margin-bottom: 16px; }
.psec-t { font-size: 13px; color: #909399; margin-bottom: 8px; }
.pgrid { display: grid; grid-template-columns: repeat(auto-fill, minmax(120px, 1fr)); gap: 8px; }
.pgrid :deep(.el-image) { width: 100%; aspect-ratio: 1; border: 1px solid #ebeef5; border-radius: 4px; cursor: zoom-in; display: block; }
.chainlog { margin-top: 12px; background: #f5f7fa; padding: 10px; border-radius: 6px; font-size: 12px; white-space: pre-wrap; max-height: 300px; overflow: auto; }
.batch-list { margin-top: 10px; display: flex; flex-direction: column; gap: 6px; }
.batch-row { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border-radius: 6px; background: #f9f9fb; flex-wrap: wrap; }
.batch-row.warn { background: #fff7e6; }
.batch-row.done { background: #f0fff4; }
.batch-row.failed { background: #fff1f0; }
.batch-row.waiting-pick { background: #e6f4ff; }
.batch-row.active { outline: 2px solid #409eff; }
.bname { font-size: 13px; font-weight: 500; }
.binfo { font-size: 12px; color: #909399; }
.bwarn { font-size: 12px; color: #e6a23c; flex: 1; }
.gen-empty { color: #909399; font-size: 13px; padding: 20px 0; text-align: center; }
.gen-hint { font-size: 12px; color: #909399; margin-left: 4px; }
.gen-hint.ok { color: #67c23a; }
</style>

