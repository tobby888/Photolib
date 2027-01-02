package cn.photolib.photo.mapper;

import cn.photolib.photo.model.PhotoEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

public interface PhotoMapper extends BaseMapper<PhotoEntity> {
    @Insert("INSERT INTO photo_processing_queue (photo_id, interactive) VALUES (#{id}, #{interactive})")
    int enqueuePhoto(@Param("id") Long id, @Param("interactive") boolean interactive);

    @Select("SELECT photo_id FROM photo_processing_queue ORDER BY interactive DESC, sequence_id LIMIT 1")
    Long nextPhoto();

    String ECI_PENDING = """
            FROM photo_processing_queue q JOIN photo p ON p.id = q.photo_id
            WHERE p.deleted = 0 AND p.status = 'PROCESSING'
              AND (p.content_type = 'image/x-camera-raw'
                   OR (p.content_type = 'image/jpeg' AND p.size > #{targetBytes}))
            """;

    @Select("SELECT COUNT(*) " + ECI_PENDING)
    int countEciPhotos(@Param("targetBytes") long targetBytes);

    @Select("SELECT q.photo_id " + ECI_PENDING + " ORDER BY q.interactive DESC, q.sequence_id LIMIT 1")
    Long nextEciPhoto(@Param("targetBytes") long targetBytes);

    @Delete("DELETE FROM photo_processing_queue WHERE photo_id = #{id}")
    int claimPhoto(@Param("id") Long id);

    // 该列不映射到 PhotoEntity，图库列表不会为每一行读取 JSON。
    @Select("SELECT technical_json FROM photo WHERE id=#{id} AND deleted=0 AND object_key=#{key}")
    String technicalJson(@Param("id") long id, @Param("key") String key);

    // 只更新同一成品刚读到的缓存，不影响业务版本号，也不会覆盖裁切或并发升级后的新数据。
    @Update("""
            UPDATE photo SET technical_json=#{json}, updated_at=updated_at
            WHERE id=#{id} AND object_key=#{key} AND deleted=0 AND status IN ('AVAILABLE','ARCHIVED')
              AND ((technical_json IS NULL AND #{previous} IS NULL) OR technical_json=#{previous})
            """)
    int cacheTechnicalJson(@Param("id") long id, @Param("key") String key,
                           @Param("previous") String previous, @Param("json") String json);

    @Update("""
            UPDATE photo
            SET thumbnail_object_key=#{previewKey}, thumbnail_size=#{size},
                version=version+1, updated_at=#{now}
            WHERE id=#{id} AND deleted=0 AND status IN ('AVAILABLE', 'ARCHIVED')
              AND object_key=#{finishedKey} AND thumbnail_object_key IS NULL
            """)
    int attachCloudThumbnail(@Param("id") long id, @Param("finishedKey") String finishedKey,
                             @Param("previewKey") String previewKey, @Param("size") long size,
                             @Param("now") LocalDateTime now);

    /**
     * Publishes all derived photo fields in one row/profile CAS. The profile
     * predicate is evaluated by the database in the same statement as the
     * PROCESSING -> AVAILABLE transition, closing the gap between encoding and
     * a profile switch committed by another application instance.
     *
     * <p>{@code thumbnailObjectKey} and {@code thumbnailSize} are both null when
     * preview encoding failed for this source. The photo still becomes
     * AVAILABLE; the gallery falls back to the finished object and the preview
     * repair pipeline regenerates the missing preview later.</p>
     */
    @Update("""
            UPDATE photo
            SET stored_file_name=#{storedFileName}, content_type=#{contentType}, technical_json=#{technicalJson},
                size=#{size}, width=#{width}, taken_at=#{takenAt},
                height=#{height}, animated=#{animated}, thumbnail_object_key=#{thumbnailObjectKey,jdbcType=VARCHAR},
                thumbnail_size=#{thumbnailSize,jdbcType=BIGINT}, original_delete_after=#{originalDeleteAfter},
                status='AVAILABLE', failure_reason=NULL,
                version=version+1, updated_at=#{now}
            WHERE id=#{id} AND deleted=0 AND status='PROCESSING' AND version=#{version}
              AND (
                  EXISTS (
                      SELECT 1 FROM preview_setting ps
                      WHERE ps.id=1 AND ps.compression_ratio=#{targetRatio}
                        AND ps.generator_fingerprint=#{targetGenerator}
                  )
                  OR (
                      #{bootstrapping}=1
                      AND (
                          (
                              #{observedProfilePresent}=1
                              AND EXISTS (
                                  SELECT 1 FROM preview_setting ps
                                  WHERE ps.id=1 AND ps.compression_ratio=#{observedRatio}
                                    AND ps.generator_fingerprint=#{observedGenerator}
                              )
                          )
                          OR (
                              #{observedProfilePresent}=0
                              AND NOT EXISTS (
                                  SELECT 1 FROM preview_setting ps WHERE ps.id=1
                              )
                          )
                      )
                  )
              )
            """)
    int completeProcessingWithProfileGuard(
            @Param("id") Long id,
            @Param("version") Integer version,
            @Param("storedFileName") String storedFileName,
            @Param("technicalJson") String technicalJson,
            @Param("contentType") String contentType,
            @Param("takenAt") LocalDateTime takenAt,
            @Param("size") long size,
            @Param("width") int width,
            @Param("height") int height,
            @Param("animated") boolean animated,
            @Param("thumbnailObjectKey") String thumbnailObjectKey,
            @Param("thumbnailSize") Long thumbnailSize,
            @Param("originalDeleteAfter") LocalDateTime originalDeleteAfter,
            @Param("targetRatio") BigDecimal targetRatio,
            @Param("targetGenerator") String targetGenerator,
            @Param("bootstrapping") int bootstrapping,
            @Param("observedProfilePresent") int observedProfilePresent,
            @Param("observedRatio") BigDecimal observedRatio,
            @Param("observedGenerator") String observedGenerator,
            @Param("now") LocalDateTime now);

