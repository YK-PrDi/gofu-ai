package com.gofu.local.service.listing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gofu.local.model.SemiAutoScan;
import com.gofu.local.service.erp.KuaimaiService;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 导入外部成品图 → 建云端 ProductContext（供风格迁移②/上新用）。
 *
 * <p>职责分工：读本地文件是本地的活；建 context / 存图归云端。本 service 在本地读图 → base64
 * → 调云端 {@code /api/gen/upload-image}(转 COS 拿公网 URL) → 组 context → 调云端 {@code POST /api/context}。
 * 复用 SemiAutoService.scanProduct 的角色目录识别（主图/详情）。
 */
@Service
public class StyleImportService {

    private static final Logger log = LoggerFactory.getLogger(StyleImportService.class);
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final String cloudBase;
    private final SemiAutoService semiAutoService;
    private final KuaimaiService kuaimaiService;
    private final AccessoryRuleService accessoryRuleService;
    private final CostService costService;
    private final PricingService pricingService;
    private final ObjectMapper om = new ObjectMapper();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build();

    public StyleImportService(@Value("${gofu.cloud.base-url:http://127.0.0.1:5020}") String cloudBase,
                              SemiAutoService semiAutoService, KuaimaiService kuaimaiService,
                              AccessoryRuleService accessoryRuleService,
                              CostService costService, PricingService pricingService) {
        this.cloudBase = cloudBase != null ? cloudBase.replace("localhost", "127.0.0.1") : "http://127.0.0.1:5020";
        this.semiAutoService = semiAutoService;
        this.kuaimaiService = kuaimaiService;
        this.accessoryRuleService = accessoryRuleService;
        this.costService = costService;
        this.pricingService = pricingService;
    }

    // ── 异步导入进度：导入是单次阻塞调用(上传16张+反推刷ERP缓存+云端出21个SKU方案+AI标题≈90秒)，
    //    同步等会让前端看着像卡死。改后台线程跑、按阶段写 Progress，前端轮询 /import-progress 显示"跑到哪步+已用时"。
    private final ExecutorService importPool = Executors.newFixedThreadPool(2);
    private final Map<String, Progress> importProgress = new ConcurrentHashMap<>();

    /** 一次导入的进度快照。phase=当前阶段中文名，pct=0..100，done/error/result 终态用。 */
    public static class Progress {
        public volatile String phase = "排队中";
        public volatile int pct = 0;
        public volatile boolean done = false;
        public volatile String error;            // 非空=失败
        public volatile Map<String, Object> result;   // done=true 时的 importToContext 返回值
        public volatile String contextId;             // 建完context即置(42%),供前端中途载入实时出图,不必等生成方案完
        public final long startedAt = System.currentTimeMillis();
        void set(String ph, int p) { this.phase = ph; this.pct = p; }
    }

    /**
     * 异步识别段：只跑 上传→反推SKU→配件→白底兜底→建context，立即返回。前端拿 importId 轮询 getProgress。
     * 识别/生成分离：result 带 {contextId, category, productName, skus, warnings}，供前端确认后回传 generate-layout。
     */
    public void recognizeAsync(String importId, String folderName, List<UpImg> mainImgs, List<UpImg> detailImgs,
                               List<UpImg> whiteImgs, List<UpImg> skuImgs) {
        Progress pg = new Progress();
        importProgress.put(importId, pg);
        importPool.submit(() -> {
            try {
                Map<String, Object> out = recognizeToContext(folderName, mainImgs, detailImgs, whiteImgs, skuImgs, pg);
                pg.result = out; pg.set("识别完成", 100); pg.done = true;
            } catch (Exception e) {
                log.warn("[导入·识别异步] 失败: {}", e.getMessage(), e);
                pg.error = e.getMessage() == null ? e.toString() : e.getMessage();
                pg.done = true;
            }
        });
    }

    /**
     * 异步生成段：用户确认识别结果后调，跑 出方案→AI标题→挂SKU图→后端算价回填。
     * @param skus 识别段返回、用户确认后回传的主件+配件清单(itemCode/name/role)
     * @param profitRate 前端利润率(&lt;=0 回退 PricingService 默认)
     */
    public void generateLayoutAsync(String genId, String contextId, String category, String productName,
                                    List<Map<String, Object>> skus, List<UpImg> skuImgs, int planCount, double profitRate) {
        Progress pg = new Progress();
        pg.contextId = contextId;   // 生成段一开始即知 contextId,前端可实时刷预览
        importProgress.put(genId, pg);
        importPool.submit(() -> {
            try {
                Map<String, Object> out = generateLayout(contextId, category, productName, skus, skuImgs, pg, planCount, profitRate);
                pg.result = out; pg.set("完成", 100); pg.done = true;
            } catch (Exception e) {
                log.warn("[导入·生成异步] 失败: {}", e.getMessage(), e);
                pg.error = e.getMessage() == null ? e.toString() : e.getMessage();
                pg.done = true;
            }
        });
    }

