"""Cross-check MCP schemas and validation failures without contacting a backend."""
from pathlib import Path
import sys
from mcp import Stdio, init


def kinds(schema):
    types=schema.get('type') or []
    return [types] if isinstance(types,str) else types


def numbers(schema,wrap=lambda args:args):
    """Every number a schema takes, however deep: its types and arguments holding a value there."""
    for name,field in schema.get('properties',{}).items():
        types=kinds(field)
        if {'integer','number'}&set(types):
            yield types,lambda v,name=name: wrap({name:v})
        if 'object' in types:
            yield from numbers(field,lambda args,name=name: wrap({name:args}))
        items=field.get('items') or {}
        if 'object' in kinds(items):
            yield from numbers(items,lambda args,name=name: wrap({name:[args]}))
        if 'integer' in kinds(items):
            yield kinds(items),lambda v,name=name: wrap({name:[v]})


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
            if not b.get('isError') or 'invalid_argument' not in b['content'][0]['text']:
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
            for tool in tools:
                for types,args in numbers(tool['inputSchema']):
                    for value in (1.0,1.5,2**63):
                        calls+=1
                        a,b=[rpc.call('tools/call',name=tool['name'],arguments=args(value)) for rpc in (go,rust)]
                        refused=['json: cannot unmarshal' in a['content'][0]['text'] or 'validating "arguments"' in a['content'][0]['text'],
                                 'invalid_argument' in b['content'][0]['text']]
                        if refused[0]!=refused[1]:
                            differences.append((tool['name'],args(value),a,b))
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
