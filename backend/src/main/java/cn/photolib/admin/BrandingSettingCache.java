package cn.photolib.admin;

import cn.photolib.common.cache.AppCacheRegistry;
import cn.photolib.common.cache.TransactionalCache;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 站点品牌与外观设置（{@code branding_setting} 单行配置）的 Caffeine 缓存。
 *
 * <p>每次打开任意页面（包括匿名访客访问登录页、公开文档、分享页）都会请求 {@code GET /branding}
 * 与站点图标，而管理员修改外观的频率极低。缓存该配置可把全站品牌查询压至近 0 次数据库访问；
 * 读取时返回实体只读快照，避免写操作原地修改实体污染缓存。</p>
 */
@Component
public class BrandingSettingCache {
    static final int SETTING_ID = 1;

    private final BrandingSettingMapper mapper;
    private final TransactionalCache<Integer, BrandingSettingEntity> cache;

    @Autowired
    public BrandingSettingCache(BrandingSettingMapper mapper, AppCacheRegistry registry) {
        this.mapper = mapper;
        this.cache = registry.create("branding-setting", 4, registry.properties().brandingTtl(), true);
    }

    public BrandingSettingEntity get() {
        return cache.get(SETTING_ID, mapper::selectById);
    }

    public void invalidate() {
        cache.invalidate(SETTING_ID);
    }
}
