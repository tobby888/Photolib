"""工时：填报、审核与查询。"""

from __future__ import annotations

from typing import Any, Literal

from ..errors import PhotoLibError
from ..toolkit import ToolRegistry, compact, page_params

WorklogStatus = Literal["DRAFT", "SUBMITTED", "CONFIRMED", "REJECTED"]
WorklogSource = Literal["IN_APP", "SHARE_LINK", "OPEN_PROJECT"]


def register(registry: ToolRegistry) -> None:
    session = registry.session

    @registry.tool("worklogs_list", tags=("worklogs",))
    async def worklogs_list(page: int = 1, page_size: int = 20, request_id: int | None = None,
                            user_id: int | None = None, status: WorklogStatus | None = None,
                            date_from: str | None = None,
                            date_to: str | None = None, project_id: int | None = None,
                            campus_id: int | None = None, keyword: str | None = None,
                            source: WorklogSource | None = None) -> dict[str, Any]:
        """按工作日期分页查工时（YYYY-MM-DD，两端都含），返回修改和审核所需的 version。

        keyword 匹配姓名、学号、说明、需求标题或自定义选题。source 区分站内填报、上传链接、
        开放项目。user_id 是填报账号，链接申报时为开链接的人。按本人学号查请用 worklogs_mine。
        """
        return await session.request("GET", "/worklogs", params=page_params(
            page, page_size, requestId=request_id, userId=user_id, status=status,
            projectId=project_id, campusId=campus_id, keyword=keyword, source=source,
            **{"from": date_from, "to": date_to}))

    @registry.tool("worklogs_members", tags=("worklogs",))
    async def worklogs_members() -> list[dict[str, Any]]:
        """列出工时记录中可见的学号和姓名配对，用于 worklogs_list 的关键词搜索。"""
        return await session.request("GET", "/worklogs/members")

    @registry.tool("worklogs_mine_availability", tags=("worklogs",))
    async def worklogs_mine_availability() -> bool:
        """查询当前账号能否通过统一认证中心核对学号。仅返回布尔值。"""
        return await session.request("GET", "/worklogs/mine/availability")

    @registry.tool("worklogs_mine", tags=("worklogs",))
    async def worklogs_mine(
        page: int = 1, page_size: int = 20, scope: Literal["STUDENT", "REVIEWED"] = "STUDENT",
        date_field: Literal["SUBMITTED_AT", "WORK_DATE", "REVIEWED_AT"] | None = None,
        date_from: str | None = None, date_to: str | None = None,
        keyword: str | None = None, project_id: int | None = None,
        custom_project_title: str | None = None, status: WorklogStatus | None = None,
        review_action: Literal["CONFIRMED", "REJECTED"] | None = None,
    ) -> dict[str, Any]:
        """查询个人工时、审核历史和各状态汇总。无法核对学号时看 studentIdProblem。

        STUDENT 按本人登记学号查，默认按提交日期筛。REVIEWED 查我审核过的工时，默认按审核日期筛。
        仅 REVIEWED 可用 REVIEWED_AT 和 review_action（本人做过的审核操作，可能与当前 status 不同）。
        """
        return await session.request("GET", "/worklogs/mine", params=page_params(
            page, page_size, scope=scope, dateField=date_field, keyword=keyword,
            projectId=project_id, customProjectTitle=custom_project_title, status=status,
            reviewAction=review_action, **{"from": date_from, "to": date_to}))

    @registry.tool("worklogs_create", write=True, tags=("worklogs",))
    async def worklogs_create(work_date: str, member_contact_id: int,
                              shooting_minutes: int, retouching_minutes: int,
                              request_id: int | None = None,
                              status: WorklogStatus = "DRAFT",
                              remark: str | None = None,
                              custom_project_title: str | None = None) -> dict[str, Any]:
        """填报工时。提供 request_id 时关联需求，填写 custom_project_title 时按自定义选题统计。

        不关联需求时必须填写自定义选题，账号需有 WORKLOG_SUBMIT_ANY 权限且不受校区限制。
        member_contact_id 从 photolib_directory_members_list 查。工作日期不能晚于今天，
        拍摄和修图分钟数各 0~1440，不能同时为零。DRAFT 存草稿，SUBMITTED 提交审核。
        """
        if request_id is None and not (custom_project_title or "").strip():
            raise PhotoLibError("不关联需求时必须填写自定义选题", code="VALIDATION_ERROR")
        path = "/worklogs" if request_id is None else f"/requests/{request_id}/worklogs"
        return await session.request("POST", path, json_body=compact({
            "workDate": work_date, "memberContactId": member_contact_id,
            "shootingMinutes": shooting_minutes, "retouchingMinutes": retouching_minutes,
            "remark": remark, "status": status, "customProjectTitle": custom_project_title,
        }))

    @registry.tool("worklogs_update", write=True, tags=("worklogs",))
    async def worklogs_update(worklog_id: int, version: int, work_date: str,
                              member_contact_id: int, shooting_minutes: int,
                              retouching_minutes: int, status: WorklogStatus = "DRAFT",
                              remark: str | None = None,
                              custom_project_title: str | None = None) -> dict[str, Any]:
        """修改本人站内填报的草稿或已退回工时。说明和自定义选题需完整传入，省略会清空。

        后端始终存为草稿。重新提交请用返回的新 version 调用 worklogs_submit。
        上传链接或开放项目的工时被退回后，请从原入口重新申报。
        """
        return await session.request(
            "PUT", f"/worklogs/{worklog_id}", params={"version": version}, json_body=compact({
                "workDate": work_date, "memberContactId": member_contact_id,
                "shootingMinutes": shooting_minutes, "retouchingMinutes": retouching_minutes,
                "remark": remark, "status": status, "customProjectTitle": custom_project_title,
            }))

    @registry.tool("worklogs_correct", write=True, tags=("worklogs",))
    async def worklogs_correct(
        worklog_id: int, version: int, member_name: str, member_student_id: str, work_date: str,
        shooting_minutes: int, retouching_minutes: int, remark: str | None,
        status: WorklogStatus | None = None, request_id: int | None = None,
        clear_request: bool | None = None, custom_project_title: str | None = None,
        reject_reason: str | None = None,
    ) -> dict[str, Any]:
        """管理员直接更正已报工时，会写入审计记录。先用 worklogs_list 核对原值和 version。

        完整传入姓名、学号、工作日期、时长和说明（remark 传 null 清空）。省略状态、需求、
        自定义选题可保留原值。clear_request=true 解除需求关联，自定义选题传空串清空。
        """
        return await session.request("PUT", f"/worklogs/{worklog_id}/correction", json_body=compact({
            "version": version, "memberName": member_name, "memberStudentId": member_student_id,
            "workDate": work_date, "shootingMinutes": shooting_minutes,
            "retouchingMinutes": retouching_minutes, "remark": remark, "status": status,
            "requestId": request_id, "clearRequest": clear_request,
            "customProjectTitle": custom_project_title, "rejectReason": reject_reason,
        }))

    @registry.tool("worklogs_submit", write=True, tags=("worklogs",))
    async def worklogs_submit(worklog_id: int, version: int) -> dict[str, Any]:
        """提交本人站内填报的草稿或被退回的工时。"""
        return await session.request("POST", f"/worklogs/{worklog_id}/submit",
                                     json_body={"version": version})

    @registry.tool("worklogs_confirm", write=True, tags=("worklogs",))
    async def worklogs_confirm(worklog_id: int, version: int) -> dict[str, Any]:
        """确认一条工时（需要 WORKLOG_CONFIRM 权限）。"""
        return await session.request("POST", f"/worklogs/{worklog_id}/confirm",
                                     json_body={"version": version})

    @registry.tool("worklogs_reject", write=True, tags=("worklogs",))
    async def worklogs_reject(worklog_id: int, reason: str, version: int) -> dict[str, Any]:
        """驳回一条工时，reason 会让填报人看到。"""
        return await session.request("POST", f"/worklogs/{worklog_id}/reject",
                                     json_body={"reason": reason, "version": version})

    @registry.tool("worklogs_delete", write=True, tags=("worklogs",))
    async def worklogs_delete(worklog_id: int) -> dict[str, Any]:
        """删除一条工时。"""
        await session.request("DELETE", f"/worklogs/{worklog_id}")
        return {"status": "DELETED", "worklogId": worklog_id}