    public Progress getProgress(String importId) { return importProgress.get(importId); }

    /**
     * 批量流复用入口：给一个商品文件夹(本地路径)走导入链(建context→快麦拉白底→云端出方案+补SKU图)。
     * 目的:批量流"缺图·可AI生成"按钮复用已验证的导入补生逻辑，不重写生图。读本地图→base64→转 importAsync。
     * @param folderPath 商品文件夹绝对路径(内含 主图/详情/白底图/sku 子目录)；folderName 取其目录名(供品类/主件解析)
     */
    @SuppressWarnings("unchecked")
    public void importAsyncFromFolder(String importId, String folderPath) {
        File dir = new File(folderPath);
        String folderName = dir.getName();
        List<UpImg> main = readDirImgs(dir, "主图", "main");
        List<UpImg> detail = readDirImgs(dir, "详情", "detail");
        List<UpImg> white = readDirImgs(dir, "白底", "white");
        List<UpImg> sku = readDirImgs(dir, "sku", "款式", "颜色");
        // 批量流复用路径:识别+生成一步到底(不停在确认页)，套数默认3、利润率默认。顺带获得后端算价。
        Progress pg = new Progress();
        importProgress.put(importId, pg);
        importPool.submit(() -> {
            try {
                Map<String, Object> rec = recognizeToContext(folderName, main, detail, white, sku, pg);
                String contextId = String.valueOf(rec.get("contextId"));
                String category = String.valueOf(rec.getOrDefault("category", ""));
                String productName = String.valueOf(rec.getOrDefault("productName", ""));
                List<Map<String, Object>> skus = (List<Map<String, Object>>) rec.getOrDefault("skus", List.of());
                Map<String, Object> out = generateLayout(contextId, category, productName, skus, sku, pg, 3,
                        PricingService.DEFAULT_PROFIT_RATE);
                // 识别段告警并入生成段结果，前端一次看全
                List<Object> recWarns = (List<Object>) rec.getOrDefault("warnings", List.of());
                if (!recWarns.isEmpty()) {
                    List<Object> merged = new ArrayList<>((List<Object>) out.getOrDefault("warnings", List.of()));
                    merged.addAll(0, recWarns);
                    out.put("warnings", merged);
                }
                pg.result = out; pg.set("完成", 100); pg.done = true;
            } catch (Exception e) {
                log.warn("[批量补生] 失败: {}", e.getMessage(), e);
                pg.error = e.getMessage() == null ? e.toString() : e.getMessage();
                pg.done = true;
            }
        });
    }

    /** 读商品文件夹下匹配任一关键词的子目录里的图，转 UpImg(base64)。找不到子目录返回空。 */
    private List<UpImg> readDirImgs(File productDir, String... keywords) {
        List<UpImg> out = new ArrayList<>();
        File[] subs = productDir.listFiles(File::isDirectory);
        if (subs == null) return out;
        for (File sub : subs) {
            String n = sub.getName().toLowerCase();
            boolean hit = false;
            for (String kw : keywords) if (n.contains(kw.toLowerCase())) { hit = true; break; }
            if (!hit) continue;
            File[] imgs = sub.listFiles(f -> f.isFile() && f.getName().toLowerCase().matches(".*\\.(jpe?g|png|webp)$"));
            if (imgs == null) continue;
            for (File f : imgs) {
                try {
                    String ext = f.getName().toLowerCase().endsWith(".png") ? "png" : "jpg";
                    String b64 = Base64.getEncoder().encodeToString(Files.readAllBytes(f.toPath()));
                    out.add(new UpImg(f.getName(), b64, ext));
                } catch (Exception e) { log.warn("[批量补生] 读图失败 {}: {}", f.getName(), e.getMessage()); }
            }
        }
        return out;
    }

    /** 前端上传的一张图：name=原文件名(带尺寸/编码,用于反推与匹配)、b64=base64、ext=png/jpg。 */
    public record UpImg(String name, String b64, String ext) {}

