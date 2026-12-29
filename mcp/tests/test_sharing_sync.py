"""选题、访客上传与文件分享的 API 契约。"""

from __future__ import annotations

import json
from dataclasses import replace
from pathlib import Path

import httpx
import pytest

from photolib_mcp.config import Settings
from photolib_mcp.credentials import StoredCredentials
from photolib_mcp.server import build_server

GROUPS = ("projects", "shares", "docs")
GUEST = {"token": "album", "share_session": "guest"}


@pytest.fixture
async def tools(settings: Settings, request):
    server = build_server(replace(settings, toolsets=GROUPS))
    if getattr(request, "param", "member") == "member":
        server.photolib_session.remember(StoredCredentials(access_token="a", refresh_token="r"))
    calls: list[httpx.Request] = []
    responses: dict[str, httpx.Response] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        return responses.get(request.url.path, httpx.Response(200, json={"data": {"id": 1}}))

    server.photolib_session._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    try:
        yield server.call_tool, calls, responses
    finally:
        await server.photolib_session.aclose()


async def test_album_operations_and_public_photo_flag(tools) -> None:
    call, calls, _ = tools
    await call("photolib_projects_update", {
        "project_id": 1, "version": 3, "title": "合影", "public_photos_only": False,
    })
    assert json.loads(calls[-1].content)["publicPhotosOnly"] is False
    await call("photolib_projects_transfer_photos", {
        "project_id": 1, "target_project_id": 2, "photo_ids": [5, 6],
    })
    assert calls[-1].url.path == "/api/v1/projects/1/photos/transfer"
    assert json.loads(calls[-1].content) == {"targetProjectId": 2, "photoIds": [5, 6], "mode": "COPY"}
    await call("photolib_projects_remove_photos", {"project_id": 1, "photo_ids": [5]})
    assert calls[-1].method == "POST" and calls[-1].url.path.endswith("/photos/remove")
    await call("photolib_projects_pin", {"project_id": 1, "pinned": False})
    assert calls[-1].method == "DELETE" and calls[-1].url.path.endswith("/1/pin")


async def test_filtered_cleanup_round_trips_preview_and_token(tools) -> None:
    call, calls, _ = tools
    filters = {"project_id": 1, "taken_from": "2026-01-01", "tags": ["废片", "模糊"]}
    await call("photolib_projects_selection_cleanup_plan", filters)
    assert calls[-1].url.params.get_list("tags") == filters["tags"]
    assert calls[-1].url.params["takenFrom"] == filters["taken_from"]
    with pytest.raises(Exception, match="plan_token"):
        await call("photolib_projects_selection_cleanup", filters)
    assert len(calls) == 1
    await call("photolib_projects_selection_cleanup", {**filters, "plan_token": "confirmed"})
    assert json.loads(calls[-1].content) == {
        "tags": filters["tags"], "takenFrom": filters["taken_from"], "planToken": "confirmed",
    }
    await call("photolib_projects_selection_cleanup", {"project_id": 1})
    assert calls[-1].content == b""


async def test_share_scope_never_expands_empty_selection(tools) -> None:
    call, calls, _ = tools
    with pytest.raises(Exception, match="photo_ids"):
        await call("photolib_shares_create", {"project_id": 1, "photo_ids": []})
    assert not calls
    await call("photolib_shares_create", {"project_id": 1, "photo_ids": [11, 14]})
    assert json.loads(calls[-1].content)["photoIds"] == [11, 14]
    await call("photolib_shares_create", {"project_id": 1})
    assert "photoIds" not in json.loads(calls[-1].content)


