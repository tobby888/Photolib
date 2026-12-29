"""图库：检索、上传、元数据、收藏、归档与下载。"""

from __future__ import annotations

from asyncio import sleep
from typing import Any, Literal

from ..errors import PhotoLibError
from ..toolkit import ToolRegistry, compact, page_params
from ..transfers import (
    download_to_path, inspect_batch, inspect_file, inspect_zip, item_tags_payload, put_to_presigned_url,
)

PhotoStatus = Literal["UPLOADING", "PROCESSING", "AVAILABLE", "ARCHIVED", "DELETED"]


def _photographer(contact_id: int | None, public_photo: bool) -> dict[str, Any]:
    if public_photo:
        return {"publicPhoto": True}
    if contact_id is None:
        raise PhotoLibError("请提供通讯录成员 photographer_contact_id，或选用 public_photo=true",
                            code="VALIDATION_ERROR")
    return {"photographerContactId": contact_id}


def _batch_metadata(taken_at: str, contact_id: int | None, public_photo: bool,
                    description: str | None, tags: list[str] | None,
                    item_tags: dict[int, list[str]] | None = None) -> dict[str, Any]:
    return compact({
        **_photographer(contact_id, public_photo), "takenAt": taken_at, "description": description,
        "tags": tags, "itemTags": item_tags_payload(item_tags),
    })


