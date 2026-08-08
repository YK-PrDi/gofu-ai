package com.gofu.local.service.listing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * M15 拼多多登录态保活。
 *
 * <p>拼多多服务端 token 有 TTL，App 闲置超过 TTL 就被服务端失效、需重新扫码登录。
 * 本服务定时（默认每 8 小时）静默调 {@code pdd_listing.js --keep-alive}：headed 打开商家后台、
 * 让拼多多续期 session/token、回写 cookies 后退出。已登录才刷新，未登录不打扰。
 *
 * <p>与上新/登录互斥（{@link ListingService#isBrowserBusy()}），争用同一 pdd_browser_profile 时跳过本次。
 * 间隔：{@code app.pdd.keepalive.interval-ms}（默认 8h）。
 *
 * <p><b>仅打包态启用</b>（{@code app.resources-path} 非空，由 launcher 注入）：保活会 headed 弹出浏览器、
 * 且占用 pdd_browser_profile，开发机上突然弹窗会打断开发。测试机/用户机跑的都是打包版 exe，不受影响。
 * 开关 {@code app.pdd.keepalive.enabled} 留空=跟随环境；显式配 true/false 可强制覆盖（源码态想单独验保活时配 true）。
 */
@Service
public class PddKeepAliveService {

    private static final Logger log = LoggerFactory.getLogger(PddKeepAliveService.class);

    private final ListingService listingService;
    private final StoreService storeService;

    /** 留空=跟随环境（仅打包态开）；显式 true/false 强制覆盖。 */
    @Value("${app.pdd.keepalive.enabled:}")
    private Boolean enabled;

    /** 打包态标志：launcher 注入 app.resources-path，源码态为空。 */
    @Value("${app.resources-path:}")
    private String resourcesPath;

    public PddKeepAliveService(ListingService listingService, StoreService storeService) {
        this.listingService = listingService;
        this.storeService = storeService;
    }

    private boolean enabled() {
        if (enabled != null) return enabled;                       // 显式配置优先
        return resourcesPath != null && !resourcesPath.isBlank();  // 否则仅打包态启用
    }

    /**
     * 定时保活。间隔由 app.pdd.keepalive.interval-ms 控制（默认 28800000ms=8h），
     * initialDelay 30 分钟（避开启动高峰、也给用户时间先登录）。
     */
    @Scheduled(
        fixedDelayString = "${app.pdd.keepalive.interval-ms:28800000}",
        initialDelayString = "${app.pdd.keepalive.initial-delay-ms:1800000}"
    )
    public void keepAlive() {
        if (!enabled()) {
            log.info("[保活] 源码态(开发机)不启用，跳过；需强开配 app.pdd.keepalive.enabled=true");
            return;
        }
        try {
            var stores = storeService.loadStores();
            if (stores.isEmpty()) {
                // 无多店配置：退回单店默认行为（旧路径）
                log.info("[保活] 定时触发（单店）…");
                boolean kept = listingService.runKeepAlive();
                log.info("[保活] 本次结果：{}", kept ? "已刷新登录态" : "跳过/未登录");
                return;
            }
            // 多店：逐店按独立 profile 保活，错开避免同时起多个浏览器
            log.info("[保活] 定时触发（{} 店）…", stores.size());
            for (var s : stores) {
                String cookiesPath = storeService.cookiesPathOf(s.getProfile());
                if (!new java.io.File(cookiesPath).isFile()) {
                    log.info("[保活] 店铺「{}」未登录，跳过", s.getName());
                    continue;
                }
                boolean kept = listingService.runKeepAlive(cookiesPath, storeService.userDataDirOf(s.getProfile()));
                log.info("[保活] 店铺「{}」：{}", s.getName(), kept ? "已刷新" : "跳过/失败");
                try { Thread.sleep(8000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        } catch (Exception e) {
            log.warn("[保活] 定时任务异常(忽略): {}", e.getMessage());
        }
    }
}
