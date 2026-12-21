package cn.photolib.worklog;

import cn.photolib.auth.AuthenticatedUser;
import cn.photolib.common.api.PageResponse;
import cn.photolib.common.error.BusinessException;
import cn.photolib.common.error.ErrorCode;
import cn.photolib.permission.PermissionCode;
import cn.photolib.worklog.model.WorklogSource;
import cn.photolib.worklog.model.WorklogStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 当前账号亲自填报的工时，包括代工作人员填报的记录。审核、导出权限不扩大范围。 */
@Service
@RequiredArgsConstructor
public class MyWorklogService {
    private final MyWorklogRepository repository;

    @Transactional(readOnly = true)
    public Result list(AuthenticatedUser user, Filter filter) {
        boolean inApp = user.hasPermission(PermissionCode.WORKLOG_SUBMIT);
        boolean openProject = user.hasPermission(PermissionCode.PROJECT_OPEN_UPLOAD);
        if (!inApp && !openProject) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "没有工时申报权限");
        }
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "开始日期不能晚于结束日期");
        }
        return repository.list(user.id(), inApp, user.scopedCampusIds(), openProject, filter);
    }

    public enum DateField { SUBMITTED_AT, WORK_DATE }

    public record Filter(@Min(1) Integer page, @Min(1) @Max(100) Integer pageSize, DateField dateField,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                         @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                         @Size(max = 100) String keyword, Long projectId,
                         @Size(max = 200) String customProjectTitle, WorklogStatus status) {
        public Filter {
            page = page == null ? 1 : page;
            pageSize = pageSize == null ? 20 : pageSize;
            dateField = dateField == null ? DateField.SUBMITTED_AT : dateField;
        }
    }

    public record Result(PageResponse<Entry> records, List<Total> totals, List<Project> projects) {}

    public record Project(Long id, String title) {}

    /** 状态筛选按钮上显示的条数和时长，跟随日期、关键词和选题，不受当前页和选中状态影响。 */
    public record Total(WorklogStatus status, long count, long minutes) {}

    public record Entry(Long id, WorklogSource source, String projectTitle, boolean customProject,
                        String requestTitle, String campusName, String memberName, String memberStudentId,
                        LocalDate workDate, int shootingMinutes, int retouchingMinutes, String remark,
                        WorklogStatus status, LocalDateTime submittedAt, boolean backfilled,
                        LocalDateTime reviewedAt, String rejectReason, List<Event> history) {}

    public record Event(WorklogStatus action, LocalDateTime at, boolean backfilled, String reason,
                        Integer shootingMinutes, Integer retouchingMinutes) {}
}
