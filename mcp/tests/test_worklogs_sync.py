"""工时、个人审核记录、统计分析和导出与后端的接口约定。"""

from __future__ import annotations

import json
from dataclasses import replace
from pathlib import Path

import httpx
import pytest

from photolib_mcp.config import Settings
from photolib_mcp.credentials import StoredCredentials
from photolib_mcp.server import build_server
from photolib_mcp.tools import statistics


@pytest.fixture
async def server(settings: Settings):
    mcp = build_server(replace(settings, toolsets=("worklogs", "statistics")))
    mcp.photolib_session.remember(StoredCredentials(access_token="a", refresh_token="r"))
    yield mcp
    await mcp.photolib_session.aclose()


def _capture(server, data) -> list[httpx.Request]:
    requests: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        return httpx.Response(200, json={"data": data})

    server.photolib_session._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return requests


async def test_worklog_record_filters(server) -> None:
    calls = _capture(server, {"items": []})
    await server.call_tool("photolib_worklogs_list", {
        "project_id": 12, "campus_id": 3, "keyword": "小林", "source": "OPEN_PROJECT",
        "user_id": 4, "date_to": "2026-10-31",
    })
    request, = calls
    assert request.url.path == "/api/v1/worklogs"
    assert dict(request.url.params) == {
        "page": "1", "pageSize": "20", "projectId": "12", "campusId": "3",
        "keyword": "小林", "source": "OPEN_PROJECT", "userId": "4", "to": "2026-10-31",
    }


async def test_personal_worklogs_distinguish_review_action_from_current_status(server) -> None:
    calls = _capture(server, {"records": {"items": []}})
    await server.call_tool("photolib_worklogs_mine", {})
    await server.call_tool("photolib_worklogs_mine", {
        "scope": "REVIEWED", "review_action": "REJECTED", "status": "CONFIRMED",
        "date_from": "2026-10-01", "date_field": "REVIEWED_AT", "custom_project_title": "秋招",
    })
    own, reviewed = calls
    assert own.url.path == reviewed.url.path == "/api/v1/worklogs/mine"
    assert dict(own.url.params) == {"page": "1", "pageSize": "20", "scope": "STUDENT"}
    assert dict(reviewed.url.params) == {
        "page": "1", "pageSize": "20", "scope": "REVIEWED", "reviewAction": "REJECTED",
        "status": "CONFIRMED", "dateField": "REVIEWED_AT", "from": "2026-10-01",
        "customProjectTitle": "秋招",
    }


async def test_create_with_or_without_request_and_update_custom_title(server) -> None:
    calls = _capture(server, {"id": 4})
    fields = {"work_date": "2026-10-06", "member_contact_id": 5,
              "shooting_minutes": 45, "retouching_minutes": 0}
    with pytest.raises(Exception, match="自定义选题"):
        await server.call_tool("photolib_worklogs_create", {**fields, "custom_project_title": " "})
    await server.call_tool("photolib_worklogs_create", {**fields, "request_id": 3})
    await server.call_tool("photolib_worklogs_create", {
        **fields, "custom_project_title": "迎新", "status": "SUBMITTED",
    })
    await server.call_tool("photolib_worklogs_update", {
        **fields, "worklog_id": 4, "version": 2, "custom_project_title": "校庆",
    })
    linked, custom, updated = calls
    assert [(r.method, r.url.path) for r in calls] == [
        ("POST", "/api/v1/requests/3/worklogs"), ("POST", "/api/v1/worklogs"),
        ("PUT", "/api/v1/worklogs/4"),
    ]
    expected = {"workDate": "2026-10-06", "memberContactId": 5, "shootingMinutes": 45,
                "retouchingMinutes": 0, "status": "DRAFT"}
    assert json.loads(linked.content) == expected
    assert json.loads(custom.content) == {**expected, "customProjectTitle": "迎新", "status": "SUBMITTED"}
    assert json.loads(updated.content) == {**expected, "customProjectTitle": "校庆"}
    assert dict(updated.url.params) == {"version": "2"}


