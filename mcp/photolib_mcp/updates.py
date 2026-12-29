"""只读取官方仓库的 MCP 版本号。更新说明与命令由本地生成，不执行远端内容。"""

from __future__ import annotations

import asyncio
import json
import re
import time
from dataclasses import dataclass
from importlib.resources import files
from pathlib import Path
from tempfile import NamedTemporaryFile
from typing import Any

import httpx

from .config import Settings

__version__ = files("photolib_mcp").joinpath("VERSION").read_text(encoding="ascii").strip()
VERSION_URL = "https://raw.githubusercontent.com/tobby888/Photolib/master/mcp/photolib_mcp/VERSION"
README_URL = "https://github.com/tobby888/Photolib/tree/master/mcp"
UPGRADE_COMMAND = 'python -m pip install --upgrade "git+https://github.com/tobby888/Photolib.git@master#subdirectory=mcp"'
CACHE_TTL = 24 * 60 * 60
TIMEOUT = 2.0


@dataclass(frozen=True)
class UpdateCheck:
    status: str
    latest: str | None = None
    cached: bool = False

    def message(self) -> str:
        if self.status == "AVAILABLE":
            return (f"PhotoLib MCP 有新版本 {self.latest}（本机 {__version__}）。"
                    "更新后请重启 MCP 宿主。\n"
                    f"在原 Python 环境中安装最新版：{UPGRADE_COMMAND}\n"
                    "若使用可编辑安装，请在 PhotoLib 仓库更新源码后运行 python -m pip install -e ./mcp。")
        if self.status == "DISABLED":
            return f"PhotoLib MCP {__version__}，已通过 PHOTOLIB_MCP_CHECK_UPDATES 关闭版本检查。"
        if self.status == "UNAVAILABLE":
            return f"PhotoLib MCP {__version__}，暂时无法查询最新版本。可稍后运行 photolib-mcp check-update。"
        if self.status == "AHEAD":
            return f"PhotoLib MCP {__version__}，本机版本高于主分支的 {self.latest}。"
        return f"PhotoLib MCP {__version__}，已是最新版本。"

    def as_dict(self) -> dict[str, Any]:
        result = {"currentVersion": __version__, "latestVersion": self.latest,
                  "status": self.status, "cached": self.cached, "message": self.message(),
                  "updateAvailable": None if self.latest is None else self.status == "AVAILABLE",
                  "documentation": README_URL}
        if self.status == "AVAILABLE":
            result["upgradeCommand"] = UPGRADE_COMMAND
        return result


def _parts(value: str) -> tuple[int, ...]:
    # 只接受三段数字，禁止把网络响应或缓存中的其他文字插入宿主提示。
    if not isinstance(value, str) or not re.fullmatch(r"[0-9]{1,9}(?:\.[0-9]{1,9}){2}", value):
        raise ValueError("无效的 MCP 版本号")
    return tuple(map(int, value.split(".")))


def _cached_version(path: Path) -> str | None:
    try:
        record = json.loads(path.read_text(encoding="utf-8"))
        if 0 <= time.time() - record["checkedAt"] < CACHE_TTL:
            _parts(record["version"])
            return record["version"]
    except (OSError, ValueError, KeyError, TypeError, OverflowError):
        pass
    return None


def _save_version(path: Path, version: str) -> None:
    # 多个宿主可能同时启动。写入临时文件再替换，缓存不可写也不影响服务。
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        with NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as tmp:
            json.dump({"checkedAt": time.time(), "version": version}, tmp)
        try:
            Path(tmp.name).replace(path)
        finally:
            Path(tmp.name).unlink(missing_ok=True)
    except OSError:
        pass


async def _fetch_version() -> str:
    # 不借用带站点凭据的会话，也不发送账号、站点地址或客户端版本。
    async with httpx.AsyncClient(timeout=TIMEOUT, follow_redirects=False) as client:
        async with client.stream("GET", VERSION_URL) as response:
            response.raise_for_status()
            body = bytearray()
            async for chunk in response.aiter_bytes():
                if len(body) + len(chunk) > 64:
                    raise ValueError("版本文件过大")
                body.extend(chunk)
            return body.decode("ascii").strip()


async def check_update(settings: Settings, *, refresh: bool = False) -> UpdateCheck:
    if not settings.check_updates:
        return UpdateCheck("DISABLED")
    try:
        cache = Path.home() / ".photolib-mcp" / "update-check.json"
        latest = None if refresh else _cached_version(cache)
        cached = latest is not None
        if latest is None:
            latest = await asyncio.wait_for(_fetch_version(), timeout=TIMEOUT)
        current, remote = _parts(__version__), _parts(latest)
        if not cached:
            _save_version(cache, latest)
    except (httpx.HTTPError, asyncio.TimeoutError, OSError, ValueError, RuntimeError, ImportError):
        return UpdateCheck("UNAVAILABLE")
    status = "AVAILABLE" if remote > current else "AHEAD" if remote < current else "UP_TO_DATE"
    return UpdateCheck(status, latest, cached)
