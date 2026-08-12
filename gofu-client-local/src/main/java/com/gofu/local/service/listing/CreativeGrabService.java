package com.gofu.local.service.listing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 市调链接抓图 → 开品创意素材库（M20）。
 *
 * <p>为什么落在本地而不是云端：抓图要真浏览器 + 真买家登录态（PDD 买家端详情页强制登录，
 * 实测无登录态一律 302 到 login.html），这是本地 Playwright 的活；存图/元数据仍归云端
 * （调云端 {@code /api/creative-material/upload}），符合"生图与素材归云端、浏览器归本地"的分工。
 *
 * <p>登录态用<b>独立</b>买家 profile {@code tools/pdd_buyer_profile}，与上新的商家 profile
 * {@code pdd_browser_profile} 物理隔开——买家域与 mms 商家域 cookie 不通，混用会互相踢登录。
 */
@Service
public class CreativeGrabService {

    private static final Logger log = LoggerFactory.getLogger(CreativeGrabService.class);

    private final String cloudBase;
    private final ListingService listingService;   // 复用 node 可执行文件定位
    private final ObjectMapper om = new ObjectMapper();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build();

    /** 登录窗口同时只允许一个，避免用户连点开出多个 headed 浏览器抢同一 profile 目录。 */
    private final AtomicBoolean loginRunning = new AtomicBoolean(false);

    public CreativeGrabService(@Value("${gofu.cloud.base-url:http://127.0.0.1:5020}") String cloudBase,
                              ListingService listingService) {
        this.cloudBase = cloudBase != null ? cloudBase.replace("localhost", "127.0.0.1") : "http://127.0.0.1:5020";
        this.listingService = listingService;
    }

    /**
     * 抓一条链接的图并入库创意素材库。
     *
     * @param url  市调商品链接（短链也行，脚本内会跟 302）
     * @param note 可选备注，为空时用抓到的商品标题
     * @return {ok, source, imageUrl, goodsName, materialId}
     */
    public Map<String, Object> grabAndImport(String url, String note) throws Exception {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("链接不能为空");

        JsonNode r = runScript(new String[]{"--url", url.trim()}, 240);
        if (!r.path("ok").asBoolean(false)) {
            String err = r.path("error").asText("抓图失败");
            if (err.contains("NEED_LOGIN")) throw new IllegalStateException("NEED_LOGIN 买家登录态失效，请先点「登录买家号」");
            throw new RuntimeException(err);
        }

        File img = new File(r.path("localPath").asText(""));
        if (!img.isFile()) throw new RuntimeException("抓到的图落地失败：" + img.getAbsolutePath());

        String goodsName = r.path("goodsName").asText("");
        String finalNote = (note != null && !note.isBlank()) ? note.trim()
                : (goodsName.isBlank() ? "市调抓图" : goodsName);

        try {
            String materialId = uploadToCloud(img, finalNote);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("source", r.path("source").asText(""));       // detail_last / sku_first / dom_last
            out.put("imageUrl", r.path("imageUrl").asText(""));
            out.put("goodsName", goodsName);
            out.put("note", finalNote);
            out.put("detailCount", r.path("detailCount").asInt(0));
            out.put("skuCount", r.path("skuCount").asInt(0));
            out.put("materialId", materialId);
            log.info("[市调抓图] 入库成功 source={} note={} id={}", out.get("source"), finalNote, materialId);
            return out;
        } finally {
            if (img.exists() && !img.delete()) log.debug("[市调抓图] 临时图删除失败(不影响): {}", img);
        }
    }

    /** 后台起 headed 浏览器让用户登买家号。立即返回，前端轮询 {@link #isLoggedIn()}。 */
    public boolean startLogin() {
        if (!loginRunning.compareAndSet(false, true)) {
            log.info("[市调抓图] 登录窗口已在运行，忽略重复请求");
            return false;
        }
        Thread t = new Thread(() -> {
            try {
                runScript(new String[]{"--login"}, 330);
            } catch (Exception e) {
                log.warn("[市调抓图] 登录流程结束(可能超时或用户关窗): {}", e.getMessage());
            } finally {
                loginRunning.set(false);
            }
        }, "creative-grab-login");
        t.setDaemon(true);
        t.start();
        return true;
    }

    public boolean isLoginRunning() { return loginRunning.get(); }

    /**
     * 买家 profile 是否已有登录态。判据沿用 pdd_listing.js 那套：Cookies 库文件 &gt;4KB
     * ——浏览器跑一次就会建空库（几百B~2KB），只判"文件存在"会误报已登录。
     */
    public boolean isLoggedIn() {
        File db = new File(profileDir(), "Default/Network/Cookies");
        try { return db.isFile() && db.length() > 4096; } catch (Exception e) { return false; }
    }

    // ── 内部实现 ─────────────────────────────────────────────────────────────

    /** 跑 pdd_grab.js，解析 stdout 里的 GRAB_RESULT=<json> 行。 */
    private JsonNode runScript(String[] args, int timeoutSec) throws Exception {
        File script = resolveScript();
        if (!script.isFile()) throw new RuntimeException("找不到抓图脚本 pdd_grab.js：" + script.getAbsolutePath());

        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(listingService.resolveNodeExe());
        cmd.add(script.getAbsolutePath());
        cmd.addAll(java.util.Arrays.asList(args));

        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(script.getParentFile())
                .redirectErrorStream(true);
        Process proc = pb.start();

        String resultLine = null;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("GRAB_RESULT=")) resultLine = line.substring("GRAB_RESULT=".length());
                else log.info("[pdd_grab] {}", line);
            }
        }
        if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new RuntimeException("抓图超时（" + timeoutSec + "秒）");
        }
        if (resultLine == null) throw new RuntimeException("抓图脚本没有返回结果（退出码 " + proc.exitValue() + "）");
        return om.readTree(resultLine);
    }

    /** 上传到云端创意素材库，返回素材 id。 */
    private String uploadToCloud(File img, String note) throws Exception {
        String name = img.getName().toLowerCase();
        String mime = name.endsWith(".png") ? "image/png" : name.endsWith(".webp") ? "image/webp" : "image/jpeg";
        MultipartBody body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", img.getName(), RequestBody.create(img, MediaType.parse(mime)))
                .addFormDataPart("note", note)
                .build();
        Request req = new Request.Builder().url(cloudBase + "/api/creative-material/upload").post(body).build();
        try (Response resp = http.newCall(req).execute()) {
            String s = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) throw new RuntimeException("云端入库失败 HTTP " + resp.code() + ": " + s);
            return om.readTree(s).path("id").asText("");
        }
    }

    /** 定位 pdd_grab.js：源码态/打包态都能找到（与 ListingService.resolvePlaywrightScript 同套候选）。 */
    private File resolveScript() {
        String resourcesPath = System.getProperty("app.resources-path");
        if (resourcesPath != null && !resourcesPath.isBlank()) {
            File f = new File(resourcesPath, "tools/pdd_grab.js");
            if (f.exists()) return f;
        }
        String userDir = System.getProperty("user.dir");
        File[] candidates = {
                new File(userDir, "tools/pdd_grab.js"),                       // 工作目录=模块目录
                new File(userDir, "gofu-client-local/tools/pdd_grab.js"),     // 工作目录=仓库根
        };
        for (File f : candidates) if (f.exists()) return f;
        return candidates[0];
    }

    private File profileDir() {
        return new File(resolveScript().getParentFile(), "pdd_buyer_profile");
    }
}
