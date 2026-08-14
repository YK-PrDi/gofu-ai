package com.gofu.cloud.controller;

import com.gofu.cloud.service.DisneyAssetService;
import com.gofu.cloud.config.AppProperties;
import com.gofu.cloud.model.GenerationTask;
import com.gofu.cloud.service.CosService;
import com.gofu.cloud.service.ImageGenerationService;
import com.gofu.cloud.service.context.ContextService;
import com.gofu.cloud.service.lytext.LyTextService;
import com.gofu.shared.context.ProductContext;
import com.gofu.shared.context.SkuPlan;
import com.gofu.shared.enums.FlowStage;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 双轨交错编排（M8）。把"羽刃出图 ↔ 乐羽出结构"的交错流程串成两步，ProductContext 当中枢。
 *
 * <p>step1：记录主件白底图 → 生成首张主图(羽刃线) + SKU 布局(乐羽线) → stage=LAYOUT_DONE
 * <p>step2：生成剩余主图/详情 + SKU 图 → stage=SKU_DONE
 *
 * <p>B3：主图用 generateImageMulti（不依赖大参考目录，prompt+白底图即可）真实出图，产物走 COS。
 * 白底图入参可为 COS key/http URL/本地路径，生图前统一 localizeWhite 下载成本地文件
 * （GptImageAgent 只读本地文件，不下 URL）。无白底图则跳过并如实标注。
 */
@RestController
@RequestMapping("/api/flow")
public class FlowController {

    private static final Logger log = LoggerFactory.getLogger(FlowController.class);

    private final ImageGenerationService imageGen;
    private final LyTextService lyTextService;
    private final ContextService contextService;
    private final CosService cosService;
    private final AppProperties appProperties;
    private final com.gofu.cloud.service.lyimage.ImageGenService lyImageGen;   // 乐羽成熟 SKU 生图(sticker贴图/基准图)
    private final com.gofu.cloud.service.lyimage.PromptTemplateService templateService;   // 0a：主图构图库(按品类取构图)
    private final DisneyAssetService disneyAssetService;
    private final com.gofu.cloud.service.CreativeMaterialService creativeMaterialService;   // 开品创意素材库(市调品图随机碰撞)
    private final com.gofu.cloud.service.lyimage.ShowerCompositor compositor;   // 08.13：SKU图底部信息栏代码合成
    /** 08.13：视觉识别(读白底图尺寸)用的模型/端点/key。app.qwen 的 key 取自未设置的环境变量，
     *  真正配了 key 的是 ly-image.text（LyTextService 一直用它），故读这套。 */
    private final com.gofu.cloud.config.LyImageProperties lyProps;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build();

    public FlowController(ImageGenerationService imageGen, LyTextService lyTextService,
                          ContextService contextService, CosService cosService,
                          AppProperties appProperties,
                          com.gofu.cloud.service.lyimage.ImageGenService lyImageGen,
                          com.gofu.cloud.service.lyimage.PromptTemplateService templateService,
                          DisneyAssetService disneyAssetService,
                          com.gofu.cloud.service.CreativeMaterialService creativeMaterialService,
                          com.gofu.cloud.service.lyimage.ShowerCompositor compositor,
                          com.gofu.cloud.config.LyImageProperties lyProps) {
        this.imageGen = imageGen;
        this.lyTextService = lyTextService;
        this.contextService = contextService;
        this.cosService = cosService;
        this.appProperties = appProperties;
        this.lyImageGen = lyImageGen;
        this.templateService = templateService;
        this.disneyAssetService = disneyAssetService;
        this.creativeMaterialService = creativeMaterialService;
        this.compositor = compositor;
        this.lyProps = lyProps;
    }

    /**
     * 交错第一步。入参 {@code { contextId?, category, mainItem?, whiteImages:[url], skus:[...], sellingPoints?:[] }}。
     * 记录白底图 → 生成首张主图(best-effort) → 生成 SKU 布局 → 写 context, stage=LAYOUT_DONE。
     */
    @PostMapping("/step1")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> step1(@RequestBody Map<String, Object> body) {
        try {
            ProductContext ctx = resolveContext(body);
            List<String> rawWhites = (List<String>) body.getOrDefault("whiteImages", List.of());
            // 白底图先本地化：data URL(前端拖拽的base64) → 落地成本地文件路径，避免原始 base64 存进
            // context_json 导致 SQLite blob 膨胀+加载慢；http/COS key/本地路径原样保留。
            // data URL 本地化失败则丢弃(不回退存原始 base64，否则违背避免膨胀的初衷)。
            List<String> localWhites = new ArrayList<>();
            for (String w : rawWhites) {
                if (w == null || w.isBlank()) continue;
                if (w.startsWith("data:")) {
                    String local = localizeWhite(w);
                    if (local != null) localWhites.add(local);
                    else log.warn("白底图 data URL 本地化失败，已丢弃");
                } else {
                    localWhites.add(w);
                }
            }
            // 重跑同一 context 时先清空旧白底图，避免重复累加
            ctx.getVisual().getWhiteImages().clear();
            ctx.getVisual().getWhiteImages().addAll(localWhites);
            // 先存一次分配 id（异步生图在后台改 ctx，前端要立刻拿到 contextId 供 step2 用）
            contextService.save(ctx);

            int mainTotal = body.get("mainCount") instanceof Number n ? Math.max(1, n.intValue()) : 6;
            String mainAspect = normalizeAspect(body.get("mainAspect"));
            String customRequest = body.get("customRequest") instanceof String s ? s.trim() : "";   // M11:可选手输生图要求
            // 07.09#2 改图风格：前端传 styleId(默认 random)，random 后端随机抽一种，整组主图统一风格。
            String styleReq = resolveStylePrompt(body.get("styleId"));
            if (!styleReq.isBlank()) customRequest = (customRequest + "\n" + styleReq).trim();
            Map<String, Object> planReq = new LinkedHashMap<>(body);

            // 07.08重构：布局(乐羽线/千问)与全部主图(羽刃线/白底图)互不依赖→并行跑，缩短总时长。
            // 主图 step1 就出全部 mainTotal 张(原来只出首图);详情图/SKU图 留到 step2(选定方案后)。
            // 异步:立即返回 taskId,前端轮询;进度总数 = 主图张数(布局不计张)。
            String taskId = "flow1-" + System.nanoTime();
            GenerationTask task = new GenerationTask(taskId, mainTotal);
            task.setStatus("running");
            flowTasks.put(taskId, task);
            final int fMainTotal = mainTotal;
            final String fMainAspect = mainAspect;
            final String fCustomReq = customRequest;
            final String fStyleReq = styleReq;   // M18-R5：风格单独传，供最终生图 prompt 直拼（不只喂分析）
            imageGen.getExecutor().submit(() -> {
                try {
                    // 布局与主图并行
                    var layoutF = java.util.concurrent.CompletableFuture.runAsync(() -> {
                        try {
                            var planResult = lyTextService.generateSkuPlans(planReq);
                            var plans = lyTextService.flattenPlans(planResult);
                            synchronized (ctx) {
                                ctx.getStructure().setPlans(plans);
                                ctx.getStructure().setSelectedPlanIndex(0);
                            }
                        } catch (Exception e) {
                            log.warn("step1 SKU 布局生成失败(不阻断): {}", e.getMessage());
                        }
                    }, imageGen.getExecutor());
                    var mainF = java.util.concurrent.CompletableFuture.runAsync(() ->
                            genAllMains(ctx, localWhites, fMainTotal, fMainAspect, task, fCustomReq, fStyleReq), imageGen.getExecutor());
                    java.util.concurrent.CompletableFuture.allOf(layoutF, mainF).join();
                    ctx.setStage(FlowStage.LAYOUT_DONE);
                    contextService.save(ctx);
                    task.setStatus("done");
                } catch (Exception e) {
                    log.error("step1 异步编排失败: {}", e.getMessage(), e);
                    task.addResult(Map.of("message", "step1 失败：" + e.getMessage()));
                    task.setStatus("error");
                }
            });

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("taskId", taskId);
            resp.put("total", mainTotal);
            resp.put("contextId", ctx.getId());
            resp.put("whiteImageCount", ctx.getVisual().getWhiteImages().size());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("step1 编排失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "step1 失败：" + e.getMessage()));
        }
    }

    /**
     * 产品替换（权宜之计·抽卡档）。生图质量不够时的临时手段：拿现成好构图的参考图，只替换其中的产品主体为
     * 自家白底新品、构图近似保留，靠模型随机性抽多张凑满 count 张，供人工筛 6 张后走既有链上新。
     * 独立命名（replace-*），生图质量起来后整块删除，不污染 step1/step-all。
     *
     * <p>入参 {@code { contextId, refImages:[url...], whiteBg?/whiteBgs?:[url...], count?=100 }}。
     * 缺省取 context.visual.whiteImages 全部——多 SKU 商品(如二层+三层纸巾架)传多张白底，count 会按
     * 白底图数摊分，每张白底各自套全部参考图出图。<b>不出方案(plans)</b>——筛 6 后前端覆写 mainImages 再调 generate-layout。
     * 立即返回 {@code {taskId,total,contextId,refCount}}，前端轮询 GET /api/flow/task/{taskId}。
     */
    @PostMapping("/replace-mains")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> replaceMains(@RequestBody Map<String, Object> body) {
        try {
            String contextId = (String) body.get("contextId");
            if (contextId == null || contextId.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "contextId 必填"));
            ProductContext ctx = contextService.findById(contextId);
            if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));