async def test_guest_identity_uploads_and_worklogs_are_scoped_to_share_session(tools) -> None:
    call, calls, _ = tools
    await call("photolib_shares_guest_open", {
        "token": "album", "password": "gift", "public_photo": True, "uploader_name": "omit",
    })
    assert json.loads(calls[-1].content) == {"password": "gift", "publicPhoto": True}
    await call("photolib_shares_guest_switch_uploader", {
        **GUEST, "uploader_name": "小林", "uploader_student_id": "001234",
    })
    assert calls[-1].url.path.endswith("/session/uploader")
    assert json.loads(calls[-1].content)["uploaderStudentId"] == "001234"
    await call("photolib_shares_guest_my_uploads", {**GUEST, "tags": ["A", "B"]})
    assert calls[-1].url.params.get_list("tags") == ["A", "B"]
    await call("photolib_shares_guest_upload_batch_finish", {
        **GUEST, "batch_id": "zip", "tags": ["全班"], "item_tags": {"42": [], "43": ["合照"]},
    })
    assert json.loads(calls[-1].content) == {
        "tags": ["全班"], "itemTags": [{"itemId": 42, "tags": []}, {"itemId": 43, "tags": ["合照"]}],
    }
    await call("photolib_shares_guest_declare_worklog", {
        **GUEST, "work_date": "2026-01-01", "shooting_minutes": 40, "retouching_minutes": 0,
    })
    assert calls[-1].url.path == "/api/v1/public/shares/album/worklogs"
    assert json.loads(calls[-1].content) == {
        "workDate": "2026-01-01", "shootingMinutes": 40, "retouchingMinutes": 0,
    }
    assert all("Authorization" not in req.headers for req in calls)
    assert all(req.headers["X-Share-Session"] == "guest" for req in calls[1:])


async def test_guest_retry_of_completed_upload_never_puts_again(tools, tmp_path: Path) -> None:
    call, calls, responses = tools
    file = tmp_path / "shot.gif"
    file.write_bytes(b"GIF89a" + bytes(16))
    responses["/api/v1/public/shares/album/upload-tickets"] = httpx.Response(
        200, json={"data": {"photoId": 3, "status": "AVAILABLE", "uploadUrl": None}})
    await call("photolib_shares_guest_upload", {**GUEST, "file_path": str(file)})
    assert json.loads(calls[0].content)["contentType"] == "image/gif"
    assert [request.method for request in calls] == ["POST", "GET"]
    assert calls[1].url.path.endswith("/uploads/3")


async def test_guest_zip_checks_content_before_creating_batch(tools, tmp_path: Path) -> None:
    call, calls, _ = tools
    file = tmp_path / "not-a-zip.zip"
    file.write_bytes(b"empty")
    with pytest.raises(Exception, match="UNSUPPORTED_FILE_TYPE"):
        await call("photolib_shares_guest_upload_zip", {**GUEST, "archive_path": str(file)})
    assert not calls


async def test_pdf_and_file_upload_use_multipart_fields(tools, tmp_path: Path) -> None:
    call, calls, _ = tools
    file = tmp_path / "guide.pdf"
    file.write_bytes(b"%PDF-1.7")
    await call("photolib_docs_create", {
        "node_type": "PDF", "file_path": str(file), "title": "指南", "parent_id": 2,
    })
    assert calls[-1].url.path == "/api/v1/docs/pdf"
    assert b'name="parentId"\r\n\r\n2' in calls[-1].content
    await call("photolib_docs_files_upload", {
        "file_path": str(file), "visibility": "RESTRICTED", "user_ids": [4, 7], "group_ids": [2],
    })
    assert calls[-1].url.path == "/api/v1/doc-files"
    assert not calls[-1].url.query
    assert calls[-1].content.count(b'name="userIds"') == 2
    assert b'name="groupIds"\r\n\r\n2' in calls[-1].content
    assert file.read_bytes() in calls[-1].content


async def test_file_share_has_its_own_session_and_relative_download_url(tools, tmp_path: Path) -> None:
    call, calls, responses = tools
    await call("photolib_docs_file_share_save", {
        "file_id": 2, "share_id": 1, "version": 7, "member_visibility": "RESTRICTED",
        "group_ids": [5], "excluded_user_ids": [8], "remove_password": True,
    })
    assert calls[-1].method == "PUT" and calls[-1].url.path == "/api/v1/doc-files/2/shares/1"
    assert json.loads(calls[-1].content) == {
        "version": 7, "memberVisibility": "RESTRICTED", "groupIds": [5], "excludedUserIds": [8],
        "removePassword": True, "allowDownload": False,
    }
    await call("photolib_docs_file_share_unlock", {"token": "abc", "password": "shared"})
    assert "Authorization" not in calls[-1].headers
    download_url = "/api/v1/public/doc-files/downloads/ticket"
    responses["/api/v1/public/doc-file-shares/abc/download"] = httpx.Response(
        200, json={"data": {"downloadUrl": download_url, "fileName": "clip.mp4"}})
    responses[download_url] = httpx.Response(200, content=b"video")
    await call("photolib_docs_files_download", {
        "share_token": "abc", "file_session": "unlocked", "target_path": str(tmp_path),
    })
    assert not any(req.url.path == "/api/v1/auth/me" for req in calls)
    assert "Authorization" not in calls[-2].headers
    assert calls[-2].headers["X-File-Session"] == "unlocked"
    assert str(calls[-1].url) == "https://photolib.test" + download_url
    assert "X-File-Session" not in calls[-1].headers and "Authorization" not in calls[-1].headers
    assert (tmp_path / "clip.mp4").read_bytes() == b"video"


