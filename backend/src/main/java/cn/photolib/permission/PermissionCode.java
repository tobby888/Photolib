package cn.photolib.permission;

import java.util.EnumSet;
import java.util.Set;

public enum PermissionCode {
    PROJECT_VIEW(PermissionCategory.PROJECT, "查看接到需求的选题"),
    PROJECT_VIEW_ALL(PermissionCategory.PROJECT, "无条件查看全部选题"),
    PROJECT_ADOPT(PermissionCategory.PROJECT, "标记或取消图片被引"),
    PROJECT_CREATE(PermissionCategory.PROJECT, "新建、编辑和发布选题"),
    PROJECT_DELETE(PermissionCategory.PROJECT, "删除选题"),
    PROJECT_COMPLETE(PermissionCategory.PROJECT, "标记选题完成"),
    PROJECT_DOWNLOAD(PermissionCategory.PROJECT, "下载选题图片"),
    PROJECT_SHARE(PermissionCategory.PROJECT, "生成和管理选题对外分享链接"),
    PROJECT_OPEN_UPLOAD(PermissionCategory.PROJECT, "向开放的项目上传图片和申报工时"),

    REQUEST_VIEW(PermissionCategory.REQUEST, "需求访问、接受和提交"),
    REQUEST_CREATE(PermissionCategory.REQUEST, "新建、编辑和发布需求"),
    REQUEST_DELETE(PermissionCategory.REQUEST, "删除需求"),
    REQUEST_CLOSE(PermissionCategory.REQUEST, "关闭需求"),
    REQUEST_CONFIRM(PermissionCategory.REQUEST, "确认或退回需求"),
    REQUEST_PHOTO_MANAGE(PermissionCategory.REQUEST, "管理需求图片（上传、下载、删除）"),

    PHOTO_VIEW(PermissionCategory.PHOTO, "图库访问"),
    PHOTO_DELETE(PermissionCategory.PHOTO, "删除图库图片"),
    PHOTO_ARCHIVE(PermissionCategory.PHOTO, "归档和恢复图库图片"),
    PHOTO_UPLOAD(PermissionCategory.PHOTO, "图库上传（含批量上传）"),
    PHOTO_DOWNLOAD(PermissionCategory.PHOTO, "图库下载（含批量下载）"),

    WORKLOG_SUBMIT(PermissionCategory.WORKLOG, "工时申报"),
    WORKLOG_SUBMIT_ANY(PermissionCategory.WORKLOG, "向任意需求申报工时（不必参与需求，选题结束后也可申报，仍限授权校区）"),
    WORKLOG_CONFIRM(PermissionCategory.WORKLOG, "工时确认和退回"),
    WORKLOG_EXPORT(PermissionCategory.WORKLOG, "工时导出"),

    DIRECTORY_VIEW(PermissionCategory.DIRECTORY, "通讯录查看"),
    DIRECTORY_MANAGE(PermissionCategory.DIRECTORY, "通讯录管理"),
    MESSAGE_SEND(PermissionCategory.MESSAGE, "消息发送"),
    RECRUITMENT_VIEW(PermissionCategory.RECRUITMENT, "查看招募任务和报名详情"),
    RECRUITMENT_PUBLISH(PermissionCategory.RECRUITMENT, "创建、编辑、发布和关闭招募任务"),
    SURVEY_CREATE(PermissionCategory.SURVEY, "新建、编辑、发布和结束问卷，选择发放对象"),
    SURVEY_ACCESS(PermissionCategory.SURVEY, "访问和填写发给自己的问卷"),
    SURVEY_RESULT_VIEW(PermissionCategory.SURVEY, "查看和导出问卷结果"),
    FEATURED_MANAGE(PermissionCategory.FEATURED, "发布、删除和手动截止好图精选"),
    DOC_MANAGE(PermissionCategory.DOC, "编写文档、上传 PDF、拖拽整理目录和删除"),
    DOC_PUBLISH(PermissionCategory.DOC, "发布或撤回文档，指定读者范围（所有人 / 登录后 / 指定权限组与成员）"),
    FILE_UPLOAD(PermissionCategory.FILE, "上传文件，并管理自己上传的文件（分享、改下载范围、删除）"),
    FILE_MANAGE(PermissionCategory.FILE, "管理所有人的文件（改下载范围、删除，另有上传权限时可分享）"),
    TEACHING_MANAGE(PermissionCategory.TEACHING, "上传、替换和编辑教学资料"),
    TEACHING_DELETE(PermissionCategory.TEACHING, "删除教学资料"),
    STATISTICS_DOWNLOAD(PermissionCategory.STATISTICS, "统计数据查看和下载"),
    SETTLEMENT_MAIL_SEND(PermissionCategory.STATISTICS, "通过邮件或站内信向成员发送工时与被引清算单"),
    STATISTICS_EXPORT_MAIL_SEND(PermissionCategory.STATISTICS, "生成并向本人邮箱发送统计导出报告（含排名与名单 Excel 链接）"),
    SALARY_CALCULATE(PermissionCategory.STATISTICS, "按选题计算工资，查看和导出工资明细"),
    MANAGER_CAMPUS_ASSIGN(PermissionCategory.MANAGER_CAMPUS, "负责人校区重新指定");

    private final PermissionCategory category;
    private final String label;

    PermissionCode(PermissionCategory category, String label) {
        this.category = category;
        this.label = label;
    }

    public PermissionCategory category() {
        return category;
    }

    public String label() {
        return label;
    }

    /**
     * 这个权限能不能打开要求再验证（{@code @RequiresStepUp}）的操作。有的权限组，两步验证策略
     * 固定为强制：否则把"删除图片"交给一个"不使用两步验证"的组，删除就完全不用验证了。
     *
     * <p>清单要和 {@code @RequiresStepUp} 接口上的 {@code @PreAuthorize} 保持一致，
     * {@code StepUpPermissionCoverageTests} 会扫描全部接口核对。系统管理面板那一批接口
     * 只认管理员角色，而系统管理员组本来就固定强制，所以不在这里。
     */
    public boolean unlocksStepUpOperation() {
        return STEP_UP_OPERATIONS.contains(this);
    }

    private static final Set<PermissionCode> STEP_UP_OPERATIONS = EnumSet.of(
            PHOTO_DELETE, REQUEST_PHOTO_MANAGE, PROJECT_DELETE, REQUEST_DELETE);

    /**
     * 这条权限是从哪条旧权限里拆出来的（Flyway V62）。拆分时旧码保留名字、含义收窄，
     * 被拆出去的那部分成了新码；存量权限组按"持有旧码就补上新码"回填，升级前后行为一致。
     * 权限组面板据此提示"这是原来 X 的一部分"。
     */
    public PermissionCode splitFrom() {
        return switch (this) {
            case PROJECT_DELETE -> PROJECT_CREATE;
            case PHOTO_ARCHIVE -> PHOTO_DELETE;
            case DOC_PUBLISH -> DOC_MANAGE;
            case TEACHING_DELETE -> TEACHING_MANAGE;
            default -> null;
        };
    }
}
