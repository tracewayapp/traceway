"""What the machine and one container use: CPU, memory, disk writes and swapping, read from /proc and the cgroup (v2)."""
import os
import subprocess
import time
from pathlib import Path


def cpu_ms():
    """CPU time of the whole machine."""
    ticks = [int(x) for x in open('/proc/stat').readline().split()[1:9]]
    idle, iowait = ticks[3], ticks[4]
    return (sum(ticks) - idle - iowait) * 1000 / os.sysconf('SC_CLK_TCK')


def process_cpu_ms(pid):
    fields = open(f'/proc/{pid}/stat').read().rsplit(')', 1)[1].split()
    return (int(fields[11]) + int(fields[12])) * 1000 / os.sysconf('SC_CLK_TCK')


def swapped_pages():
    return sum(int(line.split()[1]) for line in open('/proc/vmstat') if line.startswith(('pswpin ', 'pswpout ')))


def free_mib():
    return next(int(line.split()[1]) // 1024 for line in open('/proc/meminfo') if line.startswith('MemAvailable'))


def free_disk_mib(path='/'):
    at = os.statvfs(path)
    return at.f_bavail * at.f_frsize // 2**20


def root_disk():
    """MAJOR:MINOR of the disk behind /, whose writes io.stat counts."""
    def out(*command):
        return subprocess.run(command, capture_output=True, text=True).stdout.strip()
    partition = out('findmnt', '-nvo', 'SOURCE', '/')
    disk = out('lsblk', '-ndo', 'PKNAME', partition) or Path(partition).name
    try:
        return Path(f'/sys/class/block/{disk}/dev').read_text().strip()
    except OSError:
        return ''


def wait_until_quiet(busy_cores=1.2, for_seconds=12, need_mib=7000, give_up_after=5400):
    """Returns once other programs have left the machine alone for a while."""
    start, since, told = time.time(), None, 0
    while time.time() - start < give_up_after:
        before = cpu_ms()
        time.sleep(2)
        cores = (cpu_ms() - before) / 2000
        if cores < busy_cores and free_mib() > need_mib:
            since = since or time.time()
            if time.time() - since >= for_seconds:
                return
            continue
        since = None
        if time.time() - told > 600:
            told = time.time()
            print(f'waiting for a quiet machine, {cores:.1f} cores busy, {free_mib()} MiB free', flush=True)
    raise SystemExit('the machine did not become quiet')


class Container:
    """The counters of a running container."""

    def __init__(self, container_id, disk=''):
        places = [Path(f'/sys/fs/cgroup/system.slice/docker-{container_id}.scope'), Path(f'/sys/fs/cgroup/docker/{container_id}')]
        self.group = next((p for p in places if p.exists()), None)
        if not self.group:
            raise SystemExit(f'no cgroup of container {container_id[:12]}: this needs cgroup v2 and a local Docker')
        self.disk = disk

    def _value(self, file, key):
        return int(next(line.split()[1] for line in (self.group / file).read_text().splitlines() if line.startswith(key + ' ')))

    def cpu_ms(self):
        return self._value('cpu.stat', 'usage_usec') / 1000

    def memory_mib(self):
        """Memory of the processes, without the page cache, which the kernel gives back when it is needed."""
        return self._value('memory.stat', 'anon') / 2**20

    def oom_kills(self):
        return self._value('memory.events', 'oom_kill') if self.group.exists() else -1

    def disk_writes(self):
        """Number of writes and bytes written."""
        for line in (self.group / 'io.stat').read_text().splitlines():
            if self.disk and line.startswith(self.disk + ' '):
                values = dict(pair.split('=') for pair in line.split()[1:])
                return int(values.get('wios', 0)), int(values.get('wbytes', 0))
        return 0, 0
