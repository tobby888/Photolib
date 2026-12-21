package cn.photolib.photo.batch;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Set;

@Mapper
public interface PhotoUploadItemMapper extends BaseMapper<PhotoUploadItemEntity> {
    @Select("SELECT id FROM photo_upload_item WHERE batch_id = #{batchId}")
    Set<Long> itemIds(@Param("batchId") String batchId);

    @Update("""
            UPDATE photo_upload_item SET status = #{status}, failure_reason = #{reason}, updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING'
            """)
    int finish(@Param("id") Long id, @Param("status") BatchItemStatus status,
               @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Select("SELECT id, batch_id, temp_local_path, status FROM photo_upload_item WHERE photo_id = #{id}")
    PhotoUploadItemEntity findForProcessing(@Param("id") long photoId);

    @Update("""
            UPDATE photo_upload_item SET status = #{next}, updated_at = #{now}
            WHERE id = #{id} AND status = #{expected}
            """)
    int transition(@Param("id") Long id, @Param("expected") BatchItemStatus expected,
                   @Param("next") BatchItemStatus next, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE photo_upload_item SET temp_local_path = NULL, updated_at = #{now}
            WHERE id = #{id}
            """)
    int clearTempLocalPath(@Param("id") Long id, @Param("now") LocalDateTime now);
}
