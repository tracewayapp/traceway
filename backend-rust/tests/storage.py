"""Run reference tests with disposable PostgreSQL and ClickHouse servers."""
from contextlib import contextmanager, ExitStack
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
from xml.sax.saxutils import escape

from server import serve


def ports():
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(3)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [str(sock.getsockname()[1]) for sock in sockets]


@contextmanager
def databases():
    with tempfile.TemporaryDirectory() as d:
        path = Path(d)
        pg, ch, http = ports()
        password = secrets.token_hex(16)
        conf = path / "config.xml"
        conf.write_text(f"""<clickhouse>
<logger><level>warning</level><console>1</console></logger>
<path>{escape(d)}/data/</path>
<listen_host>127.0.0.1</listen_host><tcp_port>{ch}</tcp_port><http_port>{http}</http_port>
<profiles><default><allow_simdjson>0</allow_simdjson><async_insert>0</async_insert><max_threads>4</max_threads></default></profiles>
<users><default><password>{password}</password><networks><ip>127.0.0.1</ip></networks>
<profile>default</profile><quota>default</quota></default></users>
<quotas><default/></quotas>
</clickhouse>""")
        (path/"pw").write_text(password)
        def run(*cmd):
            subprocess.run(cmd, check=True, cwd=d, stdout=subprocess.DEVNULL)
        run("initdb", "-D", "pg", "-A", "scram-sha-256", "--pwfile=pw", "-U", "traceway", "--no-locale", "-E", "UTF8")
        run("pg_ctl", "-D", "pg", "-o", f"-h 127.0.0.1 -p {pg} -k '{d}' -F", "-l", "pg.log", "-w", "start")
        try:
            with (path / "ch.log").open("w") as log:
                server = subprocess.Popen(["clickhouse", "server", "--config-file", str(conf)],
                                          cwd=d, stdout=log, stderr=subprocess.STDOUT,
                                          env=dict(os.environ, CLICKHOUSE_WATCHDOG_ENABLE="0"))
            try:
                for _ in range(300):
                    if server.poll() is not None:
                        raise RuntimeError((path/"ch.log").read_text()[-2000:])
                    try:
                        with socket.create_connection(("127.0.0.1", int(ch)), timeout=.5):
                            break
                    except OSError:
                        time.sleep(.05)
                else:
                    raise TimeoutError("ClickHouse failed to listen")
                run("clickhouse", "client", "--host", "127.0.0.1", "--port", ch, "--password", password,
                    "--query", "CREATE DATABASE traceway_test")
                yield dict(DB_TYPE="postgres", POSTGRES_HOST="127.0.0.1", POSTGRES_PORT=pg,
                           POSTGRES_USERNAME="traceway", POSTGRES_PASSWORD=password,
                           POSTGRES_DATABASE="postgres", POSTGRES_SSLMODE="disable",
                           CLICKHOUSE_SERVER="127.0.0.1:"+ch, CLICKHOUSE_DATABASE="traceway_test",
                           CLICKHOUSE_HTTP_URL="http://127.0.0.1:"+http, CLICKHOUSE_TLS="false", CLICKHOUSE_USERNAME="default", CLICKHOUSE_PASSWORD=password)
            finally:
                if server.poll() is None:
                    server.terminate()
                    try:
                        server.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        server.kill()
                        server.wait()
        finally:
            run("pg_ctl", "-D", "pg", "-m", "fast", "-w", "stop")


if __name__ == "__main__":
    with databases() as settings:
        if sys.argv[1:2] == ["case"]:
            import json
            # One fresh cluster per case, shared only across its restarts.
            subprocess.run([sys.executable, "-m", "unittest", "-v", sys.argv[2]],
                           env=dict(os.environ, SERVER=str(Path(os.environ["SERVER"]).resolve()), TEST_DATABASES=json.dumps(settings)),
                           cwd=Path(__file__).parent, check=True)
        elif sys.argv[1:2] == ["load"]:
            import load
            del sys.argv[1]
            load.run(load.options(), settings)
        else:
            with tempfile.TemporaryDirectory() as d, serve(os.environ["SERVER"], Path(d),
                                                          secrets.token_hex(32), settings=settings):
                pass
            env = dict(os.environ)
            env["PGPORT"] = settings["POSTGRES_PORT"]
            env.update({"TEST_"+k: v for k, v in settings.items()})
            subprocess.run(["go", "test", "-tags", "transactional_pg telemetry_ch", "-p", "2",
                            "-count=1", *(sys.argv[1:] or ["./..."])], check=True,
                           cwd=Path(__file__).resolve().parents[2]/"backend", env=env)
