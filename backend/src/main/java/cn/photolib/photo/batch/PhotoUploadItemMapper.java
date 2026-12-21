package cn.photolib.photo.batch;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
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

    @Insert("""
            <script>
            INSERT INTO photo_zip_queue (photo_id) VALUES
            <foreach collection="ids" item="id" separator=",">(#{id})</foreach>
            </script>
            """)
    int enqueueZipPhotos(@Param("ids") List<Long> ids);

    @Select("""
            SELECT q.photo_id, i.id, i.batch_id, i.temp_local_path, i.status
            FROM photo_zip_queue q LEFT JOIN photo_upload_item i ON i.photo_id = q.photo_id
            ORDER BY q.photo_id LIMIT 1
            """)
    PhotoUploadItemEntity nextZipPhoto();

    @Select("SELECT id, batch_id, temp_local_path, status FROM photo_upload_item WHERE photo_id = #{id}")
    PhotoUploadItemEntity findForProcessing(@Param("id") long photoId);

    @Delete("DELETE FROM photo_zip_queue WHERE photo_id = #{id}")
    int claimZipPhoto(@Param("id") Long id);

    @Select("""
            SELECT id, original_file_name, folder_path, status, failure_reason
            FROM photo_upload_item WHERE batch_id = #{batchId} AND status = #{status} ORDER BY id
            """)
    List<BatchUploadService.ProgressItem> progressItems(@Param("batchId") String batchId,
                                                       @Param("status") BatchItemStatus status);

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
