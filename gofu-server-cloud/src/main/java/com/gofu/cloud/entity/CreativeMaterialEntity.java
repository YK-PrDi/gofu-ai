package com.gofu.cloud.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Data;

/**
 * 开品创意素材库元数据表（开品部门市调积累的参考品图，供开品模式随机碰撞产品B）。
 * 全库一池，不分类（与迪士尼素材库按 tag 分类不同）。图片实体存 COS，此表只存 key 等元数据。
 * tenant_id 预埋，MVP 写死 default（ADR-004）。
 */
@Data
@Entity
@Table(name = "creative_material", indexes = {
        @Index(name = "idx_creative_material_tenant", columnList = "tenant_id")
})
public class CreativeMaterialEntity {

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId = "default";

    /** 可选备注（如"某品牌保温杯"），上传时人工填写，纯展示用途。 */
    @Column(length = 256)
    private String note;

    /** 原始文件名 */
    @Column(nullable = false, length = 256)
    private String filename;

    /** COS 永久 key（generated/yyyyMMdd/uuid.jpg），COS 未启用时存本地绝对路径 */
    @Column(name = "cos_key", nullable = false, length = 512)
    private String cosKey;

    /** 公网 URL（可选，快速展示用；COS 未启用时为空） */
    @Column(name = "public_url", length = 1024)
    private String publicUrl;

    @Column(name = "created_at", nullable = false, length = 32)
    private String createdAt;
}
