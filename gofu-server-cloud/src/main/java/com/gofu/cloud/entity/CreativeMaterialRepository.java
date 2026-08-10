package com.gofu.cloud.entity;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 开品创意素材库数据访问层。全库一池，不按分类查询（与 DisneyAssetRepository 按 tag 不同）。
 * SQLite 无 RAND()，用 RANDOM() 实现随机抽样。
 */
public interface CreativeMaterialRepository extends JpaRepository<CreativeMaterialEntity, String> {

    /** 列出某租户下全部素材，按创建时间倒序（管理页最新上传的排前面）。 */
    List<CreativeMaterialEntity> findAllByTenantIdOrderByCreatedAtDesc(String tenantId);

    /** 全库随机抽 N 张（SQLite RANDOM()）。 */
    @Query(value = "SELECT * FROM creative_material WHERE tenant_id = :tenantId ORDER BY RANDOM() LIMIT :n", nativeQuery = true)
    List<CreativeMaterialEntity> sampleRandom(@Param("tenantId") String tenantId, @Param("n") int n);

    /** 统计某租户下素材总数。 */
    long countByTenantId(String tenantId);
}
