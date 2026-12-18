"""Build disposable binaries that report synchronous SQL table names by route template."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from route_catalog import LOKI

ROOT = Path(__file__).resolve().parents[1]
BACKEND = ROOT.parent/"backend"


def replace(source, old, new, n=1):
    assert source.count(old) == n, old
    return source.replace(old,new)


def go(tmp, output, backend=BACKEND):
    mapping = {}
    def overlay(path, text):
        target = tmp/Path(path).name
        target.write_text(text)
        mapping[str(backend/path)] = str(target)
    run = "cmd/run.go"
    source = (backend/run).read_text()
    source = replace(source,'import (','import (\n "github.com/tracewayapp/traceway/backend/v2/app/db/dbtrace"')
    key = "router.Use(middleware.GuardBodyReads"
    overlay(run,replace(source,key,'''router.Use(func(c *gin.Context) {
        defer dbtrace.Audit(c.FullPath(), c.Request.Method, func()int{return c.Writer.Status()})()
        c.Next()
    })
    '''+key))
    trace = "app/db/dbtrace/dbtrace.go"
    source = (backend/trace).read_text()
    source = replace(source,"!traceway.Enabled()","false",2)
    for typ in ("Rows","Result"):
        key = f"run func() (driver.{typ}, error)) (driver.{typ}, error) {{"
        source = replace(source,key,key+"\n auditSQL(query)")
    overlay(trace,source)
    overlay("app/db/dbtrace/audit.go",replace((ROOT/"tests/audit_go.txt").read_text(),
        "AUDIT_PATH",json.dumps(str(output/"go.sql"))))
    config = tmp/"overlay.json"
    config.write_text(json.dumps({"Replace":mapping}))
    subprocess.run(["go","build","-overlay",config,"-o",output/"go-server","./cmd/traceway"],cwd=backend,check=True)


def loki(tmp,output):
    with subprocess.Popen(["git","archive",LOKI,"backend","cli"],stdout=subprocess.PIPE,cwd=ROOT) as proc:
        subprocess.run(["tar","xf","-","-C",tmp],stdin=proc.stdout,check=True)
        if proc.wait():
            raise SystemExit("The additional Go LogQL reference is unavailable")
    go(tmp,output,tmp/"backend")


def rust(tmp,output):
    (tmp/"backend").symlink_to(BACKEND)
    (tmp/"cli").symlink_to(ROOT.parent/"cli")
    work=tmp/"backend-rust"
    shutil.copytree(ROOT/"src",work/"src")
    for item in ["cli","build.rs","Cargo.lock"]:
        (work/item).symlink_to(ROOT/item)
    cargo=replace((ROOT/"Cargo.toml").read_text(),'"bundled", "serde_json"','"bundled", "serde_json", "trace"')
    cargo=replace(cargo,'default-run = "traceway-rust"','autobins = false')
    (work/"Cargo.toml").write_text(cargo+'\n[[bin]]\nname="audit-rust"\npath="src/main.rs"\n')
    main=work/"src/main.rs"
    source=replace(main.read_text(),"    Ok(db)","    audit::install(&db);\n    Ok(db)")
    main.write_text(replace(source,"process(app.clone(), client, req)","audit::process(app.clone(), client, req)")+"\nmod audit;\n")
    for file in (work/"src").rglob("*.rs"):
        text=file.read_text()
        if "tokio::task::spawn_blocking" in text:
            file.write_text(text.replace("tokio::task::spawn_blocking","crate::audit::spawn_blocking"))
    (work/"src/audit.rs").write_text(replace((ROOT/"tests/audit_rust.txt").read_text(),
        "AUDIT_PATH",json.dumps(str(output/"rust.sql"))))
    subprocess.run(["cargo","build","--locked","--release","--bin","audit-rust",
                    "--target-dir",ROOT/"target"],cwd=work,check=True)
    shutil.copy2(ROOT/"target/release/audit-rust",output/"rust-next")
    (output/"rust-next").replace(output/"rust-server")


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as temp:
        dest=Path(sys.argv[2]).resolve()
        dest.mkdir(exist_ok=True)
        {"rust":rust,"go":go,"loki":loki}[sys.argv[1]](Path(temp),dest)
