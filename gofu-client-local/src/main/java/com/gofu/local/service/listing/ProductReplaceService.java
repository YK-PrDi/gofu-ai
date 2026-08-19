package com.gofu.local.service.listing;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 【权宜模块·产品替换】本地串链服务。生图质量不足时的临时手段：拿现成好构图参考图，只替换其中产品主体，
 * 抽卡凑 100 张 → 人工筛 6 → 复用导入链出详情/SKU/定价 → from-context 上新。
 *
 * <p>M21：详情图、SKU图也走同一套"换主体抽卡"机制(不再是照新主图二次生成的AI)——
 * {@link #startDetailAsync}调云端 {@code /api/flow/replace-details}，候选池是 visual.detailImages，
 * 人工筛完调 {@link #pickDetail} 覆写终稿；{@link #startSkuAsync}调云端 {@code /api/flow/replace-sku}，
 * 按尺寸分组各自抽卡，候选池是任务级不落库，人工筛完的结果由前端转成 generate-layout 的 sku 参数走现有
 * 按尺寸挂图逻辑。三条抽卡链各自独立，互不等待。
 *
 * <p><b>物理隔离</b>：本 service 独立命名、独立文件，后续生图质量起来后整体删除时一把摘干净。
 * 仅复用 {@link StyleImportService} 的 recognize/generateLayout（不改它），生图仍只在云端(5020)，
 * 本 service 只做编排 + 上传参考图 + 调云端 {@code /api/flow/replace-*}。
 */
@Service
public class ProductReplaceService {

    private static final Logger log = LoggerFactory.getLogger(ProductReplaceService.class);
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final String cloudBase;
    private final StyleImportService styleImportService;
    private final ObjectMapper om = new ObjectMapper();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build();

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final Map<String, Progress> progressMap = new ConcurrentHashMap<>();

    public ProductReplaceService(@Value("${gofu.cloud.base-url:http://127.0.0.1:5020}") String cloudBase,
                                 StyleImportService styleImportService) {
        this.cloudBase = cloudBase != null ? cloudBase.replace("localhost", "127.0.0.1") : "http://127.0.0.1:5020";
        this.styleImportService = styleImportService;
    }

    /** 一次抽卡编排的进度。done 后 result 带 {contextId, cloudTaskId, total}；前端据 cloudTaskId 轮询云端 /api/flow/task 看逐张出图。 */
    public static class Progress {
        public volatile String phase = "排队中";
        public volatile int pct = 0;
        public volatile boolean done = false;
        public volatile String error;
        public volatile String contextId;
        public volatile String cloudTaskId;
        public volatile int total;
        // 识别段带出的品类/主件名/SKU清单(主件+配件)，前端筛6后回传 /api/semi-auto/generate-layout 用。
        public volatile Map<String, Object> recognized;
    }

    public Progress getProgress(String id) { return progressMap.get(id); }

    /** M21：SKU图换主体一个尺寸分组的参考图(sizeKey + 该尺寸的参考图)。 */
    public record SkuRefGroup(String sizeKey, List<StyleImportService.UpImg> refs) {}

    /**
     * 往识别结果的 warnings 里追加一条（08.16 · 4.6）。
     *
     * <p>`recognizeToContext` 回的 map 里 `warnings` 可能是不可变 List（`List.of()` 缺省值），
     * 直接 add 会 UOE，故复制成可变表再塞回。前端读的就是 `pg.recognized.warnings`。
     */
    @SuppressWarnings("unchecked")
    private static void addRecognizedWarning(Map<String, Object> rec, String msg) {
        List<Object> old = rec.get("warnings") instanceof List<?> l ? new ArrayList<>((List<Object>) l) : new ArrayList<>();
        old.add(msg);
        rec.put("warnings", old);
    }

    /**
     * 异步启动主图抽卡：建 context(白底→whiteImages、反推SKU) → 上传参考图 → 调云端 replace-mains 抽卡凑 count 张。
     * 返回后前端拿 replaceId 轮询 getProgress；done 后拿 cloudTaskId 直接轮询云端 /api/flow/task/{id} 看逐张出图，
     * 从 context.visual.mainImages 读 100 张预览。
     *
     * @param folderName 「品类-主件名」，用于反推 SKU/品类(下游算价/上新要)
     * @param whiteImgs  产品白底图(要替换进去的主体)，入 whiteImages
     * @param refImgs    N 张构图参考图(被替换的成品图)，仅上传作 refs 透传，不进 mainImages
     * @param count      总张数(默认 100)
     * @param replaceOnly 08.16（4.6）纯替换模式：只要替换好的图、不打算走自动化上新，
     *                    故不要求「品类-主件名」命名。此时下面 1.5/1.6 两道闸从"中断"降级为"警告"
     *                    （警告进 {@code pg.recognized.warnings} 由前端提示）。
     *                    <b>false 时行为与 08.15 完全一致</b>，两道闸照旧中断。
     */
    public void startAsync(String replaceId, String folderName, List<StyleImportService.UpImg> whiteImgs,
                           List<StyleImportService.UpImg> refImgs, int count, boolean replaceOnly) {
        Progress pg = new Progress();
        pg.total = count;
        progressMap.put(replaceId, pg);
        pool.submit(() -> {
            try {
                // 1) 建 context：白底作产品主体入 whiteImages；main/detail/sku 空(参考图不进 mainImages)。
                //    复用 recognizeToContext 顺带反推 SKU/配件/品类，供下游 generate-layout+from-context。
                pg.phase = "建立商品档案 + 反推 SKU…"; pg.pct = 5;
                StyleImportService.Progress recPg = new StyleImportService.Progress();
                Map<String, Object> rec = styleImportService.recognizeToContext(
                        folderName, List.of(), List.of(), whiteImgs, List.of(), recPg);
                String contextId = String.valueOf(rec.get("contextId"));
                pg.contextId = contextId;
                pg.recognized = rec;   // {contextId,category,productName,skus,warnings} 供下游 generate-layout

                // 1.5) 08.12 前置校验：快麦一个编码都没反推到 → 后面 generate-layout 必定出 0 个方案
                //   （StyleImportService.generatePlansAndTitle 里 `if (!mainSkus.isEmpty())` 才发请求，
                //   空则 itemCount 恒 0，前端报"快麦未找到对应商品编码，无法生成SKU方案"）。
                //   **必须拦在这里**：下面第 3 步一调云端 replace-mains，count 张图就开始烧了，
                //   而这条失败在识别段结束时就已经注定。原来的检查在前端链路第②步、即抽卡全部烧完之后
                //   才报，用户白花一整批额度换一句"编码没找到"（08.12 用户反馈）。
                //   注意：不能只在前端拦——云端抽卡是在 pg.done=true **之前**启动的，前端拿到识别结果时
                //   图已经在生成了，前端拦一张都省不下来。
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> recSkus = (List<Map<String, Object>>) rec.getOrDefault("skus", List.of());
                //   08.16（4.6）：`replaceOnly` 时这条不再中断——编码只服务于 generate-layout→算价→上新，
                //   纯替换（只要图）压根不走那条链，为它拦下整批图属于"为没打算走的流程付前置代价"。
                //   上新入口另有一道同款校验，真要上新时才拦（那时图已抽完，拦住也不浪费额度）。
                if (recSkus == null || recSkus.isEmpty()) {
                    @SuppressWarnings("unchecked")
                    List<Object> recWarns = (List<Object>) rec.getOrDefault("warnings", List.of());
                    String extra = (recWarns == null || recWarns.isEmpty()) ? ""
                            : "\n识别阶段提示：" + recWarns.stream().map(String::valueOf)
                                    .collect(java.util.stream.Collectors.joining("；"));
                    if (!replaceOnly) {
                        throw new IllegalStateException(
                                "快麦未反推到任何商品编码，SKU方案必定生成失败，已在生图前中断（本次未消耗生图额度）。"
                                + "请在快麦ERP补齐该商品的白底图/编码后重试，或到单品页手动选品上新。" + extra);
                    }
                    addRecognizedWarning(rec, "快麦未反推到任何商品编码 —— 纯替换模式下不影响出图，"
                            + "但这批图**不能走自动化上新**（SKU方案/算价都要编码）。要上新请按「品类-主件名」命名并确保快麦有该编码。");
                    log.info("[产品替换] replaceId={} 纯替换模式：未反推到编码，按警告继续（不中断）", replaceId);
                }

                // 1.6) 08.15 品类前置校验（与上面 1.5 同款理由：注定失败的事要在烧额度之前说）。
                //   起因（用户实测）：文件夹叫 `GF-小熊菜板架`（无「品类-」前缀）→ context.category 为空
                //   → 云端 `isStructuralRigidCategory("")` 首句 `c.isBlank()` 直接 false
                //   → `shelfCat=false`，而这一个布尔在云端 FlowController 里同时控制**三件事**：
                //     · :434 `shelfCat ? decideSkuRoute(...) : SkuRoute.AI` —— 不判「白底图干净→代码贴图」，
                //            无条件走 AI 重绘 → **画出不存在的四层**（贴图路是抠图贴图，结构 100% 保真，
                //            压根画不出四层）；
                //     · :378 `shelfCat && rawGroups.size()==1 && ...` —— **按白底图拆组**不执行，
                //            3 张白底图挤在 1 组、只取第 1 张 → 三个规格只有一个是对的；
                //     · :441 不调 `buildSkuBannerText` → 底栏不画。
                //   三处一起**静默**失效，用户只看到"四层哪来的"，完全无从定位（08.15 排查花了整轮）。
                //   批量上新链早有这道闸（SemiAutoOrchestrator H2「缺『品类-』前缀 → blocked」），
                //   产品替换链一直漏着。此处补齐。
                //   取 rec 里的 category（recognizeToContext 已解析并写进 context 的那个值），
                //   而不是在这里重新 parse —— 校验的必须是**真正传给云端**的值，重算一遍等于多一份会漂移的实现。
                //   08.16（4.6）修正拦截位置：上面列的三件事**全都只发生在 SKU 图那条链**
                //   （已通读 FlowController:183~332 确认：`replace-mains`/`replace-details` 两个端点
                //   压根不读 category，四处 shelfCat 全在 `replace-sku` 的 :365/378/434/441）。
                //   主图/详情图替换不需要品类，却被这道闸拦在最上游 —— 拦错了位置。
                //   现在：`replaceOnly` 时降级为警告；品类硬闸移到 `startSkuAsync`（真正需要它的地方，
                //   且那时用户已明确在用 SKU 图功能，报错不冤）。
                String recCat = rec.get("category") == null ? "" : String.valueOf(rec.get("category")).trim();
                if (recCat.isBlank()) {
                    if (!replaceOnly) {
                        throw new IllegalStateException(
                                "商品文件夹名「" + folderName + "」缺『品类-』前缀，已在生图前中断（本次未消耗生图额度）。"
                                + "品类为空会让架类专属的三件事一起静默失效：①不走代码贴图、改用 AI 重绘"
                                + "（会画出不存在的层数）②不按白底图拆组（多个规格只出第一张）③不画底栏。"
                                + "请按「品类-主件名」命名，如「菜板架-" + folderName + "」。");
                    }
                    addRecognizedWarning(rec, "文件夹名「" + folderName + "」缺『品类-』前缀 —— 主图/详情图替换不受影响，"
                            + "但**SKU 图**会失去架类专属的三件事（代码贴图/按白底拆组/底栏），且不能走自动化上新。");
                    log.info("[产品替换] replaceId={} 纯替换模式：品类为空，按警告继续（不中断）", replaceId);
                }

                // 2) 上传参考图 → 云端 ref（不进 context，仅当 replace-mains 的 refImages 透传）
                pg.phase = "上传参考图到云端 (共" + refImgs.size() + "张)…"; pg.pct = 35;
                List<String> refKeys = uploadImages(refImgs, "[产品替换]");
                if (refKeys.isEmpty()) throw new IllegalStateException("参考图全部上传失败");

                // 3) 调云端 replace-mains：抽卡凑 count 张，云端异步返回 taskId。不传 whiteBg(s)，
                //    云端缺省取 context.visual.whiteImages 全部(多SKU商品多白底会按白底数摊分 count)。
                pg.phase = "云端抽卡替换主体中 (共" + count + "张)…"; pg.pct = 60;
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("contextId", contextId);
                req.put("refImages", refKeys);
                req.put("count", count);
                Map<String, Object> resp = postJson("/api/flow/replace-mains", req);
                String cloudTaskId = resp.get("taskId") != null ? String.valueOf(resp.get("taskId")) : null;
                if (cloudTaskId == null || cloudTaskId.isBlank())
                    throw new IllegalStateException("云端未返回 taskId: " + resp);
                pg.cloudTaskId = cloudTaskId;

                log.info("[产品替换] replaceId={} contextId={} 参考图{} → 云端抽卡{}张 cloudTaskId={}",
                        replaceId, contextId, refKeys.size(), count, cloudTaskId);
                pg.phase = "抽卡已启动，逐张生成中…"; pg.pct = 100; pg.done = true;
            } catch (Exception e) {
                log.warn("[产品替换] 启动失败: {}", e.getMessage(), e);
                pg.error = e.getMessage() == null ? e.toString() : e.getMessage();
                pg.done = true;
            }
        });
    }

    /**
     * M21：异步启动详情图换主体抽卡。复用主图抽卡已建好的 contextId(不重新建档)，上传详情图参考图后
     * 调云端 /api/flow/replace-details。返回后前端拿 replaceId 轮询 getProgress，done 后拿 cloudTaskId
     * 轮询云端 /api/flow/task/{id} 看逐张出图，从 context.visual.detailImages 读候选池预览。
     */
    public void startDetailAsync(String replaceId, String contextId, List<StyleImportService.UpImg> refImgs, int count) {
        Progress pg = new Progress();
        pg.total = count;
        pg.contextId = contextId;
        progressMap.put(replaceId, pg);
        pool.submit(() -> {
            try {
                pg.phase = "上传详情图参考图到云端 (共" + refImgs.size() + "张)…"; pg.pct = 20;
                List<String> refKeys = uploadImages(refImgs, "[产品替换·详情图]");
                if (refKeys.isEmpty()) throw new IllegalStateException("详情图参考图全部上传失败");

                pg.phase = "云端抽卡替换详情图主体中 (共" + count + "张)…"; pg.pct = 50;
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("contextId", contextId);
                req.put("refImages", refKeys);
                req.put("count", count);
                Map<String, Object> resp = postJson("/api/flow/replace-details", req);
                String cloudTaskId = resp.get("taskId") != null ? String.valueOf(resp.get("taskId")) : null;
                if (cloudTaskId == null || cloudTaskId.isBlank())
                    throw new IllegalStateException("云端未返回 taskId: " + resp);
                pg.cloudTaskId = cloudTaskId;

                log.info("[产品替换·详情图] replaceId={} contextId={} 参考图{} → 云端抽卡{}张 cloudTaskId={}",
                        replaceId, contextId, refKeys.size(), count, cloudTaskId);
                pg.phase = "抽卡已启动，逐张生成中…"; pg.pct = 100; pg.done = true;
            } catch (Exception e) {
                log.warn("[产品替换·详情图] 启动失败: {}", e.getMessage(), e);
                pg.error = e.getMessage() == null ? e.toString() : e.getMessage();
                pg.done = true;
            }
        });
    }

    /**
     * M21：异步启动SKU图换主体抽卡。每个尺寸分组的参考图各自上传后，一次性调云端 /api/flow/replace-sku
     * (云端按 sizeKey 各自匹配白底图、各自跑抽卡，候选池落在任务级不落库)。
     */
    public void startSkuAsync(String replaceId, String contextId, List<SkuRefGroup> groups, int countPerGroup) {
        Progress pg = new Progress();
        pg.contextId = contextId;
        progressMap.put(replaceId, pg);
        pool.submit(() -> {
            try {
                // 08.16（4.6）：品类硬闸从 startAsync 移到这里——**只有 SKU 图这条链真的依赖 category**
                //   （云端 FlowController :365/378/434/441 四处 shelfCat 全在 replace-sku 里）。
                //   拦在这里的好处：① 纯替换（只要主图/详情图）不再被无关的命名要求挡住；
                //   ② 用户此刻正是在用 SKU 图功能，报"缺品类前缀"不冤、且仍在烧 SKU 图额度之前。
                //   `null` = 读取失败（运行态故障），不拦 —— 否则一次网络抖动就会挡住本来能跑的 SKU 图。
                String cat = fetchContextCategory(contextId);
                if (cat != null && cat.isBlank()) {
                    throw new IllegalStateException(
                            "该商品的品类为空（文件夹名缺『品类-』前缀），SKU 图已在生图前中断（本次未消耗生图额度）。"
                            + "品类为空会让架类专属的三件事一起静默失效：①不走代码贴图、改用 AI 重绘"
                            + "（会画出不存在的层数）②不按白底图拆组（多个规格只出第一张）③不画底栏。"
                            + "请按「品类-主件名」重命名文件夹后重新解析，如「菜板架-xxx」。");
                }

                pg.phase = "上传SKU图参考图到云端 (共" + groups.size() + "个尺寸分组)…"; pg.pct = 20;
                List<Map<String, Object>> cloudGroups = new ArrayList<>();
                for (SkuRefGroup g : groups) {
                    List<String> refKeys = uploadImages(g.refs(), "[产品替换·SKU图·" + g.sizeKey() + "]");
                    if (refKeys.isEmpty()) { log.warn("[产品替换·SKU图] 尺寸「{}」参考图全部上传失败，跳过", g.sizeKey()); continue; }
                    Map<String, Object> gm = new LinkedHashMap<>();
                    gm.put("sizeKey", g.sizeKey());
                    gm.put("refImages", refKeys);
                    cloudGroups.add(gm);
                }
                if (cloudGroups.isEmpty()) throw new IllegalStateException("所有尺寸分组的参考图均上传失败");

                pg.phase = "云端抽卡替换SKU图主体中…"; pg.pct = 50;
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("contextId", contextId);
                req.put("groups", cloudGroups);
                req.put("count", countPerGroup);
                Map<String, Object> resp = postJson("/api/flow/replace-sku", req);
                String cloudTaskId = resp.get("taskId") != null ? String.valueOf(resp.get("taskId")) : null;
                if (cloudTaskId == null || cloudTaskId.isBlank())
                    throw new IllegalStateException("云端未返回 taskId: " + resp);
                pg.cloudTaskId = cloudTaskId;
                pg.total = resp.get("total") instanceof Number n ? n.intValue() : 0;

                log.info("[产品替换·SKU图] replaceId={} contextId={} {}个分组 → 云端抽卡 cloudTaskId={}",
                        replaceId, contextId, cloudGroups.size(), cloudTaskId);
                pg.phase = "抽卡已启动，逐张生成中…"; pg.pct = 100; pg.done = true;
            } catch (Exception e) {
                log.warn("[产品替换·SKU图] 启动失败: {}", e.getMessage(), e);
                pg.error = e.getMessage() == null ? e.toString() : e.getMessage();
                pg.done = true;
            }
        });
    }

    /** 逐张上传 UpImg base64 → 云端 ref，收集成功的 imageRef(失败逐张打日志跳过，不整批失败)。 */
    private List<String> uploadImages(List<StyleImportService.UpImg> imgs, String logTag) throws Exception {
        List<String> keys = new ArrayList<>();
        for (StyleImportService.UpImg r : imgs) {
            if (r.b64() == null || r.b64().isBlank()) continue;
            String ext = "png".equalsIgnoreCase(r.ext()) ? "png" : "jpg";
            // 08.09：带上原始文件名，云端拼进 COS key 保留信息(见 GenController.uploadImage 注释)。
            Map<String, Object> resp = postJson("/api/gen/upload-image", Map.of("base64", r.b64(), "ext", ext, "name", r.name()));
            String ref = resp.get("imageRef") != null ? String.valueOf(resp.get("imageRef")) : null;
            if (ref != null && !ref.isBlank()) keys.add(ref);
            else log.warn("{} 参考图上传失败(无 imageRef): {}", logTag, r.name());
        }
        return keys;
    }

    /**
     * 人工筛 6：把选中的图 key 覆写进 context.visual.mainImages(读全量→改→POST 覆盖)。
     * 覆写后 mainImages 只剩这几张，下游 generate-layout/from-context 就按这几张走。
     */
    @SuppressWarnings("unchecked")
    public void pickMains(String contextId, List<String> keys) throws Exception {
        if (contextId == null || contextId.isBlank()) throw new IllegalArgumentException("contextId 不能为空");
        if (keys == null || keys.isEmpty()) throw new IllegalArgumentException("至少选 1 张");
        Map<String, Object> ctx = getJson("/api/context/" + contextId);
        Map<String, Object> visual = (Map<String, Object>) ctx.get("visual");
        if (visual == null) { visual = new LinkedHashMap<>(); ctx.put("visual", visual); }
        visual.put("mainImages", new ArrayList<>(keys));
        postJson("/api/context", ctx);
        log.info("[产品替换] contextId={} 筛定主图 {} 张", contextId, keys.size());
    }

    /**
     * 读 context 的 category（08.16 · 4.6，给 SKU 图那道品类闸用）。
     *
     * <p>读的是**云端 context 里真正会被 `isStructuralRigidCategory` 判的那个值**，
     * 不在本地按文件夹名重新 parse —— 重算一遍等于多一份会漂移的实现（同 08.15 的取值原则）。
     *
     * @return 品类字符串（可能为空串=确实没品类）；**读取失败返回 {@code null}**。
     *         两者必须分开：读失败是运行态故障（云端没起/超时），把它当"没品类"会**新造一个故障模式**
     *         —— 原本能正常跑的 SKU 图会因为一次网络抖动被拦下。故调用方只在"确定为空"时拦。
     */
    private String fetchContextCategory(String contextId) {
        try {
            Map<String, Object> ctx = getJson("/api/context/" + contextId);
            Object c = ctx == null ? null : ctx.get("category");
            return c == null ? "" : String.valueOf(c).trim();
        } catch (Exception e) {
            log.warn("[产品替换·SKU图] 读 context 品类失败(contextId={})，跳过品类校验继续: {}", contextId, e.getMessage());
            return null;
        }
    }

    /** M21：人工筛详情图：把选中的图 key 覆写进 context.visual.detailImages(同 pickMains 语义)。 */
    @SuppressWarnings("unchecked")
    public void pickDetail(String contextId, List<String> keys) throws Exception {
        if (contextId == null || contextId.isBlank()) throw new IllegalArgumentException("contextId 不能为空");
        if (keys == null || keys.isEmpty()) throw new IllegalArgumentException("至少选 1 张");
        Map<String, Object> ctx = getJson("/api/context/" + contextId);
        Map<String, Object> visual = (Map<String, Object>) ctx.get("visual");
        if (visual == null) { visual = new LinkedHashMap<>(); ctx.put("visual", visual); }
        visual.put("detailImages", new ArrayList<>(keys));
        postJson("/api/context", ctx);
        log.info("[产品替换·详情图] contextId={} 筛定详情图 {} 张", contextId, keys.size());
    }

    private Map<String, Object> getJson(String path) throws Exception {
        Request req = new Request.Builder().url(cloudBase + path).get().build();
        try (Response resp = http.newCall(req).execute()) {
            String s = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) throw new RuntimeException("云端 " + path + " HTTP " + resp.code() + ": " + s);
            return om.readValue(s, Map.class);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> postJson(String path, Object bodyObj) throws Exception {
        String json = om.writeValueAsString(bodyObj);
        Request req = new Request.Builder().url(cloudBase + path)
                .post(RequestBody.create(json, JSON)).build();
        try (Response resp = http.newCall(req).execute()) {
            String s = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) throw new RuntimeException("云端 " + path + " HTTP " + resp.code() + ": " + s);
            return om.readValue(s, Map.class);
        }
    }
}
