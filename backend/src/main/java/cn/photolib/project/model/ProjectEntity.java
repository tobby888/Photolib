package cn.photolib.project.model;

import cn.photolib.common.model.BaseEntity;
import cn.photolib.photo.PhotoTags;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;

@Getter
@Setter
@TableName("project")
public class ProjectEntity extends BaseEntity {
    private String title;
    private String description;
    private ProjectStatus status;
    /** 工作流程种类；存量选题一律是 {@link ProjectType#CREATION}。 */
    private ProjectType type;
    private Long createdBy;
    private LocalDateTime completedAt;
    /** 预设标签的 JSON 数组；对外只暴露解析后的 {@link #getTags()}。 */
    @JsonIgnore
    private String tagsJson;
    /** 仅接收公共照片（V75），见 {@code cn.photolib.photo.PublicPhoto}。 */
    private Boolean publicPhotosOnly;
    /** 当前账号有没有置顶这个选题；只有列表接口会填，置顶存在 {@code project_pin}（V65）。 */
    @TableField(exist = false)
    private Boolean pinned;
    /** 列表卡片上的需求数；只有列表接口会填，口径与选题详情一致（校区账号只数自己那一片）。 */
    @TableField(exist = false)
    private Long requestCount;
    /** 列表卡片上的图片数；只有列表接口会填，不算处理失败的上传。 */
    @TableField(exist = false)
    private Long photoCount;
    /** 列表卡片上的采用数；只有列表接口会填。 */
    @TableField(exist = false)
    private Long adoptionCount;

    /** 选题预设标签。为空表示不限制上传者使用的标签。 */
    @JsonProperty("tags")
    public List<String> getTags() {
        return PhotoTags.parse(tagsJson);
    }
}
