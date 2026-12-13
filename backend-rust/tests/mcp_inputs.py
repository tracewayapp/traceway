"""Cross-check MCP schemas and validation failures without contacting a backend."""
from pathlib import Path
import sys
from mcp import Stdio, init


def check(reference,release):
    differences=[]
    calls=0
    count=0
    for name in ['traceway','traceway-write']:
        go,rust=[Stdio(str(base/name),'http://127.0.0.1:1','twp_unused','') for base in (reference,release)]
        def compare(tool,args):
            nonlocal calls
            calls+=1
            a,b=[rpc.call('tools/call',name=tool,arguments=args) for rpc in (go,rust)]
            assert a.get('isError'),(tool,a)
            if a!=b:
                differences.append((tool,args,a,b))
        try:
            for rpc in (go,rust):
                rpc.call('initialize',**init())
                rpc.call('notifications/initialized')
            tools=go.call('tools/list')['tools']
            assert tools==rust.call('tools/list')['tools']
            count+=len(tools)
            for tool in tools:
                key=tool['name']
                schema=tool['inputSchema']
                compare(key,{'unexpected_argument':True})
                if schema.get('required'):
                    compare(key,{})
                for k,v in schema.get('properties',{}).items():
                    compare(key,{k:True if 'boolean' not in v['type'] else 2})
                    for limit,delta in [('minimum',-1),('maximum',1)]:
                        if limit in v:
                            compare(key,{k:v[limit]+delta})
            for data in [[1],[{'unexpected_argument':True}],[{'name':True}]]:
                compare('query_metrics',{'queries':data})
        finally:
            go.close()
            rust.close()
    print(f'{count} tool schemas, {calls} invalid calls, {len(differences)} differences')
    for diff in differences[:6]:
        print(*diff)
    if differences:
        raise SystemExit(1)


if __name__=='__main__':
    check(*(Path(s).resolve() for s in sys.argv[1:]))