    /**
     * 识别段(webkitdirectory 上传模型)：前端选文件夹→按子目录分组读 base64 上传，后端不再扫盘。
     * 文件夹名按「品类-主件名」解析，白底图名反推快麦建主件清单+配件搭配+白底兜底，建云端 context。
     * <b>不出方案/不算价</b>——生成段(generateLayout)在用户确认识别结果后单独跑。
     *
     * @param folderName 顶层文件夹名，如「锅盖架-圣诞树收纳架」
     * @param mainImgs/detailImgs/whiteImgs/skuImgs 各子目录图片(name+base64)
     * @return {contextId, category, productName, skus(主件+配件清单), warnings, mainCount, detailCount, whiteCount}
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> recognizeToContext(String folderName, List<UpImg> mainImgs, List<UpImg> detailImgs,
                                                  List<UpImg> whiteImgs, List<UpImg> skuImgs, Progress pg) throws Exception {
        if ((mainImgs == null || mainImgs.isEmpty()) && (detailImgs == null || detailImgs.isEmpty())
                && (whiteImgs == null || whiteImgs.isEmpty()))
            throw new IllegalStateException("没找到主图/详情图/白底图（文件夹需含 主图/ 详情/ 白底图/ 子目录）");

        FolderMeta meta = parseFolderName(folderName);
        String category = meta.category;
        String productName = meta.productName;

        // 1) 上传图 → 云端 ref（占进度 5~30%，逐张推进，让用户看到"正在传第几张"）
        int totalImgs = (mainImgs == null ? 0 : mainImgs.size()) + (detailImgs == null ? 0 : detailImgs.size())
                + (whiteImgs == null ? 0 : whiteImgs.size());
        pg.set("上传图片到云端 (共" + totalImgs + "张)", 5);
        int[] uploaded = {0};
        List<String> mainKeys = uploadAll(mainImgs, pg, uploaded, totalImgs);
        List<String> detailKeys = uploadAll(detailImgs, pg, uploaded, totalImgs);
        List<String> whiteKeys = uploadAll(whiteImgs, pg, uploaded, totalImgs);
        pg.set("反推 SKU 编码…", 32);

        // 2) 反推快麦编码 → 主件清单。名字来源按可靠度回退(用户约定:编码/人话主件名混用)：
        //    白底图名(=ERP编码,最准) → 缺则 SKU 图名 → 再缺则文件夹名「品类-」后按 + 拆的段。
        //    逐源试、命中即止：白底图缺失时也能靠 SKU 图名/文件夹名段出方案(修:sku=3 white=0 出不了方案的漏)。
        String cat = category == null ? "架类" : category;
        // 有序候选源(名称+值)，逐源试便于日志追踪到底哪一源命中/为何都没命中。
        List<String> srcTags = new ArrayList<>();
        List<List<String>> sources = new ArrayList<>();
        if (whiteImgs != null && !whiteImgs.isEmpty()) { srcTags.add("白底图名"); sources.add(namesOf(whiteImgs)); }
        if (skuImgs != null && !skuImgs.isEmpty())     { srcTags.add("sku图名");  sources.add(namesOf(skuImgs)); }
        List<String> folderSegs = splitCodeSegments(productName);
        if (!folderSegs.isEmpty()) { srcTags.add("文件夹名+段"); sources.add(folderSegs); }
        // 08.13 兜底源：**整个文件夹名原样**。上面的源都可能被切坏或压根不含编码——
        //   ① 白底图/SKU 图名是 `Image.jpg`、`微信图片_xxx.jpg` 这类，提出来的"编码"必然查不到；
        //   ② 文件夹名被按「品类-主件名」切过。虽然本次已让 `GF` 这类前缀不参与切分，
        //   但真带品类前缀时（`架类-GF-xxx`）主件名仍是切过的，原样整串也该试一次。
        //   查缓存是纯内存比对，多试几个候选零成本，命中即止。
        if (folderName != null && !folderName.isBlank()) {
            String whole = folderName.trim().replace('－', '-').replace('　', ' ');
            srcTags.add("文件夹名整串"); sources.add(List.of(whole));
        }
        log.info("[导入·反推SKU] 文件夹={} 品类={} 候选源={} (白底{}·sku{}·文件夹段{})",
                folderName, cat, srcTags, whiteImgs == null ? 0 : whiteImgs.size(),
                skuImgs == null ? 0 : skuImgs.size(), folderSegs.size());

        // 跨源补齐(B)：合并所有源的候选名字一次反推(只刷一次 ERP 缓存)，命中按编码去重累积。
        //   例：sku图名命中2个 + 文件夹名段命中第3个 → 凑满3个；同编码来自多源只算一次(去重)。
        LinkedHashSet<String> allNames = new LinkedHashSet<>();
        for (List<String> names : sources) allNames.addAll(names);
        List<Map<String, Object>> rows = semiAutoService.reverseSkuFromImages(new ArrayList<>(allNames), cat);

        List<Map<String, Object>> mainSkus = new ArrayList<>();
        Set<String> seenCodes = new LinkedHashSet<>();   // 跨源去重:同一编码只建一个 SKU
        List<String> unmatchedHints = new ArrayList<>();
        int hit = 0;
        for (Map<String, Object> r : rows) {
            if (Boolean.TRUE.equals(r.get("matched"))) {
                String code = String.valueOf(r.get("code"));
                if (seenCodes.add(code)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("itemCode", r.get("code")); m.put("name", r.get("name")); m.put("role", "main");
                    mainSkus.add(m);
                }
                hit++;
            }
        }
        log.info("[导入·反推SKU] 合并{}源{}个候选 → 命中{}个(去重后唯一编码{}个)",
                sources.size(), allNames.size(), hit, seenCodes.size());
        if (mainSkus.isEmpty()) {   // 全部候选皆未命中:报"请按 ERP 编码命名"提示(部分命中则不吵,B补齐语义)
            log.warn("[导入·反推SKU] 全部候选均未命中快麦编码 → 出不了 SKU 方案(前端可手动选品)。" +
                    "试过的候选={} 缓存共{}条", allNames, erpCacheSize());
            // 08.13：只报"试过哪些候选"一条，别把每个候选各报一条。
            //   原来逐候选报错，文件名是 Image.jpg 时用户看到的是「未找到编码「Image」」——
            //   跟他文件夹的真实名字对不上，看着像系统瞎编，实际是把文件名当编码试了一次而已。
            unmatchedHints.add("快麦 ERP 里没有匹配的商品编码。已试过这些候选：" + allNames
                    + "（来源：" + srcTags + "）。请确认文件夹名/白底图名与快麦商品编码一致"
                    + "（如 GF-奶白-湿纸巾架），或到单品页手动选品。");
        }

        // 2.4) 配件自动搭配：批量/导入链原来只反推主件、从不解析配件 → 云端出的方案无配件阶梯
        //      (对比手动上新会调 /api/listing/auto-resolve)。此处补上：按规则库+ERP单品池把主件展开成
        //      配件/批量件候选(role=accessory/batch)，并入 mainSkus 一起喂 sku-plans，方案才有配件阶梯。
        //      花洒配件规则参考 底层信息/花洒配件信息.xlsx → accessory-rules.json。
        if (!mainSkus.isEmpty()) {
            try {
                String primaryMainCode = String.valueOf(mainSkus.get(0).get("itemCode"));
                List<Map<String, Object>> erpPool = new ArrayList<>();
                for (Map<String, Object> it : kuaimaiService.getAllSkuItemsCached()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("itemCode", it.getOrDefault("outerId", ""));
                    m.put("name", it.getOrDefault("title", it.getOrDefault("outerId", "")));
                    erpPool.add(m);
                }
                Map<String, Object> resolved = accessoryRuleService.resolveForMain(cat, primaryMainCode, erpPool);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> accSkus = (List<Map<String, Object>>) resolved.getOrDefault("accSkus", List.of());
                int added = 0;
                for (Map<String, Object> a : accSkus) {
                    String code = String.valueOf(a.getOrDefault("itemCode", ""));
                    if (code.isBlank() || !seenCodes.add(code)) continue;   // 跨源去重:配件编码不与主件/已加重复
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("itemCode", code); m.put("name", a.getOrDefault("name", code));
                    m.put("role", a.getOrDefault("role", "accessory"));
                    mainSkus.add(m);
                    added++;
                }
                log.info("[导入·配件搭配] 品类={} 主件={} → 解析出配件{}个,并入方案候选{}个",
                        cat, primaryMainCode, accSkus.size(), added);
            } catch (Exception e) {
                log.warn("[导入·配件搭配] 解析失败(不阻断,方案将无配件阶梯): {}", e.getMessage());
            }
        }

        // 2.5) 白底图兜底：文件夹没放白底图子目录时，用反推命中的编码从快麦拉白底图 URL
        //      (白底图本就在快麦里，编码已知就该自动取，不该要求用户在文件夹里再放一份)。
        //      白底图是下游 SKU 图补生(step2)的结构/颜色参考，缺它整条自动链会停。
        if (whiteKeys.isEmpty() && !mainSkus.isEmpty()) {
            pg.set("从快麦拉取白底图…", 36);
            int got = 0;
            List<String> noWhiteCodes = new ArrayList<>();
            int mainCount = 0;
            for (Map<String, Object> m : mainSkus) {
                // 只给主件拉白底图：配件(软管/滤芯/底座)本无白底图，纳入会刷假"缺白底"告警。
                if (!"main".equals(String.valueOf(m.getOrDefault("role", "main")))) continue;
                mainCount++;
                String code = String.valueOf(m.get("itemCode"));
                try {
                    // 快麦白底图是 pdd 图床 http URL；云端 localizeWhite 支持 http URL(生图前自动下载)，
                    // 直接把 URL 存进 whiteImages 即可，无需本地转存 COS。
                    String url = kuaimaiService.findWhiteImageUrl(code);
                    if (url == null || url.isBlank()) {
                        log.info("[导入·白底图] 编码 {} 快麦无白底图", code);
                        noWhiteCodes.add(code);
                        continue;
                    }
                    whiteKeys.add(url); got++;
                } catch (Exception e) { log.warn("[导入·白底图] 编码 {} 拉取失败: {}", code, e.getMessage()); }
            }
            // 缺白底图必须让前端看见:无白底→补生不出SKU图(整条自动链会停)。不再只写日志。
            if (!noWhiteCodes.isEmpty())
                unmatchedHints.add("快麦缺白底图的编码：" + String.join("、", noWhiteCodes)
                        + "。无白底图无法自动补生SKU图，请在快麦补白底图后重试，或手动导入SKU图。");
            log.info("[导入·白底图] 快麦兜底拉取白底图 {}/{} 张(主件编码{}个)", got, mainCount, mainCount);
        }

        // 3) 建 context（先存图+品类，标题临时用主件名，后面 AI 覆盖）
        Map<String, Object> visual = new LinkedHashMap<>();
        visual.put("mainImages", mainKeys);
        visual.put("detailImages", detailKeys);
        visual.put("whiteImages", whiteKeys);
        visual.put("title", productName);
        visual.put("sellingPoints", List.of());
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("mainItem", productName);
        if (category != null && !category.isBlank()) ctx.put("category", category);
        ctx.put("visual", visual);
        pg.set("创建商品档案…", 42);
        Map<String, Object> saved = postJson("/api/context", ctx);
        String contextId = String.valueOf(saved.get("id"));
        pg.contextId = contextId;   // 建完context即暴露:前端可中途载入,主图/详情实时出图,不必等生成段完

        log.info("[导入·识别] 文件夹={} → contextId={} 主图{} 详情{} 白底{} 主件+配件{}",
                folderName, contextId, mainKeys.size(), detailKeys.size(), whiteKeys.size(), mainSkus.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contextId", contextId);
        out.put("mainCount", mainKeys.size()); out.put("detailCount", detailKeys.size());
        out.put("whiteCount", whiteKeys.size());
        out.put("category", category == null ? "" : category); out.put("productName", productName);
        out.put("skus", mainSkus);   // 主件+配件清单,前端确认后回传 generateLayout
        out.put("warnings", unmatchedHints);
        return out;
    }

    /**
     * 生成段：用户确认识别结果后跑。云端出 SKU 方案(planCount 套)+AI标题+挂SKU图，再<b>后端算价回填</b>
     * cost/groupPrice/singlePrice(复刻前端 fillCostAndPrice,取代前端补算兜底)。
     * @return {contextId, skuPlanCount, warnings}
     */
    public Map<String, Object> generateLayout(String contextId, String category, String productName,
                                              List<Map<String, Object>> skus, List<UpImg> skuImgs,
                                              Progress pg, int planCount, double profitRate) throws Exception {
        List<Map<String, Object>> mainSkus = skus == null ? new ArrayList<>() : skus;
        List<String> warnings = new ArrayList<>();
        // 4) 云端出方案+AI标题+挂SKU图(与自动上新同一条链)
        int planItemCount = generatePlansAndTitle(contextId, category, productName, mainSkus, skuImgs, pg, planCount);
        // 5) 后端算价回填(根治:导入方案价原为0,靠前端接管才补算)。方案落库后就地读全量→改价→覆盖。
        if (planItemCount > 0) {
            pg.set("计算成本 / 定价…", 96);
            try {
                List<String> zeroCostSkus = fillCostAndPriceBackend(contextId, category, profitRate);
                if (!zeroCostSkus.isEmpty())
                    warnings.add("以下 SKU 快麦无进价,定不出价(拼单价按0成本算,请手动核价): " + String.join("、", zeroCostSkus));
            } catch (Exception e) {
                log.warn("[导入·后端算价] 失败(不阻断,价可能为0): {}", e.getMessage(), e);
                warnings.add("后端自动算价失败(价可能为0),可在单品页「按此重算」: " + e.getMessage());
            }
        }
        log.info("[导入·生成] contextId={} 方案SKU{} 已算价", contextId, planItemCount);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contextId", contextId);
        out.put("skuPlanCount", planItemCount);
        out.put("warnings", warnings);
        return out;
    }

