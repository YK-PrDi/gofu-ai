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
     * （仿品类选择器：先选组，再选组内标签）。
     *
     * <p>⚠️ 必须写 {@code columnDefinition} 把 DEFAULT 打进 DDL，不能只靠 Java 侧初值。
     * 08.11 事故：原来写的是 {@code @Column(nullable = false)} + Java 初值 "迪士尼元素"，
     * Hibernate 对已有 501 行历史数据的表生成
     * {@code alter table disney_asset add column asset_group varchar(32) not null}，
     * SQLite 直接拒绝（<i>Cannot add a NOT NULL column with default value NULL</i>），
     * ddl-auto:update 只打 warning 继续 → <b>列根本没建出来</b>，此后 /api/disney/list、
     * /api/disney/tags-by-group、/api/disney/import 凡碰 asset_group 的语句全部
     * "no such column" → HTTP 500（表现为"加载素材失败: 500"，迪士尼/中华元素都进不去）。
     * Java 字段初值只在 new 对象时生效，管不到建表 DDL。
     *
     * <p>带 DEFAULT 的 ALTER 被 SQLite 接受，并把已有 501 行**自动回填**为"迪士尼元素"，
     * 所以历史素材不需要重导，下次启动自动痊愈。
     */
    @Column(name = "asset_group", nullable = false, length = 32,
            columnDefinition = "varchar(32) default '迪士尼元素' not null")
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
