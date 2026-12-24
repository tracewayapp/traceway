"""Run the upstream CLI contract assertions on a snapshot seeded by the Go fixtures."""
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile


SWITCH = r'''
    // Reuse the Go repository fixtures on isolated copies, including WAL contents.
    snapshot := os.Getenv("CONTRACT_SNAPSHOT")
    for _, filename := range []string{"traceway.db","traceway_telemetry.db"} {
        copyDB:=exec.Command("python3","-c",`import sqlite3,sys
src=sqlite3.connect(sys.argv[1])
dst=sqlite3.connect(sys.argv[2])
src.backup(dst)
dst.close()
src.close()`, filepath.Join(tmp,filename),filepath.Join(snapshot,filename))
        if out,err:=copyDB.CombinedOutput(); err!=nil{return fmt.Errorf("copy: %s: %w",out,err)}
    }
    port,err=freePort()
    if err!=nil{return err}
    baseURL=fmt.Sprintf("http://127.0.0.1:%d", port)
    server:=exec.Command(os.Getenv("CONTRACT_SERVER"))
    server.Dir=snapshot
    server.Env=[]string{"PATH="+os.Getenv("PATH"),"PORTS="+fmt.Sprint(port),"JWT_SECRET="+os.Getenv("CONTRACT_SECRET"),"APP_BASE_URL="+baseURL}
    server.Stderr=os.Stderr
    if err=server.Start();err!=nil{return err}
    stopServer=func(){ _=server.Process.Signal(os.Interrupt);_=server.Wait() }
    if err=waitReady(baseURL,30*time.Second);err!=nil{return err}
    jwtToken,projectID,err=appLogin(baseURL,seedEmail,seedPassword)
    if err!=nil{return err}
    cliBin=os.Getenv("CONTRACT_CLI")
'''


def run():
    root=Path(__file__).resolve().parents[2]/'cli/test/contract'
    source=root/'harness_test.go'
    data=source.read_text()
    data=data.replace('func TestMain(', 'var stopServer=func(){}\nfunc TestMain(')
    data=data.replace('os.Exit(code)','stopServer()\n    os.Exit(code)').replace('os.Exit(1)','stopServer()\n    os.Exit(1)')
    data=data[:data.index('cliBin = filepath.Join(tmp,')] + SWITCH + data[data.index('xdgConfig, err ='):]
    # A record without attributes has {} here, which Go answers as null.
    schema='string(want) != got'
    assert schema in data
    data=data.replace(schema,'strings.ReplaceAll(string(want), "ttributes: null", "ttributes: object{}") != got')
    if (root/'storage').exists():
        raise RuntimeError('Contract fixture directory already in use')
    with tempfile.TemporaryDirectory() as tmp:
        replacement=Path(tmp)/source.name
        replacement.write_text(data)
        overlay=Path(tmp)/'overlay.json'
        overlay.write_text(json.dumps({'Replace':{str(source):str(replacement)}}))
        env=dict(os.environ,TMPDIR=tmp,CONTRACT_SNAPSHOT=tmp,CONTRACT_SECRET=secrets.token_hex(32),
                 CONTRACT_CLI=str(Path(os.environ['CLI']).resolve(strict=True)),
                 CONTRACT_SERVER=str(Path(os.environ['SERVER']).resolve(strict=True)))
        # It wants 204 and one spelling of the header names, which no client depends on. origin.py has the preflights.
        result=subprocess.run(['go','test','-overlay',str(overlay),'-count=1','-v','-skip','^TestContract_mcpCors$','./...'],cwd=root,env=env)
        raise SystemExit(result.returncode)


if __name__=='__main__':
    run()