    /** 逐张 base64 → 云端 upload-image → 收集公网 URL。带进度：上传阶段占 5~30%，按已传张数线性推进。 */
    private List<String> uploadAll(List<UpImg> imgs, Progress pg, int[] uploaded, int totalImgs) throws Exception {
        List<String> keys = new ArrayList<>();
        if (imgs == null) return keys;
        for (UpImg img : imgs) {
            if (img.b64() == null || img.b64().isBlank()) continue;
            String ext = "png".equalsIgnoreCase(img.ext()) ? "png" : "jpg";
            // 08.09：带上原始文件名(name)，云端拼进 COS key 保留尺寸/编码信息——
            // 否则白底图上传后全变UUID，下游 matchWhiteForItem/rankPairWhites 反推尺寸全部失效。
            Map<String, Object> resp = postJson("/api/gen/upload-image", Map.of("base64", img.b64(), "ext", ext, "name", img.name()));
            String ref = resp.get("imageRef") != null ? String.valueOf(resp.get("imageRef")) : null;
            if (ref != null && !ref.isBlank()) keys.add(ref);
            else log.warn("导入上传失败(无 imageRef): {}", img.name());
            uploaded[0]++;
            if (totalImgs > 0) pg.set("上传图片到云端 (" + uploaded[0] + "/" + totalImgs + ")", 5 + (int) (25.0 * uploaded[0] / totalImgs));
        }
        return keys;
    }

