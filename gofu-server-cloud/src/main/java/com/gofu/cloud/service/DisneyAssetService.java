package com.gofu.cloud.service;

import com.gofu.cloud.entity.DisneyAssetEntity;
import com.gofu.cloud.entity.DisneyAssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 迪士尼素材库服务：上传图片到 COS + 写元数据，按标签随机抽样。
 */
@Service
public class DisneyAssetService {

    private static final Logger log = LoggerFactory.getLogger(DisneyAssetService.class);
    private static final String TENANT = "default";
    private static final DateTimeFormatter DT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final DisneyAssetRepository repo;
    private final CosService cosService;

    public DisneyAssetService(DisneyAssetRepository repo, CosService cosService) {
        this.repo = repo;
        this.cosService = cosService;
    }

    /** 导入一张素材图：上传 COS + 写入元数据表。返回落库的实体。 */
    public DisneyAssetEntity importAsset(File imageFile, String originalFilename, String tag) throws Exception {
        return importAsset(imageFile, originalFilename, tag, "迪士尼元素");
    }

    /**
     * 08.10 新增：带 group 的导入。用户自传素材（跟创意素材库同款交互）要选大组（迪士尼元素/
     * 中华元素），供开品标签选择器按组分层展示。group 为空时兜底成"迪士尼元素"（兼容旧脚本
     * 导入调用，不强制要求它们都传这个新参数）。
     */
    public DisneyAssetEntity importAsset(File imageFile, String originalFilename, String tag, String group) throws Exception {
        if (imageFile == null || !imageFile.isFile()) throw new IllegalArgumentException("图片文件无效");
        if (tag == null || tag.isBlank()) throw new IllegalArgumentException("tag 不能为空");
        String g = (group == null || group.isBlank()) ? "迪士尼元素" : group.trim();

        String ext = originalFilename != null && originalFilename.toLowerCase().endsWith(".png") ? ".png" : ".jpg";
        String cosFilename = "disney/" + g + "/" + tag + "/" + UUID.randomUUID() + ext;

        String cosKey = null;
        String publicUrl = null;
        if (cosService.isEnabled()) {
            cosKey = cosService.upload(imageFile, cosFilename);
            log.info("[迪士尼素材] 上传 COS: group={} tag={} key={}", g, tag, cosKey);
        } else {
            // COS 未启用：cosKey 存本地绝对路径，前端通过 /api/gen/img?ref= 代理访问
            cosKey = imageFile.getAbsolutePath();
            log.warn("[迪士尼素材] COS 未启用，cosKey 存本地路径: {}", cosKey);
        }

        DisneyAssetEntity entity = new DisneyAssetEntity();
        entity.setId(UUID.randomUUID().toString());
        entity.setTenantId(TENANT);
        entity.setGroup(g);
        entity.setTag(tag.trim());
        entity.setFilename(originalFilename != null ? originalFilename : imageFile.getName());
        entity.setCosKey(cosKey);
        entity.setPublicUrl(publicUrl);
        entity.setCreatedAt(LocalDateTime.now().format(DT));
        repo.save(entity);
        return entity;
    }

    /** 返回所有标签列表（去重排序） */
    public List<String> listTags() {
        return repo.findDistinctTagsByTenantId(TENANT);
    }

    /**
     * 08.10 新增：按 group 分组返回标签列表，供开品标签选择器分层展示。
     * 返回 {"迪士尼元素": [{tag,count},...], "中华元素": [...]}（LinkedHashMap 保序：
     * 按 group 字典序，组内按 tag 字典序，与 repo 查询的 ORDER BY 一致）。
     */
    public Map<String, List<Map<String, Object>>> listTagsByGroup() {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (Object[] row : repo.findDistinctGroupTagByTenantId(TENANT)) {
            String g = String.valueOf(row[0]);
            String tag = String.valueOf(row[1]);
            out.computeIfAbsent(g, k -> new java.util.ArrayList<>())
               .add(Map.of("tag", tag, "count", (Object) count(tag)));
        }
        return out;
    }

    /** 按大组列出全部素材（08.10 新增，素材库管理弹窗分组展示用） */
    public List<Map<String, String>> listByGroup(String group) {
        List<DisneyAssetEntity> entities = repo.findByGroupAndTenantId(group, TENANT);
        return entities.stream().map(this::toDisplayMap).toList();
    }

    private Map<String, String> toDisplayMap(DisneyAssetEntity e) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("group", e.getGroup());
        m.put("tag", e.getTag());
        m.put("cosKey", e.getCosKey());
        m.put("signedUrl", signUrl(e.getCosKey()));
        return m;
    }

    private String signUrl(String cosKey) {
        if (cosService.isEnabled() && !cosKey.startsWith("/") && !cosKey.startsWith("C:") && !cosKey.startsWith("D:")) {
            try { return cosService.signKey(cosKey); }
            catch (Exception ex) { /* 降级走代理 */ }
        }
        return "/api/gen/img?ref=" + java.net.URLEncoder.encode(cosKey, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 按标签随机抽 N 张，返回 [{cosKey, signedUrl, tag, id}] 列表。
     * signedUrl：COS 启用时走 7 天签名 URL；否则返回 /api/gen/img?ref= 代理地址。
     */
    public List<Map<String, String>> sample(String tag, int n) {
        List<DisneyAssetEntity> entities = repo.sampleByTag(tag, TENANT, Math.max(1, n));
        return entities.stream().map(this::toDisplayMap).toList();
    }

    /** 清空所有素材记录（重新导入前用）。 */
    public void deleteAll() {
        repo.deleteAll();
        log.info("[迪士尼素材] 已清空所有记录");
    }

    /** 08.10 新增：删除单张素材（用户自传素材场景，跟创意素材库同款交互，需支持逐张删除）。 */
    public void deleteOne(String id) {
        repo.deleteById(id);
        log.info("[迪士尼素材] 已删除: id={}", id);
    }

    /** 统计某标签的素材总数 */
    public long count(String tag) {
        return repo.countByTagAndTenantId(tag, TENANT);
    }
}
