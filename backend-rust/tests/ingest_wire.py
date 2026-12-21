"""Differential HTTP upload tests. Use fresh databases and only local requests."""
import gzip
import json
import os
import sys
from server import fresh


def probe(server):
    os.environ["SERVER"]=server
    out={}
    with fresh(REPORT_MAX_BODY_MB="1") as c:
        c.register()
        for signal in ("report","recordings","otel/v1/logs","otel/v1/traces","otel/v1/metrics","otel/v1development/profiles"):
            for name,body,encoding in [
                ("empty",b"", ""),("json",b"{}", ""),("null",b"null",""),("unknown",b'{"other":42}',""),
                ("truncated",b"{",""),("gzip",gzip.compress(b"{}"),"gzip"),("mixed",gzip.compress(b"{}"),"GZip"),
                ("broken",b"bad gzip body","gzip"),("gzip-cut",gzip.compress(b"{}")[:-4],"gzip"),
                ("proto",b"",""),("proto-gzip",gzip.compress(b""),"gzip"),("proto-corrupt",b"\x80",""),
                ("proto-unknown",b"\x78\x02","")]:
                if not signal.startswith("otel") and name.startswith("proto"):
                    continue
                headers={"Content-Type":"application/x-protobuf" if name.startswith("proto") else "application/json",
                         "Authorization":"Bearer "+c.ingest,"Content-Encoding":encoding}
                c.conn.request("POST","/api/"+signal,body,headers)
                r=c.conn.getresponse()
                raw=r.read()
                mime=r.getheader("content-type","").split(";")[0]
                # Go's protobuf library writes a space or a no-break space after "proto:" depending on the build.
                raw=raw.replace("\u00a0".encode(),b" ")
                value=json.loads(raw) if raw and mime=="application/json" else raw
                out[signal,name]=r.status,mime,value,r.getheader("Retry-After"),r.getheader("X-Traceway-Discarded")
    return out


if __name__=="__main__":
    go,rust=map(probe,sys.argv[1:])
    mismatches=[k for k in go if go[k]!=rust[k]]
    for k in mismatches:
        print(k,go[k][:3],rust[k][:3])
    print(len(go)-len(mismatches),"of",len(go),"ingest responses matched")
    sys.exit(bool(mismatches))
