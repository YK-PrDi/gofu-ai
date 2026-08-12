package com.gofu.local.controller;

import com.gofu.local.model.ListingConfig;
import com.gofu.local.service.listing.AccessoryRuleService;
import com.gofu.local.service.listing.ContextToListingMapper;
import com.gofu.local.service.listing.ListingService;
import com.gofu.local.service.sync.ContextSyncService;
import com.gofu.shared.context.ProductContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 上新接口。自 LY-Automation 迁入，仅保留不依赖 AI 的端点。
 *
 * <p>⚠️ 已剥离（ADR-002，待云端 AI 就绪 + M3）：
 * /prepare（标题生成）、/gen-sku-images（生图）、/analyze-bg（背景分析）、
 * 配件规则/防比价模板端点（依赖 AccessoryRuleService/PromptTemplateService）。
 */
@RestController
@RequestMapping("/api/listing")
public class ListingController {

    private final ListingService listingService;
    private final ContextSyncService contextSyncService;
    private final ContextToListingMapper contextToListingMapper;
    private final AccessoryRuleService accessoryRuleService;
    private final com.gofu.local.service.listing.StoreService storeService;
    /** 08.12：前置校验单店默认 cookie 路径要用（与 ListingService 同一套 userDataDir 推导规则）。 */
    private final com.gofu.local.config.AppProperties appProperties;

    public ListingController(ListingService listingService,
                             ContextSyncService contextSyncService,
                             ContextToListingMapper contextToListingMapper,
                             AccessoryRuleService accessoryRuleService,
                             com.gofu.local.service.listing.StoreService storeService,
                             com.gofu.local.config.AppProperties appProperties) {
        this.listingService = listingService;
        this.contextSyncService = contextSyncService;
        this.contextToListingMapper = contextToListingMapper;
        this.accessoryRuleService = accessoryRuleService;
        this.storeService = storeService;
        this.appProperties = appProperties;
    }

    /**
     * 配件自动搭配（自 LY 迁入）：只选了主件，按规则库解析出该搭配哪些配件/批量件 + 阶梯型号。
     * 入参：{ category, mainItemCode, erpSkus:[{itemCode,name}...] }
     * 出参：{ ladders:[...], accSkus:[{itemCode,name,role,keyword,type,defaultQty}...] }
     */
    @PostMapping("/auto-resolve")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> autoResolve(@RequestBody Map<String, Object> body) {
        try {
            String category = String.valueOf(body.getOrDefault("category", ""));
            String mainCode = String.valueOf(body.getOrDefault("mainItemCode", ""));
            List<Map<String, Object>> erpSkus = (List<Map<String, Object>>) body.getOrDefault("erpSkus", List.of());
            return ResponseEntity.ok(accessoryRuleService.resolveForMain(category, mainCode, erpSkus));
        } catch (Exception e) {
            return ResponseEntity.internalServerError().body(Map.of("error", "规则解析失败：" + e.getMessage()));
        }
    }

