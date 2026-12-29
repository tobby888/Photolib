"""图库和上传契约。所有请求经 MockTransport，文件和凭据只写 pytest 临时目录。"""

from __future__ import annotations

import json
from dataclasses import replace
from pathlib import Path
from unittest.mock import AsyncMock

import httpx
import pytest

from photolib_mcp.credentials import StoredCredentials
from photolib_mcp.errors import PhotoLibError
from photolib_mcp.server import build_server
from photolib_mcp.transfers import inspect_file

TAKEN_AT = "2026-01-01T12:00:00"
GIF = b"GIF89a" + bytes(16)


@pytest.fixture
async def photos(settings):
    server = build_server(replace(settings, toolsets=("photos",)))
    session = server.photolib_session
    session.remember(StoredCredentials(access_token="a", refresh_token="r"))
    calls: list[httpx.Request] = []
    replies: list[object] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        if request.url.host == "oss.test":
            assert "authorization" not in request.headers
            return httpx.Response(200)
        return httpx.Response(200, json={"data": replies.pop(0) if replies else {}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        session._client = client
        yield server.call_tool, calls, replies


async def test_photographer_filters_keep_repeated_names_dates_and_false(photos):
    call, calls, replies = photos
    replies.append(["张三", "李四"])
    await call("photolib_photos_photographers", {"favorites_only": True})
    await call("photolib_photos_list", {
        "photographers": ["张三", "李四"], "taken_from": "2026-01-01", "taken_to": "2026-01-31",
        "adopted": False, "in_project": True, "tag_match": "ANY", "tags": ["人物", "活动"],
    })
    await call("photolib_photos_technical_info", {"photo_id": 17})
    assert [r.url.path for r in calls] == [
        "/api/v1/photos/photographers", "/api/v1/photos", "/api/v1/photos/17/technical-info",
    ]
    assert calls[0].url.params["favoritesOnly"] == "true"
    params = calls[1].url.params
    assert params.get_list("photographers") == ["张三", "李四"]
    assert "uploadedBy" not in params
    assert params["takenFrom"] == "2026-01-01" and params["takenTo"] == "2026-01-31"
    assert params["adopted"] == "false" and params["inProject"] == "true"
    assert params["tagMatch"] == "ANY" and params.get_list("tags") == ["人物", "活动"]


@pytest.mark.parametrize(("name", "header", "mime"), [
    ("photo.gif", GIF, "image/gif"),
    ("still.gif", b"GIF87a", "image/gif"),
    ("camera.ARW", b"II*\0" + bytes(12), "image/x-camera-raw"),
    ("camera.cr3", bytes(4) + b"ftypcrx " + bytes(4), "image/x-camera-raw"),
])
def test_gallery_formats_do_not_expand_recruitment(name, header, mime, tmp_path: Path):
    path = tmp_path / name
    path.write_bytes(header)
    assert inspect_file(str(path), gallery=True).content_type == mime
    with pytest.raises(PhotoLibError, match="UNSUPPORTED_FILE_TYPE"):
        inspect_file(str(path))
    path.write_bytes(b"not an image" * 3)
    with pytest.raises(PhotoLibError, match="UNSUPPORTED_FILE_TYPE"):
        inspect_file(str(path), gallery=True)


async def test_public_photo_needs_no_contact_and_private_needs_one_before_ticket(photos, tmp_path):
    call, calls, replies = photos
    path = tmp_path / "test.gif"
    path.write_bytes(GIF)
    args = {"file_path": str(path), "taken_at": TAKEN_AT, "title": "动图"}
    with pytest.raises(Exception, match="photographer_contact_id"):
        await call("photolib_photos_upload", args)
    assert not calls
    replies.append({"photoId": 8, "uploadUrl": "https://oss.test/8", "contentType": "image/gif"})
    await call("photolib_photos_upload", {**args, "public_photo": True})
    body = json.loads(calls[0].content)
    assert body["publicPhoto"] and "photographerContactId" not in body
    assert calls[1].content == GIF and calls[1].headers["content-type"] == "image/gif"
    assert calls[2].url.path == "/api/v1/photos/8/complete-upload"


async def test_batch_prepare_defers_metadata_until_review(photos, tmp_path):
    call, calls, replies = photos
    path = tmp_path / "test.gif"
    path.write_bytes(GIF)
    replies.extend([
        {"batchId": "a", "tickets": [{"fileName": path.name, "contentType": "image/gif",
                                       "uploadUrl": "https://oss.test/a"}]},
        {"batch": {"id": "a", "status": "WAITING_METADATA"}, "items": [{"id": 42}]},
    ])
    await call("photolib_photos_batch_prepare", {"file_paths": [str(path)], "project_id": 27})
    assert len(calls) == 3 and calls[-1].url.path.endswith("/a/complete-upload")
    assert json.loads(calls[0].content)["files"][0]["contentType"] == "image/gif"
    await call("photolib_photos_batch_metadata", {
        "batch_id": "a", "taken_at": TAKEN_AT, "public_photo": True, "tags": ["共用标签"],
        "item_tags": {"42": []},
    })
    assert calls[-1].method == "PUT" and calls[-1].url.path.endswith("/a/metadata")
    assert json.loads(calls[-1].content) == {
        "publicPhoto": True, "takenAt": TAKEN_AT, "tags": ["共用标签"],
        "itemTags": [{"itemId": 42, "tags": []}],
    }


@pytest.mark.parametrize("status", ["WAITING_METADATA", "FAILED", "PROCESSING"])
async def test_zip_only_submits_metadata_when_ready(photos, tmp_path, monkeypatch, status):
    call, calls, replies = photos
    monkeypatch.setattr("photolib_mcp.tools.photos.sleep", AsyncMock())
    path = tmp_path / "photos.zip"
    path.write_bytes(b"PK\x03\x04")
    processing = {"batch": {"id": "zip1", "status": "PROCESSING"}}
    replies.extend([
        {"batchId": "zip1", "tickets": [{"fileName": path.name, "contentType": "application/zip",
                                          "uploadUrl": "https://oss.test/zip"}]},
        processing, processing,
    ])
    if status == "PROCESSING":
        replies.extend([processing] * 15)
    else:
        replies.append({"batch": {"id": "zip1", "status": status}})
    result = await call("photolib_photos_upload_zip", {
        "archive_path": str(path), "taken_at": TAKEN_AT, "photographer_contact_id": 3,
    })
    assert calls[2].url.path.endswith("/zip1/complete-upload")
    for request in calls[3:5]:
        assert request.method == "GET" and request.url.params["compact"] == "true"
    writes = [request for request in calls if request.url.path.endswith("/metadata")]
    if status == "WAITING_METADATA":
        assert len(writes) == 1
        assert json.loads(writes[0].content) == {"photographerContactId": 3, "takenAt": TAKEN_AT}
    else:
        assert not writes
        data = getattr(result, "structured_content", None) or json.loads(result.content[0].text)
        assert data["batch"]["id"] == "zip1"
        assert bool(data.get("metadataPending")) == (status == "PROCESSING")


async def test_fake_zip_is_rejected_before_upload(photos, tmp_path):
    call, calls, _ = photos
    path = tmp_path / "fake.zip"
    path.write_text("no archive", encoding="utf-8")
    with pytest.raises(Exception, match="UNSUPPORTED_FILE_TYPE"):
        await call("photolib_photos_batch_prepare", {"archive_path": str(path)})
    assert not calls


async def test_ordinary_update_never_uses_admin_endpoint(photos):
    call, calls, _ = photos
    args = {"photo_id": 12, "title": "报名现场", "taken_at": TAKEN_AT, "version": 2}
    await call("photolib_photos_update", {**args, "public_photo": True})
    await call("photolib_photos_admin_update", {
        **args, "photographer_name": "李四", "photographer_student_id": "0021", "sync_adoptions": False,
    })
    assert calls[0].url.path == "/api/v1/photos/12"
    assert json.loads(calls[0].content) == {
        "title": "报名现场", "takenAt": TAKEN_AT, "version": 2, "publicPhoto": True,
    }
    assert calls[1].url.path == "/api/v1/photos/12/admin-metadata"
    assert json.loads(calls[1].content) == {
        "title": "报名现场", "takenAt": TAKEN_AT, "version": 2, "photographerName": "李四",
        "photographerStudentId": "0021", "syncAdoptions": False,
    }


async def test_admin_batch_keeps_unspecified_fields_and_can_clear_campus(photos):
    call, calls, _ = photos
    await call("photolib_photos_admin_batch_update", {
        "photo_ids": [10, 11], "description": "", "clear_campus": True, "sync_adoptions": False,
        "photographer_name": "张三", "photographer_student_id": "0012",
    })
    assert calls[0].method == "POST" and calls[0].url.path == "/api/v1/photos/batch-metadata"
    assert json.loads(calls[0].content) == {
        "photoIds": [10, 11], "description": "", "campus": {"campusId": None},
        "photographer": {"name": "张三", "studentId": "0012"}, "syncAdoptions": False,
    }
