"""Starts a Traceway server in Docker the way the benchmark needs it: capped, on its own CPUs, with new databases."""
import json
import subprocess
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
IMAGES = 'tw-bench'
PASSWORD = 'bench'


def docker(*args, check=True):
    done = subprocess.run(('docker', *args), capture_output=True, text=True)
    if check and done.returncode:
        raise SystemExit(f'docker {" ".join(args[:3])}: {done.stderr.strip()}')
    return done.stdout.strip()


def variants():
    """Servers that are an image with other settings, such as another JVM. A name that is not listed is an image."""
    listed = json.loads((HERE / 'variants.json').read_text())
    return {name: v for name, v in listed.items() if not name.startswith('//')}


class Slot:
    """Two CPUs for the server, two for its databases and four for the load, or half a machine each for a pair of servers."""

    def __init__(self, number=None, cpus=2):
        self.name = IMAGES + ('' if number is None else f'-{number}')
        self.port = 8087 + 2 * (number or 0)
        self.server_cpus = f'0-{cpus - 1}'
        self.database_cpus = f'{cpus}-{cpus + 1}'
        self.load_cpus = '4-7'
        if number is not None:
            self.server_cpus = f'{2 * number}-{2 * number + 1}'
            self.load_cpus = f'{4 + 2 * number}-{5 + 2 * number}'

    @property
    def address(self):
        return f'http://127.0.0.1:{self.port}'


class Server:
    def __init__(self, slot, storage, name, cpus='2', memory='1g', env=None):
        self.slot, self.storage, self.name = slot, storage, name
        self.cpus, self.memory, self.env = cpus, memory, env or {}
        self.id = self.start_seconds = None
        self.databases = []

    def __enter__(self):
        self.remove()
        docker('network', 'create', self.slot.name)
        docker('volume', 'create', self.slot.name + '-data')
        try:
            if self.storage == 'pgch':
                self._start_databases()
            self._start()
        except BaseException:
            self.remove()
            raise
        return self

    def __exit__(self, *_):
        self.remove()

    def remove(self):
        for part in ('app', 'pg', 'ch'):
            docker('rm', '-f', '-v', f'{self.slot.name}-{part}', check=False)
        docker('volume', 'rm', self.slot.name + '-data', check=False)
        docker('network', 'rm', self.slot.name, check=False)

    def _run(self, part, *args):
        return docker('run', '-d', '--name', f'{self.slot.name}-{part}', '--network', self.slot.name, *args)

    def _start_databases(self):
        cpus = ('--cpuset-cpus', self.slot.database_cpus)
        self.databases = [
            self._run('pg', *cpus, '--memory', '1g', '-e', f'POSTGRES_PASSWORD={PASSWORD}', '-e', 'POSTGRES_DB=traceway', 'postgres:17'),
            self._run('ch', *cpus, '--memory', '3g', '--ulimit', 'nofile=262144:262144', '-e', 'CLICKHOUSE_DB=traceway',
                      '-e', 'CLICKHOUSE_USER=default', '-e', f'CLICKHOUSE_PASSWORD={PASSWORD}',
                      'clickhouse/clickhouse-server:24.8-alpine')]
        self._wait(lambda: subprocess.run(['docker', 'exec', f'{self.slot.name}-pg', 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres'],
                                          capture_output=True).returncode == 0, 'pg')
        self._wait(lambda: self.clickhouse("SELECT 1 FROM system.databases WHERE name = 'traceway'", check=False) == '1', 'ch')

    def clickhouse(self, query, check=True):
        return docker('exec', f'{self.slot.name}-ch', 'clickhouse-client', '--password', PASSWORD, '-q', query, check=check)

    def _start(self):
        variant = variants().get(self.name, {})
        env = {'JWT_SECRET': 'bench-jwt-secret-not-for-production-32chars+', 'SQLITE_RETENTION_DAYS': '0', 'DUCKDB_RETENTION_DAYS': '0'}
        if self.storage == 'pgch':
            env |= {'POSTGRES_HOST': f'{self.slot.name}-pg', 'POSTGRES_USERNAME': 'postgres', 'POSTGRES_PASSWORD': PASSWORD,
                    'POSTGRES_DATABASE': 'traceway', 'POSTGRES_SSLMODE': 'disable', 'CLICKHOUSE_SERVER': f'{self.slot.name}-ch:9000',
                    'CLICKHOUSE_DATABASE': 'traceway', 'CLICKHOUSE_USERNAME': 'default', 'CLICKHOUSE_PASSWORD': PASSWORD,
                    'CLICKHOUSE_TLS': 'false'}
        if 'java_opts' in variant:
            env['TRACEWAY_JAVA_OPTS'] = variant['java_opts']
        env |= variant.get('env', {}) | self.env
        mounts = ['-v', f'{self.slot.name}-data:' + ('/app/storage' if self.storage == 'pgch' else '/data')]
        if 'jre' in variant:
            jre = HERE / 'jvm' / variant['jre']
            if not (jre / 'bin/java').exists():
                raise SystemExit(f'{self.name} needs a JDK in {jre}')
            mounts += ['-v', f'{jre}:/opt/jre:ro']
        started = time.time()
        self.id = self._run('app', '--cpus', self.cpus, '--cpuset-cpus', self.slot.server_cpus, '--memory', self.memory,
                            '--memory-swap', self.memory, '-p', f'127.0.0.1:{self.slot.port}:80', *mounts,
                            *(x for key, value in env.items() for x in ('-e', f'{key}={value}')),
                            f'{IMAGES}:{variant.get("image", self.name)}-{self.storage}')
        self._wait(lambda: urllib.request.urlopen(self.slot.address + '/health', timeout=1).status == 200, 'app')
        self.start_seconds = time.time() - started

    def _wait(self, ready, part, seconds=90):
        end = time.time() + seconds
        while time.time() < end:
            try:
                if ready():
                    return
            except OSError:
                pass
            time.sleep(.1)
        log = subprocess.run(['docker', 'logs', '--tail', '30', f'{self.slot.name}-{part}'], capture_output=True, text=True)
        raise SystemExit(f'{part} is not ready:\n{log.stdout}{log.stderr}')

    def log(self):
        done = subprocess.run(['docker', 'logs', f'{self.slot.name}-app'], capture_output=True, text=True)
        return done.stderr + done.stdout
