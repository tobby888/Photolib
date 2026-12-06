package cn.photolib.user.mapper;

import cn.photolib.user.model.UserEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Select;

public interface UserMapper extends BaseMapper<UserEntity> {
    /** 在 PhotoLib 里删掉、但仍关联着统一认证中心账号的 idp_sub（逻辑删除的行默认查询看不到）。 */
    @Select("SELECT idp_sub FROM app_user WHERE deleted = TRUE AND idp_sub IS NOT NULL")
    List<String> selectRemovedIdpSubs();
}
