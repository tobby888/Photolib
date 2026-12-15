package cn.photolib.worklog;

import cn.photolib.mail.WorklogMailTemplates.Kind;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 统一邮件服务按幂等键去重。同一条工时被再次确认（退回后重交再确认、管理员更正改回已确认）是新的一次，
 * 键必须不同，否则第二封确认邮件会被当成重复吞掉；同一次事件则必须得到同一个键。
 */
class WorklogMailIdempotencyKeyTests {

    @Test
    void secondApprovalOfTheSameWorklogGetsItsOwnKey() {
        String first = WorklogMailDelivery.idempotencyKey(event(Kind.WORKLOG_APPROVED, 42L, 100L));
        String second = WorklogMailDelivery.idempotencyKey(event(Kind.WORKLOG_APPROVED, 42L, 205L));

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void sameReviewEventAlwaysMapsToTheSameKey() {
        assertThat(WorklogMailDelivery.idempotencyKey(event(Kind.WORKLOG_SUBMITTED, 42L, 100L)))
                .isEqualTo(WorklogMailDelivery.idempotencyKey(event(Kind.WORKLOG_SUBMITTED, 42L, 100L)))
                .isEqualTo("photolib-worklog-worklog_submitted-42-r100");
    }

    @Test
    void submittedAndApprovedNeverShareAKey() {
        assertThat(WorklogMailDelivery.idempotencyKey(event(Kind.WORKLOG_SUBMITTED, 42L, 100L)))
                .isNotEqualTo(WorklogMailDelivery.idempotencyKey(event(Kind.WORKLOG_APPROVED, 42L, 100L)));
    }

    private static WorklogMailDelivery.Event event(Kind kind, long worklogId, long reviewLogId) {
        return new WorklogMailDelivery.Event(kind, worklogId, reviewLogId, "张三", LocalDate.of(2026, 12, 1),
                60, 30, "拍摄", null, null, null);
    }
}
