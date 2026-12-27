package cn.photolib.share;

import cn.photolib.common.model.BaseEntity;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter @Setter
@TableName("project_share_link")
public class ProjectShareLinkEntity extends BaseEntity {
    private String token;
    private Long projectId;
    private String name;
    private String passwordHash;
    /** 用途：看相册还是往里传图。建立后不可改，见 {@link ShareLinkPurpose}。 */
    private ShareLinkPurpose purpose;
    private Boolean allowDownload;
    private Boolean allowAdoption;
    /**
     * 只开放相册里指定的那几张（{@code project_share_link_photo}），建立后不可改。
     * 范围与相册取交集，不是图片的副本，见 V70。
     */
    private Boolean selectedPhotosOnly;
    private LocalDateTime expiresAt;
    // 访客访问和上传通过原子 SQL 独立更新。管理操作不得把读取时的旧统计写回。
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Long viewCount;
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private LocalDateTime lastViewedAt;
    /** 通过这条上传链接传进来的图片张数（完成上传时 +1）。 */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Long uploadCount;
    private Long createdBy;
}