            // 参考图本地化：data URL 落地、http/COS key/本地路径原样（与 step1 白底图同款处理）。
            List<String> rawRefs = (List<String>) body.getOrDefault("refImages", List.of());
            List<String> refImages = new ArrayList<>();
            for (String r : rawRefs) {
                if (r == null || r.isBlank()) continue;
                if (r.startsWith("data:")) {
                    String local = localizeWhite(r);
                    if (local != null) refImages.add(local);
                    else log.warn("[产品替换] 参考图 data URL 本地化失败，已丢弃");
                } else refImages.add(r);
            }
            if (refImages.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "refImages 必填（至少 1 张参考图）"));

            // 产品白底图(可多张=多SKU)：入参 whiteBgs 优先，其次单张 whiteBg，缺则取 context.visual.whiteImages 全部。
            List<String> whiteBgs = new ArrayList<>();
            if (body.get("whiteBgs") instanceof List<?> wl) {
                for (Object o : wl) if (o instanceof String s && !s.isBlank()) whiteBgs.add(s);
            }
            if (whiteBgs.isEmpty() && body.get("whiteBg") instanceof String s && !s.isBlank()) whiteBgs.add(s);
            if (whiteBgs.isEmpty()) {
                List<String> ws = ctx.getVisual().getWhiteImages();
                if (ws != null) for (String w : ws) if (w != null && !w.isBlank()) whiteBgs.add(w);
            }
            if (whiteBgs.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "无产品白底图（请传 whiteBg(s) 或先在 context 存白底图）"));

            int count = body.get("count") instanceof Number n ? Math.max(1, n.intValue()) : 100;

            String taskId = "replace-" + System.nanoTime();
            GenerationTask task = new GenerationTask(taskId, count);
            task.setStatus("running");
            flowTasks.put(taskId, task);
            final List<String> fWhiteBgs = whiteBgs;
            final int fCount = count;
            imageGen.getExecutor().submit(() -> {
                try {
                    genReplaceMains(ctx, refImages, fWhiteBgs, fCount, task);
                    task.setStatus("done");
                } catch (Exception e) {
                    log.error("replace-mains 异步失败: {}", e.getMessage(), e);
                    task.addResult(Map.of("message", "产品替换失败：" + e.getMessage()));
                    task.setStatus("error");
                }
            });

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("taskId", taskId);
            resp.put("total", count);
            resp.put("contextId", ctx.getId());
            resp.put("refCount", refImages.size());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("replace-mains 编排失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "replace-mains 失败：" + e.getMessage()));
        }
    }

    /**
     * M21：产品替换·详情图换主体抽卡。与 {@link #replaceMains} 结构一致，唯一区别是落地口是
     * {@code ctx.visual.detailImages}(不是mainImages)。用户传"详情图参考图"，跟白底图换主体后凑满
     * count 张，前端轮询逐张可见，人工筛完后调 {@code /api/product-replace/pick-detail} 覆写终稿。
     * <p>入参/出参形状与 replace-mains 相同：{@code {contextId, refImages, whiteBg?/whiteBgs?, count?=100}}
     * → {@code {taskId,total,contextId,refCount}}。
     */
    @PostMapping("/replace-details")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> replaceDetails(@RequestBody Map<String, Object> body) {
        try {
            String contextId = (String) body.get("contextId");
            if (contextId == null || contextId.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "contextId 必填"));
            ProductContext ctx = contextService.findById(contextId);
            if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));

            List<String> rawRefs = (List<String>) body.getOrDefault("refImages", List.of());
            List<String> refImages = new ArrayList<>();
            for (String r : rawRefs) {
                if (r == null || r.isBlank()) continue;
                if (r.startsWith("data:")) {
                    String local = localizeWhite(r);
                    if (local != null) refImages.add(local);
                    else log.warn("[产品替换·详情图] 参考图 data URL 本地化失败，已丢弃");
                } else refImages.add(r);
            }
            if (refImages.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "refImages 必填（至少 1 张详情图参考图）"));

            List<String> whiteBgs = new ArrayList<>();
            if (body.get("whiteBgs") instanceof List<?> wl) {
                for (Object o : wl) if (o instanceof String s && !s.isBlank()) whiteBgs.add(s);
            }
            if (whiteBgs.isEmpty() && body.get("whiteBg") instanceof String s && !s.isBlank()) whiteBgs.add(s);
            if (whiteBgs.isEmpty()) {
                List<String> ws = ctx.getVisual().getWhiteImages();
                if (ws != null) for (String w : ws) if (w != null && !w.isBlank()) whiteBgs.add(w);
            }
            if (whiteBgs.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "无产品白底图（请传 whiteBg(s) 或先在 context 存白底图）"));

            int count = body.get("count") instanceof Number n ? Math.max(1, n.intValue()) : 100;

            String taskId = "replace-detail-" + System.nanoTime();
            GenerationTask task = new GenerationTask(taskId, count);
            task.setStatus("running");
            flowTasks.put(taskId, task);
            final List<String> fWhiteBgs = whiteBgs;
            final int fCount = count;
            imageGen.getExecutor().submit(() -> {
                try {
                    genReplaceDetails(ctx, refImages, fWhiteBgs, fCount, task);
                    task.setStatus("done");
                } catch (Exception e) {
                    log.error("replace-details 异步失败: {}", e.getMessage(), e);
                    task.addResult(Map.of("message", "产品替换·详情图失败：" + e.getMessage()));
                    task.setStatus("error");
                }
            });

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("taskId", taskId);
            resp.put("total", count);
            resp.put("contextId", ctx.getId());
            resp.put("refCount", refImages.size());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("replace-details 编排失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "replace-details 失败：" + e.getMessage()));
        }
    }

    /**
     * M21：产品替换·SKU图换主体抽卡。SKU图参考图约定"每规格各一张，文件名/子目录带尺寸标识"，
     * 故按 sizeKey 分组独立跑抽卡——每组一份白底图(按尺寸从 context.visual.whiteImages 里用
     * {@link #matchWhiteForItem} 同款规则精确匹配)对该组参考图换主体，候选池写进
     * {@link GenerationTask} 任务级槛位(不落库，见 {@link #extraSlotSink})。
     *
     * <p>入参 {@code {contextId, groups:[{sizeKey, refImages:[...]}], count?=20(每组张数)}}。
     * 找不到某 sizeKey 对应白底图的分组会被跳过并记入 results(不静默丢弃，前端可见)。
     * 立即返回 {@code {taskId, total, contextId, groupCount}}，前端轮询 {@code /api/flow/task/{taskId}}
     * 的 {@code extra} 字段(sizeKey → 候选图key列表)。
     */
    @PostMapping("/replace-sku")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> replaceSku(@RequestBody Map<String, Object> body) {
        try {
            String contextId = (String) body.get("contextId");
            if (contextId == null || contextId.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "contextId 必填"));
            ProductContext ctx = contextService.findById(contextId);
            if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));

            List<Map<String, Object>> rawGroups = (List<Map<String, Object>>) body.getOrDefault("groups", List.of());
            if (rawGroups.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "groups 必填（至少1个尺寸分组）"));
            int countPerGroup = body.get("count") instanceof Number n ? Math.max(1, n.intValue()) : 20;

            List<String> whiteImages = ctx.getVisual().getWhiteImages();
            // bannerText：08.12 新增，底部信息栏文案（"单个装 | 双层 | 产品尺寸：…"），为空则不画信息栏
            record SkuGroup(String sizeKey, List<String> refImages, String whiteBg, String bannerText,
                            SkuRoute route) {}
            List<SkuGroup> groups = new ArrayList<>();
            List<String> skippedSizes = new ArrayList<>();
            List<String> unmatchedSizes = new ArrayList<>();   // 08.11：匹配不上但已按序回退的分组，只提示不拒绝
            // 08.11：回退取图前先滤掉 null/空串——whiteImages 可能整体为 null(JSON 里显式 null 会盖掉字段初值，
            // matchWhiteForItem 自己也做了 null 检查)，元素也可能是 null(该方法内部逐个 continue 跳过)。
            // 不滤就会 NPE 或把 null 当白底图传下去，在 localizeWhite 里才炸，报错离现场很远。
            List<String> usableWhites = new ArrayList<>();
            if (whiteImages != null) for (String wImg : whiteImages) if (wImg != null && !wImg.isBlank()) usableWhites.add(wImg);

            // 08.12：架类 SKU 图统一构图。用户没传 SKU 参考图时，用仓库里那张固定模板当第二张参考图
            //   （assets/shelf-ref/_通用SKU构图/架类SKU统一构图.png：厨房台面场景、45°正侧、左上 GOFU、
            //   底部胶囊信息栏）。传了就仍用用户自己的——用户 08.12 明确"传了就用用户的，没传才用模板"。
            //   只对架类生效：花洒走贴图合成那条路，不该被这个构图套住。
            boolean shelfCat = isStructuralRigidCategory(ctx.getCategory());
            String unifiedSkuRef = null;
            if (shelfCat) {
                File tpl = templateService.assetByPath("shelf-ref/_通用SKU构图/架类SKU统一构图.png");
                if (tpl != null && tpl.isFile()) unifiedSkuRef = tpl.getAbsolutePath();
                else log.warn("[产品替换·SKU图] 架类统一构图模板缺失(assets/shelf-ref/_通用SKU构图/架类SKU统一构图.png)，回退用用户参考图");
            }
            // 08.13 后端同源保险：架类**不允许把多规格并成一组**。前端已按品类禁用「构图统一」
            //   （unifiedActive()），这里再拦一道，防止别的入口/老前端/直接打接口绕过去。
            //   为什么必须拦：底栏现在印真实尺寸，而尺寸识别能区分同款不同高（实测 300mm vs 250mm）。
            //   并成一组只会用第 1 张白底图出图，那张图的尺寸会被映射到所有规格 → 某规格标错尺寸，
            //   属虚假宣传，比"构图不统一"严重得多。
            //   拆法：按 context 里可用白底图逐张成组，sizeKey 沿用原组的（后端 matchWhiteForItem 仍按它匹配）。
            if (shelfCat && rawGroups.size() == 1 && usableWhites.size() > 1) {
                Map<String, Object> only = rawGroups.get(0);
                List<Map<String, Object>> expanded = new ArrayList<>();
                for (int wi = 0; wi < usableWhites.size(); wi++) {
                    Map<String, Object> ng = new LinkedHashMap<>(only);
                    // sizeKey 加序号区分，避免多组同名把 extra(按 sizeKey 分组的候选池)互相覆盖
                    ng.put("sizeKey", String.valueOf(only.getOrDefault("sizeKey", "规格")) + "-" + (wi + 1));
                    ng.put("__forceWhite", usableWhites.get(wi));   // 指定该组用哪张白底图，不再走匹配/回退
                    expanded.add(ng);
                }
                log.warn("[产品替换·SKU图] 架类禁用构图统一：1 组已按白底图拆成 {} 组（每规格各出一张，" +
                        "避免一张图套所有规格导致底栏尺寸标错）", expanded.size());
                rawGroups = expanded;
            }
            for (Map<String, Object> g : rawGroups) {
                String sizeKey = String.valueOf(g.getOrDefault("sizeKey", "")).trim();
                if (sizeKey.isEmpty()) continue;
                List<String> rawRefs = (List<String>) g.getOrDefault("refImages", List.of());
                List<String> refImages = new ArrayList<>();
                for (String r : rawRefs) {
                    if (r == null || r.isBlank()) continue;
                    if (r.startsWith("data:")) {
                        String local = localizeWhite(r);
                        if (local != null) refImages.add(local);
                    } else refImages.add(r);
                }
                // 08.12：架类没传 SKU 参考图时不再跳过，改用统一构图模板兜底（"没传才用模板"）
                if (refImages.isEmpty() && unifiedSkuRef != null) {
                    refImages.add(unifiedSkuRef);
                    log.info("[产品替换·SKU图] 分组「{}」未传参考图 → 用架类统一构图模板", sizeKey);
                }
                if (refImages.isEmpty()) { skippedSizes.add(sizeKey + "(无参考图)"); continue; }
                // 08.13：架类拆组时已指定该组用哪张白底图（见上面 __forceWhite），直接用，不再走匹配/回退
                //   ——拆组的目的就是"每张白底图各出一张"，再去匹配反而可能几组撞到同一张。
                String forced = g.get("__forceWhite") == null ? null : String.valueOf(g.get("__forceWhite"));
                // 按尺寸精确匹配白底图：复用现有 matchWhiteForItem 的尺寸/编码匹配规则，避免笛卡尔积乱配
                String whiteBg = forced != null ? forced : matchWhiteForItem(whiteImages, sizeKey, sizeKey);
                // 08.11 兜底：匹配失败不再直接跳过。matchWhiteForItem 只认「文件名含主件码」或「30CM 这类
                // 尺寸 token」，而白底图文件名**经常两者都不含**——实测微信截图名(微信图片_20260717163649_1334_16.png)
                // 以及"一层/二层/三层"这类**按层数而非厘米数**分档的品类，都注定匹配不上；前端同源地把
                // sizeKey 兜成"未知"(realSizeKeys)，于是 matchWhiteForItem("未知","未知") 两条路全不命中 → null。
                // 旧行为是唯一分组被跳过 → groups 空 → 400「所有分组均无法匹配白底图」，用户完全没法用。
                // 但「构图统一」模式(rawGroups 只有 1 组)下全部白底图本就是同一模具，**任取一张都对**，
                // 压根不需要匹配；多分组时按序取第 wi 张也比整批失败强。故一律回退，只 warn 不拒绝。
                if (whiteBg == null && !usableWhites.isEmpty()) {
                    // 用「已成组数」当序号：第1个回退的分组取第1张，第2个取第2张…超出张数则钳到最后一张
                    // （构图统一只有1组，永远取第1张；多分组且白底图不够时宁可复用也不整批失败）。
                    int fbIdx = Math.min(groups.size(), usableWhites.size() - 1);
                    whiteBg = usableWhites.get(fbIdx);
                    unmatchedSizes.add(sizeKey);
                    log.warn("[产品替换·SKU图] 分组「{}」按编码/尺寸匹配不到白底图(可用白底图{}张)，" +
                            "按顺序回退取第{}张：{}", sizeKey, usableWhites.size(), fbIdx + 1, whiteBg);
                }
                if (whiteBg == null) { skippedSizes.add(sizeKey + "(context 里没有任何白底图)"); continue; }
                // 08.13：架类按白底图**内容**决定走哪条路（立项 3.5）。判定要在这里做而不是留到工作体里，
                //   因为 task 总数得按「贴图组×1 + AI组×count」算，否则进度条永远到不了 100%。
                SkuRoute route = shelfCat ? decideSkuRoute(sizeKey, whiteBg) : SkuRoute.AI;
                if (route == SkuRoute.REJECT) {
                    skippedSizes.add(sizeKey + "(白底图目录里放的不是白底图，请补一张纯白/透明底的干净图)");
                    continue;
                }
                // 底栏只给架类画（花洒走贴图合成那条路，版式不同，别硬套）
                groups.add(new SkuGroup(sizeKey, refImages, whiteBg,
                        shelfCat ? buildSkuBannerText(ctx, sizeKey) : "", route));
            }
            if (groups.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "所有分组均无法匹配白底图或参考图，跳过原因：" + skippedSizes));

            // 贴图组恒 1 张（结构 100% 保真，抽卡没意义），AI 组仍 countPerGroup 张
            int pasteGroups = 0, total = 0;
            for (SkuGroup g : groups) {
                if (g.route() == SkuRoute.PASTE) { pasteGroups++; total += 1; }
                else total += countPerGroup;
            }
            String taskId = "replace-sku-" + System.nanoTime();
            GenerationTask task = new GenerationTask(taskId, total);
            task.setStatus("running");
            flowTasks.put(taskId, task);
            if (!skippedSizes.isEmpty())
                task.addResult(Map.of("message", "以下尺寸分组已跳过：" + skippedSizes));
            if (!unmatchedSizes.isEmpty())
                task.addResult(Map.of("message", "以下分组按编码/尺寸匹配不到白底图，已按顺序回退取图（若白底图非同一模具请核对结果）：" + unmatchedSizes));
            // 08.13：贴图路每规格只出 1 张，必须说出来——用户填了 20 张只拿到 1 张会当成 bug
            if (pasteGroups > 0)
                task.addResult(Map.of("message", pasteGroups + " 个规格走「代码贴图」（白底图干净，直接抠图贴场景）："
                        + "结构 100% 保真、不消耗生图额度，故每个规格只出 1 张，填的张数对它们不生效。"));

            imageGen.getExecutor().submit(() -> {
                try {
                    List<java.util.concurrent.CompletableFuture<Void>> groupFutures = new ArrayList<>();
                    for (SkuGroup g : groups) {
                        groupFutures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                            try {
                                if (g.route() == SkuRoute.PASTE)
                                    genSkuPasteInto(g.whiteBg(), task, extraSlotSink(task, g.sizeKey()),
                                            "产品替换·SKU图[" + g.sizeKey() + "]", g.bannerText());
                                else
                                    genReplaceInto(g.refImages(), List.of(g.whiteBg()), countPerGroup, task,
                                            extraSlotSink(task, g.sizeKey()), "产品替换·SKU图[" + g.sizeKey() + "]",
                                            g.bannerText());
                            } catch (Exception e) {
                                log.error("[产品替换·SKU图] 分组「{}」失败: {}", g.sizeKey(), e.getMessage(), e);
                                task.addResult(Map.of("message", "SKU图分组「" + g.sizeKey() + "」失败：" + e.getMessage()));
                            }
                        }, imageGen.getExecutor()));
                    }
                    java.util.concurrent.CompletableFuture.allOf(groupFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
                    task.setStatus("done");
                } catch (Exception e) {
                    log.error("replace-sku 异步失败: {}", e.getMessage(), e);
                    task.addResult(Map.of("message", "产品替换·SKU图失败：" + e.getMessage()));
                    task.setStatus("error");
                }
            });

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("taskId", taskId);
            resp.put("total", total);
            resp.put("contextId", ctx.getId());
            resp.put("groupCount", groups.size());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("replace-sku 编排失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "replace-sku 失败：" + e.getMessage()));
        }
    }

    // 08.07 三轮定稿：作废范围必须**只针对架体结构**，不能扩到整张参考图。
    //   一轮（原始）：只说"保留第二张的构图版式 / 把产品换成第一张的 / 自然融入原位置"，
    //     没有任何结构保真约束 → 出图是两款混血（雪人架白底图 + Jtutm 矩形波浪架竞品图，
    //     实测"波浪卡槽两端接不上外围圆框""右臂与波浪卡槽熔融成不规则多边形"——波浪卡槽
    //     来自竞品图那款、雪人架上本来没有，模型是在执行"融入原位置"）。
    //   二轮（改过头）：补了结构保真，但写成"第二张产品信息一律作废"+罗列一堆禁止照搬
    //     +"宁可与第二张的产品轮廓不重合" → 模型把参考图**整体**当不可信来源，直接弃用：
    //     实测抽卡出来全是同一视角同一构图同一背景，**锅盖砧板等被收纳物全消失**，
    //     等于完全没参考参考图。根因是我把两类内容混在一起否定了——
    //     "架子上摆了什么物品"属于**场景**，不属于"别款产品的结构"。
    //   三轮（本版）：按三类内容分别定去向，不再二元地信任/否定整张图：
    //     · 构图/背景/镜头/光影 → 照搬
    //     · 被收纳物（锅盖/砧板/勺子等）→ **照搬并必须保留**，只是改为架在本款的对应结构上
    //     · 架体自身结构（层数/杆件走向/卡槽样式/托盘形状/品牌标识）→ 只有这一类作废
    //   另删掉"宁可轮廓不重合"那句（它太强，直接鼓励模型脱离参考图），改为
    //   "结构不迁就轮廓，但位置/占比/朝向仍按第二张"——把脱离范围限定在结构本身。
    //   本方法拿不到 category（不接品类参数），故结构保真写成通用措辞，
    //   对齐架类 subjectLock 那套已验证有效的写法（1:1 复刻 + 逐个点数 + 左右对称），不用形容词。
    //   M21：主图/详情图/SKU图三处换主体抽卡共用同一份 prompt——它本身就是"保留场景，换主体"的通用语义，
    //   跟最终产物是主图/详情图/SKU图无关，故抽成共享常量供 genReplaceInto 统一使用。
    //   08.10 补一条「固定件贴合」：挂钩类实测抽卡出现吸盘与墙面/连接臂之间悬空断层（有缝隙、
    //   阴影不连续），原因是三轮定稿只管了"结构 1:1 复刻"和"构图/背景照搬"，没管两者衔接处——
    //   吸盘/卡扣/连接臂这类固定件既是第一张的结构（形状数量要照第一张），又要贴合第二张的墙面
    //   （接触关系要照第二张），是结构与场景的交界，之前两段谁都没提就被模型漏画。
    //   08.10 再补一条「反向幻觉」：详情图实测出现第一张白底图根本没有的挂钩部件——跟吸盘悬空正好
    //   反过来，不是漏画该有的接触关系，是把第二张（别款）局部结构泄漏进了产品本体。"逐个点数、
    //   不得臆造"管的是"数量对不对"，没堵死"第一张没有这个部位，第二张有，模型照第二张补"这条路，
    //   故加一句明确禁止：第一张没有的部位，第二张有也不画。
    //   08.11 上面那条禁令**实测无效**（已在 v1.1.9 打包版里，用户仍反馈"原先没有锅盖增加了锅盖"、
    //   "架类搭了花洒附件"）。真因不是禁令不够强，而是它跟【被收纳物】那段**直接矛盾**：那段无条件命令
    //   模型把第二张的收纳物"改为架在本款产品的对应卡位/层板/接水盘上"——当本款根本没有能承载它的结构时
    //   （白底图是挂钩、参考图是多层锅盖架），模型为服从这条指令**只能自己造一个承载结构**，于是"无中生有"。
    //   这不是模型随机出错，是文字指令要求的行为。且矛盾双方里，要求"保留"的那段位置更靠前（第4段）、
    //   禁令在最末段——按 08.02 起反复验证的顺序铁律，靠前的赢。
    //   本次改法（属"删矛盾"而非"加约束"，U 块统计：前者一直有效、后者一次没成功）：
    //   ① 给收纳物段加**品类前提**，逐个判断本款有无承载结构，没有就不画、并明令不许为此加部件；
    //   ② 把那条无效末段禁令**上移合并**进【产品本体只看第一张】，让本体约束排在描述第二张之前。
    private static final String REPLACE_SUBJECT_PROMPT =
            "参考图共两张：第一张是**本款产品的白底图**，第二张是一张成品场景图（其中的产品是**另一款**，但场景与构图要照它画）。\n"
            + "【产品本体只看第一张】画面里的产品必须是第一张白底图里的那一个产品本身，"
            + "外形、结构、层数/格数、部件形状与数量、颜色、材质、比例一律 1:1 复刻第一张："
            + "成排重复的部件（挂钩/卡位/杆件/分格）对着第一张逐个点数、分毫不差；"
            + "成对部件左右对称（高度相同、角度镜像、长度一致）；不得改结构、不得增减部件、不得臆造第一张上没有的细节。\n"
            + "**第一张上没有的部位、结构或配件（挂钩、卡槽、把手、层板、托盘等），即使第二张对应位置有，也绝对不能画出来**；"
            + "本款有没有某个部位，**只以第一张为唯一依据**，不能因为第二张有就替本款\"补\"上去。\n"
            + "【第二张·除了架体结构以外全部照搬】请完整保留第二张的：构图布局、主体在画面中的位置与占画面比例、"
            + "镜头角度与俯仰、以及画面里的文字块位置——这些一概不要改。\n"
            + "【背景必须照第二张·严禁纯白】背景、场景、台面与墙面的材质与颜色、环境道具、光影氛围**全部照第二张原样画**，"
            + "这是一张**有真实使用场景的成品图**，不是白底图。**严禁**把背景画成纯白、纯色、渐变或影棚无缝底，"
            + "也不要另换成别的场景——第一张只提供产品本体，它的白色背景与本次背景无关、不要当成目标底色。\n"
            + "【被收纳物·以本款结构装得下为前提】第二张里架子上摆放的锅盖、砧板、勺子等被收纳物，以及场景里的其它道具，"
            + "**逐个先判断本款产品有没有能承载它的真实结构**（对应的卡位、层板、挂杆、接水盘）：\n"
            + "· 本款**有**对应承载结构 → 照第二张原样保留（数量、种类、颜色、摆放手法、在画面中的位置都跟着第二张），"
            + "改为架在本款的该结构上，接触与遮挡关系按本款的真实结构画；\n"
            + "· 本款**没有**对应承载结构（例如本款是挂钩而第二张是多层锅盖架）→ **直接不画这件收纳物**，"
            + "**绝对不允许**为了摆放它而给本款添加卡位、层板、挂杆、托盘或任何第一张上没有的部件。"
            + "此时宁可画成没有收纳物的干净场景，也不能改本款的结构——**本款结构的完整性高于场景的丰富度**。\n"
            + "【唯一不可照搬的：第二张那款架子自己的结构】它的层数、杆件走向、卡槽样式、托盘形状、品牌标识与本次无关，"
            + "本款该是什么结构就画什么结构、不迁就它的轮廓；但本款的位置、占画面比例、朝向仍按第二张摆。"
            + "结构上与第一张冲突时，无条件以第一张为准。\n"
            + "【固定件必须贴合、严禁悬空】吸盘、卡扣、挂钩背板、连接臂等用于固定/连接墙面或台面的部件，"
            + "必须与墙面/台面/背板完全贴合接触，紧贴处不得留缝隙、不得出现断层或悬空；"
            + "接触面要画出真实的压贴阴影，阴影必须与固定件的边缘连续衔接，不能中断或错位。";

    /**
     * M21：换主体抽卡产物的落地口——主图/详情图写 ctx.visual 对应字段(覆盖模式)，SKU图写
     * GenerationTask 任务级候选池(不落库)。三种目标共用同一套两级分配+并发生图逻辑(genReplaceInto)，
     * 只是"结果写哪去"不同，故抽成接口而不是三份几乎相同的方法。
     */
    private interface ReplaceSink {
        /** 预分配 count 个 null 槽(候选池初始化)。 */
        void initSlots(int count);
        /** 第 idx 张生成完成，写入槛位(前端逐张可见)。 */
        void writeSlot(int idx, String key);
        /** 收尾：compact 掉未出的槛位，返回最终成功张数。 */
        int finishAndCount();
        /**
         * 08.11：在预分配槛位之外**追加**一张（补生用）。不能复用 writeSlot——主图/详情图那两个
         * 落在 context 的定长 List、SKU图落在定长 String[]，写超出初始 count 的下标会越界或被
         * 静默丢弃。故各实现自己扩容。追加的图排在候选池末尾，finishAndCount 的 compact 不受影响。
         */
        void appendSlot(String key);
    }

    private ReplaceSink mainImagesSink(ProductContext ctx) {
        return new ReplaceSink() {
            public void initSlots(int count) {
                synchronized (ctx) {
                    List<String> mi = ctx.getVisual().getMainImages();
                    mi.clear();
                    for (int i = 0; i < count; i++) mi.add(null);
                }
                contextService.save(ctx);
            }
            public void writeSlot(int idx, String key) { streamMainSlot(ctx, idx, key); }
            public void appendSlot(String key) {
                synchronized (ctx) { ctx.getVisual().getMainImages().add(key); }
                contextService.save(ctx);
            }
            public int finishAndCount() {
                int okCount;
                synchronized (ctx) {
                    List<String> mi = ctx.getVisual().getMainImages();
                    mi.removeIf(java.util.Objects::isNull);
                    okCount = mi.size();
                }
                contextService.save(ctx);
                return okCount;
            }
        };
    }

    private ReplaceSink detailImagesSink(ProductContext ctx) {
        return new ReplaceSink() {
            public void initSlots(int count) {
                synchronized (ctx) {
                    List<String> di = ctx.getVisual().getDetailImages();
                    di.clear();
                    for (int i = 0; i < count; i++) di.add(null);
                }
                contextService.save(ctx);
            }
            public void writeSlot(int idx, String key) { streamDetailSlot(ctx, idx, key); }
            public void appendSlot(String key) {
                synchronized (ctx) { ctx.getVisual().getDetailImages().add(key); }
                contextService.save(ctx);
            }
            public int finishAndCount() {
                int okCount;
                synchronized (ctx) {
                    List<String> di = ctx.getVisual().getDetailImages();
                    di.removeIf(java.util.Objects::isNull);
                    okCount = di.size();
                }
                contextService.save(ctx);
                return okCount;
            }
        };
    }

    /** M21：SKU图候选池不落库——只写 GenerationTask 任务级槛位，任务过期自然丢弃。 */
    private ReplaceSink extraSlotSink(GenerationTask task, String sizeKey) {
        return new ReplaceSink() {
            public void initSlots(int count) { task.initExtraSlot(sizeKey, count); }
            public void writeSlot(int idx, String key) { task.setExtraSlot(sizeKey, idx, key); }
            public void appendSlot(String key) { task.appendExtraSlot(sizeKey, key); }
            public int finishAndCount() { return task.countExtraSlotFilled(sizeKey); }
        };
    }

    /**
     * 换主体抽卡工作体（抽卡档，M21 从 genReplaceMains 抽出共享逻辑）：对每张参考图，只替换其中的产品
     * 主体为白底产品、构图近似保留，靠模型随机性抽多张变体凑满 count 张。两级分配：先按白底图数 W 摊
     * count（多SKU商品，如二层+三层纸巾架各出一半），每张白底各自的份额再按参考图数 N 摊
     * （base=份额/N，余数摊前几张）。结果流式写入 {@code sink}（前端轮询逐张可见）。
     * refs=[白底产品, 参考图]——两图都进 refImagePaths（GptImageAgent.generateMulti 只用该列表）。
     * @param logTag 日志/失败消息前缀(主图/详情图/SKU图区分)
     */
    private void genReplaceInto(List<String> refImages, List<String> whiteBgs, int count, GenerationTask task,
                                ReplaceSink sink, String logTag) {
        genReplaceInto(refImages, whiteBgs, count, task, sink, logTag, "");
    }

    /** 架类 SKU 图的三条出路（08.13 立项 3.5）。 */
    enum SkuRoute {
        /** 白底图干净 → 代码贴图，结构 100% 保真、零额度。 */
        PASTE,
        /** 白底图带工程标注（引线/cm 数字叠在产品上，抠不掉只能重绘）→ 仍走 AI 换主体抽卡。 */
        AI,
        /** 压根不是白底图（如场景实拍、灰底影棚）→ 不生图，让用户去补图。 */
        REJECT
    }

    /**
     * 08.13：按白底图**内容**决定该分组走贴图路还是 AI 路（立项 3.5）。
     *
     * <p>为什么要判"是不是白底图"：`白底图` 目录里放的不一定是白底图。08.13 盘查测试文件夹发现
     * 混着场景实拍（点蜡烛的温茶炉、木质笔筒堆叠）和灰色影棚背景图。代码去抠一张场景图会得到
     * 一整团背景（实测灰底那张前景占比 91.8%，bbox 退化成全图）。目录名不代表内容，只能看像素。
     * 按用户 08.04 定的规则：白底图有问题就拦下来让用户补，不做降级出图。
     *
     * <p>为什么带标注的还走 AI 路：标注**叠在产品上**（`15.5cm` 横穿熊头、`9cm` 压在熊身），
     * 裁不掉也抠不掉，贴出来就是把引线和数字一起贴进场景。这类图只能让模型重绘产品，
     * 即立项里说的"两条路并存"。
     *
     * <p>判定失败（读图异常）一律退回 AI 路：宁可多花额度，也不要因为一个判据把能出的图拦死。
     */
    private SkuRoute decideSkuRoute(String sizeKey, String whiteBg) {
        String local = localizeWhite(whiteBg);
        if (local == null) {
            log.warn("[产品替换·SKU图] 分组「{}」白底图无法本地化，退回 AI 路", sizeKey);
            return SkuRoute.AI;
        }
        try {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new File(local));
            if (img == null) {
                log.warn("[产品替换·SKU图] 分组「{}」白底图读不出来，退回 AI 路: {}", sizeKey, abbrev(whiteBg));
                return SkuRoute.AI;
            }
            if (!com.gofu.cloud.service.lyimage.ShowerCompositor.isWhiteBackground(img)) {
                log.warn("[产品替换·SKU图] 分组「{}」不是白底图（四边环带偏暗，疑似场景实拍/灰底影棚），" +
                        "拒绝生图: {}", sizeKey, abbrev(whiteBg));
                return SkuRoute.REJECT;
            }
            if (com.gofu.cloud.service.lyimage.ShowerCompositor.hasAnnotations(img)) {
                log.info("[产品替换·SKU图] 分组「{}」白底图带工程标注 → 走 AI 路（标注叠在产品上，抠不掉）", sizeKey);
                return SkuRoute.AI;
            }
            log.info("[产品替换·SKU图] 分组「{}」白底图干净 → 走代码贴图路（结构保真、零额度）", sizeKey);
            return SkuRoute.PASTE;
        } catch (Exception e) {
            log.warn("[产品替换·SKU图] 分组「{}」白底图判定异常，退回 AI 路: {}", sizeKey, e.getMessage());
            return SkuRoute.AI;
        }
    }

    /**
     * 08.13：架类 SKU 图**代码贴图**工作体（立项 3.5）。抠白底产品 → 贴空台面底板 → Java 画底栏。
     *
     * <p>与 {@link #genReplaceInto} 的根本差别：**不调 AI**。故不占 {@code GEN_CONC} 信号量、
     * 不烧额度、没有重试/补生逻辑，也**不需要抽卡**——结构 100% 保真，同一张白底图贴出来每次都一样，
     * 多出几张只是同一张图的副本。所以恒出 1 张，调用方已按此算 task 总数并在消息里说明。
     */
    private void genSkuPasteInto(String whiteBg, GenerationTask task, ReplaceSink sink,
                                 String logTag, String bannerText) {
        sink.initSlots(1);
        try {
            if (task.isCancelled()) return;
            String local = localizeWhite(whiteBg);
            if (local == null) throw new RuntimeException("白底图无法本地化");
            File plate = templateService.assetByPath(com.gofu.cloud.service.lyimage.ShowerCompositor.PLATE_ASSET);
            if (plate == null || !plate.isFile())
                throw new RuntimeException("贴图底板素材缺失(assets/" + com.gofu.cloud.service.lyimage.ShowerCompositor.PLATE_ASSET + ")");

            // 底栏：与 AI 路走**同一个** buildBannerCells，别在这儿抄一份（抄必漂移）。
            java.util.List<String> cells = buildBannerCells(bannerText, local);

            String out = compositor.compositeSkuPaste(plate, new File(local), cells,
                    "paste-" + System.nanoTime(), 1, logTag);
            sink.writeSlot(0, uploadIfCos(out));
            task.incrementSuccess();
            log.info("[{}] 代码贴图完成", logTag);
        } catch (Exception e) {
            log.error("[{}] 代码贴图失败: {}", logTag, e.getMessage(), e);
            task.addResult(Map.of("message", logTag + " 代码贴图失败：" + e.getMessage()));
            throw new RuntimeException(logTag + " 代码贴图失败：" + e.getMessage(), e);
        } finally {
            task.incrementProgress();
        }
    }

    /**
     * @param bannerText 08.12：非空时在 prompt 末尾追加"底部信息栏"要求（架类 SKU 图专用）。
     *                   主图/详情图传空串，行为与改动前完全一致。
     */
    private void genReplaceInto(List<String> refImages, List<String> whiteBgs, int count, GenerationTask task,
                                ReplaceSink sink, String logTag, String bannerText) {
        List<String> localWhites = new ArrayList<>();
        for (String w : whiteBgs) {
            String lw = localizeWhite(w);
            if (lw != null) localWhites.add(lw);
            else log.warn("[{}] 白底图本地化失败，跳过: {}", logTag, w);
        }
        if (localWhites.isEmpty()) throw new RuntimeException(logTag + "：产品白底图无法本地化");
        List<String> localRefs = new ArrayList<>();
        for (String r : refImages) {
            String lr = localizeWhite(r);
            if (lr != null) localRefs.add(lr);
            else log.warn("[{}] 参考图本地化失败，跳过: {}", logTag, r);
        }
        if (localRefs.isEmpty()) throw new RuntimeException(logTag + "：全部参考图无法本地化");
        int w = localWhites.size(), n = localRefs.size();

        File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), "replace-" + System.nanoTime());
        tmpOut.mkdirs();
        String aspect = resolveAutoAspect("auto", localRefs.get(0));   // 画幅按参考图吸附（保留构图）

        // 第一级：按白底图数 W 摊 count（多SKU各出一份）；第二级：每份内再按参考图数 N 摊（原单白底逻辑）
        int wBase = count / w, wExtra = count % w;
        int[] perWhite = new int[w];
        for (int i = 0; i < w; i++) perWhite[i] = wBase + (i < wExtra ? 1 : 0);

        // 08.10 修复：单份 wCount < n（参考图张数）时，若「+1」份额总是分给固定的前几个索引
        // （原来的 ri < extra），排在后面的参考图在这一份里份额恒为 0——若所有白底图的 wCount
        // 都小于 n，这些参考图在整批里份额永远是 0，一次都不会被抽中生图，且不计入失败（sink 只统计
        // 抽到的槛位），实测复现为"某张参考图的构图/局部特写从未出现在候选池"、日志却显示"全部成功"。
        // 用全局滚动游标 refCursor 让「+1」份额按环形轮转分给不同参考图：只要 count>=n，
        // 各份的滚动窗口首尾相接绕满一圈，保证每张参考图至少被分到 1 份。
        //
        // ⚠️ 08.11 修正上面这句的适用范围：环形轮转只保证**分配**不为 0，保证不了**产出**不为 0。
        // 用户实测 6 张参考图抽 20 张仍出现"一张只出现2次、一张完全没出现"——按下面的分配算法
        // 每张应得 3~4 份（模拟验证 w=1/2/3/6 全是 [4,4,3,3,3,3]，最小值 3，不存在 0），
        // 所以那张"没出现"的参考图是**分到了 3 份、3 份全部生图失败**：失败的槛位保持 null，
        // finishAndCount 直接 compact 掉，日志只报"目标20张→成功17张"看着正常，那张参考图的构图
        // 却从候选池里彻底消失。故本次加两件事：① refAssigned/refOk 逐张报账让它可见；
        // ② 产出为 0 的参考图用剩余额度各补生 1 张，补不出来就明确报给前端，不再静默。
        if (count < n) log.warn("[{}] 目标张数({})少于参考图张数({}), 无法保证每张参考图都被抽到，建议提高张数或减少参考图",
                logTag, count, n);

        // 08.13：底部信息栏**改由代码合成**，prompt 里不再提它，只多一句"别自己画文字"。
        //   为什么推翻上一版（让 AI 画）：实测文字没糊，但**数字是照抄参考图模板的**——用一张白底图上
        //   零标注的干净图（雪人锅盖架）出图，它照样写出与模板一字不差的 140mm*180mm*300mm，
        //   说明模型根本没在读白底图的尺寸标注。那意味着**所有商品底栏都是同一组数字**，
        //   比糊掉更危险（糊了看得出来，抄错了看着挺正常），属虚假宣传风险。
        //   现在尺寸由 buildSkuBannerText 在 Java 侧从 SKU 数据算好 → ShowerCompositor.stampSkuSpecBanner
        //   出图后精确绘制（那边已有圆角胶囊/自适应字号/CJK字体等现成件）。
        final String prompt = bannerText == null || bannerText.isBlank() ? REPLACE_SUBJECT_PROMPT
                : REPLACE_SUBJECT_PROMPT + "\n"
                + "【不要画任何文字】画面里**不要画**第二张底部那条信息栏，也不要画任何文字、数字、水印、"
                + "标签或价格牌（左上角品牌标识可以保留）。底部信息栏由后续程序精确绘制，"
                + "你画了反而会与它重叠。画面底部约 15% 高度请保持干净（只有台面与背景），给它留出位置。";

        // 信息栏各格：buildSkuBannerText 给的是「件数 | 层数/产品名」两格，尺寸那格在这里补。
        // 尺寸识别**整组只做一次**（读的是该组那张白底图，同组每张出图共用），别每张都调——
        // 一组 20 张就是 20 次视觉调用，纯浪费。识别不到就只画两格。
        final java.util.List<String> bannerCells =
                buildBannerCells(bannerText, localWhites.isEmpty() ? null : localWhites.get(0));

        // 预分配 count 个 null 槛，逐张完成即写（前端逐张可见），末尾 compact 掉未出的
        sink.initSlots(count);

        String[] keys = new String[count];
        // 08.11：按参考图分别统计"分到几张/成了几张"。此前只统计总成功数，某张参考图分到的 3 张
        // **全部失败**时日志显示"目标20张→成功17张"看着正常，但那张参考图的构图 0 次出现在候选池，
        // 从产出上完全消失（实测 6 张参考图抽 20 张：一张只出现2次、一张完全没出现）。
        // 环形轮转只保证**分配**不为 0，保证不了**产出**不为 0——两者必须分开统计才看得见。
        java.util.concurrent.atomic.AtomicInteger[] refAssigned = new java.util.concurrent.atomic.AtomicInteger[n];
        java.util.concurrent.atomic.AtomicInteger[] refOk = new java.util.concurrent.atomic.AtomicInteger[n];
        // 补生时要用该参考图原本配对过的白底图，多白底图(多SKU)场景下不能一律取第0张
        String[] refPairedWhite = new String[n];
        for (int i = 0; i < n; i++) { refAssigned[i] = new java.util.concurrent.atomic.AtomicInteger(); refOk[i] = new java.util.concurrent.atomic.AtomicInteger(); }
        List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();
        int slot = 0;
        int refCursor = 0;
        for (int wi = 0; wi < w; wi++) {
            final String white = localWhites.get(wi);
            int wCount = perWhite[wi];
            if (wCount <= 0) continue;
            int base = wCount / n, extra = wCount % n;
            for (int off = 0; off < n; off++) {
                int ri = (refCursor + off) % n;
                final String refLocal = localRefs.get(ri);
                int refCount = base + (off < extra ? 1 : 0);
                refAssigned[ri].addAndGet(refCount);
                if (refCount > 0 && refPairedWhite[ri] == null) refPairedWhite[ri] = white;
                final int riFinal = ri;
                for (int k = 0; k < refCount; k++) {
                    final int idx = slot++;
                    futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                        try {
                            if (task.isCancelled()) return;
                            GEN_CONC.acquire();
                            try {
                                if (task.isCancelled()) return;
                                task.setCurrentProduct(logTag + " " + (idx + 1) + "/" + count);
                                String out = new File(tmpOut, "rep-" + idx + ".jpg").getAbsolutePath();
                                List<String> refs = List.of(white, refLocal);   // [白底产品, 参考图]
                                if (genWithRetry(prompt, refs, white, out, aspect, 2)) {
                                    // 08.13：信息栏代码合成——必须在 uploadIfCos 之前贴（就地覆写本地文件，
                                    // 传上去的才是带栏的成品）。贴失败只 warn 不影响出图。
                                    if (bannerCells != null) compositor.stampSkuSpecBanner(new File(out), bannerCells);
                                    keys[idx] = uploadIfCos(out);
                                    sink.writeSlot(idx, keys[idx]);
                                    task.incrementSuccess();
                                    refOk[riFinal].incrementAndGet();
                                } else {
                                    task.addResult(Map.of("message", logTag + " 第 " + (idx + 1) + " 张替换失败"
                                            + "（参考图#" + (riFinal + 1) + "）"));
                                }
                            } finally { GEN_CONC.release(); }
                        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        catch (Exception e) {
                            task.addResult(Map.of("message", logTag + " 第 " + (idx + 1) + " 张异常: " + e.getMessage()));
                        }
                        finally { task.incrementProgress(); }
                    }, imageGen.getExecutor()));
                }
            }
            refCursor = (refCursor + extra) % n;   // 下一张白底图的「+1」份额从这里接续轮转，不重复偏袒同几个索引
        }
        java.util.concurrent.CompletableFuture.allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0])).join();

        int okCount = sink.finishAndCount();
        // 08.11：逐张参考图报账，让"某张参考图从产出里消失"直接可见，不再被总数掩盖
        StringBuilder per = new StringBuilder();
        List<Integer> zeroRefs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            per.append(" #").append(i + 1).append("=").append(refOk[i].get()).append("/").append(refAssigned[i].get());
            if (refAssigned[i].get() > 0 && refOk[i].get() == 0) zeroRefs.add(i);
        }
        log.info("[{}] 白底{}张 参考图{}张 目标{}张 → 成功{}张；各参考图成功/分配:{}",
                logTag, w, n, count, okCount, per);

        // 某张参考图分到了份额却一张都没成 → 它的构图在候选池里彻底缺席，给它补生 1 张（每张最多补 1 次）。
        // 两道闸，避免上游整体故障时白烧额度：
        //   ① okCount == 0 不补——一张都没成说明是上游/网络整体挂了（额度耗尽、baseUrl 不可达、
        //      白底图本身有问题），不是这张参考图的个别问题，再补只是重复烧钱。有成功的才证明链路是通的。
        //   ② 缺席数 == n 不补——全部参考图都零产出，同样是整体故障而非个别问题。
        // 这两条也让"20张全失败还要再补6张"这种最坏情况不会发生。
        boolean refillWorth = okCount > 0 && zeroRefs.size() < n;
        if (!zeroRefs.isEmpty() && !refillWorth)
            log.warn("[{}] {}张参考图产出为0(索引{})，但成功{}张/共{}张参考图 → 判定为上游整体故障，不补生（避免白烧额度）",
                    logTag, zeroRefs.size(), zeroRefs, okCount, n);
        if (!zeroRefs.isEmpty() && refillWorth && !task.isCancelled()) {
            log.warn("[{}] {}张参考图产出为0(索引{})，尝试各补生1张", logTag, zeroRefs.size(), zeroRefs);
            int refillNo = 0;
            for (int ri : zeroRefs) {
                if (task.isCancelled()) break;
                task.setCurrentProduct(logTag + " 补生缺席参考图 " + (++refillNo) + "/" + zeroRefs.size());
                String out = new File(tmpOut, "rep-refill-" + ri + ".jpg").getAbsolutePath();
                String whiteForRefill = refPairedWhite[ri] != null ? refPairedWhite[ri] : localWhites.get(0);
                boolean ok = false;
                try {
                    GEN_CONC.acquire();
                    try {
                        ok = genWithRetry(prompt,
                                List.of(whiteForRefill, localRefs.get(ri)), whiteForRefill, out, aspect, 2);
                    } finally { GEN_CONC.release(); }
                } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                catch (Exception e) { log.warn("[{}] 参考图#{} 补生异常: {}", logTag, ri + 1, e.getMessage()); }
                if (ok) {
                    if (bannerCells != null) compositor.stampSkuSpecBanner(new File(out), bannerCells);
                    sink.appendSlot(uploadIfCos(out));
                    refOk[ri].incrementAndGet();
                    okCount++;
                    log.info("[{}] 参考图#{} 补生成功", logTag, ri + 1);
                } else {
                    task.addResult(Map.of("message", logTag + " 参考图#" + (ri + 1)
                            + " 连续失败，该张参考图的构图未进入候选池（可单独重试该参考图）"));
                }
            }
        }
        if (okCount == 0) throw new RuntimeException(logTag + "全部失败（共 " + count + " 张，成功 0 张）");
    }

    /** 产品替换·主图抽卡（薄封装，落地口是 ctx.visual.mainImages）。 */
    private void genReplaceMains(ProductContext ctx, List<String> refImages, List<String> whiteBgs, int count, GenerationTask task) {
        genReplaceInto(refImages, whiteBgs, count, task, mainImagesSink(ctx), "产品替换");
    }

    /** M21：产品替换·详情图抽卡（薄封装，落地口是 ctx.visual.detailImages）。 */
    private void genReplaceDetails(ProductContext ctx, List<String> refImages, List<String> whiteBgs, int count, GenerationTask task) {
        genReplaceInto(refImages, whiteBgs, count, task, detailImagesSink(ctx), "产品替换·详情图");
    }

    /**
     * 开品模式·参照数据库生图。把用户上传图 + 从迪士尼素材库按标签随机抽到的 N 张参考图合并，
     * 走 generateImageMulti 生成具有贴纸风格的新商品图。
     *
     * <p>入参 {@code { contextId, userImageRef, tag, n?=3, prompt, count?=6 }}。
     * 立即返回 {@code {taskId,total,contextId}}，前端轮询 GET /api/flow/task/{taskId}。
     */
    @PostMapping("/kaipin-generate")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> kaipinGenerate(@RequestBody Map<String, Object> body) {
        try {
            String contextId = (String) body.get("contextId");
            if (contextId == null || contextId.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "contextId 必填"));
            ProductContext ctx = contextService.findById(contextId);
            if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));

            String userImageRef = (String) body.get("userImageRef");
            if (userImageRef == null || userImageRef.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "userImageRef 必填"));

            // 08.03：tag 不再必填。开品的原始设计是「产品A白底图 + 产品B参考图 碰撞出新产品」，
            // 迪士尼标签是后加的另一条路。08.08 再加第三条路：创意素材库(开品部门市调品图)随机碰撞——
            // 本质是给"产品B参考图"换了个来源(随机抽样代替人工单张上传)，与贴纸不冲突，
            // 但前端只暴露"素材库"和"人工传B图"二选一(选素材库时不再传 refImageRef)。
            // 三条路至少要有一条，否则没有任何"碰撞对象"。
            String tag = (String) body.get("tag");
            String refImageRef = (String) body.get("refImageRef");   // 产品B参考图(可选,人工上传)
            boolean useLibrary = Boolean.TRUE.equals(body.get("useLibrary"));   // 素材库随机碰撞(可选)
            boolean hasTag = tag != null && !tag.isBlank();
            boolean hasRefImg = refImageRef != null && !refImageRef.isBlank();
            if (!hasTag && !hasRefImg && !useLibrary)
                return ResponseEntity.badRequest().body(Map.of("error", "请选择迪士尼标签、上传产品B参考图，或启用创意素材库碰撞（至少要有一个碰撞参考）"));

            int count = body.get("count") instanceof Number nu ? Math.min(Math.max(1, nu.intValue()), 100) : 6;
            // 抽样数不再由前端传：自动取 count（sample 内部 LIMIT 会截断到库存量，不足就返回更少）。
            // 原来独立的 n 会造成浪费——多抽的素材被下载+缩图却永远用不上（轮询只按 i%N 取前 count 张）。
            int n = count;
            // 08.03：开品产出的是「新款产品设计提案白底图」，不是电商主图——故 prompt 落点是
            // 纯白背景+看清造型结构，而非卖货氛围。前端 buildGenPrompt 与此保持一致。
            // 默认 prompt 按碰撞方式二选一：有贴纸走 IP 融合，纯产品B走"两款碰撞出新设计"。
            // 08.04 D-1/D-2：**后端是开品 prompt 的唯一真相源**。
            //  改前：前端 Kaipin.vue buildGenPrompt() 自己拼好整段 prompt 传过来，后端一收到 prompt
            //  就把自己这几个常量整段替换掉 → 那些常量实际是**死的**，尽管两边都写着"改一处要同步另一处"。
            //  两份已经漂移出三处（第三张图说明的位置、多出的【外观设计参考】段、分析卡被砍到200字），
            //  而 08.02 实测结论正是"位置比措辞更决定结果"——前端那份怎么排，后端注释就在说谎。
            //  改后：前端只传 designNote（用户手改过的分析卡原文），组装全在这里。
            //
            //  段序按**权威降序**（这是本次要修的核心，不是措辞）：
            //    ① 主体锁 head（以第一张图为主体 / 功能本体）
            //    ② 第三张图的角色说明（仅当贴纸+产品B 同时给，输入3张时才需要）
            //    ③ 【外观设计要求】= 用户的分析卡 —— 唯一承载用户设计意图的文本，紧跟主体锁
            //    ④ 共用尾巴（白底/结构清晰/禁止项）—— 通用要求，放最后
            //  前端旧版把 ③ 挂在 ④ 之后的最末尾且砍到 200 字，是权威最低位，
            //  这很可能就是"改了分析卡但出图不体现"的真因（见 KAIPIN_DESIGN_NOTE_HEAD）。
            String designNote = clampDesignNote(
                    body.get("designNote") instanceof String dn ? dn : null);
            // 兼容直连 API / 老版前端：显式传了整段 prompt 就照用，不再插分析卡（避免与它自带的重复）。
            String rawPrompt = body.get("prompt") instanceof String s && !s.isBlank() ? s.trim() : null;
            String prompt;
            if (rawPrompt != null) {
                prompt = rawPrompt;
            } else {
                // 注意：**这里不加**"第三张图的用途"。它取决于真实输入是不是 3 张，而那要等
                //   素材抽样之后才知道——选了标签但该标签素材库为空时会降级成"只用产品B"，
                //   此时 hasTag=true 但实际只有 2 张输入，按 hasTag 加就是在描述一张不存在的图。
                //   故由 genKaipinImages 按**实际素材**决定，见 insertThirdRefClause。
                prompt = buildKaipinPrompt(hasTag, designNote);
            }
            // 第三张说明不在这里决定（见上方注释），故本行不报它——由 genKaipinImages 另落一条。
            log.info("[开品生图] prompt 来源={}, 分析卡={}（截断后{}字/原始{}字）, prompt共{}字",
                    rawPrompt != null ? "前端整段(兼容路径)" : "后端组装",
                    designNote.isEmpty() ? "无" : "已注入(主体锁之后)",
                    designNote.length(),
                    body.get("designNote") instanceof String rawDn ? rawDn.length() : 0,
                    prompt.length());

            // 1) 有标签才抽素材。抽不到不再 400——降级成"无贴纸"，只要还有产品B/素材库就能碰撞；
            //    三者都没有的情况上面已经拦掉了。
            List<java.util.Map<String, String>> samples = hasTag
                    ? disneyAssetService.sample(tag, n) : List.of();
            String warning = null;
            if (hasTag && samples.isEmpty()) {
                if (!hasRefImg && !useLibrary)
                    return ResponseEntity.badRequest().body(Map.of("error", "标签「" + tag + "」下暂无素材，请先导入"));
                warning = "标签「" + tag + "」下暂无素材，本次只用" + (useLibrary ? "创意素材库" : "产品B参考图") + "碰撞";
                log.warn("[开品生图] {}", warning);
            }

            // 1b) 素材库随机碰撞：抽 count 个，每张生成图轮换一个不同的库素材(与贴纸轮换同一思路)。
            //     库为空时降级：还有贴纸/产品B就继续，否则 400（三者都无的组合上面已拦，这里是
            //     "选了素材库但库确实是空的"这种运行时状态，不能想当然认为选了就一定有素材）。
            List<java.util.Map<String, String>> librarySamples = useLibrary
                    ? creativeMaterialService.sample(n) : List.of();
            if (useLibrary && librarySamples.isEmpty()) {
                if (!hasTag && !hasRefImg)
                    return ResponseEntity.badRequest().body(Map.of("error", "创意素材库为空，请先上传素材，或改用迪士尼标签/产品B参考图"));
                String libWarning = "创意素材库为空，本次未使用素材库碰撞";
                warning = warning == null ? libWarning : warning + "；" + libWarning;
                log.warn("[开品生图] {}", libWarning);
            }

            // 2) 本地化用户图 / 素材图 / 产品B参考图 / 素材库图
            String userLocal = localizeWhite(userImageRef);
            if (userLocal == null) return ResponseEntity.badRequest().body(Map.of("error", "用户图片无法本地化"));

            String refLocal = null;
            if (hasRefImg) {
                refLocal = localizeWhite(refImageRef);
                if (refLocal == null) {
                    if (samples.isEmpty() && librarySamples.isEmpty())
                        return ResponseEntity.badRequest().body(Map.of("error", "产品B参考图无法本地化"));
                    warning = "产品B参考图无法本地化，本次只用" + (!samples.isEmpty() ? "迪士尼素材" : "创意素材库");
                    log.warn("[开品生图] {}", warning);
                }
            }

            // disneyLocals/libraryLocals 只放各自素材图，不再把 userLocal 混在头部
            // （原来 refLocals=[userLocal, 素材...] 再 subList(1,..) 取素材，一旦素材全 localize 失败就退化成
            //   [userLocal]，导致给模型传了两张同一张图还不报错。现在物理分开，"无贴纸/无素材库"是正当状态。）
            List<String> disneyLocals = new ArrayList<>();
            for (java.util.Map<String, String> s : samples) {
                String local = localizeWhite(s.get("cosKey"));
                if (local != null) disneyLocals.add(local);
            }
            List<String> libraryLocals = new ArrayList<>();
            for (java.util.Map<String, String> s : librarySamples) {
                String local = localizeWhite(s.get("cosKey"));
                if (local != null) libraryLocals.add(local);
            }
            if (disneyLocals.isEmpty() && refLocal == null && libraryLocals.isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "参考图全部无法本地化，无法生成"));

            int total = count;
            String taskId = "kaipin-" + System.nanoTime();
            GenerationTask task = new GenerationTask(taskId, total);
            task.setStatus("running");
            flowTasks.put(taskId, task);

            final List<String> fDisney = disneyLocals;
            final List<String> fLibrary = libraryLocals;
            final String fRefLocal = refLocal;
            final String fPrompt = prompt;
            final int fCount = total;
            final String fUserLocal = userLocal;
            imageGen.getExecutor().submit(() -> {
                try {
                    genKaipinImages(ctx, fDisney, fUserLocal, fRefLocal, fLibrary, fPrompt, fCount, task);
                    task.setStatus("done");
                } catch (Exception e) {
                    log.error("[开品生图] 异步失败: {}", e.getMessage(), e);
                    task.addResult(Map.of("message", "开品生图失败：" + e.getMessage()));
                    task.setStatus("error");
                }
            });

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("taskId", taskId); resp.put("total", total); resp.put("contextId", ctx.getId());
            resp.put("sampledCount", samples.size()); resp.put("tag", hasTag ? tag : "");
            resp.put("usedRefImage", refLocal != null);
            resp.put("librarySampledCount", librarySamples.size());
            if (warning != null) resp.put("warning", warning);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("[开品生图] 编排失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "开品生图失败：" + e.getMessage()));
        }
    }

    /**
     * 开品生图工作体。每张图的输入 = [产品A白底图] + 可选的迪士尼贴纸(轮换) + 可选的产品B参考图
     * (人工单张固定，或创意素材库随机抽样轮换二者其一)，最多 3 张——产品A**必须**排第一张
     * （两套 prompt 都写"以第一张图为产品主体/功能本体"，08.02 踩过顺序坑：贴纸排第一时模型把贴纸当成了产品主体）。
     *
     * <p>贴纸和产品B都先缩到 512px 再传（减少上传体积；注意这不影响上游耗时，实测瓶颈在模型推理侧）。
     * count 张结果轮换素材列表（round-robin），流式写 ctx.visual.conceptImages。
     *
     * @param disneyLocals  迪士尼素材本地路径（可空——无标签时就是空的）
     * @param refLocal      产品B参考图本地路径（人工上传，可空，整批固定同一张）
     * @param libraryLocals 创意素材库本地路径（可空——未启用素材库碰撞时为空；非空时每张生成图
     *                      轮换一个不同的库素材，与 refLocal 二选一——两者理论上不会同时非空，
     *                      因为前端只暴露"人工传B图"/"素材库碰撞"二选一，但这里仍按"素材库优先"
     *                      处理以防两者都传的边界情况，不报错）
     */
    private void genKaipinImages(ProductContext ctx, List<String> disneyLocals, String userLocal,
                                  String refLocal, List<String> libraryLocals, String prompt, int count, GenerationTask task) {
        File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), "kaipin-" + System.nanoTime());
        tmpOut.mkdirs();
        String aspect = "1:1";

        // ⚠️ 08.04 删掉"预缩到 512px"：它是超时的**原因**，不是解药。
        // 决定性对照（同一时刻各 8 并发、3 图输入、quality=low）：
        //   小图 23~31KB(即预缩到512的产物) → 6/8 成功，2 张撞满 420s 超时，成功的也慢到 108~262s
        //   大图 155~217KB(未预缩)          → 8/8 成功，90~152s
        // 小图更慢且会超时。因为 gpt-image-2 输出固定 1024×1024：喂 512px 它得**上采样重建**细节，
        // 比喂足够大的图直接重绘更费算力。原注释"预缩减少上传体积、避免超时"的假设正好反了
        // （另有实测坐实上传体积与耗时无关：424px/23KB 耗 101s，1024px/89KB 耗 79s）。
        // 现在直接用原图，尺寸/比例由 GptImageAgent.prepareInputImage 按目标 size 统一处理。
        List<String> disneySmall = new ArrayList<>(disneyLocals);
        List<String> librarySmall = new ArrayList<>(libraryLocals);
        String refSmall = refLocal;
        // "B图槽位"：素材库非空时优先轮换库图(每张不同)，否则退回人工固定单张(可空)。
        boolean useLibraryRef = !librarySmall.isEmpty();
        boolean hasBRef = useLibraryRef || refSmall != null;
        log.info("[开品生图] 输入构成：产品A + 贴纸{}张 + B图({}) → 每张图输入 {} 张",
                disneySmall.size(), useLibraryRef ? "素材库轮换" + librarySmall.size() + "张" : (refSmall != null ? "人工单张" : "无"),
                1 + (disneySmall.isEmpty() ? 0 : 1) + (hasBRef ? 1 : 0));
        // 贴纸和B图同时在场 → 输入是 3 张，必须补一句交代第三张的角色，
        // 否则"将后续迪士尼参考图案…"会把B图也当贴纸素材画进去。
        // 判据用**实际素材**(disneySmall/hasBRef)而非请求参数 hasTag——选了标签但素材库为空时
        // 会降级成"只用B图"，那时只有 2 张输入，按 hasTag 加就是在描述一张不存在的图。
        // 08.04：改用 insertThirdRefClause 插到共用尾巴之前，不再追加到整串最末尾（位置>措辞）。
        final boolean threeInputs = !disneySmall.isEmpty() && hasBRef;
        final String promptFull = threeInputs ? insertThirdRefClause(prompt) : prompt;
        log.info("[开品生图] 第三张说明={}（实际素材：贴纸{}张 + B图{}）",
                threeInputs, disneySmall.size(), hasBRef ? "有" : "无");

        // 产出写 conceptImages(设计提案)，不写 mainImages(电商主图)——见 VisualContent.conceptImages 注释。
        synchronized (ctx) {
            List<String> ci = ctx.getVisual().getConceptImages();
            ci.clear();
            for (int i = 0; i < count; i++) ci.add(null);
        }
        contextService.save(ctx);

        String[] keys = new String[count];
        // 分批提交（批大小 = GEN_CONC 许可数）。原来把 count 个 future 一次性全塞进 executor，
        // 每个在**线程内**才 acquire 信号量 → count=100 时 20 个线程全被开品占住并停在信号量上，
        // 其它模式的生图(step-all/详情/SKU 共用同一个池和同一个 GEN_CONC)整段时间排不上队。
        // 顺带让"停止"真的能停住：未提交的批次遇到 cancel 直接不启动（原来只能等已提交的跑完）。
        final int batchSize = GEN_CONC_PERMITS;
        // 额度耗尽的原文（首个撞上的那条）。非 null 即停止后续批次，并把上游原话带给前端——
        // 那句话里有"剩余额度/需要额度"的具体数字，比"生成失败"有用得多。
        final java.util.concurrent.atomic.AtomicReference<String> quotaErr = new java.util.concurrent.atomic.AtomicReference<>();
        for (int start = 0; start < count && !task.isCancelled(); start += batchSize) {
            int end = Math.min(start + batchSize, count);
            List<java.util.concurrent.CompletableFuture<Void>> batch = new ArrayList<>();
            for (int idx = start; idx < end; idx++) {
                final int i = idx;
                // 本张专属观察视角(与其它张明显不同)，拼在共用 prompt 之后
                // 08.05：设计方向从"追加到末尾"改为"填进占位符"——它是 N 张唯一的差异来源，
                //   排在通用要求(背景/主体/光照/禁止)之后权威过低，很可能导致 N 张仍雷同。
                final String motifPrompt = fillDirection(promptFull, kaipinViewHint(i, count));
                batch.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        if (task.isCancelled()) return;
                        task.setCurrentProduct("开品生图 " + (i + 1) + "/" + count);
                        String out = new File(tmpOut, "kaipin-" + i + ".jpg").getAbsolutePath();
                        // 输入顺序是**硬约束**：产品A 必须第一张。两套 prompt 都写"以第一张图为
                        // 产品主体/功能本体"；08.02 踩过坑——贴纸排第一时模型把贴纸当成了产品主体。
                        // 贴纸(轮换取1张)与B图都是可选的，按可用情况拼，最多 3 张。
                        // B图槽位：素材库非空时每张轮换一个不同的库素材(round-robin，同贴纸轮换写法)，
                        // 否则用人工上传的固定单张(整批同一张，可空)。
                        List<String> refs = new ArrayList<>();
                        refs.add(userLocal);
                        if (!disneySmall.isEmpty()) refs.add(disneySmall.get(i % disneySmall.size()));
                        if (useLibraryRef) refs.add(librarySmall.get(i % librarySmall.size()));
                        else if (refSmall != null) refs.add(refSmall);
                        // GEN_CONC 由 genWithRetryKaipin 内部按"每次尝试"获取/释放，这里不再整段持有——
                        // 否则一张挂住的图会霸占许可 240s×3，把其它图饿死在排队上（08.04 3/10 真因）。
                        if (genWithRetryKaipin(motifPrompt, refs, userLocal, out, aspect, 1)) {
                            keys[i] = uploadIfCos(out);
                            streamConceptSlot(ctx, i, keys[i]);
                            task.incrementSuccess();
                        } else {
                            task.addResult(Map.of("message", "第 " + (i + 1) + " 张生成失败"));
                        }
                    } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    catch (com.gofu.cloud.service.agent.UpstreamQuotaExhaustedException qe) {
                        // 额度耗尽：记下原文，让后续批次别再白跑（换 key/重试都没用，只能充值）
                        quotaErr.compareAndSet(null, qe.getMessage());
                    }
                    catch (Exception e) {
                        task.addResult(Map.of("message", "第 " + (i + 1) + " 张异常: " + e.getMessage()));
                    } finally { task.incrementProgress(); }
                }, imageGen.getExecutor()));
            }
            java.util.concurrent.CompletableFuture.allOf(batch.toArray(new java.util.concurrent.CompletableFuture[0])).join();
            log.info("[开品生图] 批次 {}~{}/{} 完成", start + 1, end, count);
            if (quotaErr.get() != null) {
                log.error("[开品生图] 中转站额度耗尽，停止后续批次：{}", quotaErr.get());
                break;
            }
        }
        if (task.isCancelled()) log.info("[开品生图] 已取消，未提交的批次不再启动");

        int okCount;
        synchronized (ctx) {
            List<String> ci = ctx.getVisual().getConceptImages();
            ci.removeIf(java.util.Objects::isNull);
            okCount = ci.size();
        }
        contextService.save(ctx);
        log.info("[开品生图] contextId={} 贴纸{}张 B图({}) 目标{}张 → 成功{}张(写入 conceptImages)",
                ctx.getId(), disneySmall.size(),
                useLibraryRef ? "素材库轮换" + librarySmall.size() + "张" : (refSmall != null ? "人工单张" : "无"),
                count, okCount);
        // 额度耗尽时优先报它：这是真原因，"成功0张"只是结果。已出的图仍在 conceptImages 里，充值后不用重跑。
        if (quotaErr.get() != null) {
            throw new RuntimeException("中转站账户额度不足，请充值后重试（已出 " + okCount
                    + "/" + count + " 张，已出的图仍保留）。上游原文：" + quotaErr.get());
        }
        if (okCount == 0) throw new RuntimeException("开品生图全部失败（共 " + count + " 张，成功 0 张）");
    }

    /**
     * step1 主图工作体（M11：改用羽刃自定义模式——先视觉分析真实白底图出产品专属提示词，再逐张生图）。
     * 每张主图用各自的分析段 prompt(不再套静态模板)；首图作基调、2~N 以首图为参考保持系列一致。
     * 分析失败则降级用 buildMainPrompt。customRequest 为空则自动按品类/卖点/主件名生成。
     */
    private void genAllMains(ProductContext ctx, List<String> whiteImages, int mainTotal,
                             String mainAspect, GenerationTask task, String customRequest, String styleReq) {
        if (whiteImages == null || whiteImages.isEmpty()) { log.info("step1 无白底图，跳过主图"); return; }
        String white = localizeWhite(whiteImages.get(0));
        if (white == null) { log.info("step1 白底图无法本地化，跳过主图"); return; }
        File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), "flow1-" + System.nanoTime());
        tmpOut.mkdirs();

        // M18：品类主体一致性约束/禁止项（从品类库按 category 冒泡查找，回退全局默认）+ auto 比例按白底图推断。
        String subjectLock = lyImageGen.ecSubjectLock(ctx.getCategory());
        String negative = lyImageGen.ecNegative(ctx.getCategory());
        String aspect = resolveAutoAspect(mainAspect, white);   // R3：auto→按白底图真实宽高吸附
        // M19：细杆/框架类品类（架类/挂钩）——主图强制正面系 + 白底图强锁结构，防旋转臆造变形。
        boolean structLock = isStructuralRigidCategory(ctx.getCategory());
        boolean isShower = isShowerCategory(ctx.getCategory());   // #1 花洒出水物理约束用
        final String fStyleReq = styleReq;
        log.info("主图组装: aspect={}, subjectLock={}字, negative={}字, style={}", aspect,
                subjectLock.length(), negative.length(), styleReq == null ? "" : styleReq);

        // M11：视觉分析白底图 → 产品专属多段 prompt。8c：抽成 analyzeMainSegPrompts 供 step1/step-all 共用(行为不变)。
        MainAnalysis ma = analyzeMainSegPrompts(ctx, white, mainTotal, customRequest);
        List<String> segPrompts = ma.segPrompts();
        boolean fromLib = ma.fromLib();
        String seriesPlan = ma.seriesPlan();
        final String fSeriesPlan = seriesPlan;
        final boolean fFromLib = fromLib;   // 供 2~N 并发 lambda 用
        final List<List<String>> fLibSell = ma.libSellPointCandidates();   // 0a卖点侧:每张按构图tags过滤的候选词(空=走原逻辑)
        final String fHiConv = ma.hiConvHeadline();          // 首图高转化整句

        // B1：重新生成前清空旧主图，实现"覆盖而非追加"（重复点/一键重生都靠这里）。
        synchronized (ctx) { ctx.getVisual().getMainImages().clear(); }
        contextService.save(ctx);

        // M14 并发：首图串行定基调（2~N 参考它），第 2~N 张并发生成（限流 GEN_CONC）。
        // 结果按 index 收集保序（主图顺序=详情配对顺序，不能靠 add 顺序）。
        String[] keys = new String[mainTotal];
        // 8d 流式：预填 mainTotal 个 null 占位,每张完成即按 index 写槽位+save,前端轮询逐张可见(不再等全部齐)。
        //   保序靠固定槽位;前端渲染跳过 null/空。末尾统一 compact 掉未出的 null。
        synchronized (ctx) {
            List<String> mi = ctx.getVisual().getMainImages();
            mi.clear();
            for (int i = 0; i < mainTotal; i++) mi.add(null);
        }

        // Phase 1：首图串行（i=0）——出来后作 firstRef 供 2~N 参考
        String firstRef = null;
        {
            task.setCurrentProduct("主图 1/" + mainTotal);
            String out = new File(tmpOut, "main-0.jpg").getAbsolutePath();
            String base = !segPrompts.isEmpty() ? segPrompts.get(0) : buildMainPrompt(ctx, 1, fSeriesPlan);
            String prompt = buildSeriesPrompt(base, 1, mainTotal, fSeriesPlan, subjectLock, negative, fStyleReq, true, structLock, isShower, fromLib, sellPointFor(0, fLibSell, fHiConv));
            if (genWithRetry(prompt, List.of(white), white, out, aspect, 2)) {
                keys[0] = uploadIfCos(out);
                firstRef = localizeWhite(keys[0]);
                streamMainSlot(ctx, 0, keys[0]);   // 首图立刻写槽位+save,第1张即可见
                task.incrementSuccess();
            } else {
                // P0-A：单张失败要可见（原来静默），前端能看到"某张没出"
                task.addResult(Map.of("message", "主图 #1 生成失败"));
                log.warn("主图 #1(首图) 生成失败");
            }
            task.incrementProgress();
        }

        // Phase 2：第 2~N 张并发（refs=白底图+首图，双锚定）；首图失败则降级仅用白底图
        final String fFirstRef = firstRef;
        List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();
        for (int i = 1; i < mainTotal; i++) {
            final int idx = i;
            futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    if (task.isCancelled()) return; // #15 已停止：跳过剩余主图（finally 仍 incrementProgress）
                    GEN_CONC.acquire();
                    try {
                        if (task.isCancelled()) return;
                        task.setCurrentProduct("主图 " + (idx + 1) + "/" + mainTotal);
                        String out = new File(tmpOut, "main-" + idx + ".jpg").getAbsolutePath();
                        String base = idx < segPrompts.size() ? segPrompts.get(idx) : buildMainPrompt(ctx, idx + 1, fSeriesPlan);
                        String prompt = buildSeriesPrompt(base, idx + 1, mainTotal, fSeriesPlan, subjectLock, negative, fStyleReq, true, structLock, isShower, fFromLib, sellPointFor(idx, fLibSell, fHiConv));
                        List<String> refs = new ArrayList<>();
                        refs.add(white);
                        if (fFirstRef != null) refs.add(fFirstRef);
                        if (genWithRetry(prompt, refs, white, out, aspect, 2)) {
                            keys[idx] = uploadIfCos(out);
                            streamMainSlot(ctx, idx, keys[idx]);   // 8d:完成即写槽位+save,前端逐张可见
                            task.incrementSuccess();
                        } else {
                            task.addResult(Map.of("message", "主图 #" + (idx + 1) + " 生成失败"));
                            log.warn("主图 #{} 生成失败(重试用尽)", idx + 1);
                        }
                    } finally { GEN_CONC.release(); }
                } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                catch (Exception e) {
                    task.addResult(Map.of("message", "主图 #" + (idx + 1) + " 异常: " + e.getMessage()));
                    log.warn("主图 #{} 并发生成失败(跳过): {}", idx + 1, e.getMessage());
                }
                finally { task.incrementProgress(); }
            }, imageGen.getExecutor()));
        }
        java.util.concurrent.CompletableFuture.allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0])).join();

        // 8d:各张已流式写入槽位。这里 compact 掉未出的 null 占位(失败/取消的),保序不变。
        int okCount = 0;
        synchronized (ctx) {
            List<String> mi = ctx.getVisual().getMainImages();
            mi.removeIf(java.util.Objects::isNull);
            okCount = mi.size();
        }
        contextService.save(ctx);
        // 诊断：存主图后打印 contextId + 主图数，便于测试后从日志直接定位该 context 是否存住图。
        log.info("[诊断] step1 存主图完成 contextId={} 主图数={}", ctx.getId(), ctx.getVisual().getMainImages().size());
        // P0-A：有白底图却一张主图都没出 = 真失败，必须抛出让 step1 置 task=error，
        // 而不是静默标 done 让前端误以为成功（"图没生成还假装完成"的黑洞根因）。
        if (okCount == 0) {
            throw new RuntimeException("主图全部生成失败（共 " + mainTotal + " 张，成功 0 张）——请查生图服务返回");
        }
        log.info("主图生成完成：{}/{} 张成功", okCount, mainTotal);
    }

    /**
     * 8c：主图分析结果(库/GPT 现编产出的多段 prompt + 是否命中库 + 全局总分析)，供 step1/step-all 共用。
     * 0a卖点侧：库命中时附带卖点库产物——libSellPoints(每张一个跨组不同卖点,防同质化) + hiConvHeadline(首图高转化整句)。
     * 库未命中(GPT现编)时 libSellPoints 为空,卖点仍由 GPT 现编/seriesPlan 分配(原逻辑)。
     */
    // 07.31: libSellPoints 由"每张固定分配1个词"改为"每张按该构图tags过滤后的2-3个候选词"，
    // 交给 buildSeriesPrompt 里的 AI 在候选范围内挑一个最贴合画面场景的、允许改写措辞——见 docs/卖点画面匹配修复方案.md。
    private record MainAnalysis(List<String> segPrompts, boolean fromLib, String seriesPlan,
                                List<List<String>> libSellPointCandidates, String hiConvHeadline) {}

    /**
     * 8c：主图多段 prompt 分析(从 genAllMains 原样抽出,行为不变)。
     * 先查【主图构图库】(0a 防同质化,库为主),未命中才走 GPT 看白底图现编分析。
     * @param white 已本地化的首张白底图路径  @param mainTotal 主图张数  @param customRequest 手输生图要求(可空)
     */
    private MainAnalysis analyzeMainSegPrompts(ProductContext ctx, String white, int mainTotal, String customRequest) {
        List<String> segPrompts = new ArrayList<>();
        boolean fromLib = false;   // 主图构图库是否命中(命中则 buildSeriesPrompt 弱化连贯性+跳角度约束)
        String seriesPlan = "";   // 07.10#1 保留【总分析/系列文案规划】作全局共享上下文(原来被丢弃)
        List<List<String>> compTags = List.of();   // 07.31: 每套命中构图的 tags(值取自卖点库分组名),供下面卖点候选按标签过滤
        // 0a 防同质化：先查【主图构图库】(按品类取N套确定的优质构图,库为主+白底图锁主体)。
        //   命中→直接用库构图当每张 base prompt(不再让 GPT 看白底图现编,构图从"AI随机"变"人工筛过的库里随机",
        //   第1张也从库随机取而非AI默认正面)。未命中(该品类无库)→回退下方 GPT 现编分析。
        try {
            String skuHint = (ctx.getMainItem() == null ? "" : ctx.getMainItem());
            boolean hasFilter = skuHint.contains("滤芯") || detectFilterInPlans(ctx);
            List<com.gofu.cloud.service.lyimage.PromptTemplateService.CompositionPick> libComps =
                    templateService.pickMainCompositionsDetailed(ctx.getCategory(), skuHint, mainTotal, hasFilter, ctx.getId());
            if (!libComps.isEmpty()) {
                for (var pick : libComps) segPrompts.add(pick.prompt());
                compTags = libComps.stream().map(com.gofu.cloud.service.lyimage.PromptTemplateService.CompositionPick::tags).toList();
                fromLib = true;   // 库命中:buildSeriesPrompt 据此弱化系列连贯性+跳过角度约束,让库构图差异化真正落地(防同质化)
                log.info("0a 主图构图库命中 {} 套构图(品类={}, 带滤芯={}) → 用库构图,跳过AI现编", libComps.size(), ctx.getCategory(), hasFilter);
            }
        } catch (Exception e) { log.warn("0a 主图构图库查询失败(回退AI现编): {}", e.getMessage()); }
        // 库未命中(该品类无构图库)才走 GPT 看白底图现编分析。
        if (segPrompts.isEmpty()) try {
            String req = (customRequest != null && !customRequest.isBlank()) ? customRequest : autoCustomRequest(ctx);
            // A3 跨次防同质化：每次生图注入一个随机【构图母题种子】——打乱6种机位母题分配到各张图的起始顺序。
            // 人工流程"再生一套覆盖原来"时，首图(最关键)及各张的机位/构图母题与上一套不同，而非只换背景色。
            // (组内差异化由 custom-analysis-user.txt 规则3b保证；这里解决的是跨次重生的雷同。)
            req = req + "\n\n" + buildCompositionSeed(mainTotal);
            // 07.09#3 主图带画面卖点文案(withText=true)：羽刃主图有卖点标题/标签，本项目默认开启，自动化减人工。
            String raw = imageGen.analyzeCustomImagePrompts(req, List.of(new File(white)), mainTotal, true);
            // 返回：1段【总分析】+ N段图 prompt，--- 分隔。
            String[] parts = raw.split("(?m)^\\s*-{3,}\\s*$");
            // 07.10#1 保留首段【总分析】(含【系列文案规划】全局卖点分配表)，作共享上下文附加进每张 prompt。
            if (parts.length > 1) seriesPlan = parts[0].trim();
            for (int i = 1; i < parts.length; i++) {   // 每张图的单段 prompt
                String p = parts[i].trim();
                if (!p.isBlank()) segPrompts.add(p);
            }
            // M19-A1：段数<图数常因 LLM 漏写 --- 分隔符（把多张方案挤在一段里）导致降级。
            // 兜底按【第 N 张方案】标题重新切分，把段数补到接近图数，尽量不触发降级。
            if (segPrompts.size() < mainTotal) {
                List<String> reSplit = splitByPlanHeader(raw);
                if (reSplit.size() > segPrompts.size()) {
                    log.info("M19-A1 段数不足({}<{}), 按【第N张方案】标题重解析得 {} 段",
                            segPrompts.size(), mainTotal, reSplit.size());
                    segPrompts.clear();
                    segPrompts.addAll(reSplit);
                }
            }
            log.info("M11 自定义分析出 {} 段主图提示词，全局文案分配上下文长度 {}", segPrompts.size(), seriesPlan.length());
        } catch (Exception e) {
            log.warn("M11 自定义分析失败，降级静态模板: {}", e.getMessage());
        }
        // 0a 卖点侧防同质化：库命中构图时，为每张按其构图 tags 过滤出2-3个候选卖点词(不再固定分配1个)，
        //   首图另抽一句高转化整句(运营精选主标题)。候选池已按tags收窄到语义相关分组，
        //   交 buildSeriesPrompt 里的 AI 在候选内挑一个最贴合本张画面场景的、允许改写措辞——
        //   解决"选错方向"(卖点库与构图库各自独立随机导致语义错配)，见 docs/卖点画面匹配修复方案.md。
        //   库未命中(GPT现编)时不抽，卖点仍由 GPT 现编/seriesPlan 分配(原逻辑不变)。
        List<List<String>> libSellPointCandidates = List.of();
        String hiConvHeadline = "";
        if (fromLib) {
            try {
                String skuHint = (ctx.getMainItem() == null ? "" : ctx.getMainItem());
                List<List<String>> cands = new ArrayList<>();
                for (int i = 0; i < segPrompts.size(); i++) {
                    List<String> tags = i < compTags.size() ? compTags.get(i) : List.of();
                    cands.add(templateService.pickSellPointCandidates(ctx.getCategory(), skuHint, tags, 3));
                }
                libSellPointCandidates = cands;
                hiConvHeadline = templateService.pickHiConvHeadline(ctx.getCategory());
                log.info("0a 卖点库按构图标签过滤候选(品类={}) 各张候选数={} 首图高转化句=[{}] → 注入画面文案,防卖点画面错配",
                        ctx.getCategory(), cands.stream().map(List::size).toList(), hiConvHeadline);
            } catch (Exception e) { log.warn("0a 卖点库抽取失败(回退GPT现编卖点): {}", e.getMessage()); }
        }
        return new MainAnalysis(segPrompts, fromLib, seriesPlan, libSellPointCandidates, hiConvHeadline);
    }

    /**
     * 8d 流式:把第 idx 张主图 key 写进预分配的槽位并 save,让前端轮询逐张拿到(不必等全部生成完)。
     * mainImages 已在 genAllMains 开头预填 mainTotal 个 null;这里按 index 定位覆盖,保序。
     */
    private void streamMainSlot(ProductContext ctx, int idx, String key) {
        if (key == null) return;
        try {
            synchronized (ctx) {
                List<String> mi = ctx.getVisual().getMainImages();
                if (idx >= 0 && idx < mi.size()) mi.set(idx, key);
                else mi.add(key);
                contextService.save(ctx);
            }
        } catch (Exception e) {
            log.warn("[8d流式] 写主图槽位 {} 失败(不阻断): {}", idx, e.getMessage());
        }
    }

    /** 8d 流式:详情图逐张写槽位+save(同 streamMainSlot,detailImages 已预填 null 占位)。 */
    private void streamDetailSlot(ProductContext ctx, int idx, String key) {
        if (key == null) return;
        try {
            synchronized (ctx) {
                List<String> di = ctx.getVisual().getDetailImages();
                if (idx >= 0 && idx < di.size()) di.set(idx, key);
                else di.add(key);
                contextService.save(ctx);
            }
        } catch (Exception e) {
            log.warn("[8d流式] 写详情槽位 {} 失败(不阻断): {}", idx, e.getMessage());
        }
    }

    /**
     * 开品模式流式:概念白底图逐张写槽位+save（同 streamMainSlot，conceptImages 已预填 null 占位）。
     * 单独一份而非复用 streamMainSlot：开品产物是设计提案，绝不能混进电商主图链(mainImages)。
     */
    private void streamConceptSlot(ProductContext ctx, int idx, String key) {
        if (key == null) return;
        try {
            synchronized (ctx) {
                List<String> ci = ctx.getVisual().getConceptImages();
                if (idx >= 0 && idx < ci.size()) ci.set(idx, key);
                else ci.add(key);
                contextService.save(ctx);
            }
        } catch (Exception e) {
            log.warn("[开品流式] 写概念图槽位 {} 失败(不阻断): {}", idx, e.getMessage());
        }
    }

    /** 8d 流式:SKU 图 item 自身已隔离(setImgDir),完成即 save 让前端逐个显示。 */
    private void streamSkuSave(ProductContext ctx) {
        try { synchronized (ctx) { contextService.save(ctx); } }
        catch (Exception e) { log.warn("[8d流式] SKU save 失败(不阻断): {}", e.getMessage()); }
    }

    /** 自动生成"生图要求"（M11：零人工——按品类/卖点/主件名拼一句喂给视觉分析）。 */
    /** 0a：该商品方案里是否带滤芯配件(花洒喷头才据此纳入滤芯构图)。看方案 items 的名称/型号/配件码含"滤芯"。 */
    private boolean detectFilterInPlans(ProductContext ctx) {
        try {
            if (ctx.getStructure() == null || ctx.getStructure().getPlans() == null) return false;
            for (var p : ctx.getStructure().getPlans()) {
                if (p.getItems() == null) continue;
                for (var it : p.getItems()) {
                    String s = (it.getName() == null ? "" : it.getName()) + " "
                             + (it.getSpec2() == null ? "" : it.getSpec2());
                    if (s.contains("滤芯")) return true;
                    if (it.getAccParts() != null)
                        for (var ap : it.getAccParts())
                            if (ap.getCode() != null && ap.getCode().contains("滤芯")) return true;
                }
            }
        } catch (Exception ignore) {}
        return false;
    }

    private String autoCustomRequest(ProductContext ctx) {
        String cat = ctx.getCategory() == null ? "" : ctx.getCategory();
        String leaf = cat.contains(">") ? cat.substring(cat.lastIndexOf('>') + 1).trim() : cat;
        String pts = ctx.getVisual().getSellingPoints().isEmpty()
                ? "" : "核心卖点：" + String.join("、", ctx.getVisual().getSellingPoints()) + "。";
        String main = ctx.getMainItem() == null ? "" : ctx.getMainItem();
        return "为【" + leaf + "】" + (main.isBlank() ? "" : "（" + main + "）")
                + "生成一组电商营销主图，突出产品真实外观与质感。" + pts
                + "多角度差异化拍摄，风格统一、高级、干净，适合拼多多主图。";
    }

    /** 6 种构图母题(与 custom-analysis-user.txt 规则3b 同源)，供跨次防同质化随机指派。 */
    private static final String[] COMPOSITION_MOTIFS = {
            "正面平视全身主图(产品占2/3居中)", "俯视45度桌面场景图(带道具环境)",
            "侧面3/4角度特写(突出厚度/层次/材质)", "局部细节微距(关键结构/工艺/接口放大)",
            "使用场景图(实际摆放环境/使用中状态)", "仰视或低角度气势图(突出体量/高度)"
    };

    /**
     * A3 跨次防同质化种子：每次生图随机打乱 6 种构图母题的指派顺序，明确要求【第1张主图】用随机选中的母题，
     * 使"再生一套覆盖原来"时首图机位/构图与上一套不同（而非只换背景色）。返回一段追加进分析 request 的指令。
     */
    private String buildCompositionSeed(int mainTotal) {
        List<String> motifs = new ArrayList<>(Arrays.asList(COMPOSITION_MOTIFS));
        Collections.shuffle(motifs, styleRandom);
        int n = Math.min(mainTotal, motifs.size());
        StringBuilder sb = new StringBuilder("【本次构图母题指派·必须遵守(每次重生都不同,防跨次同质化)】\n");
        sb.append("请把下列机位母题按顺序分配给第 1..N 张主图，第1张主图务必用第一个母题，不得雷同上一次：\n");
        for (int i = 0; i < n; i++) sb.append("第").append(i + 1).append("张 → ").append(motifs.get(i)).append("\n");
        return sb.toString();
    }

    /**
     * 开品模式·工业设计观察视角序列（08.03 改）。
     *
     * <p>原来复用主图的 {@link #COMPOSITION_MOTIFS}（营销构图母题：场景氛围/情绪/景别），但开品的目的是
     * <b>开发新产品</b>——要的是看清造型与结构细节的<b>设计提案图</b>，不是卖货氛围图。营销母题会引入
     * 场景道具和情绪光影，反而遮挡结构。
     *
     * <p>改为固定的多视角序列（不洗牌）：同一个设计从不同角度看，才能判断要不要打样。
     * 顺序固定的理由——设计评审需要"第1张永远是正面"这种可预期的对照关系，
     * 洗牌反而让跨次对比同一设计变困难（与主图防同质化的诉求正好相反）。
     *
     * @param idx   第几张（0-based）
     * @param total 本次共几张
     */
    private static String kaipinViewHint(int idx, int total) {
        String dir = KAIPIN_DESIGN_DIRECTIONS[idx % KAIPIN_DESIGN_DIRECTIONS.length];
        return "\n\n【本张的设计方向·第 " + (idx + 1) + "/" + total + " 个方案】" + dir
             + "\n这 " + total + " 张是 " + total + " 个**互不相同的设计方案**，供人挑选——"
             + "本张要拿出一个**明显区别于其它方案**的外观：造型语言、比例关系、分件方式、配色搭配都可以大胆不同，"
             + "不要保守地只做微调，也不要与其它方案趋同。"
             + "\n【视角固定】所有方案统一用**正面平视**（产品正对镜头、无透视变形、完整入画）——"
             + "同一个角度才便于横向比较不同方案；不要换成侧视/俯视/特写。";
    }

    /**
     * 把图缩到长边 512px 存成 jpg（失败/本来就小于512 则原路径返回）。
     *
     * <p>⚠️ 08.04 起**已无调用方**：开品原来用它预缩贴纸/产品B，但实测证明预缩是超时的原因
     * （小图让 gpt-image-2 上采样重建，更慢更容易超时，见 genKaipinImages 内的对照数据）。
     * 暂留此方法不删——万一后续遇到"上游对超大图报 413/拒收"再启用，届时应带上尺寸下限。
     */
    @SuppressWarnings("unused")
    private String shrinkTo512(String path, File tmpOut, String prefix) {
        File src = new File(path);
        try {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(src);
            if (img == null || (img.getWidth() <= 512 && img.getHeight() <= 512)) return path;
            double scale = 512.0 / Math.max(img.getWidth(), img.getHeight());
            int sw = (int) (img.getWidth() * scale), sh = (int) (img.getHeight() * scale);
            java.awt.image.BufferedImage small = new java.awt.image.BufferedImage(sw, sh, java.awt.image.BufferedImage.TYPE_3BYTE_BGR);
            java.awt.Graphics2D g = small.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, sw, sh, null);
            g.dispose();
            File smallFile = File.createTempFile(prefix, ".jpg", tmpOut);
            javax.imageio.ImageIO.write(small, "jpeg", smallFile);
            log.info("[开品生图] 参考图缩小 {}x{} -> {}x{} ({})", img.getWidth(), img.getHeight(), sw, sh, smallFile.getName());
            return smallFile.getAbsolutePath();
        } catch (Exception e) {
            log.warn("[开品生图] 缩图失败，使用原图: {}", e.getMessage());
            return path;
        }
    }

    /**
     * 开品 prompt 的共用尾巴：白底 / 结构清晰 / 无营销元素。两种碰撞方式（贴纸、产品B）都要。
     * 与前端 Kaipin.vue buildGenPrompt() 的措辞保持一致，改一处要同步另一处。
     */
    private static final String KAIPIN_WHITE_BG_TAIL =
            "\n【背景】纯白背景(#FFFFFF)，干净无场景、无道具、无装饰、无文字、无水印、无logo；"
          + "产品下方只允许极轻微的接触阴影，不要投射到背景上形成明显影子。"
          + "\n【主体】产品完整入画、居中、不裁切、不遮挡；造型轮廓、结构分件、接缝、开孔、"
          + "连接方式都要清晰可辨（这张图是用来判断能不能打样的，结构看不清就没有价值）。"
          + "\n【光照】均匀柔和的产品摄影布光，不要强对比戏剧光、不要彩色环境光染色，真实还原材质与颜色。"
          + "\n【禁止】禁止任何营销文案、卖点标签、促销元素、边框、拼贴、多格排版；禁止出现人物或手部。";

    /**
     * 08.05：开品的**创新底线**——同品类、同功能，但外观要大改。两套主体锁共用。
     *
     * <p>用户 08.05 定的边界：「还是同一个品类，但是外观上要创新」。所以这段既要**放开外观**，
     * 也要**守住品类**——不能创新到跑成另一个品类的东西（锅盖架变成台灯就没法打样了）。
     *
     * <p>与上新链正好相反：那边是"1:1 复刻白底图这款实物"（忠于已有商品，改了算虚假宣传）；
     * 开品是"照着这款去想一款新的"（忠于品类与功能，不改就没有开品的意义）。
     * 曾把上新链那套一致性约束套到开品上，是把生产约束用在了设计探索上（见 kaipinViewHint 注释）。
     */
    static final String KAIPIN_INNOVATE_CLAUSE =
            "\n【这是开品·要的是创新不是复刻】第一张图只用来确定**品类、功能与使用场景**"
          + "（要设计的仍是同一类产品，能解决同样的问题、装同样的东西、用在同样的地方）；"
          + "它的**外观不必保留**——造型轮廓、比例关系、分件与结构方式、配色、材质、装饰细节都应当"
          + "**大胆重新设计**，做出一眼看得出是新款的东西。"
          + "\n严禁把第一张图原样描一遍或只做细微调整（换个颜色、挪个圆角不算创新）；"
          + "但也不要脱离品类——不能设计成另一类产品，功能结构必须仍然成立、能真实使用。";

    /**
     * 有迪士尼贴纸时的**主体锁头段**（不含共用尾巴）。
     * 08.04 D-1 拆出 HEAD：为了能在"主体锁"与"共用尾巴"之间插入用户的分析卡
     * （见 {@link #KAIPIN_DESIGN_NOTE_HEAD}）。拼回原样即 {@link #KAIPIN_WHITE_BG_PROMPT}。
     */
    static final String KAIPIN_WHITE_BG_PROMPT_HEAD =
            "参考第一张图片这款产品，设计一款**同品类的全新产品**，并把【第二张】迪士尼参考图案的"
          + "造型语言与图案元素融进它的外观，产出一张【新款产品设计提案白底图】。"
          + KAIPIN_INNOVATE_CLAUSE;

    /** 有迪士尼贴纸时：把 IP 的造型语言与图案融进产品外观。 */
    static final String KAIPIN_WHITE_BG_PROMPT = KAIPIN_WHITE_BG_PROMPT_HEAD + KAIPIN_WHITE_BG_TAIL;

    /**
     * 08.04 D-1：用户手改过的【外观设计分析卡】。这是开品模式里**唯一承载用户设计意图**的文本
     * （`kpStore.fields` 各字段换行拼成），最该被模型当真。
     *
     * <p>⚠ 修的是前端那份的两个缺陷（`Kaipin.vue:229`）：
     * <ul>
     *   <li><b>位置</b>：原来挂在整串 prompt 的**最末尾**（`head + WHITE_BG_TAIL + 【外观设计参考】card`），
     *       是权威最低位。按 08.02 实测结论（位置 > 措辞），末尾的文字压不住前面已建立的印象——
     *       这很可能就是"改了分析卡但出图不体现"的真因。现在提到主体锁之后、共用尾巴之前。</li>
     *   <li><b>截断</b>：原来 `card.substring(0, 200)` 硬砍 200 字。多字段的卡装不下，后面字段
     *       直接丢，且会把某个字段砍成半句。现在按**字段**截（保完整字段，不砍半句），
     *       上限放宽到 {@link #KAIPIN_NOTE_MAX} 字。</li>
     * </ul>
     */
    // 08.05 改措辞：原写"以下是本次要实现的设计意图，优先级高于下方通用要求"——这话与开品的创新
    //   方向打架。分析卡是**分析产品A得来的**（主色调/辅色/风格标签描述的是 A 现有的样子），
    //   标成"要实现的设计意图"等于在说"照 A 的颜色和风格画"，恰好抵消上面那段"外观不必保留"。
    //   但也不能不给——用户会手改这张卡，改动的部分正是他要的新设计。
    //   故如实交代它的双重身份：既是 A 的现状记录、也是用户改过之处的设计诉求，
    //   并明确"与创新要求冲突时以创新为准"（用户手改的字段自然会与 A 的原值不同，模型按新值走）。
    static final String KAIPIN_DESIGN_NOTE_HEAD =
            "\n【设计参考卡·用户可能已按新设计意图修改过】以下是对第一张图那款产品的外观分析，"
          + "**用户可能已经手动改写了其中的字段来表达他想要的新设计**（例如把主色调改成另一种颜色、"
          + "把风格标签改成另一种风格）。请这样用它：\n"
          + "· 凡是描述**目标形态/颜色/风格/材质/结构**的内容，按它执行——那是本次要做出来的东西；\n"
          + "· 但**不要**把它当成「必须保持与第一张图一致」的理由：本次是开品，外观本就该大改；\n"
          + "· 与上面【这是开品·要的是创新不是复刻】冲突时，**以创新要求为准**。\n";

    /** 分析卡注入上限（字符）。按字段边界截断，宁可少一个字段也不砍半句。 */
    static final int KAIPIN_NOTE_MAX = 1200;

    /**
     * 按**字段边界**截断分析卡：逐行累加，加不下的整行丢掉，不产生半句。
     * 原前端 `substring(0,200)` 会把字段砍成半句（如"材质：食品级硅胶+不锈"），
     * 模型读到断句反而更容易臆造。返回空串表示无可注入内容。
     */
    static String clampDesignNote(String note) {
        if (note == null || note.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : note.trim().split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            if (sb.length() + s.length() + 1 > KAIPIN_NOTE_MAX) break;   // 装不下就整行不要
            if (sb.length() > 0) sb.append('\n');
            sb.append(s);
        }
        return sb.toString();
    }

    /**
     * 08.04 D-2/D-3：开品 prompt 组装的**唯一实现**。抽成静态纯函数，为的是
     * {@code kaipinGenerate}（生产）与离线 prompt 台（PromptLab，test 源集）调**同一份**——
     * 前端另写一份 buildGenPrompt 的下场就是漂移出三处（见 KAIPIN_DESIGN_NOTE_HEAD）。
     *
     * <p>段序按权威降序：① 主体锁 → ② 分析卡（用户设计意图）→ ③ 共用尾巴（通用要求）。
     * "第三张图的用途"不在此处——它取决于真实输入张数，见 {@link #insertThirdRefClause}。
     *
     * @param hasTag     是否用迪士尼贴纸（决定主体锁用哪套）
     * @param designNote 已过 {@link #clampDesignNote} 的分析卡；空串则不注入
     */
    static String buildKaipinPrompt(boolean hasTag, String designNote) {
        StringBuilder sb = new StringBuilder(hasTag ? KAIPIN_WHITE_BG_PROMPT_HEAD : KAIPIN_COLLIDE_PROMPT_HEAD);
        if (designNote != null && !designNote.isEmpty())
            sb.append(KAIPIN_DESIGN_NOTE_HEAD).append(designNote);
        sb.append(KAIPIN_DIRECTION_SLOT);   // 占位：由 kaipinViewHint 的产物替换（本张设计方向）
        sb.append(KAIPIN_WHITE_BG_TAIL);
        return sb.toString();
    }

    /**
     * 【本张的设计方向】的插入位置占位符。
     *
     * <p>08.05：原来把设计方向**追加在整串最末尾**（通用要求之后）。但它是 N 张之间
     * <b>唯一的差异来源</b>——按 08.02 实测结论（位置 > 措辞），差异化指令排在通用要求
     * （背景/主体/光照/禁止）后面，权威低于那些每张都一样的话，很可能出来的 N 张仍然雷同。
     * 现在把它插在"创新宣言 + 分析卡"之后、共用尾巴之前。
     */
    static final String KAIPIN_DIRECTION_SLOT = "{{KAIPIN_DIRECTION}}";

    /**
     * 把本张的设计方向填进 {@link #KAIPIN_DIRECTION_SLOT}。占位符缺失（如直连 API 传了
     * 自定义 prompt）时退回追加到末尾——宁可位置不佳，也不能丢掉这张的差异化方向。
     */
    static String fillDirection(String prompt, String direction) {
        if (prompt == null) return direction;
        if (prompt.contains(KAIPIN_DIRECTION_SLOT)) return prompt.replace(KAIPIN_DIRECTION_SLOT, direction);
        return prompt + direction;
    }

    /**
     * 把"第三张图的用途"插到**共用尾巴之前**（而不是追加到整串最末尾）。
     *
     * <p>08.04：原来是 {@code prompt + KAIPIN_THIRD_REF_CLAUSE}，落在【禁止】之后的最末尾。
     * 而前端那份是插在 tail **之前**——同一段文字两个位置，正是前后端漂移的一处。
     * 按 08.02 实测结论（位置 > 措辞），"这第三张图是什么"属于交代输入构成，
     * 应紧跟主体锁一侧，不该排在通用禁止项后面。
     *
     * <p>找不到尾巴锚点（如直连 API 传了自定义 prompt）就退回追加，宁可位置不佳也不能丢这段说明——
     * 丢了会让模型把产品B也当贴纸素材画进去。
     */
    static String insertThirdRefClause(String prompt) {
        if (prompt == null || prompt.isEmpty()) return KAIPIN_THIRD_REF_CLAUSE;
        int at = prompt.indexOf(KAIPIN_WHITE_BG_TAIL);
        if (at < 0) return prompt + KAIPIN_THIRD_REF_CLAUSE;
        return prompt.substring(0, at) + KAIPIN_THIRD_REF_CLAUSE + prompt.substring(at);
    }

    /**
     * 贴纸 + 产品B 同时存在时补上：说明第三张图的角色。
     * 不补的话，"将后续迪士尼参考图案…"会把第三张(产品B)也当成贴纸素材一起画进去。
     */
    static final String KAIPIN_THIRD_REF_CLAUSE =
            "\n【第三张图的用途】第三张图是另一款产品，仅作**造型语言参考**（只取其造型手法、"
          + "曲线走势、比例关系、结构语汇），不要把它的产品原样画出来、也不要与主体并排摆放。";

    /**
     * 无贴纸、只有产品B时：两款产品**碰撞**出新设计——这是开品模式的原始设计意图。
     * 关键是讲清两张图各自的角色，否则模型会把第二张也当成要画的产品，出成"两个产品摆一起"。
     */
    static final String KAIPIN_COLLIDE_PROMPT_HEAD =
            "以第一张图片确定【品类与功能】（要设计的是同一类产品、解决同样的使用需求），"
          + "第二张图片仅作【造型语言参考】（只取它的造型手法、曲线走势、比例关系、体块与结构语汇、材质气质），"
          + "把两者碰撞融合，设计出一款【全新产品】，产出它的设计提案白底图。"
          + "\n【重要】不要把第二张图的产品原样画出来、也不要把两个产品并排摆在一起——"
          + "最终画面里只有**一款**新产品。"
          + KAIPIN_INNOVATE_CLAUSE;

    /** 无贴纸、只有产品B时的完整 prompt（HEAD + 共用尾巴）。 */
    static final String KAIPIN_COLLIDE_PROMPT = KAIPIN_COLLIDE_PROMPT_HEAD + KAIPIN_WHITE_BG_TAIL;

    /**
     * 开品出 N 张 = **N 个不同的设计方案**（08.05 改）。变化的是造型方向，视角固定成正面平视——
     * 同一个角度才好横向比方案；换角度反而让"这是两个设计还是同一个换角度"分不清。
     *
     * <p>每条只给**造型探索方向**，不指定具体形态（指定了就成了我在替设计师做决定）。
     * N > 方向数时循环复用，靠模型随机性产生同方向内的差异。
     */
    private static final String[] KAIPIN_DESIGN_DIRECTIONS = {
        "整体轮廓走**极简几何**：用最少的线条与面完成功能，去掉一切非必要装饰，转折干净利落。",
        "整体轮廓走**圆润有机**：曲线主导、边角圆滑饱满，像被水流打磨过，亲和无攻击性。",
        "结构走**通透轻量**：大量镂空、细杆件、悬挑关系，视觉上轻盈到几乎消失，但受力仍合理。",
        "结构走**体块厚重**：饱满的实体感、扎实的底座、明确的重心，传达耐用与稳定。",
        "取**仿生**灵感：从动植物/自然形态（叶片、贝壳、骨骼、水滴、翅膀）借结构逻辑与曲线走势，不要做成卡通动物摆件。",
        "做**模块化/可变**：明确的分件与拼接逻辑，部件可拆可换可堆叠，接缝本身成为设计语言。",
        "强调**材质对撞**：两种质感（金属与木、哑光与透明、硬与软）在同一件产品上形成对比与分区。",
        "做**折面/棱线**语言：以折纸般的平面转折和清晰棱线塑形，面与面之间有明确的明暗交界。",
    };

    /**
     * 改图风格库（07.09#2，从羽刃 CUSTOM_IMAGE_STYLES 移植 9 种）。
     * key=前端 styleId；value=拼进分析 request 的风格约束（参与 Gemini 分析+生图，产品主体仍以白底图为准）。
     */
    private static final Map<String, String> STYLE_PROMPTS = new LinkedHashMap<>() {{
        put("original",      "【改图风格】以白底产品图为主体基准，不强行套用夸张风格；根据需求自然扩写场景、光影、材质和卖点表达，保持产品外形、颜色、结构细节高度一致。");
        put("tech-blue",     "【改图风格·科技蓝】画面采用蓝白科技感背景、冷色调高光、玻璃/金属质感平台和精密商业棚拍布光，突出智能、高端、理性、专业。");
        put("girl-pink",     "【改图风格·少女粉】画面采用柔和粉白色调、轻盈治愈氛围、圆润道具、细腻柔光和干净背景，突出亲和、精致、甜美但不过度幼稚。");
        put("premium-gray",  "【改图风格·高级灰】画面采用浅灰到炭灰的层次背景、克制留白、柔和阴影和高端商业摄影质感，突出品质、专业、耐看和高客单价感。");
        put("natural-green", "【改图风格·自然绿】画面采用低饱和植物绿、自然光、清爽生活方式场景、木质或石材细节，突出环保、健康、舒适和生活方式价值。");
        put("sunset-orange", "【改图风格·暖阳橙】画面采用暖橙夕阳光感、温暖渐变、柔和高光和长阴影，突出活力、温度、生活幸福感和情绪感染力。");
        put("khaki",         "【改图风格·卡其色】画面采用温暖土黄卡其色调、哑光质感背景和柔和自然光，突出自然耐看的户外生活感。");
        put("light-yellow",  "【改图风格·淡黄色】画面采用柔和浅黄渐变背景、清新明快光效，突出活泼亲切的清爽氛围。");
        put("beige",         "【改图风格·米黄色】画面采用奶油米白渐变、细腻柔光和温柔哑光背景，突出温暖高级的舒适质感。");
    }};
    private final java.util.Random styleRandom = new java.util.Random();

    /**
     * 解析前端 styleId → 风格约束文案。random/空 → 从 9 种里随机抽一种（整组统一），日志记录选中的风格。
     * 未知 id 回退 original。
     */
    private String resolveStylePrompt(Object styleIdRaw) {
        String id = styleIdRaw instanceof String s ? s.trim() : "";
        if (id.isEmpty() || "random".equals(id)) {
            List<String> keys = new ArrayList<>(STYLE_PROMPTS.keySet());
            id = keys.get(styleRandom.nextInt(keys.size()));
            log.info("07.09#2 改图风格 random → 选中 [{}]", id);
        }
        return STYLE_PROMPTS.getOrDefault(id, STYLE_PROMPTS.get("original"));
    }

    /** 交错第二步的异步任务表（M10：step2 改异步，规避同步长请求 300s 超时）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, GenerationTask> flowTasks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * M14 生图并发限流：线程池有 20，但生图并发度限到 8（对齐乐羽 CONC=8），
     * 避免打爆 gpt-image 中转站触发大面积 429。主图 2~N / 详情 / SKU 三条并发循环共用此闸门。
     */
    private static final int GEN_CONC_PERMITS = 8;
    private static final java.util.concurrent.Semaphore GEN_CONC = new java.util.concurrent.Semaphore(GEN_CONC_PERMITS);

    /**
     * 交错第二步（07.08重构：选定方案后才跑）。入参 {@code { contextId, planIndex, accWhiteImages?:[], genDetail?, genSku?, templateId? }}。
     * 主图已在 step1 出全；本步只对【选定方案 planIndex】生 SKU 图 + 配对详情图(每张主图转一张9:16)。
     * 立即返回 {@code {taskId,total}}，前端轮询 GET /api/flow/task/{taskId}。
     */
    @PostMapping("/step2")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> step2(@RequestBody Map<String, Object> body) {
        String contextId = (String) body.get("contextId");
        if (contextId == null || contextId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "contextId 不能为空"));
        }
        ProductContext ctx = contextService.findById(contextId);
        if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));

        boolean genDetail = !Boolean.FALSE.equals(body.get("genDetail"));
        boolean genSku = !Boolean.FALSE.equals(body.get("genSku"));
        // 第5项·缺SKU图自动补生：skuOnlyMissing=true 时只对方案里 imgDir 为空(没成品图)的 SKU 生图，
        // 已有图的跳过。用于导入流"逐个缺的补"——有现成成品图的不重生，只补缺的。
        boolean skuOnlyMissing = Boolean.TRUE.equals(body.get("skuOnlyMissing"));
        String templateId = body.get("templateId") instanceof String s && !s.isBlank() ? s : "sticker-leftcard";
        List<String> accWhiteRefs = body.get("accWhiteImages") instanceof List<?> l
                ? (List<String>) l : List.of();
        // 选定方案：前端传 planIndex，只对该方案生图（07.08 两段式，避免白生没选中方案的图）
        int planIndex = body.get("planIndex") instanceof Number n ? n.intValue() : ctx.getStructure().getSelectedPlanIndex();
        if (!ctx.getStructure().getPlans().isEmpty()) {
            planIndex = Math.min(Math.max(0, planIndex), ctx.getStructure().getPlans().size() - 1);
            ctx.getStructure().setSelectedPlanIndex(planIndex);
        }

        // 进度总数 = 配对详情(=已有主图张数) + 选定方案 SKU 数
        int mainImgCount = ctx.getVisual().getMainImages().size();
        int skuTotal = 0;
        if (genSku && !ctx.getStructure().getPlans().isEmpty()) {
            var planItems = ctx.getStructure().getPlans().get(planIndex).getItems();
            // skuOnlyMissing 时进度总数只算缺图的 SKU
            skuTotal = skuOnlyMissing
                    ? (int) planItems.stream().filter(it -> it.getImgDir() == null || it.getImgDir().isBlank()).count()
                    : planItems.size();
        }
        int total = (genDetail ? mainImgCount : 0) + skuTotal;

        String taskId = "flow2-" + System.nanoTime();
        GenerationTask task = new GenerationTask(taskId, total);
        task.setStatus("running");
        flowTasks.put(taskId, task);

        final boolean fGenDetail = genDetail, fGenSku = genSku, fSkuOnlyMissing = skuOnlyMissing;
        final String fTemplateId = templateId;
        final List<String> fAccRefs = accWhiteRefs;
        final int fPlanIndex = planIndex;
        imageGen.getExecutor().submit(() -> {
            try {
                runStep2(ctx, task, fGenDetail, fGenSku, fTemplateId, fAccRefs, fPlanIndex, fSkuOnlyMissing);
                ctx.setStage(FlowStage.SKU_DONE);
                contextService.save(ctx);
                task.setStatus("done");
            } catch (Exception e) {
                log.error("step2 异步编排失败: {}", e.getMessage(), e);
                task.addResult(Map.of("message", "step2 失败：" + e.getMessage()));
                task.setStatus("error");
            }
        });

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", taskId);
        resp.put("total", total);
        resp.put("contextId", ctx.getId());
        return ResponseEntity.ok(resp);
    }

    /**
     * 风格迁移（②，独立能力）：对当前商品**已有成品图**（主图+详情）做 image2image 换基调，
     * 保持产品/构图/文案不变，只换风格。换完覆盖回写 context.visual（能接着上新，A/A/B 方案）。
     * 入参 {@code {contextId, styleId}}；styleId 取自 STYLE_PROMPTS（tech-blue/girl-pink…）。
     * 复用：STYLE_PROMPTS + genWithRetry(图生图) + uploadIfCos + 异步任务 + /task 轮询。
     */
    @PostMapping("/style-transfer")
    public ResponseEntity<Map<String, Object>> styleTransfer(@RequestBody Map<String, Object> body) {
        String contextId = (String) body.get("contextId");
        if (contextId == null || contextId.isBlank())
            return ResponseEntity.badRequest().body(Map.of("error", "contextId 不能为空"));
        ProductContext ctx = contextService.findById(contextId);
        if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));

        String styleId = body.get("styleId") instanceof String s ? s.trim() : "";
        if (styleId.isBlank() || "random".equals(styleId))
            return ResponseEntity.badRequest().body(Map.of("error", "请指定具体风格 styleId（风格迁移不用随机）"));
        String stylePrompt = STYLE_PROMPTS.get(styleId);
        if (stylePrompt == null)
            return ResponseEntity.badRequest().body(Map.of("error", "未知风格 styleId=" + styleId));

        List<String> mains = new ArrayList<>(ctx.getVisual().getMainImages());
        List<String> details = new ArrayList<>(ctx.getVisual().getDetailImages());
        // #2c 修：风格迁移也覆盖 SKU 图——原来只换主图/详情，SKU 图没换、且用户再点"生成布局+主图"会
        // 清掉刚迁的主图。现在收集所有方案的 SKU item.imgDir 一并换风格，回写各 item，全套统一基调。
        List<com.gofu.shared.context.SkuItem> skuItems = new ArrayList<>();
        List<String> skuImgs = new ArrayList<>();
        if (ctx.getStructure() != null && ctx.getStructure().getPlans() != null) {
            for (var pl : ctx.getStructure().getPlans()) {
                if (pl.getItems() == null) continue;
                for (var it : pl.getItems()) {
                    if (it.getImgDir() != null && !it.getImgDir().isBlank()) {
                        skuItems.add(it);
                        skuImgs.add(it.getImgDir());
                    }
                }
            }
        }
        if (mains.isEmpty() && details.isEmpty() && skuImgs.isEmpty())
            return ResponseEntity.badRequest().body(Map.of("error", "当前商品没有成品图（主图/详情/SKU），无法做风格迁移"));

        String taskId = "style-" + System.nanoTime();
        GenerationTask task = new GenerationTask(taskId, mains.size() + details.size() + skuImgs.size());
        task.setStatus("running");
        flowTasks.put(taskId, task);
        File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), taskId);
        tmpOut.mkdirs();

        final String fStylePrompt = stylePrompt;
        imageGen.getExecutor().submit(() -> {
            try {
                // 换风格但保内容：成品图当唯一参考，prompt 强调只换基调、产品/构图/文案不动。
                String prompt = fStylePrompt + "\n\n【风格迁移·硬约束】这是对一张已完成的电商成品图换视觉基调："
                        + "产品主体的外形/颜色/结构、画面构图版式、已有的文案文字与位置，全部保持与所给原图一致，"
                        + "只改变背景色调、光影氛围、材质质感等风格层面；不得改动产品本身、不得挪动或改写文案、不得增删元素。";
                String[] newMains = transferList(mains, prompt, tmpOut, "st-main", task);
                String[] newDetails = transferList(details, prompt, tmpOut, "st-detail", task);
                String[] newSkus = transferList(skuImgs, prompt, tmpOut, "st-sku", task);
                // 覆盖回写（换风格后的图直接进 visual，能接着上新）。任一张失败则保留原图不动。
                synchronized (ctx) {
                    ctx.getVisual().getMainImages().clear();
                    for (int i = 0; i < newMains.length; i++)
                        ctx.getVisual().getMainImages().add(newMains[i] != null ? newMains[i] : mains.get(i));
                    ctx.getVisual().getDetailImages().clear();
                    for (int i = 0; i < newDetails.length; i++)
                        ctx.getVisual().getDetailImages().add(newDetails[i] != null ? newDetails[i] : details.get(i));
                    // SKU 图逐个回写各自 item（失败位保留原图）
                    for (int i = 0; i < newSkus.length; i++)
                        if (newSkus[i] != null) skuItems.get(i).setImgDir(newSkus[i]);
                }
                contextService.save(ctx);
                log.info("[风格迁移] contextId={} style={} 主图{}张 详情{}张 SKU{}张 完成", ctx.getId(), styleId, newMains.length, newDetails.length, newSkus.length);
                task.setStatus("done");
            } catch (Exception e) {
                log.error("风格迁移失败: {}", e.getMessage(), e);
                task.addResult(Map.of("type", "error", "message", "风格迁移失败：" + e.getMessage()));
                task.setStatus("error");
            }
        });

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", taskId);
        resp.put("total", mains.size() + details.size() + skuImgs.size());
        resp.put("contextId", ctx.getId());
        return ResponseEntity.ok(resp);
    }

    /** 对一组成品图逐张 image2image 换风格，按序号返回新 COS key（失败位为 null，调用方回退原图）。并发受 imageGen 执行器控制。 */
    private String[] transferList(List<String> imgs, String prompt, File tmpOut, String prefix, GenerationTask task) {
        String[] out = new String[imgs.size()];
        List<java.util.concurrent.CompletableFuture<Void>> fs = new ArrayList<>();
        for (int i = 0; i < imgs.size(); i++) {
            final int idx = i;
            fs.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    if (task.isCancelled()) return; // #15 已停止：跳过剩余换风格（finally 仍 incrementProgress）
                    String local = localizeWhite(imgs.get(idx));   // COS key/URL → 本地文件
                    if (local == null) return;
                    String outPath = new File(tmpOut, prefix + "-" + idx + ".jpg").getAbsolutePath();
                    task.setCurrentProduct("风格迁移 " + prefix + " " + (idx + 1));
                    if (genWithRetry(prompt, List.of(local), local, outPath, "auto", 2)) {
                        out[idx] = uploadIfCos(outPath);
                        task.incrementSuccess();
                    }
                } catch (Exception e) {
                    log.warn("风格迁移单张失败(保留原图) {}#{}: {}", prefix, idx, e.getMessage());
                } finally {
                    task.incrementProgress();
                }
            }, imageGen.getExecutor()));
        }
        java.util.concurrent.CompletableFuture.allOf(fs.toArray(new java.util.concurrent.CompletableFuture[0])).join();
        return out;
    }

    /**
     * 8c 交叉并行融合端点。专供"一键/不需人工选方案"路径(固定方案0)——主图/SKU/详情【交叉并行】,
     * 不必"全主图→全SKU→全详情"。手选方案仍走 step1+step2(SKU 依赖 planIndex,无法与主图交叉)。
     *
     * <p>时序:①布局(layout)与主图分析并起 → ②首图串行定基调 → ③首图一出即触发详情图0 →
     * ④主图2~N并发,每张完成 thenRun 链对应详情图 → ⑤SKU 等 layout就绪+首图refMain,即开生,与剩余主图/详情交叉。
     * <p>全程非阻塞 CompletableFuture 组合,仅最外层 join 一次(规避 executor 任务内部互等死锁)。
     * <p>入参 = step1 ∪ step2:{whiteImages,category,mainItem,skus,mainCount,mainAspect,customRequest,styleId,planCount,
     * accWhiteImages,templateId,genDetail,genSku}。立即返回 {taskId,total,contextId},前端轮询 /task/{id}。
     */
    @PostMapping("/step-all")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> stepAll(@RequestBody Map<String, Object> body) {
        try {
            ProductContext ctx = resolveContext(body);
            List<String> rawWhites = (List<String>) body.getOrDefault("whiteImages", List.of());
            List<String> localWhites = new ArrayList<>();
            for (String w : rawWhites) {
                if (w == null || w.isBlank()) continue;
                if (w.startsWith("data:")) {
                    String local = localizeWhite(w);
                    if (local != null) localWhites.add(local);
                    else log.warn("[step-all] 白底图 data URL 本地化失败，已丢弃");
                } else localWhites.add(w);
            }
            ctx.getVisual().getWhiteImages().clear();
            ctx.getVisual().getWhiteImages().addAll(localWhites);
            contextService.save(ctx);

            int mainTotal = body.get("mainCount") instanceof Number n ? Math.max(1, n.intValue()) : 6;
            String mainAspect = normalizeAspect(body.get("mainAspect"));
            String customRequest = body.get("customRequest") instanceof String s ? s.trim() : "";
            String styleReq = resolveStylePrompt(body.get("styleId"));
            if (!styleReq.isBlank()) customRequest = (customRequest + "\n" + styleReq).trim();
            boolean genDetail = !Boolean.FALSE.equals(body.get("genDetail"));
            boolean genSku = !Boolean.FALSE.equals(body.get("genSku"));
            String templateId = body.get("templateId") instanceof String s && !s.isBlank() ? s : "sticker-leftcard";
            List<String> accWhiteRefs = body.get("accWhiteImages") instanceof List<?> l ? (List<String>) l : List.of();
            Map<String, Object> planReq = new LinkedHashMap<>(body);

            // 进度总数初始 = 主图 + 详情(预估=主图数);SKU 数等布局完成后 addTotal 追加。
            int initTotal = mainTotal + (genDetail ? mainTotal : 0);
            String taskId = "flowAll-" + System.nanoTime();
            GenerationTask task = new GenerationTask(taskId, initTotal);
            task.setStatus("running");
            flowTasks.put(taskId, task);

            final int fMainTotal = mainTotal;
            final String fMainAspect = mainAspect, fCustomReq = customRequest, fStyleReq = styleReq, fTemplateId = templateId;
            final boolean fGenDetail = genDetail, fGenSku = genSku;
            final List<String> fAccRefs = accWhiteRefs, fWhites = localWhites;
            imageGen.getExecutor().submit(() ->
                    runStepAll(ctx, task, planReq, fWhites, fMainTotal, fMainAspect, fCustomReq, fStyleReq,
                            fGenDetail, fGenSku, fTemplateId, fAccRefs));

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("taskId", taskId);
            resp.put("total", initTotal);
            resp.put("contextId", ctx.getId());
            resp.put("whiteImageCount", ctx.getVisual().getWhiteImages().size());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("step-all 编排失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "step-all 失败：" + e.getMessage()));
        }
    }

    /**
     * 8c 交叉并行主编排(在 executor 单线程内运行,是唯一 join 的线程)。
     * 见 stepAll javadoc 的时序说明。全程非阻塞组合,拿 GEN_CONC 令牌的任务都已在 executor 线程内运行、
     * 跑完即释放令牌+线程,无"等新线程"循环依赖 → 不死锁(executor=20 > GEN_CONC=8 有余量)。
     */
    private void runStepAll(ProductContext ctx, GenerationTask task, Map<String, Object> planReq,
                            List<String> whiteImages, int mainTotal, String mainAspect,
                            String customRequest, String styleReq,
                            boolean genDetail, boolean genSku, String templateId, List<String> accWhiteRefs) {
        var executor = imageGen.getExecutor();
        try {
            // ── A. 布局(千问出方案,SKU 依赖它;详情不依赖)──
            var layoutF = java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    var planResult = lyTextService.generateSkuPlans(planReq);
                    var plans = lyTextService.flattenPlans(planResult);
                    synchronized (ctx) {
                        ctx.getStructure().setPlans(plans);
                        ctx.getStructure().setSelectedPlanIndex(0);   // 8c:一键固定方案0
                    }
                } catch (Exception e) { log.warn("[step-all] SKU 布局生成失败(不阻断SKU外的图): {}", e.getMessage()); }
            }, executor);

            if (whiteImages == null || whiteImages.isEmpty()) {
                log.info("[step-all] 无白底图,跳过主图/详情/SKU,仅等布局");
                layoutF.join();
                ctx.setStage(FlowStage.LAYOUT_DONE); contextService.save(ctx); task.setStatus("done");
                return;
            }
            String white = localizeWhite(whiteImages.get(0));
            if (white == null) {
                log.info("[step-all] 白底图无法本地化,跳过主图");
                layoutF.join();
                ctx.setStage(FlowStage.LAYOUT_DONE); contextService.save(ctx); task.setStatus("done");
                return;
            }
            File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), "flowAll-" + System.nanoTime());
            tmpOut.mkdirs();

            // ── B. 主图分析(库/GPT 现编,复用 step1 同款 helper,阻塞可接受:是管线起点)──
            String subjectLock = lyImageGen.ecSubjectLock(ctx.getCategory());
            String negative = lyImageGen.ecNegative(ctx.getCategory());
            String aspect = resolveAutoAspect(mainAspect, white);
            boolean structLock = isStructuralRigidCategory(ctx.getCategory());
            boolean isShower = isShowerCategory(ctx.getCategory());
            MainAnalysis ma = analyzeMainSegPrompts(ctx, white, mainTotal, customRequest);
            List<String> segPrompts = ma.segPrompts();
            final boolean fFromLib = ma.fromLib();
            final String fSeriesPlan = ma.seriesPlan();
            final List<List<String>> fLibSell = ma.libSellPointCandidates();   // 0a卖点侧:每张候选词
            final String fHiConv = ma.hiConvHeadline();

            // 预填主图/详情 null 槽位(8d 流式,保序)
            synchronized (ctx) {
                List<String> mi = ctx.getVisual().getMainImages(); mi.clear();
                for (int i = 0; i < mainTotal; i++) mi.add(null);
                if (genDetail) {
                    List<String> di = ctx.getVisual().getDetailImages(); di.clear();
                    for (int i = 0; i < mainTotal; i++) di.add(null);
                }
            }
            contextService.save(ctx);
            String[] mainKeys = new String[mainTotal];

            // ── C. 首图串行(i=0)→ firstRef 定基调 ──
            String firstRef = null;
            task.setCurrentProduct("主图 1/" + mainTotal);
            {
                String out = new File(tmpOut, "main-0.jpg").getAbsolutePath();
                String base = !segPrompts.isEmpty() ? segPrompts.get(0) : buildMainPrompt(ctx, 1, fSeriesPlan);
                String prompt = buildSeriesPrompt(base, 1, mainTotal, fSeriesPlan, subjectLock, negative, styleReq, true, structLock, isShower, fFromLib, sellPointFor(0, fLibSell, fHiConv));
                if (genWithRetry(prompt, List.of(white), white, out, aspect, 2)) {
                    mainKeys[0] = uploadIfCos(out);
                    firstRef = localizeWhite(mainKeys[0]);
                    streamMainSlot(ctx, 0, mainKeys[0]);
                    task.incrementSuccess();
                } else { task.addResult(Map.of("message", "主图 #1 生成失败")); log.warn("[step-all] 主图 #1(首图) 失败"); }
                task.incrementProgress();
            }
            final String fFirstRef = firstRef;
            final String fWhite = white, fAspect = aspect, fStyleReq2 = styleReq;
            final String fSubjectLock = subjectLock, fNegative = negative;
            final boolean fStructLock = structLock, fIsShower = isShower;
            final File fTmpOut = tmpOut;

            // ── D+E. 详情图0(配对首图) + 主图2~N并发,每张完成 thenRun 链对应详情图 ──
            List<java.util.concurrent.CompletableFuture<Void>> crossFs = new ArrayList<>();
            if (genDetail && fFirstRef != null)
                crossFs.add(java.util.concurrent.CompletableFuture.runAsync(
                        () -> genOneDetail(ctx, task, 0, fFirstRef, fWhite, fTmpOut), executor));
            for (int i = 1; i < mainTotal; i++) {
                final int idx = i;
                var mainF = java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        if (task.isCancelled()) return;
                        GEN_CONC.acquire();
                        try {
                            if (task.isCancelled()) return;
                            task.setCurrentProduct("主图 " + (idx + 1) + "/" + mainTotal);
                            String out = new File(fTmpOut, "main-" + idx + ".jpg").getAbsolutePath();
                            String base = idx < segPrompts.size() ? segPrompts.get(idx) : buildMainPrompt(ctx, idx + 1, fSeriesPlan);
                            String prompt = buildSeriesPrompt(base, idx + 1, mainTotal, fSeriesPlan, fSubjectLock, fNegative, fStyleReq2, true, fStructLock, fIsShower, fFromLib, sellPointFor(idx, fLibSell, fHiConv));
                            List<String> refs = new ArrayList<>();
                            refs.add(fWhite);
                            if (fFirstRef != null) refs.add(fFirstRef);
                            if (genWithRetry(prompt, refs, fWhite, out, fAspect, 2)) {
                                mainKeys[idx] = uploadIfCos(out);
                                streamMainSlot(ctx, idx, mainKeys[idx]);
                                task.incrementSuccess();
                            } else { task.addResult(Map.of("message", "主图 #" + (idx + 1) + " 生成失败")); log.warn("[step-all] 主图 #{} 失败", idx + 1); }
                        } finally { GEN_CONC.release(); }
                    } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    catch (Exception e) { task.addResult(Map.of("message", "主图 #" + (idx + 1) + " 异常: " + e.getMessage())); log.warn("[step-all] 主图 #{} 异常: {}", idx + 1, e.getMessage()); }
                    finally { task.incrementProgress(); }
                }, executor);
                // 8c 交叉:该主图完成即链对应详情图(出一张主图生一张详情,不等全主图)
                if (genDetail) {
                    crossFs.add(mainF.thenRunAsync(() -> {
                        String mainLocal = mainKeys[idx] != null ? localizeWhite(mainKeys[idx]) : null;
                        if (mainLocal != null) genOneDetail(ctx, task, idx, mainLocal, fWhite, fTmpOut);
                        else task.incrementProgress();   // 主图没出→对应详情跳过,但进度要补(初始 total 已含它)
                    }, executor));
                } else {
                    crossFs.add(mainF);
                }
            }

            // ── F. SKU:等 layout 就绪(拿方案0 items)+ 首图 refMain,即开生,与剩余主图/详情交叉 ──
            final String fRefMain = fFirstRef;
            var skuF = layoutF.thenComposeAsync((v) -> {
                if (!genSku || ctx.getStructure().getPlans().isEmpty()) return java.util.concurrent.CompletableFuture.completedFuture(null);
                return runSkuCross(ctx, task, 0, templateId, accWhiteRefs, fRefMain, fWhite, whiteImages);
            }, executor);

            // ── G. 唯一 join:等全部交叉任务 + SKU ──
            List<java.util.concurrent.CompletableFuture<?>> all = new ArrayList<>(crossFs);
            all.add(skuF);
            java.util.concurrent.CompletableFuture.allOf(all.toArray(new java.util.concurrent.CompletableFuture[0])).join();

            // compact 掉主图/详情未出的 null 占位(失败/取消),保序不变
            synchronized (ctx) {
                ctx.getVisual().getMainImages().removeIf(java.util.Objects::isNull);
                ctx.getVisual().getDetailImages().removeIf(java.util.Objects::isNull);
            }
            ctx.setStage(FlowStage.SKU_DONE);
            contextService.save(ctx);
            task.setStatus("done");
            log.info("[step-all 完成] contextId={} 主图={} 详情={} 方案={}",
                    ctx.getId(), ctx.getVisual().getMainImages().size(), ctx.getVisual().getDetailImages().size(),
                    ctx.getStructure().getPlans().isEmpty() ? 0 : ctx.getStructure().getPlans().get(0).getItems().size());
        } catch (Exception e) {
            log.error("[step-all] 异步编排失败: {}", e.getMessage(), e);
            task.addResult(Map.of("message", "step-all 失败：" + e.getMessage()));
            task.setStatus("error");
        }
    }

    /**
     * 8c：单张详情图(每张主图转一张 9:16 竖版,以对应主图为参考)。与 runStep2 详情段逻辑等价,
     * 抽出供 step-all 交叉调用(runStep2 保持内联不动,隔离手选方案路径风险)。
     * @param mainLocal 已本地化的对应主图路径(作 ref+base)  @param white 兜底白底
     */
    /**
     * 详情图 prompt（#1 卖点不对应·07.28 重修）。
     * <p>根因（用户指正）：详情图=把对应主图【改比例】而来（以该主图作 ref+base），主图上已渲染好它自己那张
     * 被分配的卖点文案（来自 {@code sellPointFor(idx, libSellPoints, hiConv)}）。而旧逻辑却在详情 prompt 里
     * 从【另一套来源】{@code visual.sellingPoints[idx%size]} 再抠一个卖点重新盖上去——两套来源不同→详情文字与
     * 它所源出的主图文字对不上；且 runStep2 路径下主图那次分配早已出栈，根本无从对齐。
     * <p>修法（忠于源头，不再由详情侧另行编文案）：把源主图当唯一事实来源，指令模型
     * **原样保留参考主图上已有的中文文案（逐字、位置、层级不改），仅做 9:16 竖版重排**；
     * 严禁新增/改写/删减/臆造任何卖点文字。主图若本就无字，则详情也不强塞（宁缺勿错）。
     * 卖点文案是否正确、是否有错别字，交由主图生成侧（buildSeriesPrompt 的画面文案）治理，详情不越权。
     */
    private String buildDetailPrompt(ProductContext ctx, int idx) {
        return "将所给的第 " + (idx + 1) + " 张主图重新排版为 9:16 竖版电商详情图，"
            + "产品主体、颜色、角度、结构与该主图严格保持一致，适合详情页竖版展示。"
            + "\n【如何达到 9:16·关键】主图多为近方形(1:1)，转竖版必须【纵向扩展画布】(在上方/下方补足同风格的背景或场景延伸)来变高，"
            + "【严禁横向裁切/收窄画面两侧】——原主图的全部横向内容(产品与文字)必须完整保留在画面内，一个像素都不许被切到画框外。"
            + "\n【画面文案·硬性要求】以该参考主图为唯一事实来源：图上【已有的中文文案完整保留、逐字不变】，"
            + "每一个字都要完整显示、不得被裁掉半个字或截断成不完整词；随竖版重排时若某行放不下，就【整行换行折行】显示，"
            + "绝不缩掉、切掉或省略任何文字；保持原有主/副标题层级。"
            + "\n【严禁】新增、改写、缩写、删减、截断或臆造任何卖点文字，严禁出现参考主图上没有的中文词、"
            + "错别字或生造词；若参考主图本就没有文案，则详情也不要凭空编造功能卖点文字（宁可少写也不要写错）。"
            + "\n【严禁纵向拉伸/压缩产品主体】产品的长宽比例必须与参考主图完全相同，"
            + "绝不允许通过拉伸/压扁/缩放产品来填充 9:16 画幅；"
            + "只能通过在产品上方或下方【延伸背景/场景区域】来达到 9:16——产品本身尺寸占比与主图相当，不得变形。";
    }

    private void genOneDetail(ProductContext ctx, GenerationTask task, int idx, String mainLocal, String white, File tmpOut) {
        try {
            if (task.isCancelled()) return;
            GEN_CONC.acquire();
            try {
                if (task.isCancelled()) return;
                task.setCurrentProduct("详情图 " + (idx + 1));
                List<String> refs = mainLocal != null ? List.of(mainLocal) : List.of();
                String baseForDetail = mainLocal != null ? mainLocal : white;
                String out = new File(tmpOut, "detail-" + idx + ".jpg").getAbsolutePath();
                String dp = buildDetailPrompt(ctx, idx);
                if (baseForDetail != null && genWithRetryDetail(dp, refs, baseForDetail, out, 2)) {
                    streamDetailSlot(ctx, idx, uploadIfCos(out));
                    task.incrementSuccess();
                } else {
                    // 07.31: 同 runStep2，补可见失败信号，不让详情图失败静默丢张。
                    task.addResult(Map.of("message", "详情图 #" + (idx + 1) + " 生成失败"));
                    log.warn("[step-all] 详情图 #{} 生成失败", idx);
                }
            } finally { GEN_CONC.release(); }
        } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        catch (Exception e) {
            task.addResult(Map.of("message", "详情图 #" + (idx + 1) + " 异常: " + e.getMessage()));
            log.warn("[step-all] 详情图 #{} 失败(跳过): {}", idx, e.getMessage());
        }
        finally { task.incrementProgress(); }
    }

    /** 详情图后处理：contain 模式缩放到目标尺寸，两侧/上下用浅灰填充，避免 cover 裁边丢内容。 */
    private void ensureContain(String outputPath, String size) {
        try {
            String[] parts = size.split("x");
            int tw = Integer.parseInt(parts[0]), th = Integer.parseInt(parts[1]);
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(new java.io.File(outputPath));
            if (src == null) return;
            int sw = src.getWidth(), sh = src.getHeight();
            if (sw == tw && sh == th) return;
            double scale = Math.min((double) tw / sw, (double) th / sh);
            int dw = (int) Math.round(sw * scale), dh = (int) Math.round(sh * scale);
            java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(tw, th, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = out.createGraphics();
            g.setColor(new java.awt.Color(0xF5, 0xF5, 0xF5));
            g.fillRect(0, 0, tw, th);
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(src, (tw - dw) / 2, (th - dh) / 2, dw, dh, null);
            g.dispose();
            javax.imageio.ImageIO.write(out, "jpg", new java.io.File(outputPath));
        } catch (Exception e) { log.warn("ensureContain failed: {}", e.getMessage()); }
    }

    /**
     * 8c：SKU 图交叉生成(对方案 planIndex 的每个 SKU 并发生图)。返回组合 CF 供上层非阻塞等待。
     * 与 runStep2 的 SKU 段逻辑等价(白底名次配对/背景一次分析/写各 item 隔离),抽出供 step-all 交叉调用。
     */
    private java.util.concurrent.CompletableFuture<Void> runSkuCross(
            ProductContext ctx, GenerationTask task, int planIndex, String templateId,
            List<String> accWhiteRefs, String refMain, String white, List<String> whiteImages) {
        var executor = imageGen.getExecutor();
        var plansList = ctx.getStructure().getPlans();
        int pIdx = Math.min(Math.max(0, planIndex), plansList.size() - 1);
        var plan = plansList.get(pIdx);
        var items = plan.getItems();
        task.addTotal(items.size());   // SKU 数此刻才知,追加进度总数
        String productType = deriveProductTypeForGen(ctx.getCategory(), ctx.getMainItem());
        String batch = String.valueOf(System.nanoTime());

        List<String> accImagePaths = new ArrayList<>();
        for (String r : accWhiteRefs) { String lp = localizeWhite(r); if (lp != null) accImagePaths.add(lp); }
        String bgStyle = "";
        if (refMain != null && !refMain.isBlank()) {
            try { bgStyle = lyImageGen.analyzeBackgroundStyleOnce(refMain); }
            catch (Exception e) { log.warn("[step-all] 背景分析失败(降级空): {}", e.getMessage()); }
        }
        if (bgStyle == null) bgStyle = "";

        final String fBgStyle = bgStyle, fProductType = productType, fBatch = batch, fRefMain = refMain == null ? "" : refMain;
        final List<String> fAccImagePaths = accImagePaths;
        Map<Integer, String> rankWhiteByItem = rankPairWhites(items, whiteImages);
        List<java.util.concurrent.CompletableFuture<Void>> sFutures = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            final var it = items.get(i);
            String name = it.getSkuDisplayName() != null ? it.getSkuDisplayName() : it.getName();
            String matched = matchWhiteForItem(whiteImages, it.getItemCode(), it.getSpec1());
            if (matched == null) matched = rankWhiteByItem.get(i);
            String skuWhite = (it.getWhiteImgDir() != null && !it.getWhiteImgDir().isBlank())
                    ? localizeWhite(it.getWhiteImgDir()) : localizeWhite(matched);
            if (skuWhite == null) skuWhite = white;
            if (skuWhite == null) { log.info("[step-all] SKU「{}」无可用白底图,跳过", name); task.incrementProgress(); continue; }
            final String fName = name, fSkuWhite = skuWhite;
            List<Map<String, Object>> accParts = new ArrayList<>();
            if (it.getAccParts() != null)
                for (var ap : it.getAccParts()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("code", ap.getCode()); m.put("qty", ap.getQty());
                    accParts.add(m);
                }
            final List<Map<String, Object>> fAccParts = accParts;
            sFutures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    if (task.isCancelled()) return;
                    GEN_CONC.acquire();
                    try {
                        if (task.isCancelled()) return;
                        task.setCurrentProduct("SKU：" + fName);
                        String path = lyImageGen.generateSkuImage(fRefMain, fName, it.getSpec2(), fProductType,
                                fBatch, idx + 1, "", fSkuWhite, fAccImagePaths, "", fBgStyle, it.getItemCode(), fAccParts, templateId, it.getMainQty());
                        if (path != null) { it.setImgDir(uploadIfCos(path)); streamSkuSave(ctx); task.incrementSuccess(); }
                    } finally { GEN_CONC.release(); }
                } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                catch (Exception e) { log.warn("[step-all] SKU「{}」生图失败(跳过): {}", fName, e.getMessage()); }
                finally { task.incrementProgress(); }
            }, executor));
        }
        return java.util.concurrent.CompletableFuture.allOf(sFutures.toArray(new java.util.concurrent.CompletableFuture[0]));
    }

    private void runStep2(ProductContext ctx, GenerationTask task,
                          boolean genDetail, boolean genSku, String templateId, List<String> accWhiteRefs,
                          int planIndex, boolean skuOnlyMissing) {
        List<String> whiteImages = ctx.getVisual().getWhiteImages();
        String white = (whiteImages == null || whiteImages.isEmpty()) ? null : localizeWhite(whiteImages.get(0));
        File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), "flow2-" + System.nanoTime());
        tmpOut.mkdirs();

        // 已生成的主图（step1 产出）
        List<String> mainImgs = new ArrayList<>(ctx.getVisual().getMainImages());
        String refMain = mainImgs.isEmpty() ? "" :
                java.util.Optional.ofNullable(localizeWhite(mainImgs.get(0))).orElse("");

        // 详情图：配对生成——每张主图转一张 9:16 竖版，第 i 张详情以第 i 张主图为参考（内容一一对应）
        if (genDetail) {
            int dTotal = mainImgs.size();
            String[] dKeys = new String[dTotal];
            // B1覆盖+8d流式：清空旧详情后预填 dTotal 个 null 占位,每张完成即按 index 写槽位+save,前端逐张可见。
            synchronized (ctx) {
                List<String> di = ctx.getVisual().getDetailImages();
                di.clear();
                for (int i = 0; i < dTotal; i++) di.add(null);
            }
            // M14 并发：每张详情只依赖对应主图、彼此独立→全并发（限流 GEN_CONC）。保序靠固定槽位。
            List<java.util.concurrent.CompletableFuture<Void>> dFutures = new ArrayList<>();
            for (int i = 0; i < dTotal; i++) {
                final int idx = i;
                dFutures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        if (task.isCancelled()) return; // #15 已停止：跳过剩余详情图（finally 仍 incrementProgress）
                        GEN_CONC.acquire();
                        try {
                            if (task.isCancelled()) return;
                            task.setCurrentProduct("详情图 " + (idx + 1) + "/" + dTotal);
                            String mainLocal = localizeWhite(mainImgs.get(idx));
                            List<String> refs = mainLocal != null ? List.of(mainLocal) : (refMain.isBlank() ? List.of() : List.of(refMain));
                            String baseForDetail = mainLocal != null ? mainLocal : white;   // 优先用对应主图,兜底白底
                            String out = new File(tmpOut, "detail-" + idx + ".jpg").getAbsolutePath();
                            String dp = buildDetailPrompt(ctx, idx);
                            if (baseForDetail != null && genWithRetryDetail(dp, refs, baseForDetail, out, 2)) {
                                dKeys[idx] = uploadIfCos(out);
                                streamDetailSlot(ctx, idx, dKeys[idx]);   // 8d:完成即写槽位+save,前端逐张可见
                                task.incrementSuccess();
                            } else {
                                // 07.31: 失败原来静默留null槽位、最后被compact掉，用户只能数图片数量发现少了几张。
                                // 补上跟主图一致的可见失败信号——前端轮询能看到、日志能查到，不用靠数数。
                                task.addResult(Map.of("message", "详情图 #" + (idx + 1) + " 生成失败"));
                                log.warn("详情图 #{} 生成失败(baseForDetail={})", idx, baseForDetail == null ? "null" : "非空");
                            }
                        } finally { GEN_CONC.release(); }
                    } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    catch (Exception e) {
                        task.addResult(Map.of("message", "详情图 #" + (idx + 1) + " 异常: " + e.getMessage()));
                        log.warn("详情图 #{} 并发生成失败(跳过): {}", idx, e.getMessage());
                    }
                    finally { task.incrementProgress(); }
                }, imageGen.getExecutor()));
            }
            java.util.concurrent.CompletableFuture.allOf(dFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
            // 8d:各张已流式写槽位。compact 掉未出的 null 占位,保序不变。
            int dOk;
            synchronized (ctx) {
                ctx.getVisual().getDetailImages().removeIf(java.util.Objects::isNull);
                dOk = ctx.getVisual().getDetailImages().size();
            }
            contextService.save(ctx);
            log.info("[诊断] step2 存详情图完成 contextId={} 详情={}/{}", ctx.getId(), dOk, dTotal);
        }

        // SKU 图：乐羽成熟 generateSkuImage，对【选定方案】生。
        if (genSku && !ctx.getStructure().getPlans().isEmpty()) {
            var plansList = ctx.getStructure().getPlans();
            int pIdx = Math.min(Math.max(0, planIndex), plansList.size() - 1);
            var plan = plansList.get(pIdx);
            String productType = deriveProductTypeForGen(ctx.getCategory(), ctx.getMainItem());
            String batch = String.valueOf(System.nanoTime());

            // 配件白底图：把前端传来的配件图 ref 逐个本地化（缺陷A修复：不再传空 List.of()）
            List<String> accImagePaths = new ArrayList<>();
            for (String r : accWhiteRefs) {
                String lp = localizeWhite(r);
                if (lp != null) accImagePaths.add(lp);
            }
            // 共享背景：整批只分析一次首张主图（雷区：并发下别让每 SKU 各自重新分析）
            String bgStyle = "";
            if (!refMain.isBlank()) {
                try { bgStyle = lyImageGen.analyzeBackgroundStyleOnce(refMain); }
                catch (Exception e) { log.warn("背景分析失败(降级空): {}", e.getMessage()); }
            }
            if (bgStyle == null) bgStyle = "";

            // M14 并发：每个 SKU 独立、写各自 plan item（隔离），全并发（限流 GEN_CONC）。
            // bgStyle 已在循环外只分析一次（并发前置满足）；save 收敛到并发结束后一次。
            final String fBgStyle = bgStyle;
            final String fProductType = productType;
            final String fBatch = batch;
            final List<String> fAccImagePaths = accImagePaths;
            List<java.util.concurrent.CompletableFuture<Void>> sFutures = new ArrayList<>();
            var items = plan.getItems();
            // 修(#2)：SKU 白底图按主件匹配。原来仅按文件名找编码/尺寸token，遇到
            //   (a) 导入路径白底被上传成 UUID 名(编码丢失) 或
            //   (b) SKU 尺寸刻度(AI名 28/38/48) 与白底文件名刻度(30/40/50) 对不上
            // 时全落空→都回退池首张→各尺寸共用一张。改为循环前预计算「名次配对表」：
            // 每 SKU 与每白底各自提尺寸数字、各自升序、按名次一一配(28→30/38→40/…)，天然容忍刻度差。
            Map<Integer, String> rankWhiteByItem = rankPairWhites(items, whiteImages);
            for (int i = 0; i < items.size(); i++) {
                final int idx = i;
                final var it = items.get(i);
                // 第5项·只补缺图：skuOnlyMissing 时已有成品图(imgDir非空)的 SKU 跳过不重生(进度总数已不含它，不 increment)
                if (skuOnlyMissing && it.getImgDir() != null && !it.getImgDir().isBlank()) continue;
                String name = it.getSkuDisplayName() != null ? it.getSkuDisplayName() : it.getName();
                // 优先级：显式 whiteImgDir → 精确码匹配(路径B快麦直连) → 名次尺寸配对(兜底,容忍刻度差) → 池首张
                String matched = matchWhiteForItem(whiteImages, it.getItemCode(), it.getSpec1());
                if (matched == null) matched = rankWhiteByItem.get(i);
                String skuWhite = (it.getWhiteImgDir() != null && !it.getWhiteImgDir().isBlank())
                        ? localizeWhite(it.getWhiteImgDir())
                        : localizeWhite(matched);
                if (skuWhite == null) skuWhite = white; // 匹配不到再回退池首张(不至于漏图)
                if (skuWhite == null) { log.info("SKU「{}」无可用白底图，跳过", name); task.incrementProgress(); continue; }
                final String fName = name;
                final String fSkuWhite = skuWhite;
                List<Map<String, Object>> accParts = new ArrayList<>();
                if (it.getAccParts() != null) {
                    for (var ap : it.getAccParts()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("code", ap.getCode()); m.put("qty", ap.getQty());
                        accParts.add(m);
                    }
                }
                final List<Map<String, Object>> fAccParts = accParts;
                sFutures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        if (task.isCancelled()) return; // #15 已停止：跳过剩余SKU（finally 仍会 incrementProgress）
                        GEN_CONC.acquire();
                        try {
                            if (task.isCancelled()) return; // 拿到令牌后再确认一次，避免停止后仍发起生图
                            task.setCurrentProduct("SKU：" + fName);
                            String path = lyImageGen.generateSkuImage(refMain, fName, it.getSpec2(), fProductType,
                                    fBatch, idx + 1, "", fSkuWhite, fAccImagePaths, "", fBgStyle, it.getItemCode(), fAccParts, templateId, it.getMainQty());
                            if (path != null) {
                                // COS 上传走 uploadIfCos：失败(如账户欠费451)时回退本地路径，图不丢弃(07.08修)。
                                it.setImgDir(uploadIfCos(path));
                                streamSkuSave(ctx);   // 8d:该SKU完成即save,前端逐个显示(item已隔离)
                                task.incrementSuccess();
                            }
                        } finally { GEN_CONC.release(); }
                    } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    catch (Exception e) { log.warn("SKU「{}」生图失败(跳过): {}", fName, e.getMessage()); }
                    finally { task.incrementProgress(); }
                }, imageGen.getExecutor()));
            }
            java.util.concurrent.CompletableFuture.allOf(sFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
            contextService.save(ctx);
            long skuWithImg = plan.getItems().stream().filter(x -> x.getImgDir() != null && !x.getImgDir().isBlank()).count();
            log.info("[诊断] step2 存SKU图完成 contextId={} SKU有图={}/{}", ctx.getId(), skuWithImg, plan.getItems().size());
        }
    }

    /** 查询 step2 异步任务进度（走 /api/flow/** 转发；本地 /api/task 不转发到云端）。 */
    @GetMapping("/task/{taskId}")
    public ResponseEntity<Map<String, Object>> flowTaskStatus(@PathVariable String taskId) {
        GenerationTask t = flowTasks.get(taskId);
        if (t == null) return ResponseEntity.notFound().build();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("taskId", t.getId());
        resp.put("status", t.getStatus());
        resp.put("progress", t.getProgress());
        resp.put("successCount", t.getSuccessCount());
        resp.put("total", t.getTotal());
        resp.put("currentProduct", t.getCurrentProduct());
        resp.put("results", t.getResults());
        // M21：SKU图换主体抽卡的候选池(按sizeKey分组)，非空才带上，不影响其它任务类型的现有响应形状
        Map<String, List<String>> extra = t.getExtraSlotsSnapshot();
        if (!extra.isEmpty()) resp.put("extra", extra);
        return ResponseEntity.ok(resp);
    }

    /**
     * (#15) 停止生成：把任务标记为 cancelled，各生图循环在下一次检查点跳过剩余项、尽快收尾。
     * 已在途的单张生图不强杀（等它自然结束），但不再启动新的、不再写覆盖。前端据此复位按钮。
     */
    @PostMapping("/cancel/{taskId}")
    public ResponseEntity<Map<String, Object>> flowCancel(@PathVariable String taskId) {
        GenerationTask t = flowTasks.get(taskId);
        if (t == null) return ResponseEntity.notFound().build();
        t.cancel();
        t.setStatus("stopped");
        t.setCurrentProduct("已请求停止…");
        log.info("[停止生成] taskId={} 已标记 cancelled", taskId);
        return ResponseEntity.ok(Map.of("taskId", taskId, "status", "stopped"));
    }

    /**
     * 重新生成单张主图/详情图（M11：走与初次生成一致的视觉分析路径，保证重生质量不降级）。
     * 入参 {@code {contextId, kind:"main"|"detail", index, mainAspect?, customRequest?}}。
     * 同步返回 {@code {imageRef}}；原地替换 context 里第 index 张。
     */
    @PostMapping("/regen-main")
    public ResponseEntity<Map<String, Object>> regenMain(@RequestBody Map<String, Object> body) {
        String contextId = (String) body.get("contextId");
        if (contextId == null || contextId.isBlank()) return ResponseEntity.badRequest().body(Map.of("error", "contextId 必填"));
        ProductContext ctx = contextService.findById(contextId);
        if (ctx == null) return ResponseEntity.status(404).body(Map.of("error", "context 不存在"));
        String kind = String.valueOf(body.getOrDefault("kind", "main"));
        int index = body.get("index") instanceof Number n ? n.intValue() : 0;
        boolean isDetail = "detail".equals(kind);
        List<String> whites = ctx.getVisual().getWhiteImages();
        if (whites == null || whites.isEmpty()) return ResponseEntity.badRequest().body(Map.of("error", "无白底图，无法重生"));
        String white = localizeWhite(whites.get(0));
        if (white == null) return ResponseEntity.badRequest().body(Map.of("error", "白底图无法本地化"));
        try {
            File tmpOut = new File(appProperties.getPaths().getTempOutputDir(), "regen-" + System.nanoTime());
            tmpOut.mkdirs();
            String out = new File(tmpOut, kind + "-regen.jpg").getAbsolutePath();
            String key;
            if (isDetail) {
                // 详情图：以对应主图为参考转 9:16 竖版（与 step2 配对逻辑一致）
                List<String> mains = ctx.getVisual().getMainImages();
                String mref = (index < mains.size()) ? localizeWhite(mains.get(index)) : null;
                List<String> refs = mref != null ? List.of(mref) : List.of();
                String base = mref != null ? mref : white;
                String dp = buildDetailPrompt(ctx, index);
                if (!genWithRetryDetail(dp, refs, base, out, 2)) return ResponseEntity.internalServerError().body(Map.of("error", "详情图重生失败"));
                key = uploadIfCos(out);
                if (index < ctx.getVisual().getDetailImages().size()) ctx.getVisual().getDetailImages().set(index, key);
                else ctx.getVisual().getDetailImages().add(key);
            } else {
                // 主图：走 M11 视觉分析出单段 prompt（与 genAllMains 一致，保证质量），以首图为参考保持系列一致
                String mainAspect = normalizeAspect(body.get("mainAspect"));
                String req = body.get("customRequest") instanceof String s && !s.isBlank() ? s.trim() : autoCustomRequest(ctx);
                // 07.09#2 风格：重生也带 styleId（与初次一致）
                String styleReq = resolveStylePrompt(body.get("styleId"));
                if (!styleReq.isBlank()) req = (req + "\n" + styleReq).trim();
                String base;
                String seriesPlan = "";   // 07.10#1 重生同样保留全局文案分配上下文
                try {
                    // 07.09#3 主图重生同样开画面文案(withText=true)
                    String raw = imageGen.analyzeCustomImagePrompts(req, List.of(new File(white)), 1, true);
                    String[] parts = raw.split("(?m)^\\s*-{3,}\\s*$");
                    if (parts.length > 1) { seriesPlan = parts[0].trim(); base = parts[1].trim(); }
                    else base = buildMainPrompt(ctx, index + 1, seriesPlan);
                } catch (Exception e) { base = buildMainPrompt(ctx, index + 1, seriesPlan); }
                List<String> mains = ctx.getVisual().getMainImages();
                // A2：重生也包系列连贯性+角度约束（与 genAllMains 初次生成一致，避免重生比初次还散）
                int total = Math.max(mains.size(), index + 1);
                // M18：重生也用品类库 subjectLock/negative + 风格 + 文字渲染，与初次一致
                String subjectLock = lyImageGen.ecSubjectLock(ctx.getCategory());
                String negative = lyImageGen.ecNegative(ctx.getCategory());
                mainAspect = resolveAutoAspect(mainAspect, white);
                boolean structLock = isStructuralRigidCategory(ctx.getCategory());   // M19：重生与初次一致
                boolean isShower = isShowerCategory(ctx.getCategory());
                String prompt = buildSeriesPrompt(base, index + 1, total, seriesPlan, subjectLock, negative, styleReq, true, structLock, isShower, false);   // 单图重生走AI现编,非库,fromLib=false
                // A1：白底图进 refs（首图重生 ref=白底图；非首图 ref=白底图+第1张，双锚定保一致）
                String firstRef = (index > 0 && !mains.isEmpty()) ? localizeWhite(mains.get(0)) : null;
                List<String> refs = new ArrayList<>();
                refs.add(white);
                if (firstRef != null) refs.add(firstRef);
                if (!genWithRetry(prompt, refs, white, out, mainAspect, 2)) return ResponseEntity.internalServerError().body(Map.of("error", "主图重生失败"));
                key = uploadIfCos(out);
                if (index < mains.size()) mains.set(index, key); else mains.add(key);
            }
            contextService.save(ctx);
            return ResponseEntity.ok(Map.of("imageRef", key, "kind", kind, "index", index));
        } catch (Exception e) {
            log.error("重生失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", "重生失败：" + e.getMessage()));
        }
    }

    /** COS 启用则上传返回 key，否则原样返回本地路径。 */
    private String uploadIfCos(String path) {
        try {
            File f = new File(path);
            if (cosService.isEnabled() && f.isFile()) return cosService.upload(f, UUID.randomUUID() + ".jpg");
        } catch (Exception e) { log.warn("COS 上传失败 {}: {}", path, e.getMessage()); }
        return path;
    }

    /**
     * 把白底图入参统一成本地文件路径（GptImageAgent 只读本地文件）。
     * 支持四类：data:URL(前端拖拽/base64)→解码落地；本地文件→原样；http URL→下载；COS key→signKey 换 URL 再下载。
     * 任何一类失败返回 null（调用方据此跳过并如实标注，不抛断整个编排）。
     */
    /**
     * (#8) 按 SKU 主件从白底图池挑对应那张：优先 itemCode 主件段命中文件名，再退化到尺寸 token(如"30CM")。
     * 命中返回该白底 ref；匹配不到返回 null(调用方再回退池首张)。防止不同尺寸 SKU 共用同一张白底。
     */
    /**
     * 08.12：架类 SKU 图底部信息栏文案（对齐用户给的统一构图模板：{@code 单个装 | 双层 | 产品尺寸：140mm*180mm*300mm}）。
     *
     * <p>三格各自的来源：
     * <ul>
     *   <li><b>件数</b>——从 {@link SkuItem#getMainQty()} 推（1=单个装、2=两件装…）。取不到按单个装。</li>
     *   <li><b>层数/规格</b>——从 SKU 编码或规格名里的层数词提（"二层"→双层、"三层"→三层）。
     *       <b>提不到时按用户 08.12 的要求兜底成产品名</b>（注意是产品名不是编码，故优先
     *       {@code skuDisplayName}/{@code spec1}，最后才退到编码并剥掉 GF- 这类前缀）。</li>
     *   <li><b>尺寸</b>——不在这里算。白底图上已印着工程标注（30cm/18cm/13.5cm…），由 prompt 让模型
     *       从第一张白底图读出长*宽*高照抄进信息栏（用户 08.12 选定"白底图上的标注(AI识别)"）。
     *       快麦 ERP 接口不返回长宽高，已核实（KuaimaiService 无 length/width/height 字段），故没有第二数据源。</li>
     * </ul>
     *
     * @param sizeKey 该分组的尺寸键（前端按文件名/白底图推的，可能是"未知"）
     * @return 形如 {@code 单个装 | 双层} 的前两格；尺寸那格由 prompt 补，这里不拼
     */
    /**
     * 08.13：读白底图上印着的工程标注，取整体长×宽×高（单位 mm）。
     *
     * <p><b>为什么走这条路</b>：快麦缓存里确实有 x/y/z 三个字段（就是长宽高），但实测
     * 12351 个 SKU <b>全部是 0</b>（重量却填了 99.6%）——运营不维护这几项，且明确表示"不想用快麦、
     * 只想做图"。故当前唯一可行的数据源是白底图上印的标注（部分白底图带，如"30cm 总高 / 18cm / 13.5cm"）。
     * 快麦那条通路保留在 {@link #dimsFromErp} 里，等哪天 x/y/z 填了，改一个开关就能切回去，优先用它。
     *
     * <p><b>与之前失败做法的区别</b>：08.12 先试过"让生图模型顺手把尺寸写在图上"，结果它
     * <b>照抄参考图模板的数字</b>（零标注的干净白底图也照样输出 140mm*180mm*300mm）。
     * 现在改成<b>单独一次视觉问答只返回数字</b>、再由 Java 精确绘制，模型没有抄的机会。
     *
     * @return 形如 {@code 产品尺寸：140mm*180mm*300mm}；识别不到返回 null（宁可不画那格，也不画错的）
     */
    private String dimsFromWhiteImage(String whiteLocalPath) {
        if (whiteLocalPath == null || whiteLocalPath.isBlank()) return null;
        File f = new File(whiteLocalPath);
        if (!f.isFile()) return null;
        String q = """
                这张图是产品白底图，图上可能印着带箭头的工程标注线和 cm 数字。
                请只读图上**已经印着的数字**，找出这件产品的整体外形尺寸：长、宽、高三个值。
                规则：
                1. 只取整体尺寸（最外轮廓的总长/总宽/总高），不要取局部小尺寸（某个卡位宽、某段杆长）。
                2. 高 = 竖直方向那个最大值（常标在图的左侧或右侧，带上下箭头）。
                3. 长与宽 = 底座/托盘的两条边（常标在图的底部）。
                4. **只能用图上真实印着的数字，绝对不许估算、不许套用常见尺寸、不许编。**
                5. 单位统一换成毫米（30cm = 300mm；13.5cm = 135mm）。
                输出格式（只输出这一行，不要任何解释、不要 markdown）：
                长*宽*高
                例如：140*180*300
                如果图上没有印任何尺寸标注，或读不全三个值，只输出：无
                """;
        try {
            var tg = lyProps.getText();
            String raw = imageGen.askAboutImages(q, List.of(f),
                    tg.getModel(), tg.getBaseUrl(), tg.getApiKey()).trim();
            log.info("[SKU信息栏] 白底图尺寸识别原始回答: {}", raw.replaceAll("\\s+", " "));
            if (raw.contains("无") && !raw.matches(".*\\d.*")) return null;
            // 容错解析：允许 140*180*300 / 140x180x300 / 140mm*180mm*300mm / 带中文说明
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(\\d{2,4})\\s*(?:mm)?\\s*[*x×]\\s*(\\d{2,4})\\s*(?:mm)?\\s*[*x×]\\s*(\\d{2,4})")
                    .matcher(raw);
            if (!m.find()) { log.warn("[SKU信息栏] 尺寸识别结果解析不出三个数，跳过尺寸格: {}", raw); return null; }
            int a = Integer.parseInt(m.group(1)), b = Integer.parseInt(m.group(2)), c = Integer.parseInt(m.group(3));
            // 合理性闸：架类产品整体尺寸在 5~200cm 之间，越界说明读错了（如把 cm 当 mm、或读到局部尺寸）
            if (a < 50 || b < 50 || c < 50 || a > 2000 || b > 2000 || c > 2000) {
                log.warn("[SKU信息栏] 尺寸识别值不合理({}*{}*{}mm)，跳过尺寸格", a, b, c);
                return null;
            }
            return "产品尺寸：" + a + "mm*" + b + "mm*" + c + "mm";
        } catch (Exception e) {
            log.warn("[SKU信息栏] 白底图尺寸识别失败，跳过尺寸格: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 08.13 预留：从快麦 SKU 数据取长宽高（缓存字段 x/y/z）。
     * <p>当前<b>恒返回 null</b>——实测全库 12351 个 SKU 的 x/y/z 都是 0，运营不维护这几项。
     * 保留此方法作为通路：等运营愿意在快麦填尺寸时，把 SkuItem 补上 x/y/z 三个字段
     * （云端 ProductContext 侧）并在这里读出来即可，届时它应<b>优先于</b>
     * {@link #dimsFromWhiteImage}（ERP 结构化数据比视觉识别可靠）。
     */
    private String dimsFromErp(com.gofu.shared.context.SkuItem item) {
        return null;   // SkuItem 目前无长宽高字段；快麦缓存里 x/y/z 全为 0，填了再接
    }

    private String buildSkuBannerText(ProductContext ctx, String sizeKey) {
        String qtyPart = "单个装";
        String specPart = "";
        try {
            var st = ctx.getStructure();
            var plans = st == null ? null : st.getPlans();
            int pi = st == null ? 0 : Math.max(0, st.getSelectedPlanIndex());
            List<com.gofu.shared.context.SkuItem> items =
                    (plans != null && pi < plans.size()) ? plans.get(pi).getItems() : null;
            com.gofu.shared.context.SkuItem hit = null;
            if (items != null && !items.isEmpty()) {
                // 按 sizeKey 找对应 item（编码/规格/显示名任一含它即算）；找不到就用第一个
                if (sizeKey != null && !sizeKey.isBlank() && !"未知".equals(sizeKey)) {
                    String k = sizeKey.toUpperCase();
                    for (var it : items) {
                        String hay = ((it.getItemCode() == null ? "" : it.getItemCode()) + "|"
                                + (it.getSpec1() == null ? "" : it.getSpec1()) + "|"
                                + (it.getSkuDisplayName() == null ? "" : it.getSkuDisplayName())).toUpperCase();
                        if (hay.contains(k)) { hit = it; break; }
                    }
                }
                if (hit == null) hit = items.get(0);
            }
            if (hit != null) {
                int q = hit.getMainQty() <= 0 ? 1 : hit.getMainQty();
                qtyPart = q <= 1 ? "单个装" : (q == 2 ? "两件装" : q + "件装");
                String src = String.join("|",
                        hit.getSkuDisplayName() == null ? "" : hit.getSkuDisplayName(),
                        hit.getSpec1() == null ? "" : hit.getSpec1(),
                        hit.getItemCode() == null ? "" : hit.getItemCode());
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("(一层|二层|三层|四层|五层|单层|双层|多层)").matcher(src);
                if (m.find()) {
                    String lv = m.group(1);
                    specPart = switch (lv) {
                        case "一层", "单层" -> "单层";
                        case "二层" -> "双层";
                        default -> lv;
                    };
                } else {
                    // 兜底成**产品名**（用户明确"不是产品编码"）：优先营销显示名/规格名
                    String nm = hit.getSkuDisplayName();
                    if (nm == null || nm.isBlank()) nm = hit.getSpec1();
                    if (nm == null || nm.isBlank()) nm = hit.getName();
                    if ((nm == null || nm.isBlank()) && hit.getItemCode() != null)
                        // 实在只有编码时剥掉 GF- 前缀与颜色后缀，尽量像个名字而非货号
                        nm = hit.getItemCode().split("\\+")[0].replaceFirst("^(?i)GF-", "").trim();
                    if (nm != null && !nm.isBlank()) specPart = nm.length() > 12 ? nm.substring(0, 12) : nm;
                }
            }
        } catch (Exception e) {
            log.warn("[产品替换·SKU图] 底栏文案推导失败(按单个装兜底): {}", e.getMessage());
        }
        return specPart.isBlank() ? qtyPart : (qtyPart + " | " + specPart);
    }

    /**
     * 组底栏各格（08.13 改成**恒两格**）。
     *
     * <p><b>版式</b>：左格=件数（单个装/两件装…），右格=<b>尺寸，取不到就退回 SKU 名</b>。
     *
     * <p>为什么改：上一版把它做成"有尺寸=三格、没尺寸=两格"，右格缺失时整条栏只剩"单个装"一个词，
     * 看着像坏了，而且**白白浪费了右半条**。用户 08.13 指出正确版式是恒两格、右格内容按可得性降级：
     * 尺寸 → SKU 名（层数/规格名/产品名，见 {@link #buildSkuBannerText}）。
     * 尺寸依旧**绝不编造**（读不到就不写尺寸），但栏本身始终是完整两格。
     *
     * @param bannerText {@link #buildSkuBannerText} 产出的 {@code 件数 | SKU名}（SKU名可能为空）
     * @param localWhite 已本地化的白底图，用于识别尺寸；null 则跳过识别
     * @return 两格文案；bannerText 为空则返回 null（不画栏）
     */
    private java.util.List<String> buildBannerCells(String bannerText, String localWhite) {
        if (bannerText == null || bannerText.isBlank()) return null;
        java.util.List<String> parts = new ArrayList<>(java.util.Arrays.stream(bannerText.split("\\s*\\|\\s*"))
                .map(String::trim).filter(s -> !s.isEmpty()).toList());
        if (parts.isEmpty()) return null;
        String qtyPart = parts.get(0);
        String skuNamePart = parts.size() > 1 ? parts.get(1) : "";

        String dims = localWhite == null ? null : dimsFromWhiteImage(localWhite);
        String right;
        if (dims != null) {
            right = dims;
        } else if (!skuNamePart.isBlank()) {
            right = skuNamePart;
            log.info("[SKU信息栏] 未取到尺寸，右格退回 SKU 名：{}", right);
        } else {
            // 连 SKU 名都没有（方案里取不到层数/规格/产品名）→ 只能单格，但这是兜底不是常态
            log.warn("[SKU信息栏] 既无尺寸也无 SKU 名，底栏只画一格: {}", qtyPart);
            return java.util.List.of(qtyPart);
        }
        return java.util.List.of(qtyPart, right);
    }

    private String matchWhiteForItem(List<String> whiteImages, String itemCode, String spec1) {
        if (whiteImages == null || whiteImages.isEmpty()) return null;
        // 候选关键词：itemCode 主件段(去掉 + 后的配件) + spec1，抽取字母数字/尺寸 token
        String key = "";
        if (itemCode != null && !itemCode.isBlank()) key = itemCode.split("\\+")[0].trim();
        if (key.isBlank() && spec1 != null) key = spec1.trim();
        if (key.isBlank()) return null;
        String keyU = key.toUpperCase();
        // 1) 文件名(去路径)包含完整主件码 → 最精确
        for (String w : whiteImages) {
            if (w == null) continue;
            String base = w.substring(Math.max(w.lastIndexOf('/'), w.lastIndexOf('\\')) + 1).toUpperCase();
            if (base.contains(keyU)) return w;
        }
        // 2) 退化：抽尺寸 token(如 30CM/50CM)分别匹配，避免整码不同但尺寸对得上
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{2,3}\\s*CM)").matcher(keyU);
        if (m.find()) {
            String size = m.group(1).replaceAll("\\s+", "");
            for (String w : whiteImages) {
                if (w == null) continue;
                String base = w.substring(Math.max(w.lastIndexOf('/'), w.lastIndexOf('\\')) + 1).toUpperCase().replaceAll("\\s+", "");
                if (base.contains(size)) return w;
            }
        }
        return null;
    }

    /**
     * 修(#2) 名次尺寸配对：当精确码匹配失败(导入UUID/刻度不一致)时的兜底。
     * 每个 SKU 从 itemCode→spec1→spec2→显示名 里提尺寸数字，每张白底从文件名提尺寸数字，
     * 两边各自按尺寸升序，按名次一一配(28→30/38→40/48→50/58→60)——不依赖两套刻度相等。
     * 仅当 SKU 与白底数量相等且都能提到尺寸时才配(否则返回空 map，走原回退，不乱配)。
     */
    private Map<Integer, String> rankPairWhites(List<com.gofu.shared.context.SkuItem> items, List<String> whiteImages) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (items == null || whiteImages == null || items.isEmpty() || whiteImages.isEmpty()) return out;
        // 白底：提尺寸→(size, ref)，按 size 升序
        List<int[]> whiteIdxSize = new ArrayList<>();   // [whiteListIndex, size]
        for (int j = 0; j < whiteImages.size(); j++) {
            Integer s = extractSize(whiteImages.get(j));
            if (s != null) whiteIdxSize.add(new int[]{j, s});
        }
        // SKU：提尺寸→(itemIndex, size)，按 size 升序
        List<int[]> itemIdxSize = new ArrayList<>();     // [itemIndex, size]
        for (int i = 0; i < items.size(); i++) {
            var it = items.get(i);
            Integer s = extractSize(it.getItemCode());
            if (s == null) s = extractSize(it.getSpec1());
            if (s == null) s = extractSize(it.getSpec2());
            if (s == null) s = extractSize(it.getSkuDisplayName());
            if (s != null) itemIdxSize.add(new int[]{i, s});
        }
        // 只在"数量相等且都提到尺寸"时按名次配，避免数量不齐时乱配
        if (whiteIdxSize.size() != itemIdxSize.size() || whiteIdxSize.isEmpty()) return out;
        whiteIdxSize.sort(java.util.Comparator.comparingInt(a -> a[1]));
        itemIdxSize.sort(java.util.Comparator.comparingInt(a -> a[1]));
        for (int k = 0; k < itemIdxSize.size(); k++) {
            int itemIndex = itemIdxSize.get(k)[0];
            String whiteRef = whiteImages.get(whiteIdxSize.get(k)[0]);
            out.put(itemIndex, whiteRef);
            log.info("[#2 白底名次配对] SKU#{}(尺寸{}) → 白底(尺寸{}) {}", itemIndex,
                    itemIdxSize.get(k)[1], whiteIdxSize.get(k)[1],
                    whiteRef.substring(Math.max(whiteRef.lastIndexOf('/'), whiteRef.lastIndexOf('\\')) + 1));
        }
        return out;
    }

    /** 从字符串提第一个尺寸数字：优先 "30CM/30厘米" 形式，退化取第一段 2~3 位数字。提不到返回 null。 */
    private Integer extractSize(String s) {
        if (s == null || s.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{2,3})\\s*(?:CM|厘米|cm)").matcher(s);
        if (m.find()) return Integer.parseInt(m.group(1));
        // 退化：取【】/[]内或任意 2~3 位数字(避免撞到编码里长数字，限 2~3 位)
        m = java.util.regex.Pattern.compile("(?<!\\d)(\\d{2,3})(?!\\d)").matcher(s);
        if (m.find()) return Integer.parseInt(m.group(1));
        return null;
    }

    private String localizeWhite(String white) {
        if (white == null || white.isBlank()) return null;
        try {
            // 1) data:URL（前端拖拽/文件选择转的 base64）→ 解码写临时文件
            if (white.startsWith("data:")) {
                int comma = white.indexOf(',');
                if (comma < 0) { log.warn("白底图 data URL 格式非法"); return null; }
                String meta = white.substring(5, comma);           // e.g. image/png;base64
                String ext = meta.contains("png") ? ".png" : ".jpg";
                byte[] bytes = java.util.Base64.getDecoder().decode(white.substring(comma + 1));
                File out = File.createTempFile("flow-white-", ext);
                Files.write(out.toPath(), bytes);
                return out.getAbsolutePath();
            }
            // 2) 已是本地文件（路径不会太长，先长度保护再判断，避免超长字符串触发文件系统异常）
            if (white.length() < 260) {
                File local = new File(white);
                if (local.isFile()) return white;
            }
            // 3) http URL 直接下；4) 否则当 COS key 换签名 URL
            String url = white.startsWith("http") ? white
                    : (cosService.isEnabled() ? cosService.signKey(white) : null);
            if (url == null || !url.startsWith("http")) {
                log.warn("白底图无法本地化(非data/本地文件/URL/COS): {}", abbrev(white));
                return null;
            }
            File out = File.createTempFile("flow-white-", ".jpg");
            Request req = new Request.Builder().url(url).get().build();
            try (Response resp = http.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return null;
                try (InputStream in = resp.body().byteStream()) {
                    Files.copy(in, out.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return out.getAbsolutePath();
        } catch (Exception e) {
            log.warn("白底图本地化失败 {}: {}", abbrev(white), e.getMessage());
            return null;
        }
    }

    /** 日志里截断超长字符串（如 data URL），避免刷屏。 */
    private static String abbrev(String s) {
        return s == null ? "null" : (s.length() > 60 ? s.substring(0, 60) + "…(" + s.length() + ")" : s);
    }

    /** 取已有 context 或按入参新建；无论新建/复用都同步表单的 category/mainItem（重跑改品类能生效）。 */
    private ProductContext resolveContext(Map<String, Object> body) {
        String category = (String) body.getOrDefault("category", "");
        String mainItem = (String) body.getOrDefault("mainItem", "");
        String contextId = (String) body.get("contextId");
        ProductContext ctx = null;
        if (contextId != null && !contextId.isBlank()) ctx = contextService.findById(contextId);
        if (ctx == null) ctx = new ProductContext();
        if (category != null && !category.isBlank()) ctx.setCategory(category);
        if (mainItem != null && !mainItem.isBlank()) ctx.setMainItem(mainItem);
        return ctx;
    }


    /**
     * M19-A1：按【第 N 张方案】标题重新切分原始分析文本（LLM 漏写 --- 分隔符时的兜底）。
     * 从第一个【第1张方案】标题起，按后续每个【第N张方案】标题切段，丢弃标题前的【总分析】部分。
     * 切不出（无标题）返回空 list，调用方保持原 --- 切分结果。
     */
    private List<String> splitByPlanHeader(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("【第\\s*\\d+\\s*张方案】").matcher(raw);
        List<Integer> starts = new ArrayList<>();
        while (m.find()) starts.add(m.start());
        if (starts.size() < 2) return out;   // 少于2段不值得重切
        for (int i = 0; i < starts.size(); i++) {
            int s = starts.get(i);
            int e = (i + 1 < starts.size()) ? starts.get(i + 1) : raw.length();
            String seg = raw.substring(s, e).trim();
            if (!seg.isBlank()) out.add(seg);
        }
        return out;
    }

    /**
     * 主图 prompt：品类+主件+本张卖点，落白底图产品到营销场景。
     * M19-A2：降级兜底不再盲取 sellingPoints[i]（会和 seriesPlan 系列文案规划的本张分配打架→重复），
     * 改为：有 seriesPlan 时明确让模型**读取系列文案规划里分给第 index 张的卖点**并只渲染它、不与其他张重复；
     * 无 seriesPlan 时才回退按序号取单个卖点。并补最小【画面文案】结构，避免降级张丢失卖点文字。
     * @param index 本张序号(1-based)  @param seriesPlan 全局【总分析】(含系列文案规划)，可为空
     */
    private String buildMainPrompt(ProductContext ctx, int index, String seriesPlan) {
        String cat = ctx.getCategory() == null ? "" : ctx.getCategory();
        String leaf = cat.contains(">") ? cat.substring(cat.lastIndexOf('>') + 1).trim() : cat;
        java.util.List<String> sp = ctx.getVisual().getSellingPoints();
        boolean hasPlan = seriesPlan != null && !seriesPlan.isBlank();
        StringBuilder b = new StringBuilder();
        b.append("为电商主图生成营销场景：将白底图中的产品（").append(leaf)
         .append("）自然融入它【真实使用场景】的高级感环境中——根据该产品的实际用途判断场景"
               + "（如花洒→浴室淋浴墙面/湿区，挂钩/置物架→对应的墙面或厨卫收纳位，厨具→厨房台面等），"
               + "让产品出现在买家真实使用它的地方，而非抽象空场景。"
               + "保持产品主体真实、居中、留白得当，且【必须有合理支撑不浮空】"
               + "（挂墙的贴墙、放置的落在台面/地面），符合物理受力，适合电商主图。");
        if (hasPlan) {
            // A2 核心：不指定具体卖点，而是锚定到全局分配表的本张条目，杜绝与 seriesPlan 冲突
            b.append("\n【本图卖点·必须服从全局分配】严格采用上文【系列文案规划】中分配给第 ")
             .append(index).append(" 张的卖点，只渲染这一个卖点，禁止与其他张的卖点重复或混用。");
        } else {
            String point = sp.isEmpty() ? "" : sp.get((Math.max(1, index) - 1) % sp.size());
            b.append("突出本图卖点：").append(point).append("。");
        }
        // A2：补最小【画面文案】结构，保证降级张也有可渲染的卖点文字（否则文字整个缺失）
        b.append("\n【画面文案】把本图卖点做成：主标题(≤8字醒目大字)+副标题(≤15字一句解释)+2个卖点标签(≤6字/个)，"
               + "排版整齐、与背景高对比、无错别字、不遮挡产品关键结构。");
        return b.toString();
    }

    /** 生图带重试（bug1：主图/详情单张失败不静默丢，重试 maxRetry 次）。M10：撞 429 限流时指数退避后再重试。 */
    private boolean genWithRetry(String prompt, List<String> refs, String white, String out, String aspect, int maxRetry) {
        for (int a = 0; a <= maxRetry; a++) {
            try {
                if (imageGen.generateImageMulti(prompt, refs, white, out, null, aspect)) return true;
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                boolean rateLimited = msg.contains("429") || msg.contains("RESOURCE_EXHAUSTED")
                        || msg.contains("rate") || msg.contains("Too Many");
                log.warn("生图第 {} 次失败{}: {}", a + 1, rateLimited ? "(限流)" : "", msg);
                if (rateLimited && a < maxRetry) {
                    long waitMs = Math.min(16000, 2000L * (1L << Math.min(3, a)));
                    try { Thread.sleep(waitMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        }
        return false;
    }

    /** 详情图专用重试：参考图用 contain(letterbox)，避免主图被 cover 裁边导致 AI 漏画内容。 */
    private boolean genWithRetryDetail(String prompt, List<String> refs, String white, String out, int maxRetry) {
        for (int a = 0; a <= maxRetry; a++) {
            try {
                if (imageGen.generateImageMultiDetail(prompt, refs, white, out, "9:16")) return true;
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                boolean rateLimited = msg.contains("429") || msg.contains("RESOURCE_EXHAUSTED")
                        || msg.contains("rate") || msg.contains("Too Many");
                log.warn("详情图生图第 {} 次失败{}: {}", a + 1, rateLimited ? "(限流)" : "", msg);
                if (rateLimited && a < maxRetry) {
                    long waitMs = Math.min(16000, 2000L * (1L << Math.min(3, a)));
                    try { Thread.sleep(waitMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        }
        return false;
    }

    /**
     * 开品模式专用重试：quality=low，走 ImageGenerationService.generateImageMultiLowQuality。
     *
     * <p>08.04 修正：读超时**恢复重试**。08.03 曾据"超时=上游拥塞，重试同样会超"关掉重试，
     * 但 08.04 实测否证了那个前提——用户跑 10 张时 <b>同一时间窗内 6 张成功、4 张读超时</b>；
     * 若上游整体拥塞不该有 6 张正常返回。同时段独立压测 8 并发 3 图输入：8/8 成功，
     * 最快 64s / 中位 93s / 最慢 110s。故超时是**单请求级别的抖动**（个别请求在上游挂住），
     * 不是全局降级 → 换一次请求就有很大概率成功，关掉重试等于把可恢复的抖动变成永久失败。
     *
     * <p>配套：readTimeout 定在 420s（见 GptImageAgent）。实测长尾会随持续负载往上漂
     * （连续三轮 8 并发：157s → 205s → 199s，24/24 全成），故阈值不能贴着单轮长尾定，
     * 否则会把"只是这轮偏慢"的请求判死。maxRetry 同时从 2 降到 1：420×2=14 分钟已是单图上限，
     * 再加一次只是让用户多等而收益极低。
     *
     * <p><b>重试期间必须放开 GEN_CONC 许可</b>（08.04 定位 3/10 惨败的真因）：调用方原来把整个
     * 3 次重试圈在 acquire/release 之间，一张挂住的图就霸占一个许可最长 720s（240s×3）。
     * 8 个许可被这样占掉几个后，后面的图排队等许可，而<b>排队时间算在它们自己的 readTimeout 里</b>
     * → 还没发出请求就已耗掉预算，于是越往后成功率越低（用户实测 6/10 → 3/10）。
     * 现在每次尝试各自 acquire/release，失败的图在等待重试的间隙把坑让给别人。
     */
    private boolean genWithRetryKaipin(String prompt, List<String> refs, String white, String out, String aspect, int maxRetry)
            throws InterruptedException {
        for (int a = 0; a <= maxRetry; a++) {
            GEN_CONC.acquire();
            try {
                if (imageGen.generateImageMultiLowQuality(prompt, refs, white, out, aspect)) return true;
            } catch (com.gofu.cloud.service.agent.UpstreamQuotaExhaustedException qe) {
                throw qe;   // 额度耗尽：重试一定同样失败，穿透到批次循环让整批停下
            } catch (Exception e) {
                boolean timedOut = e instanceof java.net.SocketTimeoutException
                        || e.getCause() instanceof java.net.SocketTimeoutException
                        || (e.getMessage() != null && e.getMessage().contains("Read timed out"));
                log.warn("[开品生图] 第 {}/{} 次失败{}: {}", a + 1, maxRetry + 1,
                        timedOut ? "(上游读超时,将重试)" : "", e.getMessage());
            } finally {
                GEN_CONC.release();   // 重试等待期间不占许可，让别的图能跑
            }
            if (a < maxRetry) Thread.sleep(3000);
        }
        return false;
    }

    /**
     * 主图比例白名单校验：接受 5 档 gpt-image-2 合法比例 + "auto"（透传，由 resolveAutoAspect 按白底图推断），
     * 其余回退 auto（M18-R3：不再强制 1:1，避免非方产品被塞进方框裁切/留白）。
     */
    private String normalizeAspect(Object raw) {
        String a = raw instanceof String s ? s.trim() : "";
        return switch (a) {
            case "1:1", "3:4", "4:3", "9:16", "16:9", "auto" -> a;
            default -> "auto";
        };
    }

    /** M18-P0-C：全项目统一的花洒品类判定（花洒 或 淋浴）。消除"只花洒/花洒||淋浴"多口径分裂。 */
    static boolean isShowerCategory(String category) {
        return category != null && (category.contains("花洒") || category.contains("淋浴"));
    }

    /**
     * M19：刚性细杆/框架类品类判定（架类：锅盖架/挂钩/刀架/置物架/收纳架/沥水架等）。
     * 这类产品是细钢丝/薄框结构，主图 2~N 张一旦按多角度序列大幅旋转，AI 会重新臆造三维几何 →
     * 结构变形/穿模/违背物理（07.11 锅盖架"米奇耳朵红蝴蝶结"即此）。故对这类品类主图强制正面系 + 白底图强锁结构。
     * 与 deriveProductTypeForGen 的 isShelf 判定同源，抽出复用。
     */
    static boolean isStructuralRigidCategory(String category) {
        String c = normalizeCategory(category);
        if (c.isBlank() || isShowerCategory(c)) return false;
        String leaf = c.contains(">") ? c.substring(c.lastIndexOf('>') + 1).trim() : c;
        return c.contains("厨房挂件") || c.contains("挂钩") || c.contains("锅盖架")
            || c.contains("刀架") || c.contains("置物架") || c.contains("收纳架")
            || c.contains("沥水") || leaf.contains("架");
    }

    /** M18-P0-C：category 分隔符归一化（全角＞/›/半角混用 → 统一半角 >），防叶子解析口径不一致。 */
    static String normalizeCategory(String category) {
        return category == null ? "" : category.replace('＞', '>').replace('›', '>').trim();
    }

    /**
     * category 末段派生 productType：花洒/淋浴→"花洒"；厨房挂件/锅盖架/刀架等架类→"架类:&lt;叶子&gt;"
     * （下游 ImageGenService.isShelf 按前缀判定、按叶子名选品种 prompt）；其余→末段。
     * M18-P0-C：统一花洒判定、归一化分隔符、收紧架类判定（含"架"需排除花洒且不再空类目兜底架类）。
     */
    private String deriveProductTypeForGen(String rawCategory, String mainItem) {
        String category = normalizeCategory(rawCategory);
        if (category.isBlank()) return "未知";   // 不再静默兜底"架类"，避免未知品类走错生图分支
        if (isShowerCategory(category)) return "花洒";
        String leaf = category.contains(">") ? category.substring(category.lastIndexOf('>') + 1).trim() : category.trim();
        // 架类品（家装主材>厨房>厨房挂件 下的刀架/挂钩/锅盖架/沥水架/收纳架/置物架等）。
        // 花洒已在上面 return，这里 leaf.contains("架") 不会误吞花洒；仍显式列关键词优先。
        boolean isShelf = category.contains("厨房挂件") || category.contains("挂钩") || category.contains("锅盖架")
                || category.contains("刀架") || category.contains("置物架") || category.contains("收纳架")
                || category.contains("沥水") || leaf.contains("架");
        // 架类款式细分（如吸盘/落地锅盖架）靠主件名区分，把主件名一并带上供下游 shelfPick 款式分组判定。
        if (isShelf) return ("架类:" + (leaf.isBlank() ? "" : leaf) + " " + (mainItem == null ? "" : mainItem)).trim();
        return leaf.isBlank() ? "未知" : leaf;
    }

    // ── 多主图系列差异化（自 ele-business-java GenerateController 原样迁入，M9）──
    // 同场景多角度系列：第1张建基调，2~N张不同拍摄角度+不同卖点营销文案，产品主体100%一致。

    /**
     * M18-R1：文字渲染指令（照搬羽刃 index.html:1622）。withText 时每张 prompt 加，
     * 明确要求生图模型把分析产出的【画面文案】作为真实中文渲染到画面——补回"无画面文案"的根因。
     */
    // 08.04 A项：构图库文字的「只借版式·产品信息作废」围栏三件套。
    // 抽成常量而非内联字面量，是为了离线 prompt 台（test 源集 PromptLab）能按标记定位围栏——
    // 它的 --variant old 要把围栏摘掉还原成旧的裸注入，好在同一次运行里出可比的 A/B 两组图。
    // 若这三个串改了文案，PromptLab 会显式报错而不是静默给出"其实是 new"的 old 组（那会让结论失真）。
    public static final String LIB_FENCE_MARK  = "【版式方案·只借版式·产品信息一律作废】";
    public static final String LIB_FENCE_OPEN  = "--- 以下文字仅供借版式（其中的产品信息已作废）---";
    public static final String LIB_FENCE_CLOSE = "--- 以上文字仅代表版式 ---";

    private static final String TEXT_RENDER_INSTRUCTION =
        "【文字渲染要求】请把本方案【画面文案】中的主标题、副标题和卖点标签作为清晰可读的中文文字渲染在画面合适位置："
        + "字体现代简洁、排版整齐、与背景高对比、无错别字、不遮挡产品主体关键结构；"
        + "除这些卖点文案外，画面不要出现其他多余文字、水印或乱码。";

    /**
     * M18 重构：仿羽刃自定义模式最终 prompt 组装（index.html:1625-1635）。每张最终 prompt 从前到后：
     * 品类subjectLock(R5锚点) → 【总分析】前置(R4) → 本张方案(base) → 风格(R5) → 系列连贯性+角度(R2) →
     * 文字渲染指令(R1) → 品类negative。
     * @param seriesPlan 全局【总分析】(含系列文案规划)  @param subjectLock 品类主体一致性约束
     * @param negative 品类禁止项  @param styleReq 改图风格文案  @param withText 是否渲染画面文案
     * @param structLock M19：刚性细杆/框架类品类——强制正面系角度 + 白底图强锁结构（防旋转臆造变形）
     */
    /**
     * 0a卖点侧：取第 idx 张(0-based)主图的卖点候选词列表。首图(idx=0)优先用高转化整句(运营精选主标题，
     * 单独一个候选)，无高转化句则退回该张候选池；其余张取 libSellPointCandidates[idx](已按该张构图tags
     * 过滤，2-3个候选)。库未命中(列表空)返回空列表→buildSeriesPrompt 不注入。
     */
    private List<String> sellPointFor(int idx, List<List<String>> libSellPointCandidates, String hiConvHeadline) {
        if (idx == 0 && hiConvHeadline != null && !hiConvHeadline.isBlank()) return List.of(hiConvHeadline);
        if (libSellPointCandidates == null || idx >= libSellPointCandidates.size()) return List.of();
        List<String> cands = libSellPointCandidates.get(idx);
        return cands == null ? List.of() : cands;
    }

    /** 旧签名重载(单图重生等不注入库卖点的调用走这里，libSellCandidates=空)。 */
    private String buildSeriesPrompt(String basePrompt, int currentIndex, int totalCount, String seriesPlan,
                                     String subjectLock, String negative, String styleReq, boolean withText,
                                     boolean structLock, boolean isShower, boolean fromLib) {
        return buildSeriesPrompt(basePrompt, currentIndex, totalCount, seriesPlan, subjectLock, negative,
                styleReq, withText, structLock, isShower, fromLib, List.of());
    }

    /**
     * @param libSellCandidates 07.31：本张按构图tags过滤后的卖点候选词(2-3个，库命中时非空)。
     *   非空→把候选词(不是单一答案)连同本张画面场景一起给AI，AI在候选内挑最贴合画面的一个、允许微调措辞，
     *   而非照搬库文案——解决"卖点与画面语义错配"+"措辞生硬"。构图库定版式，候选词定内容方向。空→不注入(原逻辑)。
     */
    private String buildSeriesPrompt(String basePrompt, int currentIndex, int totalCount, String seriesPlan,
                                     String subjectLock, String negative, String styleReq, boolean withText,
                                     boolean structLock, boolean isShower, boolean fromLib, List<String> libSellCandidates) {
        String base = basePrompt == null ? "" : basePrompt.trim();
        StringBuilder sb = new StringBuilder();
        // R5：品类主体一致性约束前置（最高优先级锚点，锁产品结构/材质/logo/物理合理性）
        if (subjectLock != null && !subjectLock.isBlank()) sb.append(subjectLock.trim()).append("\n\n");
        // M19：架类/挂钩等细杆框架结构，白底图强锁——最高优先级，紧跟 subjectLock，防AI旋转臆造把结构画变形。
        // 关键：约束是"双向忠于白底图"——白底图有的造型件(如米奇耳朵/蝴蝶结/卡通脸/印字)必须1:1保留，
        // 白底图没有的不要加；绝不是"一律删装饰件"(那会抹掉产品真实设计特征)。
        // 08.06 删除原【结构强锁】段（322字）：与 subjectLock（品类库的【商品约束】）说的是同一件事
        //   ——"照白底图 1:1 复刻框架走线/杆件数/层数/卡位/接水盘/造型件"，两段措辞不同但信息重合；
        //   末句"前后遮挡/不穿模/不悬空"又与无条件追加的【三维层级与禁止穿模】重复第三遍。
        //   1500 字是官方给的精度上限，而主图原本 3159 字（208%）——同一个约束说四遍不会比说一遍更有效，
        //   只会挤掉真正需要被读到的指令。故此处不再重复，structLock 现仅用于 buildAngleConstraint 的分支判定。
        // R4：【总分析】前置作产品物理识别 + 全局卖点分配强锚点（不再降级到末尾"勿渲染"）
        if (seriesPlan != null && !seriesPlan.isBlank())
            sb.append("【总分析·产品与系列规划】\n").append(seriesPlan.trim()).append("\n\n");
        // 本张分析方案（含本图卖点、画面文案、场景构图）
        // 08.04 A项：库命中(fromLib)时给构图库文字套「只借版式·产品信息作废」围栏。
        //   根因：main-compositions.json 的 构图/核心主体 字段带的是**另一款商品的实物描述**
        //   （锅盖架落地 row0 = "完整锅盖架位于右侧并承托红色锅盖"），原来裸注入在中性标题
        //   【第 N 张方案】下面，模型读起来就是"这张图该画什么" → 照别款画。
        //   写法照抄 image-shelf-main.txt:35-40 —— 那套是 08.02 A/B 实测验证过的（同白底图同构图条目，
        //   改前出杯架+一堆杯子、改后连跑2次都出真实筷子筒，证据 shots/ab-A-current.jpg vs ab-C-final-run*.jpg）。
        //   位置不动(主图路径本来就是 subjectLock 第1段、构图第4段，顺序已对)，本次只加围栏这一个变量。
        //   fromLib=false(GPT 现编)时**不套**：那段是照着白底图现编的、描述的就是本款，套围栏会把真描述作废掉。
        if (fromLib) {
            // 08.06 压缩免责（-320字）：原来三句话反复申明"这是别款/禁止照搬/以白底图为准"。
            //   而 08.06 已从源头把污染字段删掉（assembleComposition 只取版式字段，
            //   核心主体/视觉记忆点/风格与画质 不再进 prompt），围栏要防的东西少了一大半，
            //   剩下的用一句说清即可。
            // 08.06 第二轮：「参考图/参考图1」那句(44字)改为**按需追加**。
            //   分级品类(锅盖架/置物架/支架挂钩等 63 行)经第二轮裁字段后已 0 行含"参考图"字样，
            //   对它们说"它提到的参考图不是你收到的图"是在凭空引入一个 prompt 里不存在的概念——
            //   反而可能让模型去找第二张参考图。只有旧 baked 格式(花洒喷头 41 行全部含"参考图N")
            //   才真需要这句消歧，故改成检测 base 实际内容后再决定加不加。
            String refDisclaim = base.contains("参考图")
                    ? "它提到的「参考图/参考图N」不是你收到的任何一张图（你收到的第一张是本款白底图，只定产品、不定版式）。"
                    : "";
            sb.append(LIB_FENCE_MARK).append('\n')
              .append("下面这段文字是从**另一款商品**的图上反推的，只用来定**版式**："
                    + "视角俯仰、主体在画面中的位置与占比、信息栏分区、功能小图数量与排布、标题与标签位置、"
                    + "被收纳物的摆放手法。其中出现的产品名称、颜色、材质、层数、部件形状、具体摆了什么物品，"
                    + "一律与本次无关、禁止照搬；与白底图冲突时无条件以白底图为准。")
              .append(refDisclaim).append('\n')
              .append(LIB_FENCE_OPEN).append('\n')
              .append(base).append('\n')
              .append(LIB_FENCE_CLOSE).append('\n');
        } else {
            sb.append("【第 ").append(currentIndex).append(" 张方案】\n").append(base).append("\n");
        }
        // 0a 卖点侧(07.31改)：给候选词+允许AI在候选内挑并微调措辞，而非照搬单一答案——
        //   候选池已按本张构图的tags过滤到语义相关分组，AI在此范围内选最贴合上方【第N张方案】(构图库)所描绘画面场景的一个。
        //   首图(第1张)候选通常只有高转化整句一个，其余张2-3个候选。空则不注入(走 base 里 GPT 现编/泛词)。
        if (libSellCandidates != null && !libSellCandidates.isEmpty()) {
            String candList = libSellCandidates.stream().map(w -> "【" + w.trim() + "】").reduce((a, b) -> a + b).orElse("");
            // 08.04 A项连带：库命中时上方那节标题已从【第N张方案】改成围栏，这里的指代要跟着改，
            // 否则模型被指向一个 prompt 里不存在的小节名。
            String planRef = fromLib ? "上方" + LIB_FENCE_MARK : "上方【第 " + currentIndex + " 张方案】";
            sb.append("\n【本图卖点·参考基调】").append(planRef).append("里那段版式文字所描绘的**画面场景/版式**是这张图要照的（产品本体仍以白底图为准）。"
                    + "从以下候选卖点中选出最贴合这个画面场景的一个作为主标题基调：").append(candList)
              .append("。可以在候选词原意基础上改写措辞使其更贴合画面(不要求逐字照搬)，做成醒目主标题(≤10字)+一句副标题解释，"
                    + "只强调选中的这一个方向，禁止与其他张的卖点重复或混用；文字位置/字号/色块版式以上方方案指定的文字区为准。\n");
        }
        // R5：改图风格直拼进生图 prompt（原来只喂分析）
        if (styleReq != null && !styleReq.isBlank()) sb.append("\n【画面风格】").append(styleReq.trim()).append("\n");
        // 系列连贯性 + 角度约束（R2 恢复多角度+防变形）
        // 08.06：totalCount==1 时整段跳过——只出一张图，"与第1张保持一致""各张可明显不同"
        //   这类跨张约束全是废话（库命中时 281 字、现编时 380 字+角度约束）。
        //   1500 字是精度上限，单张生成时白扔两三百字在无意义的段落上，会挤掉真正要被读到的指令。
        if (totalCount <= 1) {
            // 单张：只补一句产品原生文字要求（这条与张数无关，是唯一有用的部分）
            sb.append("\n【产品原生文字】产品本体上的 LOGO/品牌名/型号/标签/刻度须清晰正确，不得模糊、变形或消失。\n");
        } else if (fromLib) {
            // 库命中：构图/机位由构图库指定(人工筛过、每套版式各异)。只保留"产品本体一致"约束，
            // 去掉"同场景/同色调/同背景/连续感"和 buildAngleConstraint 的 flat 正面序列——
            // 那两层是为"无库时防AI大旋转变形"设计的兜底，会把库的差异化机位/版式抹平→两次生图雷同(防同质化失效)。
            sb.append(String.format("""

                    【系列一致性·仅锁产品本体】这是同一产品系列的第 %d/%d 张：
                    1. 产品主体必须100%%一致：外形、颜色、材质、品牌标识、关键结构完全相同
                    2. **产品原生文字必须与第1张完全相同**：本体上的LOGO/品牌名/型号/标签/刻度，字形/位置/颜色/清晰度一致，禁止模糊变形消失
                    3. 本张的构图、机位、景别、场景版式**以上方%s里那段版式文字指定的为准**，各张可明显不同（这是防同质化的关键，不要强行统一成同一机位）；但该段文字里的产品信息一律作废，产品本体只看白底图
                    4. 禁止：产品变形、产品原生文字错误/模糊
                    """.trim(), currentIndex, totalCount, LIB_FENCE_MARK));
            // 不追加 buildAngleConstraint：机位由库方案主导，产品不变形已由 subjectLock+structLock 保障。
        } else {
            sb.append(String.format("""

                    【系列连贯性·最高优先级】这是同一场景系列拍摄的第 %d/%d 张：
                    1. 产品主体必须100%%一致：外形、颜色、材质、品牌标识、关键结构完全相同
                    2. **产品原生文字必须与第1张完全相同**：产品本体上的LOGO、品牌名、型号、按钮标签、刻度等，字形/位置/颜色/清晰度一致，禁止模糊变形消失
                    3. 场景类型必须完全一致（浴室保持浴室、厨房保持厨房）
                    4. 整体色调、光线氛围、背景材质保持一致，营造"同一时间同一地点"的连续感
                    5. 允许变化：拍摄角度、景别(远近)、场景中摆放位置、光照角度、**画面营销文案（每张按本图卖点不同）**
                    6. 禁止：场景类型切换、色调剧变、产品变形、产品原生文字错误/模糊、风格跳跃
                    7. 最终效果：同一场景不同角度/景别拍同一产品的连续镜头，每张用不同营销文案强调不同卖点
                    """.trim(), currentIndex, totalCount));
            sb.append(buildAngleConstraint(currentIndex, totalCount, structLock));
        }
        // 花洒出水物理（#1）：若本张演示出水，水流必须从喷面正下方成束喷出、强劲有力如瀑布，
        // 不得从侧面/斜向乱喷、不得软弱无力或雾化飘散。仅花洒品类追加，不污染其它品类。
        if (isShower)
            sb.append("\n\n【出水形态·仅当画面展示出水时】若本张展示花洒喷水：水流必须自喷头面板正下方垂直向下、"
                    + "成密集平行的强劲水柱束（瀑布/大水量花洒既视感），水流饱满有力、方向笔直向下；"
                    + "严禁水流从花洒侧面或斜向喷出、严禁水流软弱稀疏/雾化飘散/方向散乱；"
                    + "喷头出水面朝向合理（面朝下或斜向使用者），符合真实手持花洒的出水物理。");
        // R1：文字渲染指令（补回画面文案）
        if (withText) sb.append("\n\n").append(TEXT_RENDER_INSTRUCTION);
        // 品类禁止项收尾
        if (negative != null && !negative.isBlank()) sb.append("\n\n").append(negative.trim());
        return sb.toString();
    }

    /**
     * 角度差异化约束。第1张正面基调；2~N 张按 selectAngleSequence 走"正面系温和序列"
     * （景别近远/构图位置/微侧≤15度），强约束"仅换景别机位、产品本体结构不变形、有支撑不浮空"。
     * M19-P3：原来非架类走大角度旋转(侧/俯/45度)，对正面白底图 image2image 会致浮空/穿模/变形，
     * 现全品类统一走正面系温和策略，对齐羽刃"变化交给分析阶段场景构图驱动、不强制大旋转"。
     * structLock（架类/挂钩细杆框架）另有更严的专属 flat 序列。
     */
    private String buildAngleConstraint(int currentIndex, int totalCount, boolean structLock) {
        if (currentIndex == 1) {
            return """

                【第1张·基调建立】
                产品主视角（正面或正面45度），清晰展示产品正面特征、品牌LOGO、核心卖点。
                这张图将作为后续图片的参考基准，必须完整呈现产品全貌。
                **画面营销文案**：根据卖点设计本图营销文案（主标题、副标题、卖点标签），强调第1个核心卖点
                """;
        }
        // M19：细杆框架类——正面系微变化序列，禁止大角度旋转
        if (structLock) {
            String[] flat = {
                "正面平视中景（正对镜头，展示完整框架全貌，与第1张同视角但机位略拉远/换构图位置）",
                "核心功能区正面近景特写（镜头拉近放大挂位/卡位/接水盘等功能部位，仍正面视角）",
                "正面微侧≤15度（机位仅轻微偏移带一点立体感，产品本体结构/杆件走向不变形）",
                "材质与细节正面特写（拉近展示金属表面质感/焊点/防滑处理，正面视角）"
            };
            String shot = flat[(currentIndex - 2) % flat.length];
            return String.format("""

                【第%d张·角度约束·细杆框架防变形·强制执行】
                本图采用：%s。
                - **产品必须正对镜头**，靠景别(远近/特写)与画面构图位置区分各张，**严禁侧视/俯视/仰视/背面等大角度旋转**
                - 细杆/薄框结构在大角度下极易被AI臆造成变形几何，故本品类只做正面系微变化
                - 产品本体的框架走线、杆件数量与走向、层数、挂位/卡位、底座/接水盘形状**严格照白底图不变**，不得因换景别而变形/拉伸/增减部件
                - 保持产品主体完整可见、不被裁切；被收纳物与产品前后遮挡、支撑受力符合物理，不穿模不悬空
                **产品原生文字**：参考第1张，产品本体文字/LOGO与第1张完全一致
                **画面营销文案**：可与前面不同，设计新营销标题强调第%d个卖点
                """, currentIndex, shot, currentIndex);
        }
        String[] angles = selectAngleSequence(totalCount);
        String currentShot = angles[(currentIndex - 2) % angles.length];
        return String.format("""

                【第%d张·角度约束·强制执行】
                本图采用：%s。
                - 靠**景别(远近/特写)、画面构图位置、≤15度轻微机位偏移**与前面各张区分，形成系列展示
                - **严禁侧视/俯视/仰视/背面等大角度旋转**：对着正面参考图大旋转会让模型脑补看不见的几何，导致产品变形/穿模/浮空
                - 产品本体的结构、比例、部件数量与位置、轮廓、侧边缘几何**严格照参考图保持不变**，不得因换景别而变形、拉伸、增减部件
                - 产品必须有真实支撑（底座/挂架/接触面），不得悬空浮空；与台面/墙面接触处有清晰接触边界与合理阴影，符合物理与重力
                - 保持产品主体完整可见、不被裁切
                **产品原生文字**：参考第1张，产品本体文字/LOGO与第1张完全一致
                **画面营销文案**：可与前面不同，设计新营销标题强调第%d个卖点或从新景别证明功能
                """, currentIndex, currentShot, currentIndex);
    }

    /**
     * 按总张数返回景别序列（不含第1张正面基调）。
     * M19-P3：对齐羽刃——羽刃主图不强制大角度旋转，靠景别(远近/特写)+构图位置+轻微机位偏移区分各张，
     * 变化交给分析阶段的【场景构图】驱动。原"正面45度侧视/俯视45/左侧45斜视"等大角度旋转，对着一张
     * 正面白底图做 image2image 时会让模型脑补看不见的几何→浮空/穿模/结构变形(07.11 花洒/挂钩反馈)。
     * 故改为"正面系温和序列"：景别近远 + 构图位置 + 微侧≤15度，杜绝侧/俯/仰/背大旋转。
     */
    private String[] selectAngleSequence(int totalCount) {
        if (totalCount <= 3) {
            return new String[]{
                "正面平视中景（正对镜头，与第1张同视角但机位略拉远或换画面构图位置区分）",
                "核心部件正面近景特写（镜头拉近放大功能区/出水口等核心部件，仍正面视角）"
            };
        } else if (totalCount <= 5) {
            return new String[]{
                "正面平视中景（机位略拉远或换构图位置，展示完整全貌）",
                "核心部件正面近景特写（拉近放大核心功能部件，正面视角）",
                "材质局部特写（拉近展示表面质感/LOGO/细节，正面视角）",
                "正面微侧≤15度（机位仅轻微偏移带一点立体感，产品结构不变形）"
            };
        } else {
            return new String[]{
                "正面平视中景（机位略拉远，展示完整全貌）",
                "核心部件正面近景特写（拉近放大核心功能部件）",
                "材质局部特写（拉近展示表面质感/LOGO）",
                "正面微侧≤15度（轻微机位偏移带立体感，结构不变形）",
                "功能演示正面近景（正面展示使用/出水状态，产品朝向不变）",
                "正面平视全景（正对镜头稍拉远，展示完整全貌与场景）"
            };
        }
    }

    /**
     * M18-R3：auto 比例解析——按白底图真实宽高吸附到最近的 gpt-image-2 合法比例（仿羽刃 resolveAutoAspect）。
     * requested 为具体比例(非auto)时原样返回；auto/空时读图推断，读图失败回退 1:1。
     */
    private String resolveAutoAspect(String requested, String whiteFile) {
        if (requested != null && !requested.isBlank() && !"auto".equals(requested)) return requested;
        try {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(new File(whiteFile));
            if (img == null) return "1:1";
            double r = (double) img.getWidth() / img.getHeight();
            // 吸附到最近的 5 档合法比例
            String[] cands = {"1:1", "3:4", "4:3", "9:16", "16:9"};
            double[] ratios = {1.0, 3.0 / 4, 4.0 / 3, 9.0 / 16, 16.0 / 9};
            int best = 0; double bestDiff = Double.MAX_VALUE;
            for (int i = 0; i < cands.length; i++) {
                double d = Math.abs(Math.log(r) - Math.log(ratios[i]));
                if (d < bestDiff) { bestDiff = d; best = i; }
            }
            return cands[best];
        } catch (Exception e) {
            log.warn("resolveAutoAspect 读图失败({})，回退 1:1: {}", whiteFile, e.getMessage());
            return "1:1";
        }
    }
}
