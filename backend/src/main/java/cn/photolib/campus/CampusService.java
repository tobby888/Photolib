package cn.photolib.campus;

import cn.photolib.campus.mapper.CampusMapper;
import cn.photolib.campus.model.CampusEntity;
import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.statistics.StatisticsCache;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Service
public class CampusService {
    private static final String ALL_KEY = "all";

    private final CampusMapper mapper;
    private final TransactionalCache<String, List<CampusEntity>> allCampusesCache;
    private StatisticsCache statisticsCache;

    @Autowired
    public CampusService(CampusMapper mapper, AppCacheRegistry cacheRegistry) {
        this.mapper = mapper;
        this.allCampusesCache = cacheRegistry.create("campuses-all", 4,
                cacheRegistry.properties().campusTtl(), false);
    }

    @Autowired(required = false)
    void setStatisticsCache(StatisticsCache statisticsCache) {
        this.statisticsCache = statisticsCache;
    }

    @Transactional
    public CampusEntity create(String code, String name) {
        String normalizedCode = code.toUpperCase();
        if (mapper.selectCount(Wrappers.<CampusEntity>lambdaQuery()
                .eq(CampusEntity::getCode, normalizedCode)) > 0) {
            throw new BusinessException(ErrorCode.DUPLICATE_RESOURCE, "资源已存在");
        }
        CampusEntity campus = new CampusEntity();
        campus.setCode(normalizedCode);
        campus.setName(name);
        campus.setEnabled(true);
        mapper.insert(campus);
        invalidateCaches();
        return campus;
    }

    public List<CampusEntity> list(Boolean enabled) {
        return allCached().stream()
                .filter(campus -> enabled == null || Objects.equals(enabled, campus.getEnabled()))
                .map(CampusService::copy)
                .toList();
    }

    public CampusEntity get(Long id) {
        if (id != null) {
            for (CampusEntity campus : allCached()) {
                if (id.equals(campus.getId())) {
                    return copy(campus);
                }
            }
        }
        throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "校区不存在");
    }

    @Transactional
    public CampusEntity update(Long id, String name, boolean enabled, int version) {
        CampusEntity campus = requireFresh(id);
        campus.setName(name);
        campus.setEnabled(enabled);
        campus.setVersion(version);
        if (mapper.updateById(campus) != 1) {
            throw new BusinessException(ErrorCode.RESOURCE_STATE_CONFLICT, "校区已被其他操作修改");
        }
        invalidateCaches();
        return requireFresh(id);
    }

    private CampusEntity requireFresh(Long id) {
        CampusEntity campus = mapper.selectById(id);
        if (campus == null) {
            throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "校区不存在");
        }
        return campus;
    }

    private List<CampusEntity> allCached() {
        return allCampusesCache.get(ALL_KEY, ignored ->
                mapper.selectList(Wrappers.<CampusEntity>lambdaQuery().orderByAsc(CampusEntity::getName))
                        .stream().map(CampusService::copy).toList());
    }

    private void invalidateCaches() {
        allCampusesCache.invalidateAll();
        if (statisticsCache != null) {
            statisticsCache.invalidateAll();
        }
    }

    private static CampusEntity copy(CampusEntity source) {
        CampusEntity target = new CampusEntity();
        target.setId(source.getId());
        target.setCode(source.getCode());
        target.setName(source.getName());
        target.setEnabled(source.getEnabled());
        target.setCreatedAt(source.getCreatedAt());
        target.setUpdatedAt(source.getUpdatedAt());
        target.setVersion(source.getVersion());
        target.setDeleted(source.getDeleted());
        return target;
    }
}
