"""文档中心：目录树、正文与 PDF、文件库和受控分享。"""

from __future__ import annotations

from typing import Any, Literal

from ..errors import MfaEnrollmentRequiredError, NotAuthenticatedError, PhotoLibError
from ..toolkit import ToolRegistry, compact, page_params
from ..transfers import download_to_path, save_bytes

NodeType = Literal["FOLDER", "DOCUMENT", "PDF"]
Visibility = Literal["MEMBERS", "PUBLIC", "RESTRICTED"]
MemberVisibility = Literal["MEMBERS", "RESTRICTED"]


def register(registry: ToolRegistry) -> None:
    session = registry.session

    async def reader_authenticated(*, mine: bool = False, file_session: str | None = None) -> bool:
        # 公开入口会把过期令牌视作匿名用户，既不会触发 401 续期，又会忽略 mine。
        # 在签票前先核实成员身份，避免重复签票和扣流量。密码会话独立于成员登录。
        if file_session or (not mine and session.credentials() is None):
            return False
        user = await session.request("GET", "/auth/me")
        if not user or user.get("id") is None:
            raise NotAuthenticatedError()
        if mine:
            # AccessTokenFilter 会把尚未改初始密码或未完成强制绑定的账号也降为匿名。
            if (user.get("mfa") or {}).get("enrollmentRequired"):
                raise MfaEnrollmentRequiredError()
            if user.get("mustChangePassword"):
                raise PhotoLibError("请先修改初始密码，再查询本人上传的文件。")
        return True

    # ---- 编辑端（需要 DOC_MANAGE）---------------------------------------

    @registry.tool("docs_tree", tags=("docs",))
    async def docs_tree() -> list[dict[str, Any]]:
        """编辑视角的完整目录树，含草稿和受限文档（需要 DOC_MANAGE 或 DOC_PUBLISH）。"""
        return await session.request("GET", "/docs/tree")

    @registry.tool("docs_get", tags=("docs",))
    async def docs_get(node_id: int) -> dict[str, Any]:
        """一个文档节点的详情与正文（需要 DOC_MANAGE 或 DOC_PUBLISH）。"""
        return await session.request("GET", f"/docs/{node_id}")

    @registry.tool("docs_create", write=True, tags=("docs",))
    async def docs_create(node_type: NodeType, title: str,
                          parent_id: int | None = None, file_path: str | None = None) -> dict[str, Any]:
        """新建文件夹、Markdown 或 PDF 文档。PDF 必须同时给出本地 file_path。文档发布后读者才可见。"""
        if node_type == "PDF":
            if not file_path:
                raise PhotoLibError("新建 PDF 文档时请提供 file_path。")
            return await session.request("POST", "/docs/pdf", file_path=file_path,
                                         form_data={"parentId": parent_id, "title": title})
        if file_path is not None:
            raise PhotoLibError("只有 PDF 文档支持 file_path，上传普通文件请用 photolib_docs_files_upload。")
        return await session.request("POST", "/docs", json_body=compact({
            "parentId": parent_id, "nodeType": node_type, "title": title,
        }))

    @registry.tool("docs_replace_pdf", write=True, tags=("docs",))
    async def docs_replace_pdf(node_id: int, file_path: str, version: int) -> dict[str, Any]:
        """替换 PDF 文档的文件，原有阅读链接继续有效。"""
        return await session.request("PUT", f"/docs/{node_id}/pdf", file_path=file_path,
                                     form_data={"version": version})

    @registry.tool("docs_upload_asset", write=True, tags=("docs",))
    async def docs_upload_asset(node_id: int, file_path: str) -> dict[str, Any]:
        """向一篇 Markdown 文档上传插图，返回可在正文引用的地址。"""
        return await session.request("POST", f"/docs/{node_id}/assets", file_path=file_path)

    @registry.tool("docs_audience", tags=("docs",))
    async def docs_audience() -> dict[str, Any]:
        """查文档、文件或分享链接指定读者时可选的权限组和账号。"""
        return await session.request("GET", "/doc-audience")

    @registry.tool("docs_rename", write=True, tags=("docs",))
    async def docs_rename(node_id: int, title: str, version: int) -> dict[str, Any]:
        """重命名一个节点。"""
        return await session.request("PUT", f"/docs/{node_id}/title",
                                     json_body={"title": title, "version": version})

    @registry.tool("docs_save_content", write=True, tags=("docs",))
    async def docs_save_content(node_id: int, content: str, version: int) -> dict[str, Any]:
        """保存 Markdown 正文（全量覆盖）。改之前先 photolib_docs_get 读一遍。"""
        return await session.request("PUT", f"/docs/{node_id}/content",
                                     json_body={"content": content, "version": version})

    @registry.tool("docs_set_published", write=True, tags=("docs",))
    async def docs_set_published(node_id: int, published: bool, version: int) -> dict[str, Any]:
        """发布或撤回一篇文档。没有正文的文档发布不了。"""
        return await session.request("POST", f"/docs/{node_id}/publication",
                                     json_body={"published": published, "version": version})

    @registry.tool("docs_set_visibility", write=True, tags=("docs",))
    async def docs_set_visibility(node_id: int, visibility: Visibility, version: int,
                                  group_ids: list[int] | None = None,
                                  user_ids: list[int] | None = None) -> dict[str, Any]:
        """改读者范围（需要 DOC_PUBLISH）：PUBLIC 任何人都能看，MEMBERS 需要登录，
        RESTRICTED 只有 `group_ids` 里的权限组成员和 `user_ids` 里的成员能看（至少给一个）。

        改读者范围不会顺带改发布状态，两件事互不影响。PUBLIC / MEMBERS 会清空已有名单。
        """
        return await session.request("POST", f"/docs/{node_id}/visibility", json_body=compact({
            "visibility": visibility, "version": version,
            "groupIds": group_ids, "userIds": user_ids,
        }))

    @registry.tool("docs_move", write=True, tags=("docs",))
    async def docs_move(node_id: int, index: int, version: int,
                        parent_id: int | None = None) -> dict[str, Any]:
        """把节点移到某个父节点下的第 `index` 位（从 0 开始）。

        `parent_id` 传 null 表示移到根。文件夹不能被移进自己的子树。
        """
        return await session.request("POST", f"/docs/{node_id}/move", json_body=compact({
            "parentId": parent_id, "index": index, "version": version,
        }))

    @registry.tool("docs_delete", write=True, tags=("docs",))
    async def docs_delete(node_id: int, version: int) -> dict[str, Any]:
        """删除一个节点。删文件夹会连整棵子树一起删掉，先确认里面有什么。"""
        return await session.request("DELETE", f"/docs/{node_id}", params={"version": version})

    # ---- 阅读端（不需要 DOC_MANAGE，未登录也能看公开文档）-----------------

    @registry.tool("docs_public_tree", tags=("docs", "public"))
    async def docs_public_tree() -> list[dict[str, Any]]:
        """读者视角的目录树。登录会话能多看到"仅成员可见"的那部分。"""
        return await session.request("GET", "/public/docs", authenticated=await reader_authenticated())

    @registry.tool("docs_public_get", tags=("docs", "public"))
    async def docs_public_get(public_id: str) -> dict[str, Any]:
        """按公开 id 读一篇文档。"""
        return await session.request("GET", f"/public/docs/{public_id}",
                                     authenticated=await reader_authenticated())

    @registry.tool("docs_public_download_file", write=True, tags=("docs", "public"))
    async def docs_public_download_file(public_id: str, target_path: str) -> dict[str, Any]:
        """把一篇 PDF 文档存到本地。"""
        response = await session.raw_request(
            "GET", f"/public/docs/{public_id}/file",
            authenticated=await reader_authenticated(), timeout=session.settings.transfer_timeout)
        return save_bytes(response.content, target_path, f"{public_id}.pdf")

    # ---- 文件库 -----------------------------------------------------------

    @registry.tool("docs_files_list", tags=("docs", "public"))
    async def docs_files_list(page: int = 1, page_size: int = 20, keyword: str | None = None,
                              mine: bool = False) -> dict[str, Any]:
        """搜索可见文件。mine=true 只查本人上传的文件。管理用 id，预览和下载用 publicId。"""
        return await session.request("GET", "/public/doc-files", authenticated=await reader_authenticated(mine=mine),
                                     params=page_params(page, page_size, keyword=keyword, mine=mine))

    @registry.tool("docs_files_usage", tags=("docs",))
    async def docs_files_usage() -> dict[str, Any]:
        """查看本人文件库的空间用量、今日上传数及限额。"""
        return await session.request("GET", "/doc-files/usage")

    @registry.tool("docs_files_upload", write=True, tags=("docs",))
    async def docs_files_upload(
        file_path: str, title: str | None = None, description: str | None = None,
        visibility: Visibility = "MEMBERS", group_ids: list[int] | None = None,
        user_ids: list[int] | None = None,
    ) -> dict[str, Any]:
        """上传本地文件到文件库。默认成员可见，PUBLIC 对外开放，RESTRICTED 要提供权限组或账号名单。"""
        return await session.request("POST", "/doc-files", file_path=file_path, form_data={
            "title": title, "description": description, "visibility": visibility,
            "groupIds": group_ids, "userIds": user_ids,
        })

    @registry.tool("docs_files_update", write=True, tags=("docs",))
    async def docs_files_update(
        file_id: int, version: int, title: str, visibility: Visibility,
        description: str | None = None, group_ids: list[int] | None = None,
        user_ids: list[int] | None = None,
    ) -> dict[str, Any]:
        """整体替换文件库标题、说明和下载范围。RESTRICTED 请同时提交完整名单。"""
        return await session.request("PUT", f"/doc-files/{file_id}", json_body=compact({
            "version": version, "title": title, "description": description, "visibility": visibility,
            "groupIds": group_ids, "userIds": user_ids,
        }))

    @registry.tool("docs_files_delete", write=True, tags=("docs",))
    async def docs_files_delete(file_id: int, version: int) -> dict[str, Any]:
        """从文件库删除文件，其分享链接随之失效。"""
        await session.request("DELETE", f"/doc-files/{file_id}", params={"version": version})
        return {"status": "DELETED", "fileId": file_id}

    @registry.tool("docs_file_shares_list", tags=("docs",))
    async def docs_file_shares_list(file_id: int) -> list[dict[str, Any]]:
        """查看文件现有分享链接、读者范围、有效期和版本号。"""
        return await session.request("GET", f"/doc-files/{file_id}/shares")

    @registry.tool("docs_file_share_save", write=True, tags=("docs",))
    async def docs_file_share_save(
        file_id: int, member_visibility: MemberVisibility | None = None,
        group_ids: list[int] | None = None, user_ids: list[int] | None = None,
        excluded_user_ids: list[int] | None = None, password: str | None = None,
        allow_download: bool = False, expires_at: str | None = None,
        share_id: int | None = None, version: int | None = None, remove_password: bool = False,
    ) -> dict[str, Any]:
        """创建文件分享链接，或带 share_id 和 version 整体替换现有链接权限。

        成员验证（MEMBERS 或 RESTRICTED 指定名单）与分享密码至少选一项，两者满足其一即可访问。
        读者范围独立于文件库。更新时省略密码保留原密码，remove_password=true 删除密码。
        省略有效期表示长期有效。不能预览的文件会自动允许下载。创建或修改前请确认授权范围。
        """
        if (share_id is None) != (version is None):
            raise PhotoLibError("修改文件分享时需同时提供 share_id 和 version。")
        path = f"/doc-files/{file_id}/shares"
        if share_id is not None:
            path += f"/{share_id}"
        return await session.request("POST" if share_id is None else "PUT", path, json_body=compact({
            "memberVisibility": member_visibility, "groupIds": group_ids, "userIds": user_ids,
            "excludedUserIds": excluded_user_ids, "password": password, "removePassword": remove_password,
            "allowDownload": allow_download, "expiresAt": expires_at, "version": version,
        }))

    @registry.tool("docs_file_share_revoke", write=True, tags=("docs",))
    async def docs_file_share_revoke(file_id: int, share_id: int) -> dict[str, Any]:
        """撤销一条文件分享链接。"""
        await session.request("DELETE", f"/doc-files/{file_id}/shares/{share_id}")
        return {"status": "REVOKED", "shareId": share_id}

    @registry.tool("docs_file_share_access", tags=("docs", "public"))
    async def docs_file_share_access(token: str, file_session: str | None = None) -> dict[str, Any]:
        """查看文件分享链接的验证要求。通过成员验证或提供有效 file_session 后可见文件信息。"""
        return await session.request("GET", f"/public/doc-file-shares/{token}",
                                     authenticated=await reader_authenticated(file_session=file_session),
                                     headers=_file_headers(file_session))

    @registry.tool("docs_file_share_unlock", write=True, tags=("docs", "public"))
    async def docs_file_share_unlock(token: str, password: str) -> dict[str, Any]:
        """用用户给出的文件分享密码取得会话。返回的 token 只作为后续工具的 file_session。"""
        return await session.request("POST", f"/public/doc-file-shares/{token}/session",
                                     authenticated=False, json_body={"password": password})

    @registry.tool("docs_files_preview", write=True, tags=("docs", "public"))
    async def docs_files_preview(public_id: str | None = None, share_token: str | None = None,
                                 file_session: str | None = None) -> dict[str, Any]:
        """取 PDF、MP3、MP4 临时预览地址。传文件库 public_id，或分享链接 share_token 和可选 file_session。"""
        path = _file_path(public_id, share_token, file_session)
        ticket = await session.request("POST", f"{path}/preview",
                                       authenticated=await reader_authenticated(file_session=file_session),
                                       headers=_file_headers(file_session))
        return {**ticket, "previewUrl": session.settings.url(f"/public/doc-files/previews/{ticket['token']}")}

    @registry.tool("docs_files_download", write=True, tags=("docs", "public"))
    async def docs_files_download(public_id: str | None = None, share_token: str | None = None,
                                  file_session: str | None = None,
                                  target_path: str | None = None) -> dict[str, Any]:
        """取文件库下载地址，给 target_path 时保存到本地。传 public_id 或分享链接 share_token。"""
        path = _file_path(public_id, share_token, file_session)
        link = await session.request("POST", f"{path}/download",
                                     authenticated=await reader_authenticated(file_session=file_session),
                                     headers=_file_headers(file_session))
        # 文件库给的是存储直链，分享下载则返回站内相对路径，取文件时都只需票据。
        if link["downloadUrl"].startswith("/api/v1/"):
            link["downloadUrl"] = session.settings.base_url + link["downloadUrl"]
        if not target_path:
            return link
        saved = await download_to_path(session, link["downloadUrl"], target_path, default_name=link["fileName"])
        return {"saved": saved, "link": link}


def _file_path(public_id: str | None, share_token: str | None, file_session: str | None) -> str:
    if bool(public_id) == bool(share_token):
        raise PhotoLibError("请提供文件库 public_id 或分享链接 share_token，两者选一。")
    if share_token:
        return f"/public/doc-file-shares/{share_token}"
    if file_session is not None:
        raise PhotoLibError("file_session 只能与分享链接 share_token 一起使用。")
    return f"/public/doc-files/{public_id}"


def _file_headers(file_session: str | None) -> dict[str, str]:
    return {"X-File-Session": file_session} if file_session else {}