@pytest.mark.parametrize("tools", ["anonymous"], indirect=True)
async def test_anonymous_docs_stay_public_and_mine_requires_a_login(tools) -> None:
    call, calls, responses = tools
    responses["/api/v1/public/docs"] = httpx.Response(200, json={"data": []})
    await call("photolib_docs_public_tree", {})
    await call("photolib_docs_files_list", {})
    with pytest.raises(Exception, match="NOT_AUTHENTICATED"):
        await call("photolib_docs_files_list", {"mine": True})
    assert [r.url.path for r in calls] == ["/api/v1/public/docs", "/api/v1/public/doc-files"]
    assert all("Authorization" not in r.headers for r in calls)


@pytest.mark.parametrize("user", [None, {"id": 1, "mustChangePassword": True},
                                  {"id": 1, "mfa": {"enrollmentRequired": True}}])
async def test_mine_does_not_silently_become_a_public_listing(tools, user) -> None:
    call, calls, responses = tools
    responses["/api/v1/auth/me"] = httpx.Response(200, json={"data": user})
    with pytest.raises(Exception, match="NOT_AUTHENTICATED|初始密码|MFA_ENROLLMENT_REQUIRED"):
        await call("photolib_docs_files_list", {"mine": True})
    assert [r.url.path for r in calls] == ["/api/v1/auth/me"]


@pytest.mark.parametrize(("name", "args", "path"), [
    ("docs_files_list", {"mine": True}, "/public/doc-files"),
    ("docs_public_get", {"public_id": "guide"}, "/public/docs/guide"),
    ("docs_file_share_access", {"token": "abc"}, "/public/doc-file-shares/abc"),
    ("docs_files_preview", {"public_id": "file"}, "/public/doc-files/file/preview"),
    ("docs_files_download", {"share_token": "abc"}, "/public/doc-file-shares/abc/download"),
])
async def test_reader_renews_before_public_requests_without_replaying_tickets(settings, name, args, path):
    server = build_server(replace(settings, toolsets=("docs",)))
    session = server.photolib_session
    session.remember(StoredCredentials(access_token="expired", refresh_token="r"))
    calls = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request.url.path)
        if request.url.path.endswith("/auth/mcp/token/refresh"):
            return httpx.Response(200, json={"data": {"accessToken": "new", "refreshToken": "r2"}})
        if request.headers["Authorization"] == "Bearer expired":
            return httpx.Response(401, json={})
        assert request.headers["Authorization"] == "Bearer new"
        return httpx.Response(200, json={"data": {"id": 1, "token": "ticket", "downloadUrl": "https://oss.test/file"}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        session._client = client
        await server.call_tool("photolib_" + name, args)
    assert calls == ["/api/v1/auth/me", "/api/v1/auth/mcp/token/refresh", "/api/v1/auth/me", "/api/v1" + path]


def test_read_only_keeps_lists_and_drops_writes(settings: Settings) -> None:
    server = build_server(replace(settings, toolsets=GROUPS, read_only=True))
    names = set(server.photolib_registry.registered)
    assert {"photolib_docs_files_list", "photolib_shares_guest_worklogs"} <= names
    assert names.isdisjoint({"photolib_docs_files_download", "photolib_docs_files_preview",
                             "photolib_docs_file_share_save", "photolib_projects_transfer_photos",
                             "photolib_shares_guest_delete_uploads", "photolib_shares_guest_declare_worklog"})