    /**
     * 一键上新（M7 串联）：从云端拉 context → 转 ListingConfig（下载图+价格元转分）→ 启动上新。
     * 入参 {@code { contextId, planIndex?, dryRun? }}，出参 {@code { taskId }}。
     */
    @PostMapping("/from-context")
    public ResponseEntity<Map<String, Object>> fromContext(@RequestBody Map<String, Object> body) {
        String contextId = (String) body.get("contextId");
        if (contextId == null || contextId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "contextId 不能为空"));
        }
        int planIndex = body.get("planIndex") instanceof Number n ? n.intValue() : 0;
        boolean dryRun = Boolean.TRUE.equals(body.get("dryRun"));
        // material/brand 在 ProductContext 无字段承载，由上新请求 body 透传（前端 entry.brand 等）
        String material = body.get("material") != null ? String.valueOf(body.get("material")) : null;
        String brand = body.get("brand") != null ? String.valueOf(body.get("brand")) : null;
        // 目标店铺（多店）：非空则注入该店独立 cookie/profile 路径；空则 ListingService 回退单店默认。
        String storeProfile = body.get("storeProfile") != null ? String.valueOf(body.get("storeProfile")).trim() : "";
        try {
            ProductContext ctx = contextSyncService.fetch(contextId);
            ListingConfig config = contextToListingMapper.toListingConfig(ctx, planIndex, material, brand);
            if (!storeProfile.isBlank()) {
                config.setCookiesPath(storeService.cookiesPathOf(storeProfile));
                config.setUserDataDir(storeService.userDataDirOf(storeProfile));
            }
            // 08.12 前置校验：本端点是产品替换/单品上新/导入建品**共用**的上新入口，原来一道校验都没有
            //   （fetch → map → runListing 直冲），而 SemiAutoOrchestrator 那条半自动链在提交前有六道
            //   （店铺已匹配/已登录/品类非空/完整性…，:91~:107）。同样的失败在两条链上体验差一个量级：
            //   半自动明确报"未登录，请先登录"，这里要拖到 Playwright 起浏览器发现没登录态才炸
            //   ——正是 :103 那句注释"别拖到 Playwright 提交才炸"想避免的形态。
            //   `ListingService` 只 log 不校验 cookie 存在性（:75 那行日志），故必须在这里拦。
            //   注意 storeProfile 为空（单店）时 cookiesPath 此刻还没被设——它是在 ListingService
            //   内部回退成 `userDataDir + "/pdd_cookies.json"` 的（那边 :69~:71）。这里按同一规则
            //   补出来校验，否则最常用的单店路径反而漏掉，等于只保护了多店。
            String ck = config.getCookiesPath();
            if (ck == null || ck.isBlank()) {
                String udd = appProperties.getPaths().getUserDataDir();
                if (udd == null || udd.isBlank()) udd = System.getProperty("user.dir");
                ck = udd + "/pdd_cookies.json";
            }
            if (!new java.io.File(ck).isFile()) {
                return ResponseEntity.badRequest().body(Map.of("error",
                        (storeProfile.isBlank() ? "默认店铺" : "店铺「" + storeProfile + "」")
                        + "未登录（找不到 cookie 文件 " + ck + "），请先到「店铺管理」登录后再上新。"
                        + "已在启动浏览器前中断，避免跑到提交环节才失败。"));
            }
            // 品类为空 → 拼多多类目/必填属性会残缺，同样拖到提交才炸（对齐半自动 :105 那道校验）
            if (ctx.getCategory() == null || ctx.getCategory().isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("error",
                        "该商品档案没有品类（category 为空），无法确定拼多多类目与必填属性，已中断上新。"
                        + "请先在单品页选好品类，或确认文件夹名按「品类-主件名」命名。"));
            }
            String taskId = listingService.runListing(config, dryRun);
            return ResponseEntity.ok(Map.of("taskId", taskId));
        } catch (Exception e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "一键上新启动失败：" + e.getMessage()));
        }
    }

    /** 启动自动化上新 / 仅登录（反风控核心）。 */
    @PostMapping("/run")
    public ResponseEntity<Map<String, Object>> run(@RequestBody Map<String, Object> body) {
        try {
            boolean loginOnly = Boolean.TRUE.equals(body.get("loginOnly"));
            if (loginOnly) {
                String taskId = listingService.runLoginOnly();
                return ResponseEntity.ok(Map.of("taskId", taskId));
            }
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            om.configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
            ListingConfig config = om.convertValue(body, ListingConfig.class);
            boolean dryRun = Boolean.TRUE.equals(body.get("dryRun"));
            String taskId = listingService.runListing(config, dryRun);
            return ResponseEntity.ok(Map.of("taskId", taskId));
        } catch (Exception e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "启动自动化失败：" + e.getMessage()));
        }
    }

    /** 扫描商品大文件夹，自动识别子文件夹。入参 {folderPath}。 */
    @PostMapping("/scan-folder")
    public ResponseEntity<Map<String, Object>> scanFolder(@RequestBody Map<String, Object> body) {
        String folderPath = (String) body.get("folderPath");
        if (folderPath == null || folderPath.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "folderPath 不能为空"));
        }
        try {
            return ResponseEntity.ok(listingService.scanFolder(folderPath));
        } catch (Exception e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "扫描失败：" + e.getMessage()));
        }
    }

    /** 扫描文件夹根目录图片，按数字顺序返回。入参 {folderPath} 出参 {images}。 */
    @PostMapping("/list-images")
    public ResponseEntity<Map<String, Object>> listImages(@RequestBody Map<String, Object> body) {
        String folderPath = (String) body.get("folderPath");
        if (folderPath == null || folderPath.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "folderPath 不能为空"));
        }
        try {
            return ResponseEntity.ok(Map.of("images", listingService.listImagesInFolder(folderPath)));
        } catch (Exception e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "扫描失败：" + e.getMessage()));
        }
    }

    /** 取某品类预设属性。入参 ?category=...，出参 {attributes}。 */
    @GetMapping("/product-info")
    public ResponseEntity<Map<String, Object>> productInfo(@RequestParam(defaultValue = "") String category) {
        try {
            return ResponseEntity.ok(Map.of("attributes", listingService.productInfoFor(category)));
        } catch (Exception e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "查询失败：" + e.getMessage()));
        }
    }
}
