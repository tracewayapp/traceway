"""Refresh static MCP schemas, prompts and skill documents from both Go editions.

No API calls. Only local MCP discovery methods run. The two editions have
different playbooks and resource visibility, as do Cloud and self-hosted.
"""
import re
import gzip
import json
import os
from pathlib import Path
from mcp import Stdio,init


def capture(binary,url):
    """Each answer is kept as the server wrote it, so the Rust server can repeat Go's key order byte for byte."""
    rpc=Stdio(binary,url,"twp_unused","")

    def f(method,**params):
        rpc.seq+=1
        print(json.dumps(dict(jsonrpc="2.0",id=rpc.seq,method=method,params=params)),file=rpc.process.stdin,flush=True)
        line=rpc.process.stdout.readline().rstrip("\n")
        head='{"jsonrpc":"2.0","id":%d,"result":'%rpc.seq
        assert line.startswith(head) and line.endswith("}"),line[:300]
        return line[len(head):-1]
    try:
        meta={"initialize":f("initialize",**init())}
        rpc.call("notifications/initialized")
        for method in ["tools/list","skills/list","prompts/list","resources/list","resources/templates/list"]:
            meta[method]=f(method)
        meta["documents"]={}
        for resource in json.loads(meta["resources/list"])["resources"]:
            uri=resource["uri"]
            meta["documents"][uri]=f("resources/read",uri=uri)
        meta["skills"]={}
        for skill in json.loads(meta["skills/list"])["skills"]:
            meta["skills"][skill["uri"]]=f("skills/get",uri=skill["uri"])
        meta["prompts"]={}
        for prompt in json.loads(meta["prompts/list"])["prompts"]:
            key=prompt["arguments"][0]["name"]
            meta["prompts"][prompt["name"]]=f("prompts/get",name=prompt["name"],arguments={key:"__MCP_AGENT_ARGUMENT__"})
        return meta
    finally:
        rpc.close()


if __name__=="__main__":
    specs=(Path(__file__).parent.parent.parent/"cli/pkg/mcpserver/tools_alerting_configuration.go").read_text()
    catalog={"operations":{name:pair for pair,name in re.findall(r'"([a-z/-]+)":\s+\{"([a-z_]+)",',specs)}}
    for mode,binary in [("read",os.environ["CLI"]),("write",os.environ["WRITE_CLI"])]:
        for host,url in [("self","http://traceway.invalid"),("cloud","https://cloud.tracewayapp.com")]:
            catalog[mode+"-"+host]=capture(binary,url)
    dest=Path(__file__).parent.parent/"cli"/"src"/"catalog.json.gz"
    data=json.dumps(catalog,ensure_ascii=False,sort_keys=True,separators=(",",":")).encode()
    assert b"twp_unused" not in data
    dest.write_bytes(gzip.compress(data,mtime=0))
