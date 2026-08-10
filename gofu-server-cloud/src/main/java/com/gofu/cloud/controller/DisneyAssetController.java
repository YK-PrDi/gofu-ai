package com.gofu.cloud.controller;

import com.gofu.cloud.service.DisneyAssetService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 迪士尼/中华元素素材库管理接口（08.10 起支持用户自传，不再只靠脚本导入）。
 * 物理隔离：此 Controller 及 DisneyAssetService/Entity 可整体删除。
 *
 * <p>端点：
 * POST   /api/disney/import         — 批量导入（脚本调用或前端弹窗上传，见 group 参数）
 * GET    /api/disney/tags           — 标签列表（旧格式，不分组，兼容保留）
 * GET    /api/disney/tags-by-group  — 按大组分层的标签列表（开品页标签选择器用）
 * GET    /api/disney/list           — 按大组列出全部素材（管理弹窗用）
 * DELETE /api/disney/{id}           — 删除单张素材
 * GET    /api/disney/sample         — 按标签随机抽 N 张
 */
@RestController
@RequestMapping("/api/disney")
public class DisneyAssetController {

    private static final Logger log = LoggerFactory.getLogger(DisneyAssetController.class);

    private final DisneyAssetService service;

    public DisneyAssetController(DisneyAssetService service) {
        this.service = service;
    }

    /**
     * 批量导入素材图片。入参：files[]=图片文件（可多张），tag=标签名（如"米奇"），
     * group=大组（08.10新增，可选，如"迪士尼元素"/"中华元素"，缺省兜底"迪士尼元素"，
     * 兼容旧脚本 `import-disney.mjs` 不传这个新参数的调用）。
     * 每张上传 COS + 写元数据表。返回 {imported, failed, errors}。
     */
    @PostMapping("/import")
    public ResponseEntity<Map<String, Object>> importAssets(
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam("tag") String tag,
            @RequestParam(value = "group", required = false) String group) {

        if (tag == null || tag.isBlank())
            return ResponseEntity.badRequest().body(Map.of("error", "tag 不能为空"));

        int imported = 0, failed = 0;
        List<String> errors = new ArrayList<>();
        for (MultipartFile f : files) {
            if (f == null || f.isEmpty()) continue;
            File tmp = null;
            try {
                String ext = getExt(f.getOriginalFilename());
                tmp = File.createTempFile("disney_import_", ext);
                f.transferTo(tmp);
                service.importAsset(tmp, f.getOriginalFilename(), tag, group);
                imported++;
            } catch (Exception e) {
                failed++;
                errors.add(f.getOriginalFilename() + ": " + e.getMessage());
                log.warn("[迪士尼导入] 失败 {}: {}", f.getOriginalFilename(), e.getMessage());
            } finally {
                if (tmp != null && tmp.exists()) tmp.delete();
            }
        }
        log.info("[迪士尼导入] group={} tag={} 导入{}张, 失败{}张", group, tag, imported, failed);
        return ResponseEntity.ok(Map.of("imported", imported, "failed", failed, "errors", errors));
    }

    /**
     * 返回所有标签列表及各标签素材数量（旧格式，兼容原有调用方，不分组）。
     * @deprecated 08.10 起前端标签选择器改用 {@link #listTagsByGroup()} 的分组结构，
     * 此端点保留给可能还在用扁平列表的旧调用方（如直连 API 调试）。
     */
    @GetMapping("/tags")
    public ResponseEntity<Map<String, Object>> listTags() {
        List<String> tags = service.listTags();
        List<Map<String, Object>> result = tags.stream().map(t ->
                Map.<String, Object>of("tag", t, "count", service.count(t))
        ).toList();
        return ResponseEntity.ok(Map.of("tags", result));
    }

    /**
     * 08.10 新增：按大组分层返回标签列表，供开品页标签选择器仿品类选择器展示
     * （先选组「迪士尼元素/中华元素」，再选组内标签）。
     * 返回 {groups: {"迪士尼元素": [{tag,count},...], "中华元素": [...]}}。
     */
    @GetMapping("/tags-by-group")
    public ResponseEntity<Map<String, Object>> listTagsByGroup() {
        return ResponseEntity.ok(Map.of("groups", service.listTagsByGroup()));
    }

    /** 08.10 新增：按大组列出全部素材（素材库管理弹窗用）。 */
    @GetMapping("/list")
    public ResponseEntity<Map<String, Object>> listByGroup(@RequestParam("group") String group) {
        List<Map<String, String>> materials = service.listByGroup(group);
        return ResponseEntity.ok(Map.of("materials", materials, "count", materials.size()));
    }

    /** 08.10 新增：删除单张素材。 */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteOne(@PathVariable String id) {
        service.deleteOne(id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /**
     * 按标签随机抽 N 张素材，返回 [{id,tag,cosKey,signedUrl}]。
     * n 默认 3，最大 20。
     */
    @GetMapping("/sample")
    public ResponseEntity<Map<String, Object>> sample(
            @RequestParam("tag") String tag,
            @RequestParam(value = "n", defaultValue = "3") int n) {

        if (tag == null || tag.isBlank())
            return ResponseEntity.badRequest().body(Map.of("error", "tag 不能为空"));
        n = Math.min(Math.max(1, n), 20);
        List<Map<String, String>> samples = service.sample(tag, n);
        return ResponseEntity.ok(Map.of("tag", tag, "n", n, "samples", samples));
    }

    /** 清空所有素材（重新导入时用）。 */
    @DeleteMapping("/all")
    public ResponseEntity<Map<String, Object>> deleteAll() {
        service.deleteAll();
        return ResponseEntity.ok(Map.of("ok", true, "message", "已清空所有迪士尼素材记录"));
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
