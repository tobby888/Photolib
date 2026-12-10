package cn.photolib.admin;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AdminAlertMapper extends BaseMapper<AdminAlertEntity> {

    @Select("""
            SELECT COUNT(*)
            FROM admin_alert
            WHERE type=#{type}
              AND resource_type=#{resourceType}
              AND resource_id=#{resourceId}
              AND resolved=0
            """)
    long countUnresolved(@Param("type") String type,
                         @Param("resourceType") String resourceType,
                         @Param("resourceId") String resourceId);
}
