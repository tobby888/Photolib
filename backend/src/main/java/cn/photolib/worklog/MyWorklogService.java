package cn.photolib.worklog;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.auth.IdpStudentIdDirectory;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.permission.PermissionCode;
import cn.photolib.recruitment.RecruitmentStudentId;
import cn.photolib.user.mapper.UserMapper;
import cn.photolib.worklog.model.WorklogSource;
import cn.photolib.worklog.model.WorklogStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 个人工时按统一认证中心的学号匹配，审核记录按实际操作人匹配。 */
@Service
@RequiredArgsConstructor
public class MyWorklogService {
    private final MyWorklogRepository repository;
    private final UserMapper users;
    private final IdpStudentIdDirectory studentIds;

    /** 为没有填报权限的成员展示入口。只返回登记状态，不查询工时或暴露学号。 */
    public boolean available(AuthenticatedUser user) {
        return identity(user.id()).studentId() != null;
    }

    public Result list(AuthenticatedUser user, Filter filter) {
        if (filter.scope() == Scope.REVIEWED
                && (!user.hasSystemAccess() || !user.hasPermission(PermissionCode.WORKLOG_CONFIRM))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该范围的工时");
        }
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "开始日期不能晚于结束日期");
        }
        if (filter.scope() != Scope.REVIEWED
                && (filter.reviewAction() != null || filter.dateField() == DateField.REVIEWED_AT)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "审核操作和审核时间仅用于「我审核的」");
        }
        // 先读认证中心，再开启只读事务。没有可核对的学号时绝不按账号或姓名推断。
        Identity identity = identity(user.id());
        if (identity.studentId() == null) return Result.unavailable(filter, identity.problem());
        return repository.list(user, identity.studentId(), filter);
    }

    private record Identity(String studentId, String problem) {}

    private Identity identity(long userId) {
        var account = users.selectById(userId);
        if (account == null) throw new BusinessException(ErrorCode.UNAUTHORIZED, "账号不存在");
        if (!StringUtils.hasText(account.getIdpSub())) {
            return new Identity(null, "当前账号尚未关联统一认证中心，请先通过统一认证中心登录并登记学号。");
        }
        try {
            String registered = studentIds.lookupForAccess(account.getIdpSub()).studentId();
            if (!StringUtils.hasText(registered)) {
                return new Identity(null, "请先在统一认证中心登记学号，再刷新查看。");
            }
            return new Identity(RecruitmentStudentId.normalize(registered).value(), null);
        } catch (BusinessException ex) {
            return new Identity(null, "暂时无法从统一认证中心核对学号，请稍后刷新或联系管理员。");
        }
    }

    public enum Scope { STUDENT, REVIEWED }
    public enum ReviewAction { CONFIRMED, REJECTED }
    public enum DateField { SUBMITTED_AT, WORK_DATE, REVIEWED_AT }

    public record Filter(@Min(1) Integer page, @Min(1) @Max(100) Integer pageSize, DateField dateField,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                         @Size(max = 100) String keyword, Long projectId,
                         @Size(max = 200) String customProjectTitle, WorklogStatus status,
                         Scope scope, ReviewAction reviewAction) {
        public Filter {
            page = page == null ? 1 : page;
            pageSize = pageSize == null ? 20 : pageSize;
            scope = scope == null ? Scope.STUDENT : scope;
            if (dateField == null) dateField = scope == Scope.REVIEWED ? DateField.REVIEWED_AT : DateField.SUBMITTED_AT;
        }
    }

    public record Result(String studentId, String studentIdProblem, PageResponse<Entry> records,
                         List<Total> totals, List<Project> projects) {
        static Result unavailable(Filter filter, String problem) {
            return new Result(null, problem, new PageResponse<>(List.of(), filter.page(), filter.pageSize(), 0, 0),
                    List.of(), List.of());
        }
    }

    public record Project(Long id, String title) {}

    /** 状态筛选按钮上显示的条数和时长，跟随日期、关键词和选题，不受当前页和选中状态影响。 */
    public record Total(WorklogStatus status, long count, long minutes) {}

    public record Entry(Long id, WorklogSource source, String projectTitle, boolean customProject,
                        String requestTitle, String campusName, String memberName, String memberStudentId,
                        LocalDate workDate, int shootingMinutes, int retouchingMinutes, String remark,
                        WorklogStatus status, LocalDateTime submittedAt, boolean backfilled,
                        LocalDateTime reviewedAt, String rejectReason, List<Event> history) {}

    public record Event(WorklogStatus action, LocalDateTime at, boolean backfilled, boolean reviewedByMe, String reason,
                        Integer shootingMinutes, Integer retouchingMinutes) {}
}
