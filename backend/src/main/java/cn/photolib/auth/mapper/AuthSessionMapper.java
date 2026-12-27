package cn.photolib.auth.mapper;

import cn.photolib.auth.model.AuthSessionEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

public interface AuthSessionMapper extends BaseMapper<AuthSessionEntity> {
    /** 在鉴权与写入之间，其他请求可能已经续期、撤销会话，或者令牌已过期。 */
    @Update("""
            UPDATE auth_session
            SET idle_expires_at = #{nextExpiry}, updated_at = #{now}
            WHERE id = #{id} AND revoked_at IS NULL AND access_expires_at > #{now}
                AND idle_expires_at > #{now} AND idle_expires_at < #{renewBefore}
            """)
    int renewIfDue(@Param("id") Long id, @Param("now") LocalDateTime now,
                   @Param("nextExpiry") LocalDateTime nextExpiry, @Param("renewBefore") LocalDateTime renewBefore);

    @Update("""
            UPDATE auth_session
            SET revoked_at = #{now}, updated_at = #{now}
            WHERE id = #{id} AND revoked_at IS NULL AND idle_expires_at > #{now}
            """)
    int revokeActive(@Param("id") Long id, @Param("now") LocalDateTime now);
}
