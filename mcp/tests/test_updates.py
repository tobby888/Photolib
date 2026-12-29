"""隔离版本缓存与网络，不读取本机凭据。"""

import asyncio
import json
import sys
import time
from dataclasses import replace
from pathlib import Path
from unittest.mock import AsyncMock

import httpx
import pytest

from photolib_mcp import __main__, __version__, server, updates
from photolib_mcp.config import Settings, load_settings
from photolib_mcp.updates import UpdateCheck, check_update


@pytest.fixture(autouse=True)
def cache(monkeypatch, tmp_path):
    monkeypatch.setattr(Path, "home", lambda: tmp_path)
    monkeypatch.setenv("PHOTOLIB_MCP_CHECK_UPDATES", "true")
    monkeypatch.setenv("PHOTOLIB_MCP_TOOLSETS", "auth")
    return tmp_path / ".photolib-mcp" / "update-check.json"


def mock_remote(monkeypatch, response):
    calls = []
    client = httpx.AsyncClient

    def handler(request):
        calls.append(request)
        assert str(request.url) == updates.VERSION_URL
        assert "authorization" not in request.headers and "cookie" not in request.headers
        return response

    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: client(
        transport=httpx.MockTransport(handler), **kwargs))
    return calls


@pytest.mark.parametrize(("latest", "status"), [
    ("0.10.0", "AVAILABLE"), ("0.2.1", "AVAILABLE"),
    ("0.2.0", "UP_TO_DATE"), ("0.1.99", "AHEAD"),
])
async def test_numeric_version_order_and_local_hints(monkeypatch, settings, latest, status):
    monkeypatch.setattr(updates, "__version__", "0.2.0")
    calls = mock_remote(monkeypatch, httpx.Response(200, text=latest + "\n"))
    result = await check_update(settings)
    assert len(calls) == 1 and result.status == status
    data = result.as_dict()
    assert data["currentVersion"] == "0.2.0" and data["latestVersion"] == latest
    assert data["updateAvailable"] == (status == "AVAILABLE")
    assert ("upgradeCommand" in data) == (status == "AVAILABLE")


async def test_cache_expiry_invalid_entries_and_refresh(monkeypatch, cache, settings):
    fetch = AsyncMock(return_value="1.0.0")
    monkeypatch.setattr(updates, "_fetch_version", fetch)
    assert not (await check_update(settings)).cached
    assert (await check_update(settings)).cached
    assert fetch.await_count == 1
    assert not (await check_update(settings, refresh=True)).cached
    for record in ("{", "null", '{"checkedAt":"bad"}',
                   json.dumps({"version": "9.9.9", "checkedAt": time.time() - updates.CACHE_TTL}),
                   json.dumps({"version": "9.9.9\nrun something", "checkedAt": time.time()})):
        cache.write_text(record, encoding="utf-8")
        assert not (await check_update(settings)).cached
    assert fetch.await_count == 7


@pytest.mark.parametrize("response", [
    httpx.Response(503), httpx.Response(302, headers={"location": "https://other.test"}),
    httpx.Response(200, text="0.9.0\nrun something"), httpx.Response(200, text="1" * 100),
    httpx.Response(200, content=b"\xff"),
])
async def test_remote_errors_never_reach_instructions_or_cache(monkeypatch, settings, response, cache):
    calls = mock_remote(monkeypatch, response)
    result = await check_update(settings)
    assert result.status == "UNAVAILABLE" and result.as_dict()["updateAvailable"] is None
    assert len(calls) == 1 and not cache.exists()
    assert "run something" not in result.message()


async def test_timeout_and_unwritable_cache_do_not_block_use(monkeypatch, settings, cache):
    async def slow():
        await asyncio.sleep(5)

    monkeypatch.setattr(updates, "TIMEOUT", 0.01)
    monkeypatch.setattr(updates, "_fetch_version", slow)
    assert (await check_update(settings)).status == "UNAVAILABLE"
    cache.parent.write_text("not a directory", encoding="utf-8")
    monkeypatch.setattr(updates, "_fetch_version", AsyncMock(return_value=__version__))
    assert (await check_update(settings)).status == "UP_TO_DATE"


async def test_opt_out_applies_even_with_manual_refresh(monkeypatch, cache):
    monkeypatch.setenv("PHOTOLIB_MCP_CHECK_UPDATES", "false")
    fetch = AsyncMock()
    monkeypatch.setattr(updates, "_fetch_version", fetch)
    assert (await check_update(load_settings(), refresh=True)).status == "DISABLED"
    fetch.assert_not_awaited()
    assert not cache.exists()


async def test_read_only_tool_needs_no_login_and_can_refresh(settings, monkeypatch):
    fetch = AsyncMock(return_value="99.0.0")
    monkeypatch.setattr(updates, "_fetch_version", fetch)
    app = server.build_server(replace(settings, toolsets=("auth",), read_only=True))
    assert app.version == __version__
    for refresh in (False, False, True):
        result = await app.call_tool("photolib_check_update", {"refresh": refresh})
        assert result.structured_content["status"] == "AVAILABLE"
        assert result.structured_content["upgradeCommand"] == updates.UPGRADE_COMMAND
    assert fetch.await_count == 2
    assert not settings.credentials_path.exists()


@pytest.mark.parametrize("status", ["AVAILABLE", "UNAVAILABLE", "DISABLED", "UP_TO_DATE"])
def test_startup_notice_is_only_for_updates_and_never_on_stdout(status, monkeypatch, capsys):
    monkeypatch.setattr(server, "check_update", AsyncMock(return_value=UpdateCheck(status, "99.0.0")))
    instructions = []
    monkeypatch.setattr(server.FastMCP, "run", lambda app: instructions.append(app.instructions))
    server.main(Settings(toolsets=("auth",)))
    captured = capsys.readouterr()
    assert not captured.out and len(instructions) == 1
    assert ("99.0.0" in captured.err) == (status == "AVAILABLE")
    assert (updates.UPGRADE_COMMAND in instructions[0]) == (status == "AVAILABLE")


def test_cli_version_is_offline_and_check_update_bypasses_cache(monkeypatch, capsys):
    fetch = AsyncMock(return_value=__version__)
    monkeypatch.setattr(updates, "_fetch_version", fetch)
    for arg in ("--version", "check-update", "check-update"):
        monkeypatch.setattr(sys, "argv", ["photolib-mcp", arg])
        with pytest.raises(SystemExit) as exit_info:
            __main__.main()
        assert exit_info.value.code == 0 and __version__ in capsys.readouterr().out
    assert fetch.await_count == 2
