"""开放项目独立于通讯录和访客分享，所有站内请求均使用当前会话。"""

import json
from dataclasses import replace

import httpx
import pytest

from photolib_mcp.credentials import StoredCredentials
from photolib_mcp.server import build_server

BASE = "/api/v1/open-project-uploads"


@pytest.fixture
async def uploads(settings):
    server = build_server(replace(settings, toolsets=("open_uploads",)))
    session = server.photolib_session
    session.remember(StoredCredentials(access_token="access", refresh_token="refresh"))
    calls = []
    replies = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        if request.url.host == "oss.test":
            assert "authorization" not in request.headers and request.method == "PUT"
            return httpx.Response(200)
        assert request.headers["authorization"] == "Bearer access"
        assert request.url.path.startswith(BASE + "/")
        return httpx.Response(200, json={"data": replies.pop(0)})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        session._client = client
        yield server.call_tool, calls, replies


async def test_upload_public_and_retry_without_replacing_existing(uploads, tmp_path):
    call, calls, replies = uploads
    path = tmp_path / "photo.gif"
    path.write_bytes(b"GIF89a" + bytes(20))
    args = {"project_id": 3, "file_path": str(path), "public_photo": True, "tags": ["现场"]}
    replies.extend([
        {"photoId": 8, "uploadUrl": "https://oss.test/file", "contentType": "image/gif", "status": "UPLOADING"},
        {"photoId": 8, "status": "PROCESSING"},
        {"photoId": 8, "uploadUrl": None, "status": "AVAILABLE"},
        {"photoId": 8, "status": "AVAILABLE"},
    ])
    await call("photolib_open_uploads_upload", args)
    result = await call("photolib_open_uploads_upload", args)
    assert result.structured_content["status"] == "AVAILABLE"
    assert [req.method for req in calls] == ["POST", "PUT", "POST", "POST", "GET"]
    assert calls[0].url.path == BASE + "/projects/3/upload-tickets"
    ticket = json.loads(calls[0].content)
    assert ticket["publicPhoto"] is True and "photographerContactId" not in ticket
    assert calls[1].content == path.read_bytes()
    assert calls[2].url.path == BASE + "/uploads/8/complete"
    assert json.loads(calls[2].content) == {"tags": ["现场"]}
    assert calls[4].url.path == BASE + "/uploads/8"


async def test_zip_finishes_separately_with_explicit_identity_and_per_item_tags(uploads, tmp_path):
    call, calls, replies = uploads
    path = tmp_path / "batch.zip"
    path.write_bytes(b"PK\x03\x04" + bytes(20))
    replies.extend([
        {"batchId": "b", "tickets": [{"uploadUrl": "https://oss.test/zip", "contentType": "application/zip"}]},
        {"batchId": "b", "status": "PROCESSING"},
        {"batchId": "b", "status": "WAITING_METADATA", "items": [{"itemId": 42}]},
        {"batchId": "b", "status": "PROCESSING"},
    ])
    await call("photolib_open_uploads_upload_zip", {"project_id": 4, "archive_path": str(path)})
    assert calls[2].url.path == BASE + "/upload-batches/b/complete"
    assert json.loads(calls[0].content)["publicPhoto"] is False
    await call("photolib_open_uploads_batch", {"batch_id": "b"})
    await call("photolib_open_uploads_finish_zip", {
        "batch_id": "b", "public_photo": False, "tags": ["全组"], "item_tags": {"42": []},
    })
    assert calls[3].method == "GET" and calls[3].url.path == BASE + "/upload-batches/b"
    assert calls[4].url.path == BASE + "/upload-batches/b/finish"
    assert json.loads(calls[4].content) == {
        "publicPhoto": False, "tags": ["全组"], "itemTags": [{"itemId": 42, "tags": []}],
    }


async def test_own_worklog_uses_account_and_keeps_zero_minutes(uploads):
    call, calls, replies = uploads
    replies.extend([{"id": 1}, [{"id": 1}]])
    await call("photolib_open_uploads_declare_worklog", {
        "project_id": 5, "work_date": "2026-01-01", "shooting_minutes": 60, "retouching_minutes": 0,
    })
    assert calls[0].url.path == BASE + "/projects/5/worklogs"
    assert json.loads(calls[0].content) == {
        "workDate": "2026-01-01", "shootingMinutes": 60, "retouchingMinutes": 0,
    }
    await call("photolib_open_uploads_worklogs", {"project_id": 5})
    assert calls[1].url.path == BASE + "/worklogs" and calls[1].url.params["projectId"] == "5"


async def test_read_only_open_uploads_has_only_queries(settings):
    server = build_server(replace(settings, toolsets=("open_uploads",), read_only=True))
    assert {t.name.removeprefix("photolib_open_uploads_") for t in await server.list_tools()} == {
        "me", "projects", "project_tags", "photos", "status", "batch", "worklogs",
    }
