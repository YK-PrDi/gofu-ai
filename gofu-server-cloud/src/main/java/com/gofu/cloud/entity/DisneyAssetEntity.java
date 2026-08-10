package com.gofu.cloud.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Data;

/**
 * 迪士尼素材库元数据表。
 * 图片实体存 COS，此表只存 key/tag 等元数据，按标签随机抽样。
 * tenant_id 预埋，MVP 写死 default（ADR-004）。
 */
@Data
@Entity
@Table(name = "disney_asset", indexes = {
        @Index(name = "idx_disney_tag", columnList = "tag"),
        @Index(name = "idx_disney_tenant", columnList = "tenant_id"),
        @Index(name = "idx_disney_group", columnList = "asset_group")
})
public class DisneyAssetEntity {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId = "default";

    /**
     * 素材大组（08.10 新增）：「迪士尼元素」/「中华元素」，供开品标签选择器分组展示
     * （仿品类选择器：先选组，再选组内标签）。历史数据（导入脚本早期批次）没有这个字段，
     * 建表时给默认值"迪士尼元素"兜底，不强制回填。
     */
    @Column(name = "asset_group", nullable = false, length = 32)
    private String group = "迪士尼元素";

    /** 分类标签，即角色/系列名（如"米奇"、"冰雪奇缘"、"十二生肖"），组内的细分维度 */
    @Column(nullable = false, length = 128)
    private String tag;

    /** 原始文件名 */
    @Column(nullable = false, length = 256)
    private String filename;

    /** COS 永久 key（generated/yyyyMMdd/uuid.jpg） */
    @Column(name = "cos_key", nullable = false, length = 512)
    private String cosKey;

    /** 公网 URL（可选，快速展示用；COS 未启用时为空） */
    @Column(name = "public_url", length = 1024)
    private String publicUrl;

    @Column(name = "created_at", nullable = false, length = 32)
    private String createdAt;
}
