package com.gofu.cloud.controller;

import com.gofu.cloud.service.CreativeMaterialService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * 开品创意素材库管理接口（开品部门市调品图，供开品模式随机碰撞产品B）。
 * 物理隔离：此 Controller 及 CreativeMaterialService/Entity 可整体删除。
 *
 * <p>与迪士尼素材库（/api/disney/**）的区别：全库一池不分类，且逐张管理（上传/删除），
 * 不是脚本批量导入 + 整体清空那套。
 *
 * <p>端点：
 * POST   /api/creative-material/upload  — 单图上传（前端管理弹窗用）
 * GET    /api/creative-material/list    — 列出全部素材
 * DELETE /api/creative-material/{id}    — 删除单张
 * GET    /api/creative-material/sample  — 随机抽 N 张（调试用；生产链路走 FlowController 直调 service）
 */
@RestController
@RequestMapping("/api/creative-material")
public class CreativeMaterialController {

    private static final Logger log = LoggerFactory.getLogger(CreativeMaterialController.class);

    private final CreativeMaterialService service;

    public CreativeMaterialController(CreativeMaterialService service) {
        this.service = service;
    }

    /** 上传一张素材图。入参：file=图片文件，note=可选备注（如"某品牌保温杯"）。 */
    @PostMapping("/upload")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "note", required = false) String note) {
        if (file == null || file.isEmpty())
            return ResponseEntity.badRequest().body(Map.of("error", "file 不能为空"));
        File tmp = null;
        try {
            String ext = getExt(file.getOriginalFilename());
            tmp = File.createTempFile("creative_material_", ext);
            file.transferTo(tmp);
            var entity = service.importOne(tmp, file.getOriginalFilename(), note);
            return ResponseEntity.ok(Map.of(
                    "id", entity.getId(),
                    "note", entity.getNote() == null ? "" : entity.getNote(),
                    "filename", entity.getFilename()
            ));
        } catch (Exception e) {
            log.warn("[创意素材库] 上传失败 {}: {}", file.getOriginalFilename(), e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("error", "上传失败：" + e.getMessage()));
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
        }
    }

    /** 列出全部素材及总数。 */
    @GetMapping("/list")
    public ResponseEntity<Map<String, Object>> list() {
        List<Map<String, String>> materials = service.list();
        return ResponseEntity.ok(Map.of("materials", materials, "count", materials.size()));
    }

    /** 删除单张素材。 */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        service.deleteOne(id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /**
     * 全库随机抽 N 张素材，返回 [{id,cosKey,signedUrl,note}]。
     * n 默认 3，最大 100（生产链路里 kaipinGenerate 直调 service.sample，不经此端点；
     * 这里保留是为了方便直连 API 调试）。
     */
    @GetMapping("/sample")
    public ResponseEntity<Map<String, Object>> sample(@RequestParam(value = "n", defaultValue = "3") int n) {
        n = Math.min(Math.max(1, n), 100);
        List<Map<String, String>> samples = service.sample(n);
        return ResponseEntity.ok(Map.of("n", n, "samples", samples));
    }

    private String getExt(String filename) {
        if (filename == null) return ".jpg";
        String lower = filename.toLowerCase();
        if (lower.endsWith(".png")) return ".png";
        if (lower.endsWith(".webp")) return ".webp";
        if (lower.endsWith(".gif")) return ".gif";
        return ".jpg";
    }
}