    /**
     * 用选片页里裁切/旋转后的图片替换成品图（issue #94）。
     *
     * <p>成品图的字节被 SHA-256 和对象 key 依赖，所以替换必须是**一次全量改写**：
     * 新的 {@code object_key}（全新 UUID，绝不复用旧 key——同一个 URL 上还挂着
     * 浏览器和签名窗口里的缓存条目，复用就会让人看到旧画面）、新的哈希、新的
     * 尺寸和体积，以及新的预览对象。少改一样，库里的记录就和桶里的字节对不上。</p>
     *
     * <p>预览 profile 的判定与 {@link #completeProcessingWithProfileGuard} 逐字一致：
     * 编码和 profile 切换之间的空档同样存在，理由见那个方法的注释。区别只在于起始状态
     * 是 {@code AVAILABLE}（编辑的是一张已经发布的图）而不是 {@code PROCESSING}。</p>
     */
    @Update("""
            UPDATE photo
            SET object_key=#{objectKey}, original_object_key=#{originalObjectKey},
                content_type=#{contentType}, sha256=#{sha256}, technical_json=#{technicalJson},
                size=#{size}, width=#{width}, height=#{height},
                thumbnail_object_key=#{thumbnailObjectKey,jdbcType=VARCHAR},
                thumbnail_size=#{thumbnailSize,jdbcType=BIGINT},
                original_delete_after=#{originalDeleteAfter},
                failure_reason=NULL, version=version+1, updated_at=#{now}
            WHERE id=#{id} AND deleted=0 AND status='AVAILABLE' AND version=#{version}
              AND (
                  EXISTS (
                      SELECT 1 FROM preview_setting ps
                      WHERE ps.id=1 AND ps.compression_ratio=#{targetRatio}
                        AND ps.generator_fingerprint=#{targetGenerator}
                  )
                  OR (
                      #{bootstrapping}=1
                      AND (
                          (
                              #{observedProfilePresent}=1
                              AND EXISTS (
                                  SELECT 1 FROM preview_setting ps
                                  WHERE ps.id=1 AND ps.compression_ratio=#{observedRatio}
                                    AND ps.generator_fingerprint=#{observedGenerator}
                              )
                          )
                          OR (
                              #{observedProfilePresent}=0
                              AND NOT EXISTS (
                                  SELECT 1 FROM preview_setting ps WHERE ps.id=1
                              )
                          )
                      )
                  )
              )
            """)
    int replaceFinishedImageWithProfileGuard(
            @Param("id") Long id,
            @Param("version") Integer version,
            @Param("objectKey") String objectKey,
            @Param("originalObjectKey") String originalObjectKey,
            @Param("contentType") String contentType,
            @Param("sha256") String sha256,
            @Param("technicalJson") String technicalJson,
            @Param("size") long size,
            @Param("width") int width,
            @Param("height") int height,
            @Param("thumbnailObjectKey") String thumbnailObjectKey,
            @Param("thumbnailSize") Long thumbnailSize,
            @Param("originalDeleteAfter") LocalDateTime originalDeleteAfter,
            @Param("targetRatio") BigDecimal targetRatio,
            @Param("targetGenerator") String targetGenerator,
            @Param("bootstrapping") int bootstrapping,
            @Param("observedProfilePresent") int observedProfilePresent,
            @Param("observedRatio") BigDecimal observedRatio,
            @Param("observedGenerator") String observedGenerator,
            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE photo
            SET status='UPLOADING', failure_reason=#{failureReason},
                version=version+1, updated_at=#{now}
            WHERE id=#{id} AND deleted=0 AND status='PROCESSING' AND version=#{version}
            """)
    int failProcessing(@Param("id") Long id, @Param("version") Integer version,
                       @Param("failureReason") String failureReason,
                       @Param("now") LocalDateTime now);

    @Select("""
            SELECT id, original_object_key
            FROM photo
            WHERE deleted=0
              AND original_object_key IS NOT NULL
              AND original_delete_after <= #{now}
              AND id > #{afterId}
            ORDER BY id ASC
            LIMIT #{limit}
            """)
    List<PhotoEntity> findExpiredOriginals(@Param("now") LocalDateTime now,
                                           @Param("afterId") long afterId,
                                           @Param("limit") int limit);

    @Update("""
            UPDATE photo
            SET original_object_key=NULL, original_delete_after=NULL, updated_at=#{now}
            WHERE id=#{id} AND original_object_key=#{originalObjectKey}
            """)
    int clearOriginalObject(@Param("id") Long id,
                            @Param("originalObjectKey") String originalObjectKey,
                            @Param("now") LocalDateTime now);
}
