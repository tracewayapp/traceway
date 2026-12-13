"""Count physical lines in tracked backend sources, including comments and blanks."""
from collections import Counter
import subprocess
from route_catalog import ROOT, LOKI


def count(folder, ext, version=None):
    cmd = ["git","ls-tree","-r","--name-only",version] if version else ["git","ls-files"]
    totals = Counter()
    for path in subprocess.check_output(cmd+["--",folder], cwd=ROOT,text=True).splitlines():
        if not path.endswith(ext) or path.startswith("backend-rust/cli/"):
            continue
        data = (subprocess.check_output(["git","show",version+":"+path],cwd=ROOT)
                if version else (ROOT/path).read_bytes())
        n = len(data.splitlines())
        if path.startswith("backend/tools/"):
            totals["tools"] += n
        elif path.endswith("_test.go"):
            totals["tests"] += n
        else:
            production = len(data.partition(b"\n#[cfg(test)]\n")[0].splitlines())
            totals["implementation"] += production
            totals["tests"] += n-production
    print(version or folder,dict(totals),"total",sum(totals.values()))


if __name__=="__main__":
    count("backend",".go")
    count("backend-rust",".rs")
    count("backend",".go",LOKI)
