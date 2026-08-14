package com.gofu.cloud.service.lytext;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gofu.cloud.config.LyImageProperties;
import com.gofu.cloud.service.lyimage.ImageGenService;
import com.gofu.cloud.service.lyimage.PromptLoader;
import com.gofu.shared.context.AccPart;
import com.gofu.shared.context.SkuItem;
import com.gofu.shared.context.SkuPlan;
import com.gofu.shared.enums.SkuRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LY 文本 AI 能力（标题生成 + SKU 规划）。自 LY-Automation ListingService 迁入云端（M5a，ADR-002 延伸：AI 算力归云端）。
 *
 * <p>都是 prompt 工程 + 调 {@link ImageGenService#geminiText}（文本/多模态 LLM）。
 * 剥离了 Playwright/上新相关逻辑（那些在本地 gofu-client-local）。
 *
 * <p>M5c：generateSkuPlans 新增 sellingPoints 入参，实现"卖点→SKU规划反哺"（双轨打通核心）。
 */
@Service
public class LyTextService {

    private static final Logger log = LoggerFactory.getLogger(LyTextService.class);

    /** 花洒品类命名规范（增压/软管/滤芯/喷头卖点体系）。 */
    private static final String SHOWER_NAMING_SPEC =
        "【命名规范——必须带营销卖点词，参考爆款风格】\n"
        + "- 主件 specName：颜色/款式 + 营销卖点，如\"【雅黑色】过滤增压\"\"月光银-过滤净水\"\"枪灰304不锈钢旗舰款\"，不要只写裸色名\n"
        + "- **【防虚假宣传·硬性要求】同一批全部主件的功能卖点词必须完全统一**：只有颜色/款式名可以不同，功能卖点（增压/过滤/净水/亲肤等）必须是这一系列共有的真实功能，取同一组词。"
        + "严禁给个别颜色臆造它并不具备的独有功能——例如不能只给某个颜色写\"按摩\"而其它颜色没有；若不确定某功能是否全系列都有，则该功能词一律不写。\n"
        + "- 型号 specName：用营销化的配件描述，如\"增压亲肤单喷头\"\"喷头+不锈钢支架\"\"喷头+1.5米防爆软管\"\"过滤喷头+5个滤芯\"，不要只写\"+支架\"这种干巴巴的简写\n"
        + "- **【硬性要求】型号名必须逐一列清该型号实际包含的每个配件，禁止用「全配」「全套」「套装」笼统词概括**；"
        + "如含 底座+软管+5滤芯 要写「喷头+稳固银底座+1.5米防爆软管+5支滤芯」，绝不写「全配+5支滤芯」。\n"
        + "- 批量件型号 specName 必须体现数量和价值点，如\"过滤喷头+10支滤芯【可用1年】\"\"+5支滤芯【半年装】\"\n"
        + "- 卖点词库（务必融入）：增压、亲肤、过滤、一键止水、免安装一体发货、加厚硅胶防滑、稳固不晃、防爆\n"
        + "- 每个 specName 控制在 6-15 字，既有卖点又简洁；绝不要把\"手喷袋子\"\"好评卡\"\"胶纸\"等包材写进任何 specName\n";

    /** 通用/架类命名规范（禁止臆造层数/规格档位，型号只描述真实配件组合）。 */
    private static final String GENERIC_NAMING_SPEC =
        "【命名规范——本品类不是花洒，严禁套用花洒话术(增压/亲肤/软管/滤芯/喷头/一体发货等一律不准出现)】\n"
        + "- **【最高优先级·specName 是给顾客看的营销规格名，不是商品编码】** 严禁照抄主件清单里的内部编码/货号串——"
        + "凡形如「GF-奶白-红吸盘红色移动挂钩-60CM 稳固承重免打孔-标准单品款」这种带字母前缀(GF-)、连字符堆叠、把颜色+功能+款式全塞一串的，"
        + "都是内部编码，禁止原样搬进 specName。要提炼成顾客一眼能读的短规格名，形如「60cm | 双吸盘可移动挂钩 强力承重」"
        + "(核心规格在前、竖线分隔、卖点在后)，只保留【尺寸/关键规格 + 1~2 个真实卖点】，去掉编码前缀和冗余款式后缀。\n"
        + "- 主件 specName：**必须保留主件清单里名称包含的规格属性(层数/尺寸/容量/材质)**，只在其后补颜色和通用卖点，但整体是提炼后的营销短名而非编码原文。"
        + "例：主件名是\"三层锅盖架\"→specName 必须含\"三层\"(如\"三层大容量锅盖架\")，绝对不能丢掉或改成别的层数。\n"
        + "- **【最高优先级·尺寸数字锁死·防错配白底图】specName 里出现的尺寸/规格数字，必须【逐字照抄】主件清单编码/名称里已有的数字，"
        + "严禁改动、四舍五入、也严禁按钩数/件数/层数自行推算尺寸。**"
        + "例：编码是「…移动挂钩-30CM」→specName 必须写「30cm」，绝对不能写成 28cm/32cm 或按\"六钩≈28cm\"臆造；"
        + "编码是「…-60CM」→必须写「60cm」。数字写错会导致该 SKU 匹配到错误尺寸的白底图(如30cm款用了60cm的图)。"
        + "若编码/名称里根本没有尺寸数字，则 specName 里也不要凭空编造尺寸。\n"
        + "- **【防虚假宣传·硬性要求】同一批全部主件的功能卖点词必须完全统一**：只有颜色/款式/规格可以不同，功能卖点必须是这一系列共有的真实功能，取同一组词，严禁臆造。\n"
        + "- **【最高优先级·绝对禁止】型号(models)维度 specName 里禁止出现任何层数/尺寸/规格档位词**——"
        + "包括但不限于\"单层\"\"双层\"\"三层\"\"X层架\"\"基础款\"\"旗舰款\"\"大号\"\"小号\"等。"
        + "层数/尺寸是主件的固有属性(已在主件 specName 里)，型号维度只表示\"在主件基础上加装了哪些配件\"，两者是正交的两个维度。"
        + "违反例(严禁)：主件是三层锅盖架，型号却写\"单层架+挂钩\"→ 顾客会看到\"三层锅盖架 单层架+挂钩\"自相矛盾。\n"
        + "- 型号 specName 正确写法：单品型号写\"标准款\"或\"单品\"(components为空)；带配件的写\"+挂钩\"\"+沥水盘\"\"+3个挂篮\"\"+隔板\"，"
        + "即【加号开头 + 该型号实际加装的配件及数量】，逐一列清，禁止用「全配」「全套」「套装」概括。\n"
        + "- 批量件型号 specName 体现数量，如\"+10个S型挂钩\"\"+5个沥水篮\"\n"
        + "- 卖点词库(按品类真实功能选用)：稳固承重、免打孔、加厚防锈、大容量、多层收纳、防滑、易安装\n"
        + "- **【最高优先级·配件真实性】components 只能取自下方【共享配件清单】【批量件清单】里真实列出的编码；"
        + "若清单为空或写着「无独立配件/无批量件」，则所有型号 components 一律留空，"
        + "**此时改用【件数档位】铺型号**（单件装 mainQty=1 / 两件装 mainQty=2 / 三件装 mainQty=3，"
        + "specName 就写\"单件装\"\"两件装\"\"三件装\"，components 全留空）——"
        + "这是无配件品类唯一合法的多型号做法。**绝对不许为了凑型号去编配件**"
        + "(实测事故：肥皂架没有任何配件，却编出\"+2个移动挂钩\"，那是别款商品的东西)，"
        + "绝对禁止臆造配件、更禁止套用花洒配件(软管/滤芯/喷头等本品类没有的东西)**\n"
        + "- 每个 specName 控制在 6-15 字；绝不要把\"包装袋\"\"好评卡\"\"胶纸\"等包材写进任何 specName\n";

    /** 挂钩类专属追加提示：挂钩类不做多件装、不同尺寸不合并型号(M21，架类通用规范里"数量档位测试款"不适用于挂钩)。 */
    private static final String HOOK_NO_MULTIPACK_HINT =
        "\n【挂钩类专属·硬性规则】本品类是挂钩类：**只做单件装，绝对不要生成任何多件装型号**"
        + "(不要\"两件装\"\"三件装\"，不要 mainQty>1)；**不同尺寸(如30/40/50cm)是不同的主件，"
        + "型号维度绝不能把它们合并或混在一起**，每个尺寸各自独立按单件卖。\n";

    /** 花洒专属配件关键词：非花洒品类喂 LLM 前从配件/批量件清单剔除，防误配进成本。 */
    private static final String[] SHOWER_ONLY_ACC = {"软管", "水管", "滤芯", "喷头", "手喷", "花洒", "增压"};

    /**
     * M21：挂钩类品类判定（区别于其它架类叶子）。含"挂钩"但不含其它架类叶子词才算挂钩类——
     * 避免跟锅盖架/置物架等共享"架类"字符串规则冲突(挂钩类的 mainQty/混尺寸约束与它们不同)。
     */
    static boolean isHookCategory(String category) {
        if (category == null) return false;
        if (!category.contains("挂钩")) return false;
        return !category.contains("锅盖架") && !category.contains("置物架") && !category.contains("刀架")
                && !category.contains("收纳架") && !category.contains("沥水");
    }

    /** 逐行剔除含花洒专属配件关键词的清单行（保留其余行原样，含末尾换行）。 */
    private static String stripShowerOnlyAcc(String lines) {
        if (lines == null || lines.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (String ln : lines.split("\n")) {
            if (ln.isBlank()) continue;
            boolean showerOnly = false;
            for (String kw : SHOWER_ONLY_ACC) if (ln.contains(kw)) { showerOnly = true; break; }
            if (!showerOnly) sb.append(ln).append("\n");
        }
        return sb.toString();
    }

    private final LyImageProperties props;
    private final ImageGenService imageGenService;
    // 宽松解析：LLM 常返回带尾逗号/单引号/注释/未转义控制符的 JSON，容错以免整批失败
    private final ObjectMapper objectMapper = new ObjectMapper()
            .configure(JsonReadFeature.ALLOW_TRAILING_COMMA.mappedFeature(), true)
            .configure(JsonReadFeature.ALLOW_SINGLE_QUOTES.mappedFeature(), true)
            .configure(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS.mappedFeature(), true)
            .configure(JsonReadFeature.ALLOW_JAVA_COMMENTS.mappedFeature(), true);

    public LyTextService(LyImageProperties props, ImageGenService imageGenService) {
        this.props = props;
        this.imageGenService = imageGenService;
    }

    // ── 标题生成 ─────────────────────────────────────────────────────────

    /** 拼多多标题上限：60 个字符(汉字/全角=2，ascii=1)，即 30 个汉字。 */
    private static final int PDD_TITLE_MAX_CHARS = 60;

    /** 拼多多字符计法长度：汉字/全角字符算 2，其余算 1。 */
    private static int pddCharLen(String s) {
        if (s == null) return 0;
        int n = 0;
        for (int i = 0; i < s.length(); i++) n += s.charAt(i) > 0xFF ? 2 : 1;
        return n;
    }

    /**
     * 标题硬截断（#6 超长修，07.24）。根因：三个标题生成方法只在 prompt 里嘱咐"30汉字/60字符"，
     * 但 LLM 常写超(实测 62 字符)，正常返回路径无硬校验 → 上架被拼多多"标题最多30汉字"拦下。
     * 这里对 result.title 按拼多多字符计法(汉字=2)硬截断到 ≤60，且不截半个字符。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> clampTitle(Map<String, Object> result) {
        if (result == null) return result;
        Object t = result.get("title");
        if (!(t instanceof String s) || s.isBlank()) return result;
        s = s.trim();
        if (pddCharLen(s) <= PDD_TITLE_MAX_CHARS) return result;
        int used = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            int c = s.charAt(i) > 0xFF ? 2 : 1;
            if (used + c > PDD_TITLE_MAX_CHARS) break;   // 不截半个字符
            sb.append(s.charAt(i));
            used += c;
        }
        String clamped = sb.toString().trim();
        log.warn("[标题超长截断] {} 字符 → {} 字符: 「{}」→「{}」", pddCharLen(s), pddCharLen(clamped), s, clamped);
        result.put("title", clamped);
        return result;
    }

    /** 纯文本生成标题+款式名（无图）。 */
    public Map<String, Object> prepareWithAI(String productType, String productName,
                                             String brand, List<String> skuColors) {
        String brandStr = (brand != null && !brand.isBlank()) ? brand : "";
        String colorsStr = skuColors != null ? String.join("、", skuColors) : "";
        String prompt = String.format(
            "你是一个拼多多电商运营专家，请根据以下信息生成商品标题和SKU款式名。\n\n" +
            "商品类型：%s\n商品简称：%s\n品牌：%s\nSKU颜色：%s\n\n" +
            "要求：\n" +
            "1. 商品标题：30个汉字以内，包含品牌+核心卖点+颜色+材质，符合拼多多搜索习惯\n" +
            "2. SKU款式名：每个颜色对应一个款式名，格式与标题风格一致，15字以内\n\n" +
            "请严格按以下JSON格式返回，不要有其他内容：\n" +
            "{\"title\":\"商品标题\",\"skuNames\":{\"颜色1\":\"款式名1\",\"颜色2\":\"款式名2\"}}",
            productType, productName, brandStr, colorsStr);
        try {
            return clampTitle(parseJsonObject(imageGenService.geminiText(prompt, null)));
        } catch (Exception e) {
            log.error("AI 生成标题失败: {}", e.getMessage(), e);
            Map<String, Object> fallback = new LinkedHashMap<>();
            // 修(#4)：AI 额度耗尽等失败时，标题**绝不拼 SKU 名**——否则把每个 SKU displayName
            // 用"、"串成一大坨当标题(Image#20)，脏标题传拼多多直接上新失败。
            // fallback 只给"品牌+品名"的干净短标题(≤30字)，宁可朴素也要合法。
            String fbTitle = (brandStr + productName).trim();
            if (fbTitle.length() > 30) fbTitle = fbTitle.substring(0, 30);
            fallback.put("title", fbTitle);
            Map<String, String> skuMap = new LinkedHashMap<>();
            if (skuColors != null) skuColors.forEach(c -> skuMap.put(c, c)); // 款式名沿用传入值，不再前缀品名
            fallback.put("skuNames", skuMap);
            fallback.put("error", e.getMessage());
            return fallback;
        }
    }

    /** 看图生成标题+款式名（多模态）。无图回落标题库版。 */
    public Map<String, Object> prepareWithVision(String category, String material, String brand,
                                                 List<String> skuNames, List<String> mainImgPaths) {
        String brandStr = (brand != null && !brand.isBlank()) ? brand : "";
        String materialStr = (material != null && !material.isBlank()) ? material : "";
        String skuStr = skuNames != null ? String.join("、", skuNames) : "";
        String catLeaf = leafOf(category);

        List<String> imgPaths = new ArrayList<>();
        if (mainImgPaths != null) imgPaths.addAll(mainImgPaths);
        if (imgPaths.isEmpty()) return prepareFromTitleLib(category, material, brand, skuNames);

        List<String> refTitles = titleRefByCategory(category);
        String refBlock = refTitles.isEmpty() ? "（无参考标题，按品类自行生成爆款风格）" : String.join("\n", refTitles);
        String brandStr2 = brandStr.isEmpty() ? "本店" : brandStr;
        String prompt = String.format(
            "你是拼多多电商运营专家。请仔细观察这些商品主图，识别商品外观、功能和卖点，" +
            "结合下面同品类爆款标题的关键词风格，生成商品标题和SKU款式名。\n\n" +
            "【同品类爆款标题参考（学其关键词和结构，不要照抄）】\n%s\n\n" +
            "商品品类：%s\n材质：%s\n品牌：%s\nSKU列表：%s\n\n" +
            "要求：\n1. 商品标题【第一个词必须是品牌「%s」】，紧跟品类和卖点关键词；\n" +
            "2. 标题长度【严格 27-30 个汉字】（含品牌），不足则补图中观察到的卖点关键词；\n" +
            "3. 必须包含从图片观察到的核心卖点，符合拼多多搜索习惯；\n" +
            "4. 绝不要出现参考标题里别人的品牌商标名；\n" +
            "5. 同时为每个SKU生成一个15字以内款式名，风格与标题一致。\n\n" +
            "请严格按以下JSON格式返回，不要有其他内容：\n" +
            "{\"title\":\"商品标题\",\"skuNames\":{\"SKU1\":\"款式名1\",\"SKU2\":\"款式名2\"}}",
            refBlock, catLeaf, materialStr, brandStr, skuStr, brandStr2);
        try {
            return clampTitle(parseJsonObject(imageGenService.geminiText(prompt, imgPaths)));
        } catch (Exception e) {
            log.error("看图生成标题失败: {}", e.getMessage(), e);
            Map<String, Object> fallback = prepareFromTitleLib(category, material, brand, skuNames);
            fallback.put("error", e.getMessage());
            return fallback;
        }
    }

    /** 参考标题库生成标题。 */
    public Map<String, Object> prepareFromTitleLib(String category, String material,
                                                   String brand, List<String> skuNames) {
        String brandStr = (brand != null && !brand.isBlank()) ? brand.trim() : "";
        String materialStr = (material != null && !material.isBlank()) ? material : "";
        String skuStr = skuNames != null ? String.join("、", skuNames) : "";
        String catLeaf = leafOf(category);
        List<String> refTitles = readTitleLib();
        try {
            String refBlock = refTitles.isEmpty()
                ? "（无参考标题，请根据品类自行生成同类爆款风格标题）" : String.join("\n", refTitles);
            String brandRule = brandStr.isEmpty()
                ? "本商品不指定品牌：生成的标题里【绝对不要】出现任何品牌名，只保留品类、卖点、用途等通用词。"
                : "本商品品牌为「" + brandStr + "」：标题开头放该品牌，并把参考标题里别人的品牌词全部替换掉。";
            String prompt =
                "你是拼多多电商运营专家。下面是同品类的爆款商品标题，供你参考其关键词、卖点和结构：\n" +
                refBlock + "\n\n请模仿上面标题的风格和关键词，为以下商品生成 1 条新的拼多多标题。\n" +
                "商品品类：" + catLeaf + "\n材质：" + materialStr + "\nSKU列表：" + skuStr + "\n\n" +
                "要求：\n1. 标题 30 个汉字以内，融合多条参考标题的卖点关键词，不要原样照抄任何一条。\n" +
                "2. " + brandRule + "\n3. 同时为每个 SKU 名生成一个 15 字以内的款式名，风格与标题一致。\n\n" +
                "请严格按以下JSON格式返回，不要有其他内容：\n" +
                "{\"title\":\"商品标题\",\"skuNames\":{\"SKU1\":\"款式名1\"}}";
            return clampTitle(parseJsonObject(imageGenService.geminiText(prompt, null)));
        } catch (Exception e) {
            log.error("标题库生成标题失败: {}", e.getMessage(), e);
            Map<String, Object> fallback = prepareWithAI(catLeaf, catLeaf, brand, skuNames);
            fallback.put("error", e.getMessage());
            return fallback;
        }
    }

    // ── SKU 规划（M5c：接卖点反哺）────────────────────────────────────────

    /**
     * 生成多套 SKU 搭配方案。M5c 新增 sellingPoints——围绕卖点策划型号名（双轨打通核心）。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> generateSkuPlans(Map<String, Object> req) throws Exception {
        String category    = (String) req.getOrDefault("category", "");
        String productName = (String) req.getOrDefault("productName", "");
        String brand       = (String) req.getOrDefault("brand", "");
        String material    = (String) req.getOrDefault("material", "");
        int    planCount   = ((Number) req.getOrDefault("planCount", 3)).intValue();
        List<Map<String, Object>> skus = (List<Map<String, Object>>) req.getOrDefault("skus", List.of());
        // M5c：卖点（从 ProductContext.visual.sellingPoints 传入）
        List<String> sellingPoints = (List<String>) req.getOrDefault("sellingPoints", List.of());

        StringBuilder mainLines = new StringBuilder(), accLines = new StringBuilder(), batchLines = new StringBuilder();
        int mainCount = 0;
        for (Map<String, Object> s : skus) {
            String role = String.valueOf(s.getOrDefault("role", "main"));
            String line = s.getOrDefault("itemCode", "") + " | " + s.getOrDefault("name", "") + "\n";
            if ("accessory".equals(role)) accLines.append(line);
            else if ("batch".equals(role)) batchLines.append(line);
            else { mainLines.append(line); mainCount++; }
        }
        if (accLines.length() == 0) accLines.append("（无独立配件，可只用主件单独成 SKU）\n");
        if (batchLines.length() == 0) batchLines.append("（无批量件）\n");

        // M5c：卖点反哺段——非空则注入 prompt，让型号名/方案紧扣视觉流提取的核心卖点
        String sellingBlock = (sellingPoints == null || sellingPoints.isEmpty())
            ? ""
            : "\n【核心卖点（来自视觉流，务必围绕这些卖点策划型号名与方案）】" + String.join("、", sellingPoints) + "\n";

        // 07.08修：命名规范按品类分支。花洒用增压/软管/滤芯那套；架类/通用禁止臆造层数档位
        // （架类主件本身带层数=一层/二层/三层，型号名再编"单层款/三层款"会与主件冲突→款式对不上）。
        boolean isShower = category != null && (category.contains("花洒") || category.contains("淋浴"));
        boolean isHook = isHookCategory(category);   // M21：挂钩类禁止多件装/混尺寸，专属追加提示
        String namingSpec = isShower ? SHOWER_NAMING_SPEC : (GENERIC_NAMING_SPEC + (isHook ? HOOK_NO_MULTIPACK_HINT : ""));

        // M19：非花洒品类误配花洒配件根治——从喂给 LLM 的配件/批量件清单里剔除花洒专属配件（软管/滤芯/喷头/手喷/花洒）。
        // 根因：ERP 单品池或规则可能混入花洒配件，LLM 会把它们配到锅盖架/挂钩等架类型号上，
        // 配件随 accParts 进 combo-cost 求和→非花洒品成本被误加。清单层拦掉，配不上就不进成本。
        if (!isShower) {
            int before = accLines.length() + batchLines.length();
            String cleanedAcc = stripShowerOnlyAcc(accLines.toString());
            String cleanedBatch = stripShowerOnlyAcc(batchLines.toString());
            accLines.setLength(0);   accLines.append(cleanedAcc);
            batchLines.setLength(0); batchLines.append(cleanedBatch);
            if (accLines.length() == 0) accLines.append("（无独立配件，可只用主件单独成 SKU）\n");
            if (batchLines.length() == 0) batchLines.append("（无批量件）\n");
            if (before != accLines.length() + batchLines.length())
                log.info("M19 非花洒品类[{}]已剔除花洒专属配件(软管/滤芯/喷头)，防误配进成本", category);
        }

        String prompt = String.format(
            "你是拼多多电商运营专家。用户已选定主件款式和共享配件（来自ERP）。\n"
            + "拼多多商品是【二维规格】：维度一=主件（颜色/款式，多个并排），维度二=型号（配件组合阶梯，所有主件共享同一组型号）。\n"
            + "【关键要求】请生成 %d 套不同的「搭配方案」，每套方案 = 一个完整商品，同时包含全部 %d 个主件 和一组共享型号。"
            + "主件数量不影响方案数量：要 %d 套就出 %d 套，绝不要按主件拆分相乘。\n\n"
            + "本阶段只做\"搭配 + 命名\"，不要定价。\n"
            + "%s"
            + "\n【商品品类】%s\n【商品简称】%s，品牌：%s，材质：%s\n"
            + "【主件清单（编码 | 名称）——作为维度一，全部并排】\n%s\n"
            + "【共享配件清单（编码 | 名称）——用于拼装维度二的型号】\n%s\n"
            + "【批量件清单（编码 | 名称）——可按不同数量打包成不同型号】\n%s\n"
            + "【方案结构】每套方案含两个维度：\n"
            + "- mainItems：全部主件，每个给 itemCode 和 specName（颜色/款式简名）\n"
            + "- models：一组型号（所有主件共享），每个给 specName、components 和 mainQty。"
            + "components 只列【配件/批量件】编码及数量（不含主件本身）。型号按\"配件由少到多\"阶梯排列，第一个通常是\"单品\"（components 为空）。\n"
            + "- **mainQty（主件数量/几件装）**：整数，表示该型号是同一主件卖【几个】(单件装=1，两件装=2，三件装=3…)。"
            + "绝大多数型号是 1；只有做\"多件装\"档位时才 >1。**mainQty 与 components 是正交两维**："
            + "mainQty 管主件卖几个、components 管加装了哪些配件，不要混淆。做多件装档时 specName 用固定格式\"N件装\"(如\"三件装\")，"
            + "并把 mainQty 设为对应整数；单件档 mainQty 省略或填 1。**严禁把主件数量写进 components(那是配件)。**\n"
            + "【硬约束】components 里的 itemCode 只能取自【共享配件清单】和【批量件清单】，绝对禁止放入整支花洒/喷头主体/整机。\n"
            + "【多套方案差异化策略】\n"
            + "- 精简款：3-4个型号，主推单品和热门组合\n"
            + "- 全阶梯款：单品→+配件1→+配件2→+全配件，覆盖所有价格带\n"
            + "- 套餐款：突出高配组合（多配件/多滤芯打包），拉高客单价\n"
            + "- 数量档位测试款：同一【单个主件自己】卖不同【件数】(单件装/两件装/三件装，最多三件装)，每档用 mainQty 标注件数(1/2/3)、"
            + "specName 写\"N件装\"；**绝对禁止把两个不同的主件(如二层+三层、30cm+40cm)混进同一个多件装型号**——"
            + "多件装只能是同一个主件自己重复N份，不是拼别的主件\n"
            + "%s"
            + "【输出格式】严格按JSON，不要其他内容：\n"
            + "{\"plans\":[{\"planName\":\"方案名\",\"description\":\"30字内策略说明\","
            + "\"mainItems\":[{\"itemCode\":\"主件编码\",\"specName\":\"银色\"}],"
            + "\"models\":[{\"specName\":\"单品\",\"mainQty\":1,\"components\":[]},{\"specName\":\"+配件\",\"mainQty\":1,\"components\":[{\"itemCode\":\"配件编码\",\"qty\":1}]},{\"specName\":\"三件装\",\"mainQty\":3,\"components\":[]}]}]}\n"
            + "itemCode 必须用清单里的真实编码，不要编造。",
            planCount, mainCount, planCount, planCount, sellingBlock,
            category, productName, brand, material, mainLines, accLines, batchLines, namingSpec);

        Map<String, Object> result = parseJsonObject(imageGenService.geminiText(prompt, null));
        // 权威真码带出:LLM 照抄长编码常篡改/截断(如 GF-喜人锅盖架-三层-白 → GF-喜人锅盖架-备)。
        // flattenPlans 用这份原始清单把 LLM 回传的 itemCode 校正回真码,不信 LLM 的编码。
        if (result != null) {
            List<String> realMainCodes = new ArrayList<>();
            List<String> realAllCodes = new ArrayList<>();
            Map<String, String> codeNames = new LinkedHashMap<>();   // itemCode→ERP名称,校正时核对规格用
            for (Map<String, Object> s : skus) {
                String c = String.valueOf(s.getOrDefault("itemCode", "")).trim();
                if (c.isEmpty()) continue;
                realAllCodes.add(c);
                codeNames.put(c, String.valueOf(s.getOrDefault("name", "")));
                if (!"accessory".equals(String.valueOf(s.getOrDefault("role", "main")))
                        && !"batch".equals(String.valueOf(s.getOrDefault("role", "main")))) realMainCodes.add(c);
            }
            result.put("__mainCodes", realMainCodes);
            result.put("__allCodes", realAllCodes);
            result.put("__codeNames", codeNames);
            result.put("__category", category);   // M21：flattenPlans 按品类做跨主件混装拦截 + mainQty clamp
        }
        return result;
    }

    /**
     * 把 LLM 回传的编码校正回权威真码：完全相等直接用；否则找"真码以 LLM 码为前缀"或"LLM 码以真码为前缀"
     * 的候选(应对 LLM 截断/补尾)。<b>M20 修</b>：唯一前缀候选原来无条件接受，但同款不同规格的编码常互为
     * 前缀(如 GF-099-灰/GF-099-白截断后都能唯一前缀命中对方)，会把"灰色"行的编码错纠正成"白色"款的编码
     * ——规格文字对，编码却指向别的款。现用 {@code codeNames} 核对候选码的 ERP 名称是否跟 {@code expectedSpec}
     * 吻合：吻合才接受；不吻合宁可不改。{@code codeNames}/{@code expectedSpec} 为空(如配件校正，没有可比的
     * specName)时退化为原有行为，不引入新臆测。多候选时新增"按规格筛出唯一"这一步，筛不出仍不瞎改。
     */
    private static String correctCode(String llmCode, List<String> realCodes,
                                       Map<String, String> codeNames, String expectedSpec) {
        if (llmCode == null) return "";
        String c = llmCode.trim();
        if (realCodes == null || realCodes.isEmpty()) return c;
        if (realCodes.contains(c)) return c;                    // 精确命中
        List<String> pref = new ArrayList<>();
        for (String r : realCodes) if (r.startsWith(c) || c.startsWith(r)) pref.add(r);
        if (pref.size() == 1) {
            String cand = pref.get(0);
            if (codeNames == null || expectedSpec == null || expectedSpec.isBlank()
                    || nameMatchesSpec(codeNames.get(cand), expectedSpec)) return cand;   // 唯一前缀匹配→校正
            log.warn("[SKU编码校正] 唯一前缀候选「{}」名称与规格「{}」不符,拒绝校正,保留原码「{}」", cand, expectedSpec, c);
            return c;
        }
        if (pref.size() > 1 && codeNames != null && expectedSpec != null && !expectedSpec.isBlank()) {
            List<String> byName = new ArrayList<>();
            for (String cand : pref) if (nameMatchesSpec(codeNames.get(cand), expectedSpec)) byName.add(cand);
            if (byName.size() == 1) return byName.get(0);       // 多候选按规格名称筛出唯一→校正
        }
        return c;                                               // 多义/无匹配:不瞎改,保留原值
    }

    /** erpName/specName 任一空则视为无法判断(放行,不影响没有规格上下文的场景)；否则判 specName 里 2~4 字连续子串是否出现在 erpName 里(容忍措辞差异)。 */
    private static boolean nameMatchesSpec(String erpName, String specName) {
        if (erpName == null || erpName.isBlank() || specName == null || specName.isBlank()) return true;
        String a = erpName.replaceAll("[\\s\\-_]", "");
        String b = specName.replaceAll("[\\s\\-_]", "");
        if (a.isEmpty() || b.isEmpty()) return true;
        int maxLen = Math.min(4, b.length());
        for (int len = maxLen; len >= Math.min(2, b.length()); len--) {
            for (int i = 0; i + len <= b.length(); i++) {
                if (a.contains(b.substring(i, i + len))) return true;
            }
        }
        return false;
    }

    /**
     * 把 {@link #generateSkuPlans} 的 LLM 原始结果拍平成带结构的 {@link SkuPlan} 列表（M6 补链）。
     *
     * <p>LLM 产出是二维：每个 plan = mainItems[]（主件）× models[]（共享型号阶梯）。
     * 拼多多二维 SKU 展开 = 主件 × 型号 的笛卡尔积，每个组合是一个 {@link SkuItem}：
     * spec1=主件名、spec2=型号名、itemCode=`主件码+配件码*N`、accParts=型号的 components。
     *
     * <p>⚠️ 价格/成本此处留 0：LLM 规划阶段不定价（提示词明确"本阶段只做搭配+命名"），
     * 成本来自 ERP、售价靠预览页人工填。拍平只负责结构展开，不造价格数据。
     */
    @SuppressWarnings("unchecked")
    public List<SkuPlan> flattenPlans(Map<String, Object> llmResult) {
        List<SkuPlan> out = new ArrayList<>();
        if (llmResult == null) return out;
        Object rawPlans = llmResult.get("plans");
        if (!(rawPlans instanceof List)) return out;

        // 权威真码清单(generateSkuPlans 带出):用于把 LLM 篡改/截断的编码校正回真码。
        List<String> realMainCodes = llmResult.get("__mainCodes") instanceof List
                ? (List<String>) llmResult.get("__mainCodes") : List.of();
        List<String> realAllCodes = llmResult.get("__allCodes") instanceof List
                ? (List<String>) llmResult.get("__allCodes") : List.of();
        Map<String, String> codeNames = llmResult.get("__codeNames") instanceof Map
                ? (Map<String, String>) llmResult.get("__codeNames") : Map.of();
        String category = llmResult.get("__category") instanceof String ? (String) llmResult.get("__category") : "";
        // M21：主件码集合，components 里出现的编码若落在这个集合里就是跨主件混装(如三层锅盖架码混进二层型号)，
        // 代码层强制拦截——不依赖 LLM 是否听话(见 buildItem)。
        Set<String> mainCodeSet = new java.util.HashSet<>(realMainCodes);
        boolean isShower = category.contains("花洒") || category.contains("淋浴");
        boolean isHook = isHookCategory(category);
        int maxMainQty = isHook ? 1 : (isShower ? Integer.MAX_VALUE : 3);   // 挂钩=1；架类(非花洒非挂钩)≤3；花洒不限

        for (Object po : (List<Object>) rawPlans) {
            if (!(po instanceof Map)) continue;
            Map<String, Object> pm = (Map<String, Object>) po;

            SkuPlan plan = new SkuPlan();
            plan.setPlanName(String.valueOf(pm.getOrDefault("planName", "")));
            plan.setDescription(String.valueOf(pm.getOrDefault("description", "")));

            List<Map<String, Object>> mainItems = asMapList(pm.get("mainItems"));
            List<Map<String, Object>> models = asMapList(pm.get("models"));
            // 型号缺省时兜底一个"单品"，保证主件至少展开成一行
            if (models.isEmpty()) models = List.of(Map.of("specName", "单品", "components", List.of()));

            for (Map<String, Object> main : mainItems) {
                String rawCode = String.valueOf(main.getOrDefault("itemCode", ""));
                String mainSpec = String.valueOf(main.getOrDefault("specName", ""));
                String mainCode = correctCode(rawCode, realMainCodes, codeNames, mainSpec);   // 校正回权威真码(按规格核对)
                if (!mainCode.equals(rawCode.trim()))
                    log.info("[SKU编码校正] LLM 回传「{}」→ 真码「{}」", rawCode, mainCode);
                for (Map<String, Object> model : models) {
                    plan.getItems().add(buildItem(mainCode, mainSpec, model, realAllCodes, codeNames, mainCodeSet, maxMainQty));
                }
            }
            out.add(plan);
        }
        return out;
    }

    /**
     * 组合一个 SKU 条目：主件 × 单个型号。itemCode 拼 `主件码+配件码*N`，accParts 结构化。
     * <b>M21</b>：{@code mainCodeSet} 非空时，components 里若出现属于其它主件自己的编码(跨主件混装，
     * 如"二层锅盖架"型号里混入"三层锅盖架"的码)，直接跳过不计入——不依赖 LLM 是否遵守 prompt 约束。
     * {@code maxMainQty} 对 mainQty 做品类相关上限 clamp(挂钩类=1，架类≤3，花洒不限)。
     */
    @SuppressWarnings("unchecked")
    private SkuItem buildItem(String mainCode, String mainSpec, Map<String, Object> model, List<String> realAllCodes,
                              Map<String, String> codeNames, Set<String> mainCodeSet, int maxMainQty) {
        String modelSpec = String.valueOf(model.getOrDefault("specName", ""));
        List<Map<String, Object>> comps = asMapList(model.get("components"));

        // 主件数量（几件装）：LLM 结构化输出的 mainQty 整数，缺省/非法回退 1；按品类 clamp 上限(M21)。
        int mainQty = model.get("mainQty") instanceof Number n ? Math.max(1, n.intValue()) : 1;
        if (mainQty > maxMainQty) {
            log.warn("[M21 mainQty clamp] 主件「{}」型号「{}」mainQty={} 超品类上限{}，已clamp", mainCode, modelSpec, mainQty, maxMainQty);
            mainQty = maxMainQty;
        }

        SkuItem item = new SkuItem();
        item.setName(mainSpec);
        item.setSpec1(mainSpec);
        item.setMainQty(mainQty);
        item.setRole(SkuRole.MAIN);
        // 注意：spec2 / skuDisplayName 在下面配件校验**之后**才设——校验会丢掉幻觉配件，
        //   名字必须跟着改，否则会出现"名字宣传的配件根本不在 components 里"（见下方 08.13 注释）。

        StringBuilder code = new StringBuilder(mainCode);
        for (Map<String, Object> c : comps) {
            String rawCcode = String.valueOf(c.getOrDefault("itemCode", ""));
            // 配件无可比的 specName，expectedSpec 传 null → 退化为原有行为，不引入新臆测
            String ccode = correctCode(rawCcode, realAllCodes, codeNames, null);
            if (ccode.isBlank()) continue;
            // 08.09：幻觉配件拦截。prompt 里的"硬约束：components 只能取自共享配件/批量件清单"
            // 只是文字约束，代码此前完全没校验——LLM 会凭空编造根本不存在的配件(如"S型挂钩"，
            // 实测某锅盖架方案里出现，快麦配件库里查无此码)，且这个编造码若跟真码不构成前缀
            // 关系，correctCode 也校正不动，原样放行。加一道硬校验：校正后仍不在真实配件清单里
            // → 直接跳过，不计入 accParts/itemCode，打日志留痕方便排查是哪次生成编的。
            if (realAllCodes != null && !realAllCodes.isEmpty() && !realAllCodes.contains(ccode)) {
                log.warn("[幻觉配件拦截] 主件「{}」型号「{}」components 里的「{}」(LLM原码「{}」)不在真实配件清单里，已跳过",
                        mainCode, modelSpec, ccode, rawCcode);
                continue;
            }
            if (mainCodeSet != null && mainCodeSet.contains(ccode) && !ccode.equals(mainCode)) {
                log.warn("[M21 跨主件混装拦截] 主件「{}」型号「{}」components 里的「{}」是别的主件自己的编码，已跳过", mainCode, modelSpec, ccode);
                continue;
            }
            int qty = c.get("qty") instanceof Number n ? n.intValue() : 1;
            code.append("+").append(ccode).append("*").append(qty);
            item.getAccParts().add(new AccPart(ccode, qty));
        }
        item.setItemCode(code.toString());

        // 08.13：名字必须与**实际保住的** components 一致，否则虚假宣传。
        //   起因（用户实测）：熊头肥皂架在快麦里只有 4 个编码（奶白/灰色 × 单件/`-2`），**没有任何配件**，
        //   LLM 却编出型号「+2个移动挂钩」（把别款 `GF-奶白-红吸盘红色移动挂钩-30CM` 串了过来）。
        //   上面那道【幻觉配件拦截】把假编码从 components 里丢掉了，但 spec2/skuDisplayName 早在
        //   循环**之前**就按 LLM 原文设好了 → 出来的 SKU 叫「…-+2个移动挂钩」而实际不含任何配件，
        //   顾客付钱买不到那个挂钩。故改成：配件全被丢光时，把型号名里的「+配件」段一并去掉。
        String finalSpec = modelSpec;
        if (item.getAccParts().isEmpty() && !comps.isEmpty() && modelSpec.contains("+")) {
            // 「+」开头的整段都是配件描述（prompt 规定的写法），全丢光就退回件数档/单品
            String stripped = modelSpec.substring(0, modelSpec.indexOf('+')).trim();
            finalSpec = stripped.isEmpty() ? (mainQty > 1 ? qtyLabel(mainQty) : "单品") : stripped;
            log.warn("[幻觉配件拦截·改名] 主件「{}」型号「{}」的配件全部无效，型号名改为「{}」(否则名字宣传了不存在的配件)",
                    mainCode, modelSpec, finalSpec);
        }
        item.setSpec2(finalSpec);
        item.setSkuDisplayName(mainSpec + (finalSpec.isBlank() ? "" : "-" + finalSpec));
        // 价格/成本留默认 0（见方法注释）
        return item;
    }

    /** 件数档中文名（与底栏/型号名口径一致）。 */
    private static String qtyLabel(int n) {
        return switch (n) {
            case 1 -> "单件装";
            case 2 -> "两件装";
            case 3 -> "三件装";
            default -> n + "件装";
        };
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asMapList(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List) {
            for (Object e : (List<Object>) o) if (e instanceof Map) out.add((Map<String, Object>) e);
        }
        return out;
    }

    /**
     * 按品类取卖点清单(classpath prompt/selling-points-lib.json)，拼成 prompt 参考块。
     * key 命中规则：productType 包含清单里某品类关键词(如"花洒")即用那份。无匹配返回空串。
     */
    @SuppressWarnings("unchecked")
    private String sellingPointLibBlock(String productType) {
        if (productType == null || productType.isBlank()) return "";
        try {
            Map<String, Object> lib = objectMapper.readValue(PromptLoader.load("prompt/selling-points-lib.json"), Map.class);
            for (Map.Entry<String, Object> e : lib.entrySet()) {
                String cat = e.getKey();
                if (cat.startsWith("_") || !(e.getValue() instanceof Map)) continue;
                if (!productType.contains(cat)) continue;   // 品类命中
                Map<String, Object> node = (Map<String, Object>) e.getValue();
                StringBuilder sb = new StringBuilder("【卖点清单·按品类·优先从中选贴合的】\n");
                Object groups = node.get("groups");
                if (groups instanceof Map) {
                    for (Map.Entry<String, Object> g : ((Map<String, Object>) groups).entrySet()) {
                        if (g.getValue() instanceof List) {
                            sb.append("· ").append(g.getKey()).append("：")
                              .append(String.join("、", (List<String>) g.getValue())).append("\n");
                        }
                    }
                }
                Object hc = node.get("highConversion");
                if (hc instanceof List && !((List<?>) hc).isEmpty()) {
                    sb.append("· 高转化组合(整句可直接用于文案)：").append(String.join("、", (List<String>) hc)).append("\n");
                }
                return sb.toString();
            }
        } catch (Exception ex) {
            log.warn("卖点清单读取失败(不影响,AI自由提炼): {}", ex.getMessage());
        }
        return "";
    }

    /**
     * 从标题/产品/主图提取结构化核心营销卖点（写入 ProductContext.visual.sellingPoints）。
     * 这是"视觉流→结构流"数据链的起点：卖点由此产出，供 SKU 规划反哺（M5c）。
     *
     * @return 卖点字符串列表（如 ["过滤","增压","抑菌"]）
     */
    @SuppressWarnings("unchecked")
    public List<String> extractSellingPoints(String title, String productType, List<String> imagePaths) {
        String libBlock = sellingPointLibBlock(productType);   // 按品类取卖点清单，非空则注入作参考
        String prompt =
            "你是拼多多电商运营专家。请从以下商品信息中提取 3-6 个【核心营销卖点】关键词。\n" +
            "商品类型：" + (productType == null ? "" : productType) + "\n" +
            "商品标题：" + (title == null ? "" : title) + "\n" +
            (imagePaths != null && !imagePaths.isEmpty() ? "并结合所给商品图观察到的功能特征。\n" : "") +
            libBlock +
            "要求：每个卖点是 2-4 字的精炼关键词（如\"过滤\"\"增压\"\"抑菌\"\"一键止水\"），不要整句。\n" +
            (libBlock.isEmpty() ? "" : "优先从上方【卖点清单】里挑选与本商品真实相符的词；清单没有合适的才自行补充。\n") +
            "严格按 JSON 数组返回，不要其他内容：[\"卖点1\",\"卖点2\",\"卖点3\"]";
        try {
            String content = imageGenService.geminiText(prompt, imagePaths);
            if (content == null) return new ArrayList<>();
            int start = content.indexOf('['), end = content.lastIndexOf(']');
            if (start >= 0 && end > start) content = content.substring(start, end + 1);
            List<Object> raw = objectMapper.readValue(content, List.class);
            List<String> out = new ArrayList<>();
            for (Object o : raw) if (o != null && !o.toString().trim().isEmpty()) out.add(o.toString().trim());
            return out;
        } catch (Exception e) {
            log.warn("卖点提取失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    // ── 标题库辅助 ───────────────────────────────────────────────────────

    private File titleLibFile() {
        return new File(props.getPaths().getUserDataDir(), "title-lib.json");
    }

    public synchronized String loadTitleLibJson() {
        return PromptLoader.loadVersioned("prompt/title-lib.json", titleLibFile(), objectMapper);
    }

    @SuppressWarnings("unchecked")
    private List<String> readTitleLib() {
        try {
            Map<String, Object> root = objectMapper.readValue(loadTitleLibJson(), Map.class);
            Object t = root.get("titles");
            List<String> titles = new ArrayList<>();
            if (t instanceof List) {
                for (Object o : (List<Object>) t) {
                    if (o != null && !o.toString().trim().isEmpty()) titles.add(o.toString().trim());
                }
            }
            return titles;
        } catch (Exception e) {
            log.warn("解析标题库 JSON 失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private List<String> titleRefByCategory(String category) {
        List<String> all = readTitleLib();
        if (all.isEmpty()) return all;
        boolean isShower = category != null && (category.contains("花洒") || category.contains("淋浴"));
        List<String> shower = new ArrayList<>(), shelf = new ArrayList<>();
        List<String> cur = null;
        for (String t : all) {
            if (t.contains("花洒商品标题")) { cur = shower; continue; }
            if (t.contains("架类商品标题") || t.contains("架商品标题")) { cur = shelf; continue; }
            if (t.endsWith("商品标题") && t.length() <= 8) continue;
            if (cur != null) cur.add(t);
        }
        List<String> picked = isShower ? shower : shelf;
        return picked.isEmpty() ? all : picked;
    }

    private static String leafOf(String category) {
        if (category == null || category.isBlank()) return "";
        String[] segs = category.split("[>›]");
        return segs[segs.length - 1].trim();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonObject(String content) throws Exception {
        if (content == null) throw new RuntimeException("LLM 返回空");
        String cleaned = stripJsonFence(content);
        int start = cleaned.indexOf('{'), end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) cleaned = cleaned.substring(start, end + 1);
        try {
            return objectMapper.readValue(cleaned, Map.class);
        } catch (Exception e) {
            log.warn("LLM 返回非法 JSON，原始内容：{}", content);
            throw new RuntimeException("LLM 返回非法 JSON：" + e.getMessage(), e);
        }
    }

    /** 剥掉 markdown 代码块围栏（```json ... ``` 或 ``` ... ```），LLM 常包这层。 */
    private static String stripJsonFence(String s) {
        String t = s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl > 0) t = t.substring(nl + 1);           // 去掉首行 ```json
            int fence = t.lastIndexOf("```");
            if (fence >= 0) t = t.substring(0, fence);      // 去掉尾部 ```
        }
        return t.trim();
    }
}
