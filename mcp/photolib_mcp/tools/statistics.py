"""统计与导出任务。"""

from __future__ import annotations

import asyncio
from typing import Any, Literal

from ..errors import PhotoLibError
from ..toolkit import ToolRegistry, compact
from ..transfers import download_to_path

#: 等导出任务的轮询间隔与最长等待。导出是后台任务，大数据量要跑一会儿。
POLL_INTERVAL_SECONDS = 2.0
MAX_WAIT_SECONDS = 180.0

Granularity = Literal["AUTO", "DAY", "WEEK", "MONTH"]
AdoptionBasis = Literal["ADOPTED", "PROJECT_COMPLETED"]
WorklogDimension = Literal[
    "MEMBER", "CAMPUS", "PROJECT", "SUBMITTER", "STATUS", "SOURCE", "DAY", "WEEK", "MONTH", "WEEKDAY",
]


def register(registry: ToolRegistry) -> None:
    session = registry.session

    @registry.tool("statistics_overview", tags=("statistics",))
    async def statistics_overview(date_from: str | None = None, date_to: str | None = None,
                                  project_id: int | None = None) -> dict[str, Any]:
        """总览计数：选题、需求、图片、采用等。日期是 `YYYY-MM-DD`，两端都包含。"""
        return await session.request("GET", "/statistics/overview", params={
            "from": date_from, "to": date_to, "projectId": project_id,
        })

    @registry.tool("statistics_members", tags=("statistics",))
    async def statistics_members(date_from: str | None = None, date_to: str | None = None,
                                 project_id: int | None = None, campus_id: int | None = None,
                                 user_id: int | None = None) -> list[dict[str, Any]]:
        """按学号汇总已确认工时和被引张数。选题按结束日期统计，自定义选题按工作日期统计。

        user_id 筛选填报账号。查某个学号的逐条工时请用 statistics_member_worklogs。
        """
        return await session.request("GET", "/statistics/members", params={
            "from": date_from, "to": date_to, "projectId": project_id,
            "campusId": campus_id, "userId": user_id,
        })

    @registry.tool("statistics_worklog_members", tags=("statistics",))
    async def statistics_worklog_members() -> list[dict[str, Any]]:
        """统计面板可见的工时成员学号和姓名配对，不限日期。用于查找成员明细的 student_id。"""
        return await session.request("GET", "/statistics/worklog-members")

    @registry.tool("statistics_member_worklogs", tags=("statistics",))
    async def statistics_member_worklogs(student_id: str, date_from: str | None = None,
                                         date_to: str | None = None, project_id: int | None = None,
                                         campus_id: int | None = None) -> list[dict[str, Any]]:
        """按学号查已确认工时明细，与 statistics_members 的日期和校区范围一致。"""
        return await session.request("GET", "/statistics/members/worklogs", params={
            "studentId": student_id, "from": date_from, "to": date_to,
            "projectId": project_id, "campusId": campus_id,
        })

    @registry.tool("statistics_worklog_analysis_options", tags=("statistics",))
    async def statistics_worklog_analysis_options(date_from: str, date_to: str) -> dict[str, Any]:
        """查询工作日期范围内可供工时分析筛选的选题、校区、成员和填报账号。"""
        return await session.request("GET", "/statistics/worklog-analysis/options",
                                     params={"from": date_from, "to": date_to})

    # 条件树通过 POST 传递，后端仅查询，保持在只读模式中可用。
    @registry.tool("statistics_worklog_analysis", tags=("statistics",))
    async def statistics_worklog_analysis(
        date_from: str, date_to: str, group_by: WorklogDimension | None = None,
        granularity: Granularity | None = None, filter: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """按工作日期分析非草稿工时，默认按成员分组。日期范围最长三年，明细最多返回 500 条。

        filter 是条件树，如 {"field":"STATUS","operator":"EQ","values":["CONFIRMED"]}。
        values 元素用字符串，多个条件可用 {"logic":"AND","children":[...]} 组合，支持 OR 和 not。
        用 statistics_worklog_analysis_options 查 PROJECT、CAMPUS、MEMBER_STUDENT_ID、SUBMITTER 的值。
        """
        return await session.request("POST", "/statistics/worklog-analysis", json_body=compact({
            "from": date_from, "to": date_to, "groupBy": group_by,
            "granularity": granularity, "filter": filter,
        }))

    @registry.tool("statistics_adoption_analysis_options", tags=("statistics",))
    async def statistics_adoption_analysis_options(date_from: str, date_to: str,
                                                    basis: AdoptionBasis | None = None) -> dict[str, Any]:
        """查询被引分析可选的选题、校区和摄影师。basis 应与分析时一致。"""
        return await session.request("GET", "/statistics/adoption-analysis/options", params={
            "from": date_from, "to": date_to, "basis": basis,
        })

    @registry.tool("statistics_adoption_analysis", tags=("statistics",))
    async def statistics_adoption_analysis(
        date_from: str, date_to: str, basis: AdoptionBasis | None = None,
        project_id: int | None = None, campus_id: int | None = None,
        student_id: str | None = None, granularity: Granularity | None = None,
    ) -> dict[str, Any]:
        """按被引时间（ADOPTED，默认）或选题结束时间（PROJECT_COMPLETED）查被引趋势和分布。

        student_id 为被引时记录的摄影师学号。日期范围最长三年，明细最多返回 500 条。
        """
        return await session.request("GET", "/statistics/adoption-analysis", params={
            "from": date_from, "to": date_to, "basis": basis, "projectId": project_id,
            "campusId": campus_id, "studentId": student_id, "granularity": granularity,
        })

    @registry.tool("statistics_export", write=True, tags=("statistics",))
    async def statistics_export(export_format: str = "xlsx", date_from: str | None = None,
                                date_to: str | None = None, project_id: int | None = None,
                                campus_id: int | None = None,
                                save_to: str | None = None) -> dict[str, Any]:
        """导出成员统计表。后端固定生成 XLSX，export_format 保留用于兼容旧调用。

        `save_to` 给了就等任务跑完并把文件存到本地，否则只返回任务信息，
        之后用 photolib_export_job_get 自己查。
        """
        job = await session.request("POST", "/statistics/members/export", json_body=compact({
            "from": date_from, "to": date_to, "projectId": project_id,
            "campusId": campus_id, "format": export_format,
        }))
        return await _maybe_wait(session, job, save_to, "statistics.xlsx")

    @registry.tool("worklogs_export", write=True, tags=("statistics", "worklogs"))
    async def worklogs_export(date_from: str, date_to: str, export_format: str = "xlsx",
                              save_to: str | None = None) -> dict[str, Any]:
        """导出按学号汇总的工时、被引张数和工时状态（XLSX）。日期为 YYYY-MM-DD，含起止日。

        选题按结束日期统计，自定义选题按工作日期统计。提供 save_to 会等待完成并保存文件。
        """
        job = await session.request("POST", "/worklogs/export", json_body={
            "from": date_from, "to": date_to, "format": export_format,
        })
        return await _maybe_wait(session, job, save_to, "worklogs.xlsx")

    @registry.tool("export_job_get", tags=("statistics",))
    async def export_job_get(job_id: str) -> dict[str, Any]:
        """查询导出或打包任务进度。已成功且文件仍有效时返回 downloadUrl 和链接过期时间。"""
        return await session.request("GET", f"/export-jobs/{job_id}")

    @registry.tool("export_job_download", write=True, tags=("statistics",))
    async def export_job_download(job_id: str, target_path: str,
                                  wait: bool = True) -> dict[str, Any]:
        """把一个已完成（或等它完成）的导出/打包任务下载到本地。"""
        view = await _wait_for_job(session, job_id, wait=wait)
        return await download_to_path(session, view["downloadUrl"], target_path,
                                      default_name=_file_name_of(view, job_id))


async def _maybe_wait(session: Any, job: dict[str, Any], save_to: str | None,
                      default_name: str) -> dict[str, Any]:
    job_id = job.get("id") or job.get("jobId")
    if not save_to:
        return {"job": job, "jobId": job_id,
                "hint": "导出在后台进行，用 photolib_export_job_get 查询进度。"}
    view = await _wait_for_job(session, job_id)
    saved = await download_to_path(session, view["downloadUrl"], save_to, default_name=default_name)
    return {"jobId": job_id, "saved": saved, "job": view.get("job")}


async def _wait_for_job(session: Any, job_id: str, *, wait: bool = True) -> dict[str, Any]:
    waited = 0.0
    while True:
        current = await session.request("GET", f"/export-jobs/{job_id}")
        status = _status_of(current)
        if current.get("downloadUrl"):
            return current
        if status in {"FAILED", "CANCELLED"}:
            raise PhotoLibError(
                f"导出任务失败（{status}）：{_failure_of(current) or '后端未给出原因'}",
                code="JOB_FAILED",
            )
        if status == "SUCCEEDED":
            # 文件过期或已清理，任务记录仍会返回成功。继续轮询不会恢复文件。
            raise PhotoLibError("导出任务已完成，但文件已不可用，请重新导出。", code="JOB_EXPIRED")
        if not wait:
            raise PhotoLibError(
                f"任务还没有可下载的文件（当前状态 {status}）。"
                "可以稍后再试，或用 photolib_export_job_get 查询进度。",
                code="JOB_NOT_READY",
            )
        if waited >= MAX_WAIT_SECONDS:
            raise PhotoLibError(
                f"等待导出任务超时（已等 {int(waited)} 秒，当前状态 {status}）。"
                f"任务仍在后台进行，稍后用 photolib_export_job_get 查 {job_id} 即可。",
                code="JOB_TIMEOUT",
            )
        await asyncio.sleep(POLL_INTERVAL_SECONDS)
        waited += POLL_INTERVAL_SECONDS


def _status_of(view: dict[str, Any]) -> str:
    job = view.get("job") or {}
    return job.get("status") or view.get("status") or "UNKNOWN"


def _failure_of(view: dict[str, Any]) -> str:
    job = view.get("job") or {}
    return job.get("failureReason") or job.get("errorMessage") or ""


def _file_name_of(view: dict[str, Any], job_id: str) -> str:
    job = view.get("job") or {}
    extension = {"MEMBER_STATISTICS": ".xlsx", "WORKLOGS": ".xlsx", "PHOTO_BATCH": ".zip"}
    return job.get("fileName") or f"export-{job_id}{extension.get(job.get('type'), '')}"
