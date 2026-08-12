package com.gofu.local.controller;

import com.gofu.local.service.listing.CreativeGrabService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 市调链接抓图入库接口（本地，M20）。
 *
 * <p>路径故意不叫 /api/creative-material/**——那个前缀被 {@link CloudGatewayController} 透传到云端，
 * 而抓图必须在本地跑浏览器。前端管理弹窗同时用两套：列表/删除走云端那套，抓图走这里。
 *
 * <p>端点：
 * GET  /api/creative-grab/state   — 买家登录态 + 登录窗口是否开着
 * POST /api/creative-grab/login   — 起 headed 浏览器让用户登买家号（立即返回，前端轮询 state）
 * POST /api/creative-grab/by-url  — 抓一条链接的图并入库 {url, note?}
 */
@RestController
@RequestMapping("/api/creative-grab")
public class CreativeGrabController {

    private static final Logger log = LoggerFactory.getLogger(CreativeGrabController.class);

    private final CreativeGrabService service;

    public CreativeGrabController(CreativeGrabService service) {
        this.service = service;
    }

    @GetMapping("/state")
    public ResponseEntity<Map<String, Object>> state() {
        return ResponseEntity.ok(Map.of(
                "loggedIn", service.isLoggedIn(),
                "loginRunning", service.isLoginRunning()
        ));
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login() {
        boolean started = service.startLogin();
        return ResponseEntity.ok(Map.of(
                "started", started,
                "message", started ? "已打开浏览器，请在窗口里用买家号登录" : "登录窗口已在运行中"
        ));
    }

    @PostMapping("/by-url")
    public ResponseEntity<Map<String, Object>> byUrl(@RequestBody Map<String, String> req) {
        String url = req.get("url");
        try {
            return ResponseEntity.ok(service.grabAndImport(url, req.get("note")));
        } catch (IllegalStateException e) {
            // 登录态失效：给前端可识别的标记，好引导去点登录
            return ResponseEntity.ok(Map.of("ok", false, "needLogin", true, "error", e.getMessage()));
        } catch (Exception e) {
            log.warn("[市调抓图] 失败 url={}: {}", url, e.getMessage());
            return ResponseEntity.ok(Map.of("ok", false, "error", String.valueOf(e.getMessage())));
        }
    }
}