    /** 无进度重载(同步旧调用兜底)。 */
    private List<String> uploadAll(List<UpImg> imgs) throws Exception {
        return uploadAll(imgs, new Progress(), new int[]{0}, imgs == null ? 0 : imgs.size());
    }

    /** 文件夹名解析结果：品类(可空) + 主件名。 */
    private record FolderMeta(String category, String productName) {}

    /**
     * 解析「品类-主件名」(与 SemiAutoOrchestrator 一致)：第一个"-"分隔，无"-"则整名为主件名、品类空。
     *
     * <p><b>08.13 容错</b>：首段是 <b>ERP 编码前缀</b>（`GF` 这类品牌前缀，非品类词）时**不当品类切**，
     * 整名留作主件名。起因：文件夹名 `GF-熊头肥皂架-奶白` 被切成 品类=`GF` + 主件名=`熊头肥皂架-奶白`，
     * 拿后者去查快麦查不到（真实编码是带 `GF-` 的整串，实测快麦 12351 个编码里 2885 个以 `GF-` 开头，
     * `GF-熊头肥皂架-奶白` 确实存在），于是报"未反推到任何商品编码"并在生图前中断。
     * 用户按「品类-主件名」和「直接用 ERP 编码」两种方式命名文件夹都合理，这里两种都得认。
     */
    private FolderMeta parseFolderName(String folderName) {
        if (folderName == null || folderName.isBlank()) return new FolderMeta(null, folderName);
        // M3：全角连字符－/全角空格归一化(中文输入法常打全角横线)
        String s = folderName.trim().replace('－', '-').replace('　', ' ');
        int dash = s.indexOf('-');
        if (dash <= 0 || dash >= s.length() - 1) return new FolderMeta(null, s.replaceAll("^-+|-+$", "").trim());
        String head = s.substring(0, dash).trim();
        // 首段像编码前缀(纯 ASCII 字母/数字，如 GF / ZH / ZHYPXRJ)→ 它不是品类，整名都是编码
        if (isCodePrefix(head)) return new FolderMeta(null, s);
        return new FolderMeta(head, s.substring(dash + 1).trim());
    }