def register(registry: ToolRegistry) -> None:
    session = registry.session

    @registry.tool("photos_list", tags=("photos",))
    async def photos_list(page: int = 1, page_size: int = 30, keyword: str | None = None,
                          project_id: int | None = None, request_id: int | None = None,
                          photographer_student_id: str | None = None,
                          photographer_name: str | None = None, uploaded_by: int | None = None,
                          campus_id: int | None = None, status: PhotoStatus | None = None,
                          include_all_statuses: bool = False, favorites_only: bool = False,
                          selectable_only: bool = False,
                          tags: list[str] | None = None, photographers: list[str] | None = None,
                          taken_from: str | None = None, taken_to: str | None = None,
                          adopted: bool | None = None, in_project: bool | None = None,
                          tag_match: Literal["ALL", "ANY"] = "ALL") -> dict[str, Any]:
        """分页检索图库。

        默认只返回可用（AVAILABLE）的图片；要连归档的一起看就把 `include_all_statuses`
        置为 true。看得到哪些图片取决于账号的图库可见范围（仅本人上传 / 授权校区 / 全站）。
        photographer_name 为姓名模糊匹配，photographers 多选精确匹配，uploaded_by 仅筛上传账号。
        拍摄日期 YYYY-MM-DD 含首尾。
        adopted / in_project 分别筛是否被采用、是否已归入选题。标签匹配 ALL 全部、ANY 任一。
        """
        return await session.request("GET", "/photos", params=page_params(
            page, page_size, keyword=keyword, projectId=project_id, requestId=request_id,
            photographerStudentId=photographer_student_id, photographerName=photographer_name,
            uploadedBy=uploaded_by, campusId=campus_id, status=status,
            includeAllStatuses=include_all_statuses, favoritesOnly=favorites_only,
            selectableOnly=selectable_only, tags=tags, photographers=photographers,
            takenFrom=taken_from, takenTo=taken_to, adopted=adopted, inProject=in_project,
            tagMatch=tag_match))

    @registry.tool("photos_photographers", tags=("photos",))
    async def photos_photographers(favorites_only: bool = False) -> list[str]:
        """列出可见图库（或仅收藏夹）的拍摄者姓名，供 photolib_photos_list 的 photographers 多选。"""
        return await session.request("GET", "/photos/photographers",
                                     params={"favoritesOnly": favorites_only})

    @registry.tool("photos_get", tags=("photos",))
    async def photos_get(photo_id: int) -> dict[str, Any]:
        """单张图片的详情。"""
        return await session.request("GET", f"/photos/{photo_id}")

    @registry.tool("photos_technical_info", tags=("photos",))
    async def photos_technical_info(photo_id: int) -> dict[str, Any]:
        """查看图片的拍摄参数、对焦区域、色彩信息、动画帧数和时长。文件未记录的参数可能为空。"""
        return await session.request("GET", f"/photos/{photo_id}/technical-info")

    @registry.tool("photos_upload", write=True, tags=("photos",))
    async def photos_upload(file_path: str, title: str, taken_at: str,
                            photographer_contact_id: int | None = None, request_id: int | None = None,
                            project_id: int | None = None, description: str | None = None,
                            tags: list[str] | None = None, public_photo: bool = False) -> dict[str, Any]:
        """上传一张本地 JPEG、PNG（含 APNG）、GIF 或相机 RAW。RAW 由服务端转成 JPEG。

        - `photographer_contact_id` 是通讯录里的成员 id，用
          photolib_directory_members_list 查。公共照片设 public_photo=true，不署名、不计被引。
        - `taken_at` 是拍摄时间，ISO 本地时间（`2026-09-01T14:30:00`），**不能晚于现在**。
        - `request_id` / `project_id` 二选一或都不传：挂到需求下、挂到选题相册里，或先进图库。

        上传完成后后端会异步压缩并生成预览图，图片会短暂处于 PROCESSING 状态。
        """
        photographer = _photographer(photographer_contact_id, public_photo)
        local = inspect_file(file_path, gallery=True)
        ticket = await session.request("POST", "/photos/upload-tickets", json_body=compact({
            "requestId": request_id, "projectId": project_id,
            "fileName": local.name, "contentType": local.content_type, "size": local.size,
            "sha256": local.sha256, "takenAt": taken_at, **photographer,
        }))
        # 用票据回的 contentType 直传：签名是按它算的，本地再猜一次只会把签名弄错。
        await put_to_presigned_url(session, ticket["uploadUrl"], local, ticket["contentType"])
        return await session.request(
            "POST", f"/photos/{ticket['photoId']}/complete-upload",
            json_body=compact({"title": title, "description": description, "tags": tags}))

    async def prepare_batch(file_paths: list[str] | None, archive_path: str | None,
                            request_id: int | None, project_id: int | None) -> dict[str, Any]:
        if (file_paths is None) == (archive_path is None):
            raise PhotoLibError("请在 file_paths 和 archive_path 中选择一项", code="VALIDATION_ERROR")
        if archive_path is not None:
            archive = inspect_zip(archive_path)
            files = [archive]
            payload = {"mode": "ZIP", "archiveFileName": archive.name, "archiveSize": archive.size}
        else:
            if not file_paths or len(file_paths) > 100:
                raise PhotoLibError("一批需上传 1 至 100 张图片", code="VALIDATION_ERROR")
            files = inspect_batch(file_paths, gallery=True)
            payload = {"mode": "FILES", "files": [
                {"fileName": f.name, "contentType": f.content_type, "size": f.size, "sha256": f.sha256}
                for f in files
            ]}

        ticket = await session.request("POST", "/photos/batch-upload-tickets", json_body=compact({
            **payload, "requestId": request_id, "projectId": project_id,
        }))
        by_name = {item.name: item for item in files}
        for entry in ticket["tickets"]:
            local = by_name[entry["fileName"]]
            await put_to_presigned_url(session, entry["uploadUrl"], local, entry["contentType"])
        return await session.request("POST", f"/photos/batches/{ticket['batchId']}/complete-upload")

    @registry.tool("photos_batch_prepare", write=True, tags=("photos",))
    async def photos_batch_prepare(file_paths: list[str] | None = None, archive_path: str | None = None,
                                   request_id: int | None = None,
                                   project_id: int | None = None) -> dict[str, Any]:
        """上传 1 至 100 张图片或一个 ZIP，留待逐张确认标签或标题。两种来源选其一。

        取返回的 batch.id，用 photolib_photos_batch_get 查询。等到 WAITING_METADATA，
        用 photolib_photos_batch_metadata 整批提交，或用 photolib_photos_batch_item_metadata
        逐张提交。未提交的图片不会入库。
        """
        return await prepare_batch(file_paths, archive_path, request_id, project_id)

    @registry.tool("photos_batch_upload", write=True, tags=("photos",))
    async def photos_batch_upload(file_paths: list[str], taken_at: str,
                                  photographer_contact_id: int | None = None,
                                  request_id: int | None = None, project_id: int | None = None,
                                  description: str | None = None, tags: list[str] | None = None,
                                  public_photo: bool = False) -> dict[str, Any]:
        """上传 1 至 100 张图片，按文件名取标题，统一提交拍摄者、时间和标签。

        提供通讯录成员 photographer_contact_id 或选用 public_photo=true。
        要在入库前逐张整理，请改用 photolib_photos_batch_prepare。
        """
        metadata = _batch_metadata(taken_at, photographer_contact_id, public_photo, description, tags)
        view = await prepare_batch(file_paths, None, request_id, project_id)
        return await session.request("PUT", f"/photos/batches/{view['batch']['id']}/metadata",
                                     json_body=metadata)

    @registry.tool("photos_upload_zip", write=True, tags=("photos",))
    async def photos_upload_zip(archive_path: str, taken_at: str,
                                photographer_contact_id: int | None = None,
                                request_id: int | None = None, project_id: int | None = None,
                                description: str | None = None, tags: list[str] | None = None,
                                public_photo: bool = False) -> dict[str, Any]:
        """上传 ZIP，待解包完成后统一提交元数据。提供通讯录成员或选用 public_photo=true。

        若返回 metadataPending=true，按提示继续整理原批次，无需重传。
        要先按文件夹确认标签，请改用 photolib_photos_batch_prepare。
        """
        metadata = _batch_metadata(taken_at, photographer_contact_id, public_photo, description, tags)
        view = await prepare_batch(None, archive_path, request_id, project_id)
        path = f"/photos/batches/{view['batch']['id']}"
        # ZIP complete 只启动异步解包，立刻提交会被拒绝。限制轮询次数，避免长时间占用宿主。
        for _ in range(15):
            if view["batch"]["status"] != "PROCESSING":
                break
            await sleep(1)
            view = await session.request("GET", path, params={"compact": True})
        if view["batch"]["status"] == "WAITING_METADATA":
            return await session.request("PUT", f"{path}/metadata", json_body=metadata)
        if view["batch"]["status"] == "PROCESSING":
            return {**view, "metadataPending": True, "hint": (
                "仍在解包，元数据尚未提交。用 batch.id 调用 photolib_photos_batch_get，"
                "到 WAITING_METADATA 后调用 photolib_photos_batch_metadata 提交原拍摄信息和标签。"
            )}
        return view

    @registry.tool("photos_batch_get", tags=("photos",))
    async def photos_batch_get(batch_id: str, compact: bool = False) -> dict[str, Any]:
        """查询上传批次。compact=true 适合轮询，只含进度和待整理条目或部分失败明细。"""
        return await session.request("GET", f"/photos/batches/{batch_id}", params={"compact": compact})

    @registry.tool("photos_batch_metadata", write=True, tags=("photos",))
    async def photos_batch_metadata(batch_id: str, taken_at: str,
                                    photographer_contact_id: int | None = None,
                                    public_photo: bool = False, description: str | None = None,
                                    tags: list[str] | None = None,
                                    item_tags: dict[int, list[str]] | None = None) -> dict[str, Any]:
        """整理 WAITING_METADATA 批次，提供通讯录成员或选用 public_photo=true。

        用批次 items 中的 id 指定逐张完整标签，如 item_tags={"42":["合影"],"43":[]}。
        列出的条目用自己的标签替换整批 tags，未列出的沿用 tags。可根据 folderPath 确认标签。
        """
        metadata = _batch_metadata(taken_at, photographer_contact_id, public_photo,
                                   description, tags, item_tags)
        return await session.request("PUT", f"/photos/batches/{batch_id}/metadata", json_body=metadata)

    @registry.tool("photos_batch_item_metadata", write=True, tags=("photos",))
    async def photos_batch_item_metadata(batch_id: str, item_id: int, title: str, taken_at: str,
                                         photographer_contact_id: int | None = None,
                                         description: str | None = None,
                                         tags: list[str] | None = None,
                                         public_photo: bool = False) -> dict[str, Any]:
        """整理一条 WAITING_METADATA 图片。指定通讯录成员，或用 public_photo=true 上传公共照片。"""
        return await session.request(
            "PUT", f"/photos/batches/{batch_id}/items/{item_id}/metadata", json_body=compact({
                "title": title, "description": description,
                **_photographer(photographer_contact_id, public_photo),
                "takenAt": taken_at, "tags": tags,
            }))

    @registry.tool("photos_update", write=True, tags=("photos",))
    async def photos_update(photo_id: int, title: str, taken_at: str, version: int,
                            photographer_contact_id: int | None = None, description: str | None = None,
                            tags: list[str] | None = None, public_photo: bool = False) -> dict[str, Any]:
        """全量覆盖图片元数据，先读再改。指定通讯录成员或 public_photo=true（公共照片）。"""
        return await session.request("PUT", f"/photos/{photo_id}", json_body=compact({
            "title": title, "description": description,
            **_photographer(photographer_contact_id, public_photo),
            "takenAt": taken_at, "tags": tags, "version": version,
        }))

    @registry.tool("photos_admin_update", write=True, tags=("photos",))
    async def photos_admin_update(photo_id: int, title: str, photographer_name: str, taken_at: str,
                                  version: int, photographer_student_id: str | None = None,
                                  campus_id: int | None = None, description: str | None = None,
                                  tags: list[str] | None = None,
                                  sync_adoptions: bool = True) -> dict[str, Any]:
        """管理员全量修改图片信息，可直接填写拍摄者姓名与学号。拍摄者变更默认同步被引记录。

        先读取图片再修改，省略校区、学号、说明或标签会清空对应字段。
        """
        return await session.request("PUT", f"/photos/{photo_id}/admin-metadata", json_body=compact({
            "title": title, "description": description, "photographerName": photographer_name,
            "photographerStudentId": photographer_student_id, "takenAt": taken_at, "campusId": campus_id,
            "tags": tags, "version": version, "syncAdoptions": sync_adoptions,
        }))

    @registry.tool("photos_admin_batch_update", write=True, tags=("photos",))
    async def photos_admin_batch_update(photo_ids: list[int], title: str | None = None,
                                        description: str | None = None,
                                        photographer_name: str | None = None,
                                        photographer_student_id: str | None = None,
                                        campus_id: int | None = None, clear_campus: bool = False,
                                        sync_adoptions: bool = True) -> dict[str, Any]:
        """管理员批量修改 1 至 200 张图片，仅修改指定项。请先确认范围及更改内容。

        description 传空字符串清空说明；clear_campus=true 清空校区。拍摄者按姓名和学号
        一起替换，只传姓名会清空学号，默认同步被引记录。
        """
        if photographer_student_id is not None and photographer_name is None:
            raise PhotoLibError("修改学号时需同时提供拍摄者姓名", code="VALIDATION_ERROR")
        if clear_campus and campus_id is not None:
            raise PhotoLibError("请在设置校区和清空校区中选择一项", code="VALIDATION_ERROR")
        body = compact({"photoIds": photo_ids, "title": title, "description": description,
                        "syncAdoptions": sync_adoptions})
        if photographer_name is not None:
            body["photographer"] = {"name": photographer_name, "studentId": photographer_student_id}
        if clear_campus or campus_id is not None:
            body["campus"] = {"campusId": campus_id}
        return await session.request("POST", "/photos/batch-metadata", json_body=body)

    @registry.tool("photos_batch_tags", write=True, tags=("photos",))
    async def photos_batch_tags(photo_ids: list[int], add_tags: list[str] | None = None,
                                remove_tags: list[str] | None = None,
                                project_id: int | None = None) -> list[dict[str, Any]]:
        """给多张图片批量增删标签（一次最多 200 张）。

        在某个选题的场景下操作时带上 `project_id`，新增标签会受该选题的预设标签约束。
        """
        return await session.request("POST", "/photos/batch-tags", json_body=compact({
            "photoIds": photo_ids, "addTags": add_tags,
            "removeTags": remove_tags, "projectId": project_id,
        }))

    @registry.tool("photos_set_campus", write=True, tags=("photos",))
    async def photos_set_campus(photo_id: int, campus_id: int | None, version: int) -> dict[str, Any]:
        """改一张图片归属的校区（仅管理员）。传 null 表示不归属任何校区。"""
        return await session.request("PATCH", f"/photos/{photo_id}/campus",
                                     json_body={"campusId": campus_id, "version": version})

    @registry.tool("photos_favorite", write=True, tags=("photos",))
    async def photos_favorite(photo_id: int, favorited: bool = True) -> dict[str, Any]:
        """收藏或取消收藏一张图片。"""
        if favorited:
            await session.request("PUT", f"/photos/{photo_id}/favorite")
        else:
            await session.request("DELETE", f"/photos/{photo_id}/favorite")
        return {"photoId": photo_id, "favorited": favorited}

    @registry.tool("photos_download_url", write=True, tags=("photos",))
    async def photos_download_url(photo_id: int) -> dict[str, Any]:
        """取一张图片的临时下载地址（签名链接，很快过期，不要保存或转发）。"""
        return await session.request("POST", f"/photos/{photo_id}/download-url")

    @registry.tool("photos_download", write=True, tags=("photos",))
    async def photos_download(photo_id: int, target_path: str) -> dict[str, Any]:
        """把一张图片下载到本地。`target_path` 可以是目录，也可以是完整文件名。"""
        link = await session.request("POST", f"/photos/{photo_id}/download-url")
        return await download_to_path(session, link["downloadUrl"], target_path,
                                      default_name=link.get("fileName") or f"photo-{photo_id}.jpg")

    @registry.tool("photos_archive", write=True, tags=("photos",))
    async def photos_archive(photo_id: int, archived: bool = True) -> dict[str, Any]:
        """归档或恢复一张图片。归档只是下架，不删数据。"""
        action = "archive" if archived else "restore"
        return await session.request("POST", f"/photos/{photo_id}/{action}")

    @registry.tool("photos_delete", write=True, tags=("photos",))
    async def photos_delete(photo_id: int) -> dict[str, Any]:
        """删除一张图片（软删除）。已被采用的图片删不掉。"""
        await session.request("DELETE", f"/photos/{photo_id}")
        return {"status": "DELETED", "photoId": photo_id}

    @registry.tool("photos_batch_delete", write=True, tags=("photos",))
    async def photos_batch_delete(photo_ids: list[int]) -> dict[str, Any]:
        """批量删除图片（一次最多 200 张）。

        批量删除影响面大且不可撤销，执行前请把张数和筛选条件复述给用户确认。
        """
        await session.request("POST", "/photos/batch-delete", json_body={"photoIds": photo_ids})
        return {"status": "DELETED", "count": len(photo_ids)}

    @registry.tool("photos_batch_download", write=True, tags=("photos",))
    async def photos_batch_download(photo_ids: list[int], purpose: str | None = None) -> dict[str, Any]:
        """发起一个打包下载任务（一次最多 200 张），返回任务信息。

        任务是异步的：用 photolib_export_job_get 轮询，完成后拿到下载地址。
        """
        return await session.request("POST", "/photos/batch-download", json_body=compact({
            "photoIds": photo_ids, "purpose": purpose,
        }))

    @registry.tool("photos_preview_generation_status", tags=("photos",))
    async def photos_preview_generation_status() -> dict[str, Any]:
        """后台预览图生成/重建的进度。"""
        return await session.request("GET", "/preview-generation/status")
