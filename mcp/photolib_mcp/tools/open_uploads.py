"""开放项目的本人交图与工时。服务端按当前账号取身份，不代填通讯录成员。"""

from __future__ import annotations

from typing import Any

from ..toolkit import ToolRegistry, compact, page_params
from ..transfers import inspect_file, inspect_zip, item_tags_payload, put_to_presigned_url

BASE = "/open-project-uploads"


def register(registry: ToolRegistry) -> None:
    session = registry.session

    @registry.tool("open_uploads_me", tags=("open_uploads",))
    async def open_uploads_me() -> dict[str, Any]:
        """查看开放项目使用的本人姓名、学号及是否需要补录。查询失败时查看 studentIdProblem。"""
        return await session.request("GET", f"{BASE}/me")

    @registry.tool("open_uploads_fill_student_id", write=True, tags=("open_uploads",))
    async def open_uploads_fill_student_id(student_id: str) -> dict[str, Any]:
        """在 needsStudentId 为真且本人明确确认学号后补录一次。写入统一认证中心，无法覆盖已有学号。"""
        return await session.request("PUT", f"{BASE}/me/student-id", json_body={"studentId": student_id})

    @registry.tool("open_uploads_projects", tags=("open_uploads",))
    async def open_uploads_projects() -> list[dict[str, Any]]:
        """列出可交图的进行中选题。publicPhotosOnly 为真时只能提交公共照片。"""
        return await session.request("GET", f"{BASE}/projects")

    @registry.tool("open_uploads_project_tags", tags=("open_uploads",))
    async def open_uploads_project_tags(project_id: int) -> dict[str, Any]:
        """获取选题预设标签和已有标签，检查是否只收公共照片、本人是否已交个人照片。"""
        return await session.request("GET", f"{BASE}/projects/{project_id}/tags")

    @registry.tool("open_uploads_photos", tags=("open_uploads",))
    async def open_uploads_photos(project_id: int, page: int = 1, page_size: int = 24) -> dict[str, Any]:
        """分页查看自己在该开放项目上传的图片和标签。"""
        return await session.request("GET", f"{BASE}/projects/{project_id}/photos",
                                     params=page_params(page, page_size))

    @registry.tool("open_uploads_upload", write=True, tags=("open_uploads",))
    async def open_uploads_upload(project_id: int, file_path: str, public_photo: bool = False,
                                  taken_at: str | None = None, title: str | None = None,
                                  description: str | None = None,
                                  tags: list[str] | None = None) -> dict[str, Any]:
        """本人向开放项目交一张图。公共照片要显式传 public_photo=true，不计入个人工时或被引。

        返回 PROCESSING 时用 photolib_open_uploads_status 查询处理结果。同项目重复提交已交的本人照片
        只返回已有状态，不覆盖标题或标签。
        """
        local = inspect_file(file_path, gallery=True)
        ticket = await session.request("POST", f"{BASE}/projects/{project_id}/upload-tickets",
                                       json_body=compact({
                                           "fileName": local.name, "contentType": local.content_type,
                                           "size": local.size, "sha256": local.sha256,
                                           "takenAt": taken_at, "publicPhoto": public_photo,
                                       }))
        if ticket.get("status") in {"PROCESSING", "AVAILABLE", "ARCHIVED"}:
            return await session.request("GET", f"{BASE}/uploads/{ticket['photoId']}")
        await put_to_presigned_url(session, ticket["uploadUrl"], local, ticket["contentType"])
        return await session.request("POST", f"{BASE}/uploads/{ticket['photoId']}/complete",
                                     json_body=compact({"title": title, "description": description,
                                                        "tags": tags}))

    @registry.tool("open_uploads_status", tags=("open_uploads",))
    async def open_uploads_status(photo_id: int) -> dict[str, Any]:
        """查询本人交图后的处理状态及失败原因。"""
        return await session.request("GET", f"{BASE}/uploads/{photo_id}")

    @registry.tool("open_uploads_set_tags", write=True, tags=("open_uploads",))
    async def open_uploads_set_tags(photo_id: int, tags: list[str]) -> dict[str, Any]:
        """替换本人上传图片的标签，空列表表示清空可编辑标签。"""
        return await session.request("PUT", f"{BASE}/uploads/{photo_id}/tags", json_body={"tags": tags})

    @registry.tool("open_uploads_upload_zip", write=True, tags=("open_uploads",))
    async def open_uploads_upload_zip(project_id: int, archive_path: str,
                                      public_photo: bool = False) -> dict[str, Any]:
        """上传 ZIP 并启动异步解包。用 photolib_open_uploads_batch 查询进度。

        等待 WAITING_METADATA 后调用 photolib_open_uploads_finish_zip，记得传入相同的 public_photo。
        """
        local = inspect_zip(archive_path)
        ticket = await session.request("POST", f"{BASE}/projects/{project_id}/upload-batches",
                                       json_body={"archiveFileName": local.name, "archiveSize": local.size,
                                                  "publicPhoto": public_photo})
        entry = ticket["tickets"][0]
        await put_to_presigned_url(session, entry["uploadUrl"], local, entry["contentType"])
        return await session.request("POST", f"{BASE}/upload-batches/{ticket['batchId']}/complete")

    @registry.tool("open_uploads_batch", tags=("open_uploads",))
    async def open_uploads_batch(batch_id: str) -> dict[str, Any]:
        """查询本人 ZIP 解包进度、失败原因及待整理的 itemId、文件名和目录。"""
        return await session.request("GET", f"{BASE}/upload-batches/{batch_id}")

    @registry.tool("open_uploads_finish_zip", write=True, tags=("open_uploads",))
    async def open_uploads_finish_zip(batch_id: str, public_photo: bool,
                                      taken_at: str | None = None, tags: list[str] | None = None,
                                      item_tags: dict[int, list[str]] | None = None) -> dict[str, Any]:
        """在 WAITING_METADATA 时确认 ZIP 归属和标签。public_photo 须和上传时一致。

        item_tags 按 itemId 指定单张完整标签，未指定的使用整批 tags。公共照片不能申报工时。
        """
        return await session.request("POST", f"{BASE}/upload-batches/{batch_id}/finish", json_body=compact({
            "takenAt": taken_at, "publicPhoto": public_photo, "tags": tags,
            "itemTags": item_tags_payload(item_tags),
        }))

    @registry.tool("open_uploads_worklogs", tags=("open_uploads",))
    async def open_uploads_worklogs(project_id: int | None = None) -> list[dict[str, Any]]:
        """查询本人通过开放项目申报的工时和审核结果，可按选题筛选。"""
        return await session.request("GET", f"{BASE}/worklogs", params={"projectId": project_id})

    @registry.tool("open_uploads_declare_worklog", write=True, tags=("open_uploads",))
    async def open_uploads_declare_worklog(project_id: int, work_date: str, shooting_minutes: int,
                                           retouching_minutes: int, remark: str | None = None) -> dict[str, Any]:
        """本人交过个人照片后申报待审核工时。日期为 YYYY-MM-DD，拍摄、后期分别按分钟填写。"""
        return await session.request("POST", f"{BASE}/projects/{project_id}/worklogs", json_body=compact({
            "workDate": work_date, "shootingMinutes": shooting_minutes,
            "retouchingMinutes": retouching_minutes, "remark": remark,
        }))