    /**
     * 首段是否 ERP 编码前缀而非品类词：全 ASCII 字母数字（品类词一律是中文，如 架类/花洒/挂钩）。
     * 实测快麦编码前缀有 GF(2885)、ZHYPXRJ、ZHYPKP180、HNGT01108、ZH… 均属此形。
     */
    static boolean isCodePrefix(String seg) {
        if (seg == null || seg.isBlank()) return false;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) return false;
        }
        return true;
    }

    /** 取一批上传图的原文件名(供 reverseSku 提编码用)。 */
    private static List<String> namesOf(List<UpImg> imgs) {
        List<String> ns = new ArrayList<>();
        for (UpImg i : imgs) ns.add(i.name());
        return ns;
    }

    /** 主件名展开成候选编码段(+拼接、/枚举笛卡尔积)。委托 SemiAutoService 单一真相源。 */
    private static List<String> splitCodeSegments(String productName) {
        return SemiAutoService.expandCodeSegments(productName);
    }

    /** ERP 缓存条数（只为报错时说清"缓存里有多少条"，取不到返回 -1，绝不因此抛异常）。 */
    private int erpCacheSize() {
        try { return kuaimaiService.getAllSkuItemsCached().size(); } catch (Exception e) { return -1; }
    }
    /**
     * 云端出 SKU 方案(默认3套) + AI标题，再把 sku 图按尺寸名次挂到方案 item.imgDir。
     * 走的是与自动上新同一条链(反推主件→快麦查信息→LLM规划器出多套方案)，只是入口是导入。
     * @return 方案里的 SKU item 总数(3套×每套型号数；0=没建出方案，前端仍能手动选品/生成)
     */
    @SuppressWarnings("unchecked")
    private int generatePlansAndTitle(String contextId, String category, String productName,
                                      List<Map<String, Object>> mainSkus, List<UpImg> skuImgs, Progress pg, int planCount) {
        int itemCount = 0;
        List<String> skuNames = new ArrayList<>();
        // 4a) SKU 方案：有反推到主件才出(默认3套供挑选)。这步最慢(云端LLM规划)。
        if (!mainSkus.isEmpty()) {
            pg.set("AI 生成 SKU 方案中（" + Math.max(1, planCount) + "套，主件" + mainSkus.size() + "个，约需 1 分钟）…", 52);
            try {
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("contextId", contextId); req.put("category", category == null ? "" : category);
                req.put("productName", productName); req.put("brand", "");
                req.put("skus", mainSkus); req.put("planCount", Math.max(1, planCount));   // 套数由前端设置传入(默认1,测试省算力)
                Map<String, Object> r = postJson("/api/gen/sku-plans", req);
                if (r.get("savedItemCount") instanceof Number n) itemCount = n.intValue();
            } catch (Exception e) { log.warn("导入·SKU方案生成失败(不阻断): {}", e.getMessage()); }
        }
        for (Map<String, Object> m : mainSkus) skuNames.add(String.valueOf(m.get("name")));
        // 4b) AI 标题（与自动流程同款 mode=ai）
        pg.set("AI 生成标题…", 88);
        try {
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("contextId", contextId); req.put("mode", "ai");
            req.put("category", category == null ? "" : category); req.put("productType", category == null ? "" : category);
            req.put("productName", productName); req.put("brand", ""); req.put("skuNames", skuNames);
            postJson("/api/gen/title", req);
        } catch (Exception e) { log.warn("导入·AI标题生成失败(不阻断，留主件名): {}", e.getMessage()); }
        // 4c) sku 图按尺寸名次挂方案：上传 sku 图→云端接口按尺寸配对写回 item.imgDir（复用云端 #2 名次配对思路）
        if (skuImgs != null && !skuImgs.isEmpty() && itemCount > 0) {
            pg.set("挂载 SKU 成品图…", 94);
            try { attachSkuImages(contextId, skuImgs); }
            catch (Exception e) { log.warn("导入·SKU图挂载失败(不阻断，可后续生成): {}", e.getMessage()); }
        }
        return itemCount;
    }

    /** 上传 sku 图并调云端把它们按尺寸名次挂到方案 item.imgDir（云端 /api/gen/attach-sku-images）。 */
    private void attachSkuImages(String contextId, List<UpImg> skuImgs) throws Exception {
        List<Map<String, Object>> uploaded = new ArrayList<>();
        for (UpImg s : skuImgs) {
            if (s.b64() == null || s.b64().isBlank()) continue;
            String ext = "png".equalsIgnoreCase(s.ext()) ? "png" : "jpg";
            Map<String, Object> resp = postJson("/api/gen/upload-image", Map.of("base64", s.b64(), "ext", ext, "name", s.name()));
            String ref = resp.get("imageRef") != null ? String.valueOf(resp.get("imageRef")) : null;
            if (ref != null && !ref.isBlank()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", s.name()); m.put("ref", ref);
                uploaded.add(m);
            }
        }
        if (uploaded.isEmpty()) return;
        postJson("/api/gen/attach-sku-images", Map.of("contextId", contextId, "skuImages", uploaded));
    }

    /**
     * 后端算价回填(复刻前端 useGen.fillCostAndPrice/fillOnePlan)：读云端 context 全量 → 每套方案按
     * CostService.calcCost(单件成本) → calcComboCost(组合成本) → PricingService.calculate(拼单价) 算 →
     * 就地改 items 的 cost/groupPrice/singlePrice → POST 覆盖回云端。
     *
     * <p>约束(见 plan)：云端无字段级更新，必须读全量→改→覆盖；且这是生成段<b>最后一次写</b>
     * (在 sku-plans/title/attach 之后)，避免覆盖掉标题/imgDir。
     * @return 组合成本≤0 的 SKU 名字清单(快麦无进价,前端据此提示手动核价)
     */
    @SuppressWarnings("unchecked")
    private List<String> fillCostAndPriceBackend(String contextId, String category, double profitRate) throws Exception {
        double rate = profitRate > 0 ? profitRate : PricingService.DEFAULT_PROFIT_RATE;
        // 品类→productType(与前端 fillCostAndPrice 同款判定)
        String cp = category == null ? "" : category;
        String productType = cp.contains("花洒") ? "花洒" : cp.contains("代发") ? "代发" : "架类";

        Map<String, Object> ctx = getJson("/api/context/" + contextId);
        Map<String, Object> structure = (Map<String, Object>) ctx.get("structure");
        if (structure == null) return List.of();
        List<Map<String, Object>> plans = (List<Map<String, Object>>) structure.get("plans");
        if (plans == null || plans.isEmpty()) return List.of();

        List<String> zeroCost = new ArrayList<>();
        for (Map<String, Object> plan : plans) {
            List<Map<String, Object>> items = (List<Map<String, Object>>) plan.get("items");
            if (items == null || items.isEmpty()) continue;

            // a) 收集主件码(itemCode 取 + 前第一段)+配件码 → calcCost 拿单件成本/重量
            LinkedHashSet<String> codes = new LinkedHashSet<>();
            for (Map<String, Object> it : items) {
                String mc = mainCodeOf(it);
                if (!mc.isBlank()) codes.add(mc);
                for (Map<String, Object> a : accPartsOf(it)) {
                    String ac = String.valueOf(a.getOrDefault("code", ""));
                    if (!ac.isBlank()) codes.add(ac);
                }
            }
            Map<String, double[]> costMap = new HashMap<>();   // code → [cost, weight]
            if (!codes.isEmpty()) {
                Map<String, Object> cd = costService.calcCost(new ArrayList<>(codes), productType);
                for (Map<String, Object> x : (List<Map<String, Object>>) cd.getOrDefault("items", List.of())) {
                    costMap.put(String.valueOf(x.get("skuOuterId")),
                            new double[]{toD(x.get("cost")), toD(x.get("weight"))});
                }
            }

            // b) 组每个 SKU 的组件清单 → calcComboCost 拿组合成本
            List<Map<String, Object>> comboSkus = new ArrayList<>();
            for (Map<String, Object> it : items) {
                List<Map<String, Object>> comps = new ArrayList<>();
                String mc = mainCodeOf(it);
                if (!mc.isBlank()) {
                    double[] cw = costMap.getOrDefault(mc, new double[]{0, 0});
                    // 08.13 修：主件件数必须用 mainQty，原来恒写 1 → **多件装成本 = 单件成本**，
                    //   三个档位（单件/两件装/三件装）算出来完全一样的价（用户实测 28.69/28.69/28.69）。
                    //   `calcComboCost` 本就按 Σ(组件cost×qty) 算，只是这里没把件数传进去。
                    //   注意重量也跟着 qty 走（在 calcComboCost 里乘），运费才不会按单件算。
                    int mq = mainQtyOf(it);
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("itemCode", mc); c.put("qty", mq); c.put("name", it.get("spec1"));
                    c.put("cost", cw[0]); c.put("weight", cw[1]);
                    comps.add(c);
                }
                for (Map<String, Object> a : accPartsOf(it)) {
                    String ac = String.valueOf(a.getOrDefault("code", ""));
                    double[] cw = costMap.getOrDefault(ac, new double[]{0, 0});
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("itemCode", ac); c.put("qty", a.getOrDefault("qty", 1));
                    c.put("cost", cw[0]); c.put("weight", cw[1]);
                    comps.add(c);
                }
                Map<String, Object> cs = new LinkedHashMap<>();
                cs.put("name", skuName(it)); cs.put("components", comps);
                comboSkus.add(cs);
            }
            Map<String, Object> combo = costService.calcComboCost(productType, List.of(), comboSkus);
            List<Map<String, Object>> comboOut = (List<Map<String, Object>>) combo.getOrDefault("skus", List.of());
            for (int i = 0; i < items.size() && i < comboOut.size(); i++) {
                double cost = toD(comboOut.get(i).get("cost"));
                items.get(i).put("cost", cost);
                if (cost <= 0) zeroCost.add(skuName(items.get(i)));
            }

            // c) 定价：pinPrice→groupPrice(行级)，singlePrice(顶层,全表统一)
            List<Map<String, Object>> priceIn = new ArrayList<>();
            for (Map<String, Object> it : items) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("itemCode", it.getOrDefault("itemCode", "")); p.put("name", skuName(it));
                p.put("cost", toD(it.get("cost")));
                priceIn.add(p);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("profitRate", rate); body.put("skus", priceIn);
            Map<String, Object> pd = pricingService.calculate(body);
            List<Map<String, Object>> pdSkus = (List<Map<String, Object>>) pd.getOrDefault("skus", List.of());
            double singlePrice = toD(pd.get("singlePrice"));
            for (int i = 0; i < items.size() && i < pdSkus.size(); i++) {
                items.get(i).put("groupPrice", toD(pdSkus.get(i).get("pinPrice")));
                items.get(i).put("singlePrice", singlePrice);
            }
        }

        // 读全量→改价→POST 覆盖回云端(生成段最后一次写,保住标题/imgDir)
        postJson("/api/context", ctx);
        return zeroCost;
    }

    /** itemCode 取 + 前第一段作主件码(与前端 mainCodeOf 同款)。 */
    private static String mainCodeOf(Map<String, Object> it) {
        return String.valueOf(it.getOrDefault("itemCode", "")).split("\\+")[0].trim();
    }

    /** 取 item 的展示名(skuDisplayName 优先,回退 name),与前端一致。 */
    private static String skuName(Map<String, Object> it) {
        Object d = it.get("skuDisplayName");
        String s = d == null ? "" : String.valueOf(d);
        return s.isBlank() ? String.valueOf(it.getOrDefault("name", "")) : s;
    }

    /** 取 item 的主件件数 mainQty（几件装），缺省/非法回退 1。 */
    private static int mainQtyOf(Map<String, Object> it) {
        Object q = it == null ? null : it.get("mainQty");
        return q instanceof Number n ? Math.max(1, n.intValue()) : 1;
    }

    /** 取 item 的配件清单 accParts:[{code,qty}]，无则空。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> accPartsOf(Map<String, Object> it) {
        Object a = it.get("accParts");
        return a instanceof List ? (List<Map<String, Object>>) a : List.of();
    }

    private static double toD(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        try { return v == null ? 0 : Double.parseDouble(v.toString()); } catch (Exception e) { return 0; }
    }

    @SuppressWarnings("unchecked")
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
