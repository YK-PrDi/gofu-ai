import { defineStore } from 'pinia'
import { useContextStore } from '@/stores/context.js'

// 产品替换的状态。放 store 切页不丢;白名单持久化后刷新/重启也不丢(不含 base64)。
export const useProductReplaceStore = defineStore('productReplace', {
  state: () => ({
    folderName: '',
    refsCount: 0,       // 抽卡启动时快照的参考图张数(重启后也能显示正确上限)
    count: 100,
    // 08.16(4.6)：纯替换模式——只要替换好的图、不走自动化上新，故不要求「品类-主件名」命名。
    // 勾上后：不校验品类/快麦编码(两道闸降级为警告)、隐藏「确认并全自动上新」只留下载。
    // 默认 false = 保持原行为(要上新就得规范命名)，老用户零感知。
    replaceOnly: false,
    // 08.09：详情图/SKU图各自独立张数(原来跟主图共用count，SKU还是硬编码20，三条链各自独立
    // 抽卡，理应各自能调)。detailCount 默认跟count同步(常见用法是三个都设一样)，skuCount单独给
    // 一个更小默认值(SKU图通常每尺寸/构图只要几张挑1张，不必跟主图一样量级)。
    detailCount: 100,
    skuCount: 20,
    msg: '', msgType: '',
    phase: '', pct: 0,
    gachaDone: false,
    cloudTaskId: '',
    contextId: '',      // 抽卡完成后的 context(切页回来仍可筛图)
    picked: [],
    // 抽卡出的全集快照。/pick 会把 context.visual.mainImages 覆写成筛中的那几张,
    // 筛选区若直接读 mainImages 就会塌成几张、失败了也没法重选 —— 故单独留全集。
    gachaImages: [],
    chaining: false,
    chainLog: '',
    recognizedCategory: '',
    recognizedProductName: '',
    recognizedSkus: [],
    // M21：详情图换主体抽卡面板状态(与主图抽卡同构，跟主图并行独立跑，互不等待)
    detailCloudTaskId: '', detailPct: 0, detailPhase: '', detailMsg: '', detailMsgType: '',
    detailGachaDone: false, detailPicked: [],
    // 候选池快照(同 gachaImages 语义：/pick-detail 会覆写 context.visual.detailImages 成筛中的那几张，
    // 筛选区需要保留全集才能重选)
    detailGachaImages: [],
    // M21：SKU图换主体抽卡面板状态。按尺寸分组，候选池不落库(任务级extra字段)，故这里直接存轮询快照。
    skuCloudTaskId: '', skuPct: 0, skuPhase: '', skuMsg: '', skuMsgType: '', skuGachaDone: false,
    skuPicked: {},       // { [sizeKey]: 选中的图key }
    skuGachaImages: {},  // { [sizeKey]: [候选图key,...] }
    // 08.09：挂钩类"构图统一"开关——同一模具不同长度，只需1张图复用到全部尺寸，不必每尺寸各自抽卡。
    // 勾选后 skuGroups 合并成单组只跑1次抽卡，选中结果映射到全部真实尺寸(见 skuRefsForGenerateLayout)。
    // 08.10 默认改为勾选：不勾选时尺寸分组从SKU参考图文件名提取(groupSkuBySize)，实测被"微信图片_
    // 2026-08-09_111545_418.jpg"这类无尺寸信息的文件名坑过(抠出假尺寸44cm，匹配不到白底图直接400)。
    // ⚠️ 08.11 更正：改默认值**治不了**那个 400。勾选后尺寸清单确实换成从白底图文件名取，但用的是
    // 同一个 extractSizeKey，白底图同样是微信截图名时照样得到"未知"，且勾选后只有一个分组——这唯一
    // 分组一被跳过就必然 400，比不勾选(有尺寸的分组还能各自跑)更脆。真因是云端 matchWhiteForItem
    // 匹配不上就整批拒绝，已在 FlowController 改为按序回退兜底；extractSizeKey 也删了裸数字兜底
    // (它才是"假尺寸44cm"的来源)。默认值保持勾选：对挂钩类同模具场景本就合理，不是为绕 bug 而留。
    skuUnified: true,
    // 08.12：上新前人工核价。产品替换原来是"筛完图→全自动冲到上新"，中途没有改价机会，
    // 是唯一不能人工定价的模式（单品上新有④SKU方案/定价面板）。勾选后链路在"方案/定价"之后
    // 停住，露出定价表让人改拼单价/调利润率重算，确认后再继续 step2+上新。
    // 默认开：真实提交上新前让人看一眼价格，比事后发现价错更划算；不想核价的可以取消勾选。
    // 仅单商品模式生效——批量模式弹一次卡一个商品，整批会堵死（见 doChain 的 pausePricing）。
    manualPricing: true,
    // 批量状态(白底/参考图 base64 太大不存,切页回来 pending 行需重选文件夹)
    batchItems: [],   // [{shopName,productName,status,profile,warnReason,contextId,cloudTaskId,pct,phase,gachaDone,picked,gachaImages,chainLog,refsCount,whiteCount}]
    batchCurIdx: -1,
  }),
  actions: {
    resetGacha() {
      this.gachaDone = false
      this.cloudTaskId = ''
      this.contextId = ''
      this.picked = []
      this.gachaImages = []
      this.chainLog = ''
      this.phase = ''
      this.pct = 0
      this.msg = ''
      this.msgType = ''
      this.detailCloudTaskId = ''; this.detailPct = 0; this.detailPhase = ''
      this.detailMsg = ''; this.detailMsgType = ''; this.detailGachaDone = false
      this.detailPicked = []; this.detailGachaImages = []
      this.skuCloudTaskId = ''; this.skuPct = 0; this.skuPhase = ''
      this.skuMsg = ''; this.skuMsgType = ''; this.skuGachaDone = false
      this.skuPicked = {}; this.skuGachaImages = {}
      this.skuUnified = true
      this.manualPricing = true
      useContextStore().releaseOwner('product-replace')
    },
    syncBatchItem(idx, item) {
      // 只持久化不含 base64 的字段
      const { white, refs, detail, sku, ...rest } = item
      this.batchItems[idx] = { ...rest,
        refsCount: refs?.length ?? item.refsCount ?? 0, whiteCount: white?.length ?? item.whiteCount ?? 0,
        detailCount: detail?.length ?? item.detailCount ?? 0, skuCount: sku?.length ?? item.skuCount ?? 0 }
    },
  },
  // 不持久化(08.03 二次修正,同 context.js):抽卡进度/已勾选是干活中间态,切页靠内存态就够了
  // (hash 路由切页不重载页面),F5 该是干净重来。sessionStorage 也不行——它跨 F5 存活。
})
