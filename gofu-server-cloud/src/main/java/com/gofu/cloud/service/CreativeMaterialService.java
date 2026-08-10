package com.gofu.cloud.service;

import com.gofu.cloud.entity.CreativeMaterialEntity;
import com.gofu.cloud.entity.CreativeMaterialRepository;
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
 * 开品创意素材库服务：上传图片到 COS + 写元数据，全库随机抽样（不分类）。
 * 与 DisneyAssetService 同构，区别只是没有 tag 分组、多了逐张删除（素材是开品部门陆续
 * 增量上传管理的，不是一次性批量导入后整体清空）。
 */
@Service
public class CreativeMaterialService {

    private static final Logger log = LoggerFactory.getLogger(CreativeMaterialService.class);
    private static final String TENANT = "default";
    private static final DateTimeFormatter DT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final CreativeMaterialRepository repo;
    private final CosService cosService;

    public CreativeMaterialService(CreativeMaterialRepository repo, CosService cosService) {
        this.repo = repo;
        this.cosService = cosService;
    }

    /** 导入一张素材图：上传 COS + 写入元数据表。返回落库的实体。 */
    public CreativeMaterialEntity importOne(File imageFile, String originalFilename, String note) throws Exception {
        if (imageFile == null || !imageFile.isFile()) throw new IllegalArgumentException("图片文件无效");

        String ext = originalFilename != null && originalFilename.toLowerCase().endsWith(".png") ? ".png" : ".jpg";
        String cosFilename = "creative-material/" + UUID.randomUUID() + ext;

        String cosKey;
        String publicUrl = null;
        if (cosService.isEnabled()) {
            cosKey = cosService.upload(imageFile, cosFilename);
            log.info("[创意素材库] 上传 COS: key={}", cosKey);
        } else {
            // COS 未启用：cosKey 存本地绝对路径，前端通过 /api/gen/img?ref= 代理访问
            cosKey = imageFile.getAbsolutePath();
            log.warn("[创意素材库] COS 未启用，cosKey 存本地路径: {}", cosKey);
        }

        CreativeMaterialEntity entity = new CreativeMaterialEntity();
        entity.setId(UUID.randomUUID().toString());
        entity.setTenantId(TENANT);
        entity.setNote(note != null ? note.trim() : null);
        entity.setFilename(originalFilename != null ? originalFilename : imageFile.getName());
        entity.setCosKey(cosKey);
        entity.setPublicUrl(publicUrl);
        entity.setCreatedAt(LocalDateTime.now().format(DT));
        repo.save(entity);
        return entity;
    }

    /** 列出全部素材（管理页用），按上传时间倒序。 */
    public List<Map<String, String>> list() {
        return repo.findAllByTenantIdOrderByCreatedAtDesc(TENANT).stream()
                .map(this::toMap)
                .toList();
    }

    /**
     * 全库随机抽 N 张，返回 [{id, cosKey, signedUrl, note}] 列表。
     * signedUrl：COS 启用时走 7 天签名 URL；否则返回 /api/gen/img?ref= 代理地址。
     */
    public List<Map<String, String>> sample(int n) {
        return repo.sampleRandom(TENANT, Math.max(1, n)).stream()
                .map(this::toMap)
                .toList();
    }

    /** 删除单张素材（不删 COS 上的对象，只删元数据——同项目其它地方"永不物理删图"的一贯做法）。 */
    public void deleteOne(String id) {
        repo.deleteById(id);
        log.info("[创意素材库] 已删除: id={}", id);
    }

    /** 统计素材总数。 */
    public long count() {
        return repo.countByTenantId(TENANT);
    }

    private Map<String, String> toMap(CreativeMaterialEntity e) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("note", e.getNote() == null ? "" : e.getNote());
        m.put("cosKey", e.getCosKey());
        String signed;
        if (cosService.isEnabled() && !e.getCosKey().startsWith("/") && !e.getCosKey().startsWith("C:") && !e.getCosKey().startsWith("D:")) {
            try { signed = cosService.signKey(e.getCosKey()); }
            catch (Exception ex) { signed = "/api/gen/img?ref=" + java.net.URLEncoder.encode(e.getCosKey(), java.nio.charset.StandardCharsets.UTF_8); }
        } else {
            signed = "/api/gen/img?ref=" + java.net.URLEncoder.encode(e.getCosKey(), java.nio.charset.StandardCharsets.UTF_8);
        }
        m.put("signedUrl", signed);
        m.put("createdAt", e.getCreatedAt());
        return m;
    }
}
