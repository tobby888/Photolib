package cn.photolib.user;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.campus.mapper.CampusMapper;
import cn.photolib.campus.model.CampusEntity;
import cn.photolib.permission.PermissionGroupEntity;
import cn.photolib.permission.PermissionGroupService;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.user.model.UserEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 选题详情、需求详情上「创建人」那一块的资料。
 *
 * <p>能打开详情的人都能看到创建人的全部资料：姓名、账号、头像、权限组、授权校区、手机和邮箱，
 * 不另看通讯录权限——有疑问的成员要能直接联系到发起人。</p>
 *
 * <p>创建人的账号被删了（逻辑删除）时只返回 id，{@code deleted = true}，前端显示「账号已删除」。</p>
 */
@Service
@RequiredArgsConstructor
public class CreatorProfileService {
    private final UserMapper userMapper;
    private final PermissionGroupService permissionGroups;
    private final CampusMapper campusMapper;

    /** @param viewer 当前登录的人；资料对所有能打开详情的人一样，留着这个参数只为调用处统一。 */
    public CreatorProfile of(Long creatorId, AuthenticatedUser viewer) {
        if (creatorId == null) return null;
        UserEntity creator = userMapper.selectById(creatorId);
        if (creator == null) {
            return new CreatorProfile(creatorId, null, null, null, null, List.of(), null, null, true);
        }
        PermissionGroupEntity group = permissionGroups.resolveForUser(creator);
        return new CreatorProfile(creator.getId(), creator.getDisplayName(), creator.getUsername(),
                UserAvatarService.avatarUrl(creator), group == null ? null : group.getName(),
                campusNames(creator),
                creator.getPhone(),
                creator.getEmail(),
                false);
    }

    /** 与登录身份同一口径：先看校区授权表，没有授权行时退回账号上的主校区。 */
    private List<String> campusNames(UserEntity creator) {
        Set<Long> ids = permissionGroups.campusIds(creator.getId());
        List<Long> lookup = new ArrayList<>(ids);
        if (lookup.isEmpty() && creator.getCampusId() != null) lookup.add(creator.getCampusId());
        if (lookup.isEmpty()) return List.of();
        return campusMapper.selectBatchIds(lookup).stream()
                .sorted(Comparator.comparingInt(campus -> lookup.indexOf(campus.getId())))
                .map(CampusEntity::getName)
                .toList();
    }

    /**
     * @param permissionGroupName 创建人当前所在的权限组（不是创建时的）
     * @param campusNames         创建人当前的授权校区，全局范围的账号通常为空
     * @param phone               创建人账号上登记的手机，没填为 null
     * @param email               创建人账号上登记的邮箱，没填为 null
     * @param deleted             创建人的账号已被删除，此时只有 id
     */
    public record CreatorProfile(Long id, String displayName, String username, String avatarUrl,
                                 String permissionGroupName, List<String> campusNames,
                                 String phone, String email, boolean deleted) {
    }
}
