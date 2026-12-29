"""选题：建立、流转、相册、选片人与选片台。"""

from __future__ import annotations

from typing import Any, Literal

from ..errors import PhotoLibError
from ..toolkit import ToolRegistry, compact, page_params

ProjectStatus = Literal["DRAFT", "ACTIVE", "COMPLETED", "CANCELLED"]
ProjectType = Literal["CREATION", "EVENT"]
AdoptionFilter = Literal["ADOPTED", "NOT_ADOPTED"]


def register(registry: ToolRegistry) -> None:
    session = registry.session

    @registry.tool("projects_list", tags=("projects",))
    async def projects_list(page: int = 1, page_size: int = 20, keyword: str | None = None,
                            status: ProjectStatus | None = None) -> dict[str, Any]:
        """分页查询选题。

        看到的范围取决于账号权限：只有 PROJECT_VIEW 的成员只看得到自己接过需求的选题，
        PROJECT_VIEW_ALL 才看得到全部。
        """
        return await session.request("GET", "/projects", params=page_params(
            page, page_size, keyword=keyword, status=status))

    @registry.tool("projects_get", tags=("projects",))
    async def projects_get(project_id: int) -> dict[str, Any]:
        """选题详情，含需求数、图片数、采用数、选片人、置顶状态和公共照片限制。"""
        return await session.request("GET", f"/projects/{project_id}")

    @registry.tool("projects_pin", write=True, tags=("projects",))
    async def projects_pin(project_id: int, pinned: bool = True) -> dict[str, Any]:
        """置顶选题，传 pinned=false 取消置顶。只影响当前账号的选题列表。"""
        await session.request("PUT" if pinned else "DELETE", f"/projects/{project_id}/pin")
        return {"projectId": project_id, "pinned": pinned}

    @registry.tool("projects_create", write=True, tags=("projects",))
    async def projects_create(title: str, status: ProjectStatus, description: str | None = None,
                              project_type: ProjectType | None = None,
                              tags: list[str] | None = None,
                              public_photos_only: bool | None = None) -> dict[str, Any]:
        """新建选题。

        `project_type` 省略时按创作选题（CREATION）建立，**建立后不可修改**。
        初始状态限 DRAFT 或 ACTIVE。创作和活动选题都支持选片和上传链接。
        `tags` 是预设标签，`public_photos_only=true` 表示仅接收公共照片。
        """
        return await session.request("POST", "/projects", json_body=compact({
            "title": title, "description": description, "status": status,
            "type": project_type, "tags": tags, "publicPhotosOnly": public_photos_only,
        }))

    @registry.tool("projects_update", write=True, tags=("projects",))
    async def projects_update(project_id: int, title: str, version: int,
                              description: str | None = None,
                              tags: list[str] | None = None,
                              public_photos_only: bool | None = None) -> dict[str, Any]:
        """修改选题的标题、说明和预设标签。

        `version` 是乐观锁，取自 projects_get 的返回；版本对不上说明别人刚改过，
        应当重新读一遍再改，不要盲目重试。`tags` 省略表示保留原预设标签，传空数组
        表示取消标签限制。`public_photos_only` 省略时保留原设置，修改只影响之后上传和加入的图片。
        """
        return await session.request("PUT", f"/projects/{project_id}", json_body=compact({
            "title": title, "description": description, "tags": tags, "version": version,
            "publicPhotosOnly": public_photos_only,
        }))

    @registry.tool("projects_change_status", write=True, tags=("projects",))
    async def projects_change_status(project_id: int, status: ProjectStatus,
                                     version: int) -> dict[str, Any]:
        """流转选题状态（草稿 / 进行中 / 已完成 / 已取消）。"""
        return await session.request("POST", f"/projects/{project_id}/status",
                                     json_body={"status": status, "version": version})

    @registry.tool("projects_reopen", write=True, tags=("projects",))
    async def projects_reopen(project_id: int, reason: str, version: int) -> dict[str, Any]:
        """把已完成的选题重新打开（仅管理员）。reason 会进审计日志。"""
        return await session.request("POST", f"/projects/{project_id}/reopen",
                                     json_body={"reason": reason, "version": version})

    @registry.tool("projects_delete", write=True, tags=("projects",))
    async def projects_delete(project_id: int) -> dict[str, Any]:
        """删除选题（软删除）。"""
        await session.request("DELETE", f"/projects/{project_id}")
        return {"status": "DELETED", "projectId": project_id}

    @registry.tool("projects_add_photos", write=True, tags=("projects",))
    async def projects_add_photos(project_id: int, photo_ids: list[int]) -> dict[str, Any]:
        """把已有图片加进选题相册（一次最多 200 张）。"""
        await session.request("POST", f"/projects/{project_id}/photos",
                              json_body={"photoIds": photo_ids})
        return {"status": "ADDED", "projectId": project_id, "count": len(photo_ids)}

    @registry.tool("projects_remove_photos", write=True, tags=("projects",))
    async def projects_remove_photos(project_id: int, photo_ids: list[int]) -> dict[str, Any]:
        """从进行中的选题移出图片（最多 200 张），图库文件保留。已采用或直接上传到本选题的会跳过。"""
        return await session.request("POST", f"/projects/{project_id}/photos/remove",
                                     json_body={"photoIds": photo_ids})

    @registry.tool("projects_transfer_photos", write=True, tags=("projects",))
    async def projects_transfer_photos(project_id: int, target_project_id: int,
                                       photo_ids: list[int],
                                       mode: Literal["COPY", "MOVE"] = "COPY") -> dict[str, Any]:
        """复制或移动相册中的图片到另一选题（最多 200 张），不复制文件或采用记录。

        默认 COPY。MOVE 会从来源相册移出图片，已采用或直接上传到来源选题的仍会留在来源相册。
        """
        return await session.request("POST", f"/projects/{project_id}/photos/transfer", json_body={
            "targetProjectId": target_project_id, "photoIds": photo_ids, "mode": mode,
        })

    # ---- 选片 ------------------------------------------------------------

    @registry.tool("projects_selectors_list", tags=("projects",))
    async def projects_selectors_list(project_id: int) -> list[dict[str, Any]]:
        """这个选题当前的选片人。"""
        return await session.request("GET", f"/projects/{project_id}/selectors")

    @registry.tool("projects_selector_candidates", tags=("projects",))
    async def projects_selector_candidates(project_id: int) -> list[dict[str, Any]]:
        """可以被指派为选片人的成员。"""
        return await session.request("GET", f"/projects/{project_id}/selector-candidates")

    @registry.tool("projects_selectors_replace", write=True, tags=("projects",))
    async def projects_selectors_replace(project_id: int, user_ids: list[int]) -> list[dict[str, Any]]:
        """整体替换选片人名单（传空数组表示清空）。"""
        return await session.request("PUT", f"/projects/{project_id}/selectors",
                                     json_body={"userIds": user_ids})

    @registry.tool("projects_selection_photos", tags=("projects",))
    async def projects_selection_photos(project_id: int, page: int = 1,
                                        page_size: int = 60) -> dict[str, Any]:
        """选片台里的待选图片。"""
        return await session.request("GET", f"/projects/{project_id}/selection/photos",
                                     params=page_params(page, page_size))

    @registry.tool("projects_selection_image_url", tags=("projects",))
    async def projects_selection_image_url(project_id: int, photo_id: int) -> dict[str, Any]:
        """取选片台里某张图的临时查看地址（短期有效的签名链接）。"""
        return await session.request(
            "GET", f"/projects/{project_id}/selection/photos/{photo_id}/image-url")

    @registry.tool("projects_selection_tag", write=True, tags=("projects",))
    async def projects_selection_tag(project_id: int, photo_ids: list[int],
                                     add_tags: list[str] | None = None,
                                     remove_tags: list[str] | None = None) -> list[dict[str, Any]]:
        """在选片台里批量增删标签。有预设时新增普通标签限预设范围。「不可用」用 deprecated。"""
        return await session.request("POST", f"/projects/{project_id}/selection/tags",
                                     json_body=compact({
                                         "photoIds": photo_ids,
                                         "addTags": add_tags, "removeTags": remove_tags,
                                     }))

    @registry.tool("projects_selection_cleanup_plan", tags=("projects",))
    async def projects_selection_cleanup_plan(
        project_id: int, tags: list[str] | None = None, taken_from: str | None = None,
        taken_to: str | None = None, photographers: list[str] | None = None,
        adoption: AdoptionFilter | None = None,
    ) -> dict[str, Any]:
        """预览活动选题里符合条件的待删图片数量、样图和 planToken。已被采用的图片会跳过。

        按标签、拍摄日期（含起止日）、拍摄者和被引状态筛选。无条件时只匹配「不可用」标签。
        清理前请把待删数量和范围告诉用户，等他确认。
        """
        return await session.request(
            "GET", f"/projects/{project_id}/selection/cleanup",
            params=_cleanup_filter(tags, taken_from, taken_to, photographers, adoption))

    @registry.tool("projects_selection_cleanup", write=True, tags=("projects",))
    async def projects_selection_cleanup(
        project_id: int, tags: list[str] | None = None, taken_from: str | None = None,
        taken_to: str | None = None, photographers: list[str] | None = None,
        adoption: AdoptionFilter | None = None, plan_token: str | None = None,
    ) -> dict[str, Any]:
        """永久删除已完成活动选题中匹配条件的图片，连同图库和存储文件一起删除。

        请先用 photolib_projects_selection_cleanup_plan 预览并取得用户明确确认。
        原样传回筛选条件及 plan_token。无条件时只清理「不可用」标签。
        """
        body = _cleanup_filter(tags, taken_from, taken_to, photographers, adoption)
        if body and not plan_token:
            raise PhotoLibError("按条件清理请先预览，再传回对应的 plan_token。")
        if plan_token is not None:
            body["planToken"] = plan_token
        return await session.request("POST", f"/projects/{project_id}/selection/cleanup",
                                     json_body=body or None)


def _cleanup_filter(tags: list[str] | None, taken_from: str | None, taken_to: str | None,
                    photographers: list[str] | None, adoption: AdoptionFilter | None) -> dict[str, Any]:
    return compact({"tags": tags, "takenFrom": taken_from, "takenTo": taken_to,
                    "photographers": photographers, "adoption": adoption})