async def test_correction_keeps_version_in_body_and_allows_clearing_custom_title(server) -> None:
    calls = _capture(server, {"id": 4})
    await server.call_tool("photolib_worklogs_correct", {
        "worklog_id": 4, "version": 7, "member_name": "小林", "member_student_id": "0012",
        "work_date": "2026-10-06", "shooting_minutes": 0, "retouching_minutes": 30,
        "request_id": 9, "custom_project_title": "", "remark": "已核对",
    })
    request, = calls
    assert request.method == "PUT"
    assert request.url.path == "/api/v1/worklogs/4/correction"
    assert not request.url.params
    assert json.loads(request.content) == {
        "version": 7, "memberName": "小林", "memberStudentId": "0012",
        "workDate": "2026-10-06", "shootingMinutes": 0, "retouchingMinutes": 30,
        "requestId": 9, "customProjectTitle": "", "remark": "已核对",
    }


async def test_read_only_allows_worklog_analysis_but_hides_correction_and_export(settings: Settings) -> None:
    server = build_server(replace(settings, toolsets=("worklogs", "statistics"), read_only=True))
    names = {tool.name for tool in await server.list_tools()}
    assert "photolib_worklogs_mine" in names
    assert "photolib_worklogs_correct" not in names
    assert "photolib_worklogs_export" not in names
    server.photolib_session.remember(StoredCredentials(access_token="a", refresh_token="r"))
    calls = _capture(server, {"groups": []})
    filters = {"logic": "AND", "children": [
        {"field": "STATUS", "operator": "EQ", "values": ["CONFIRMED"]},
        {"field": "MEMBER_STUDENT_ID", "operator": "IN", "values": ["0012"], "not": True},
    ]}
    await server.call_tool("photolib_statistics_worklog_analysis", {
        "date_from": "2026-10-01", "date_to": "2026-10-31", "group_by": "SOURCE", "filter": filters,
    })
    await server.photolib_session.aclose()
    request, = calls
    assert request.method == "POST"
    assert request.url.path == "/api/v1/statistics/worklog-analysis"
    assert json.loads(request.content) == {
        "from": "2026-10-01", "to": "2026-10-31", "groupBy": "SOURCE", "filter": filters,
    }


async def test_adoption_options_and_analysis_share_date_basis(server) -> None:
    calls = _capture(server, {})
    params = {"date_from": "2026-10-01", "date_to": "2026-10-31", "basis": "PROJECT_COMPLETED"}
    await server.call_tool("photolib_statistics_adoption_analysis_options", params)
    await server.call_tool("photolib_statistics_adoption_analysis", {
        **params, "project_id": 5, "student_id": "0012", "granularity": "WEEK",
    })
    options, analysis = calls
    assert options.url.path == "/api/v1/statistics/adoption-analysis/options"
    assert analysis.url.path == "/api/v1/statistics/adoption-analysis"
    expected = {"from": "2026-10-01", "to": "2026-10-31", "basis": "PROJECT_COMPLETED"}
    assert dict(options.url.params) == expected
    assert dict(analysis.url.params) == {
        **expected, "projectId": "5", "studentId": "0012", "granularity": "WEEK",
    }


async def test_completed_export_without_a_url_is_not_polled_again(server, tmp_path: Path, monkeypatch) -> None:
    monkeypatch.setattr(statistics, "MAX_WAIT_SECONDS", 0)
    calls = _capture(server, {"job": {"status": "SUCCEEDED"}, "downloadUrl": None})
    with pytest.raises(Exception, match="JOB_EXPIRED"):
        await server.call_tool("photolib_export_job_download", {"job_id": "123", "target_path": str(tmp_path)})
    assert len(calls) == 1


async def test_export_job_download_uses_job_type_and_keeps_credentials_local(server, tmp_path: Path) -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/v1/export-jobs/123":
            return httpx.Response(200, json={"data": {
                "job": {"type": "WORKLOGS", "status": "SUCCEEDED"},
                "downloadUrl": "https://storage.test/export",
            }})
        assert str(request.url) == "https://storage.test/export"
        assert "Authorization" not in request.headers
        return httpx.Response(200, content=b"worklogs")

    server.photolib_session._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    await server.call_tool("photolib_export_job_download", {
        "job_id": "123", "target_path": str(tmp_path), "wait": False,
    })
    assert (tmp_path / "export-123.xlsx").read_bytes() == b"worklogs"
