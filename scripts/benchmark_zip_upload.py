#!/usr/bin/env python3
"""在一次性的本机 MySQL、文件存储上并发上传 ZIP。用法见 docs/ZIP_UPLOAD_BENCHMARK.md。"""

import argparse
import concurrent.futures
import contextlib
import gzip
import hashlib
import http.client
import json
import math
import os
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
from pathlib import Path

MIB = 1024 * 1024
CASES = {
    "mixed": ["high-quality-fits", "camera", "large", "progressive"],
    "camera": ["camera", "normal", "camera", "normal"],
    "event": ["camera", "normal"] * 50,
    "small": [],
}
MYSQL = ["mysqld", "--no-defaults", "--secure-file-priv=NULL", "--mysqlx=OFF",
         "--innodb-buffer-pool-size=128M", "--skip-log-bin", "--innodb-flush-log-at-trx-commit=2"]


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@contextlib.contextmanager
def process(command, env):
    child = subprocess.Popen(command, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
    try:
        yield child
    finally:
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(30)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()


def wait_until(condition, child, seconds=75):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        if child.poll() is not None:
            raise RuntimeError(f"子进程提前退出，退出码 {child.returncode}")
        if condition():
            return
        time.sleep(0.1)
    raise TimeoutError("等待测试服务超时")


def serve(work):
    """仅由下方的 systemd 临时作用域调用。服务端不读取现有实例的地址、凭据或存储。"""
    os.chdir(work)
    cfg = json.loads(Path("config.json").read_text())
    env = dict(PATH="/usr/bin:/usr/sbin:/bin", HOME=work, TMPDIR=work, LANG="C.UTF-8", TZ="Asia/Shanghai")
    db_password = secrets.token_hex(24)
    admin_password = "Zip3!" + secrets.token_hex(16)
    sock = work + "/sql.sock"
    dbcmd = MYSQL + ["--datadir=" + work + "/data", "--socket=" + sock,
                     "--pid-file=" + work + "/mysql.pid", "--max-connections=50"]
    sqlcmd = ["mysql", "--no-defaults", "--protocol=SOCKET", "--socket=" + sock,
              "-uroot", "--batch", "-N", "--database=bench"]

    def sql(statement):
        return subprocess.run(sqlcmd, input=statement, text=True, capture_output=True, timeout=10,
                              env={**env, "MYSQL_PWD": db_password})

    # 初次启动只监听私有 Unix socket，设置随机密码后再允许回环 TCP。
    init = Path("init.sql")
    init.write_text("ALTER USER 'root'@'localhost' IDENTIFIED BY '" + db_password
                    + "';\nCREATE DATABASE bench CHARACTER SET utf8mb4;\n")
    with process(dbcmd + ["--skip-networking", "--init-file=" + str(init.resolve())], env) as db:
        wait_until(lambda: sql("SELECT 1").returncode == 0, db)
        init.unlink()
        sql("SHUTDOWN").check_returncode()
        db.wait(20)

    port = free_port()
    with process(dbcmd + ["--port=" + str(port), "--bind-address=127.0.0.1"], env) as db:
        wait_until(lambda: sql("SELECT @@port").stdout.strip() == str(port), db)
        http_port = free_port()
        app_env = dict(
            env, SERVER_PORT=str(http_port), SERVER_ADDRESS="127.0.0.1",
            DB_URL=f"jdbc:mysql://127.0.0.1:{port}/bench?useUnicode=true&characterEncoding=utf8"
                   "&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false"
                   "&rewriteBatchedStatements=true&cachePrepStmts=true&prepStmtCacheSize=250&prepStmtCacheSqlLimit=2048",
            DB_USERNAME="root", DB_PASSWORD=db_password, STORAGE_MODE="local",
            LOCAL_STORAGE_DIRECTORY=work + "/objects", LOCAL_STORAGE_SIGNING_SECRET=secrets.token_hex(32),
            LOCAL_STORAGE_PUBLIC_BASE_URL=f"http://127.0.0.1:{http_port}/api/v1/local-storage/objects",
            PHOTO_PROCESSING_TEMPORARY_DIRECTORY=work + "/scratch", PHOTO_PROCESSING_THREADS="1",
            ADMIN_BOOTSTRAP_ENABLED="true", ADMIN_USERNAME="it_admin", ADMIN_INITIAL_PASSWORD=admin_password,
            DATABASE_BACKUP_ENABLED="false", IDP_ONLY_LOGIN="false",
        )
        cmd = [cfg["java"], "-XX:ActiveProcessorCount=2", "-Xms48m", f"-Xmx{cfg['heap']}m"]
        if cfg["small_jvm"]:
            cmd += ["-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1"]
        cmd += ["-Djava.io.tmpdir=" + work, "-jar", cfg["jar"]]
        with process(cmd, app_env) as app:
            cgroup = Path("/proc/self/cgroup").read_text().strip().split("::")[-1]
            ready = Path("ready.partial")
            ready.write_text(json.dumps([app.pid, db.pid, http_port, admin_password, cgroup]))
            ready.rename("ready.json")
            wait_until(Path("stop").exists, app, cfg["timeout"] + 300)
            result = sql("""
                SELECT status, COUNT(*) FROM photo GROUP BY status;
                SELECT CONCAT('batch_', status), COUNT(*) FROM photo_upload_batch GROUP BY status;
                SELECT 'local_paths', COUNT(*) FROM photo_upload_item WHERE temp_local_path IS NOT NULL;
                SELECT 'recoveries', COALESCE(SUM(processing_recoveries),0) FROM photo;
            """)
            result.check_returncode()
            Path("db.json").write_text(json.dumps({name: int(n) for name, n in
                                                  (s.split() for s in result.stdout.splitlines())}))
        sql("SHUTDOWN").check_returncode()
        db.wait(20)


def archive(work, args, user):
    """JPEG 注释段只改变文件摘要，保留样图的扫描、像素和 EXIF。"""
    path = work / f"{user}.zip"
    samples = CASES[args.case]
    # 相机大包使用存储模式，避免压测机在造包时反复对 JPEG 做无效压缩。
    compression = zipfile.ZIP_STORED if args.case == "event" else zipfile.ZIP_DEFLATED
    with zipfile.ZipFile(path, "w", compression, compresslevel=2) as output:
        for index in range(args.count):
            name = samples[index] if index < len(samples) else "small"
            image = args.inputs / (name + ".jpg")
            if name == "small" and not image.is_file():
                image = Path(__file__).resolve().parents[1] / "Diagram.jpg"
            with image.open("rb") as source:
                if source.read(2) != b"\xff\xd8":
                    raise ValueError(f"{name}.jpg 不是 JPEG")
                mark = f"{user:06}-{index:06}".encode()
                with output.open(f"活动{user}/{index:03}-{name}.jpg", "w") as dest:
                    dest.write(b"\xff\xd8\xff\xfe" + (len(mark) + 2).to_bytes(2, "big") + mark)
                    shutil.copyfileobj(source, dest)
    return path


def request(port, path, method="GET", data=None, token=None, upload=None):
    headers = {"Content-Type": upload or "application/json", "Accept-Encoding": "gzip"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if upload:
        origin = f"http://127.0.0.1:{port}"
        if not path.startswith(origin + "/"):
            raise ValueError("拒绝向测试实例以外的地址上传")
        url = path[len(origin):]
        headers["Content-Length"] = str(os.fstat(data.fileno()).st_size)
    else:
        url = "/api/v1" + path
        data = json.dumps(data).encode() if data is not None else None
    with contextlib.closing(http.client.HTTPConnection("127.0.0.1", port, timeout=300 if upload else 100)) as conn:
        conn.request(method, url, data, headers)
        response = conn.getresponse()
        body = response.read()
        wire = len(body)
        if not 200 <= response.status < 300:
            raise RuntimeError(f"{method} {'upload' if upload else path} 返回 HTTP {response.status}")
        if upload or not body:
            return {}, 0, 0
        if response.getheader("Content-Encoding") == "gzip":
            body = gzip.decompress(body)
        result = json.loads(body)
        return result.get("data", result), len(body), wire


def accounts(port, password, users):
    def login(name, initial):
        session = request(port, "/auth/login", "POST", dict(username=name, password=initial))[0]
        change = dict(initialPassword=initial, newPassword="Zip4!" + secrets.token_hex(12))
        return request(port, "/auth/initial-password", "PUT", change, session["accessToken"])[0]["accessToken"]

    admin = login("it_admin", password)
    tokens = []
    for i in range(users):
        user = dict(username=f"zip_{i:03}", displayName=f"Event {i}", role="MINISTER")
        created = request(port, "/users", "POST", user, admin)[0]
        tokens.append(login(user["username"], created["initialPassword"]))
    for _ in range(5):
        for path in ("/photos", "/projects", "/auth/me", "/notifications/unread-count"):
            request(port, path, token=admin)
    return tokens


def memory(pid):
    status = Path(f"/proc/{pid}/status").read_text().splitlines()
    return {line.split(":")[0]: int(line.split()[1]) for line in status
            if line.startswith(("VmRSS:", "VmHWM:", "RssAnon:"))}


def cpu(pid):
    fields = Path(f"/proc/{pid}/stat").read_text().split()
    return (int(fields[13]) + int(fields[14])) / os.sysconf("SC_CLK_TCK")


def benchmark(work, args, archives, service):
    wait_until((work / "ready.json").exists, service)
    app, db, port, password, group = json.loads((work / "ready.json").read_text())
    cg = Path("/sys/fs/cgroup" + group)

    def healthy():
        try:
            return request(port, "/actuator/health")[0]["status"] == "UP"
        except (OSError, RuntimeError):
            return False

    wait_until(healthy, service, 120)
    time.sleep(2)
    tokens = accounts(port, password, args.users)
    time.sleep(1.5)
    peak = dict(anon=0, rss_db=0, anon_db=0, dirty=0)
    windows = []
    stopped = threading.Event()

    def monitor():
        while not stopped.is_set():
            rss = memory(app)
            # 记录每 10 秒内的最高常驻内存，用来区分大图单次尖峰与连续上传时的增长。
            window = int((time.monotonic() - start) // 10)
            if not windows or windows[-1]["start_s"] != 10 * window:
                windows.append(dict(start_s=10 * window, peak_rss_mib=0))
            windows[-1]["peak_rss_mib"] = max(windows[-1]["peak_rss_mib"], round(rss["VmRSS"] / 1024, 1))
            stats = dict(line.split() for line in (cg / "memory.stat").read_text().splitlines())
            peak["anon"] = max(peak["anon"], rss["RssAnon"] * 1024)
            peak["rss_db"] = max(peak["rss_db"], (rss["VmRSS"] + memory(db)["VmRSS"]) * 1024)
            peak["anon_db"] = max(peak["anon_db"], int(stats["anon"]))
            peak["dirty"] = max(peak["dirty"], int(stats["file_dirty"]))
            stopped.wait(0.020)

    barrier = threading.Barrier(args.users, timeout=20)
    polls, metadata = [], []
    before = memory(app)["VmRSS"]
    cpu_before = cpu(app)
    start = time.monotonic()

    def upload(index):
        path, token = archives[index], tokens[index]
        ticket_data = dict(mode="ZIP", archiveFileName="event.zip", archiveSize=path.stat().st_size)
        barrier.wait()
        ticket = request(port, "/photos/batch-upload-tickets", "POST", ticket_data, token)[0]
        put = ticket["tickets"][0]
        route = "/photos/batches/" + ticket["batchId"]
        with path.open("rb") as source:
            request(port, put["uploadUrl"], "PUT", source, upload=put["contentType"])
        request(port, route + "/complete-upload", "POST", token=token)

        def poll(expected):
            while time.monotonic() - start < args.timeout:
                now = time.monotonic()
                result, raw, wire = request(port, route + "?compact=true", token=token)
                polls.append((time.monotonic() - now, raw, wire))
                status = result["batch"]["status"]
                if status == expected:
                    return result
                if status in ("FAILED", "PARTIALLY_SUCCEEDED"):
                    raise RuntimeError(f"批次 {index} 异常结束 {status}")
                time.sleep(2)
            raise TimeoutError(f"批次 {index} 未完成")

        stage = poll("WAITING_METADATA")
        if len(stage["items"]) != args.count:
            raise ValueError("解压张数不符")
        tags = [dict(itemId=item["id"], tags=[f"活动{index}", "event"]) for item in stage["items"]]
        data = dict(publicPhoto=True, takenAt="2025-02-01T12:00:00", description="活动记录" * 50,
                    tags=["event"], itemTags=tags)
        _, size, _ = request(port, route + "/metadata?compact=true", "PUT", data, token)
        metadata.append(size)
        if poll("SUCCEEDED")["batch"]["successCount"] != args.count:
            raise ValueError("入库张数不符")

    with concurrent.futures.ThreadPoolExecutor(max_workers=args.users + 1) as threads:
        watcher = threads.submit(monitor)
        jobs = [threads.submit(upload, i) for i in range(args.users)]
        try:
            concurrent.futures.wait(jobs)
            duration = time.monotonic() - start
            time.sleep(4)
        finally:
            stopped.set()
        watcher.result()
    peak["rss"] = memory(app)["VmHWM"] * 1024
    peak["cgroup"] = int((cg / "memory.peak").read_text())
    events = dict(line.split() for line in (cg / "memory.events").read_text().splitlines())
    return dict(
        case=args.case, users=args.users, photos_per_zip=args.count, heap_mib=args.heap,
        small_jvm=args.small_jvm,
        zip_mib=round(sum(path.stat().st_size for path in archives) / MIB, 1),
        wall_s=round(duration, 3), app_cpu_s=round(cpu(app) - cpu_before, 2),
        before_mib=round(before / 1024, 1), peak_mib={k: round(v / MIB, 1) for k, v in peak.items()},
        end_mib=round(memory(app)["VmRSS"] / 1024, 1), windows=windows,
        polls=len(polls), poll_kib=round(sum(p[1] for p in polls) / 1024, 1),
        wire_kib=round(sum(p[2] for p in polls) / 1024, 1), metadata_kib=round(sum(metadata) / 1024, 1),
        p95_ms=round(sorted(p[0] for p in polls)[math.ceil(len(polls) * 0.95) - 1] * 1000, 1) if polls else None,
        oom=int(events["oom"]), oom_kill=int(events["oom_kill"]),
        errors=[str(job.exception()) for job in jobs if job.exception()],
    )


def digests(directory):
    entries = []
    for path in directory.rglob("*"):
        if path.is_file() and path.suffix in (".jpg", ".webp"):
            with path.open("rb") as photo:
                entries.append(hashlib.file_digest(photo, "sha256").hexdigest())
    return dict(count=len(entries), digest=hashlib.sha256("".join(sorted(entries)).encode()).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--inputs", type=Path, default=Path.cwd(), help="JPEG 样图目录，small 默认使用仓库 Diagram.jpg")
    parser.add_argument("--case", choices=CASES, default="mixed")
    parser.add_argument("--users", type=int, default=6)
    parser.add_argument("--count", type=int, default=20)
    parser.add_argument("--heap", type=int, default=384)
    parser.add_argument("--small-jvm", action="store_true", help="单独测试 Serial GC 和 C1 编译")
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    if not sys.platform.startswith("linux") or os.geteuid() == 0:
        parser.error("请使用 Linux 普通用户运行")
    if not args.jar.is_file() or not shutil.which(args.java):
        parser.error("找不到 JAR 或 Java")
    if not (1 <= args.users <= 32 and 1 <= args.count <= 100 and args.timeout > 0 and args.heap >= 48):
        parser.error("请使用 1～32 个账号、每包 1～100 张图片和有效的超时、堆大小")
    cpus = sorted(os.sched_getaffinity(0))[:2]
    if len(cpus) < 2:
        parser.error("需要两个可用 CPU")
    with tempfile.TemporaryDirectory(prefix="pl-zip-", dir="/var/tmp") as directory:
        work = Path(directory)
        archives = [archive(work, args, i) for i in range(args.users)]
        subprocess.run(MYSQL + ["--initialize-insecure", "--datadir=" + str(work / "data")],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        cfg = dict(java=str(Path(shutil.which(args.java)).resolve()), jar=str(args.jar.resolve()),
                   heap=args.heap, timeout=args.timeout, small_jvm=args.small_jvm)
        (work / "config.json").write_text(json.dumps(cfg))
        command = ["systemd-run", "--user", "--scope", "--quiet", "--property=MemoryMax=2G",
                   "--property=MemorySwapMax=0", "--property=CPUQuota=200%", "taskset", "-c",
                   ",".join(map(str, cpus)), sys.executable, str(Path(__file__).resolve()), "_serve", directory]
        with process(command, os.environ) as service:
            try:
                result = benchmark(work, args, archives, service)
            finally:
                (work / "stop").touch()
                service.wait(60)
        result["database"] = json.loads((work / "db.json").read_text())
        result["files"] = {name: digests(work / "objects" / name) for name in ("photos", "temporary", "thumbnails")}
        print(json.dumps(result, ensure_ascii=False))
        total = args.users * args.count
        if (result["errors"] or result["oom"] or result["oom_kill"]
                or result["database"] != dict(AVAILABLE=total, batch_SUCCEEDED=args.users, local_paths=0, recoveries=0)
                or any(lane["count"] != total for lane in result["files"].values())):
            return 1
    return 0


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "_serve":
        serve(sys.argv[2])
    else:
        sys.exit(main())
