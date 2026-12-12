"""Probe every advertised leaf in an empty home against the compiled Go CLI."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

from inventory import commands


def inspect(reference, release):
    failures=[]
    checked=0
    switches=0
    with tempfile.TemporaryDirectory() as home:
        def call(binary, *args):
            result=subprocess.run([binary,*args], cwd=home, capture_output=True, timeout=5,
                         input='', text=True, env={'HOME':home,'PATH':os.environ['PATH']})
            err=result.stderr
            if err.startswith('{'):
                err=json.loads(err)
            return result.returncode,result.stdout,err

        def flags(cli, path):
            status, out, err=call(cli,*path,'--help')
            assert status==0 and not err
            return set(re.findall(r'^\s+(?:-\w, )?--([\w-]+)',out,re.M))

        def compare(*args):
            a=call(go,*args)
            b=call(rust,*args)
            if a!=b:
                failures.append((' '.join(args),str(a)[:135],str(b)[:135]))

        for name in ['traceway','traceway-write']:
            go=reference/name
            rust=release/name
            for flag in ['--version','-v','version']:
                compare(flag)
            for path in sorted(commands(go,home)):
                words=path.split()
                missing=flags(go,words)-flags(rust,words)
                if missing:
                    failures.append((path,'missing flags',sorted(missing)))
                compare(*words,'--unknown-traceway-option')
                checked+=1
                if path not in ('login','mcp','logout','version') and not path.startswith('setup '):
                    compare(*words)
            if name=='traceway':
                for path in sorted(commands(reference/'traceway-write',home)-commands(go,home)):
                    words=path.split()
                    result=call(go,*words,'--dry-test')
                    if isinstance(result[2],dict) and result[2].get('error')=='write_required':
                        compare(*words,'--dry-test')
                        switches+=1

    print(f'{checked} command paths, {switches} read-only refusals, {len(failures)} differences')
    for diff in failures:
        print(*diff,sep=' | ')
    if failures:
        raise SystemExit(1)


if __name__=='__main__':
    inspect(*(Path(s).resolve() for s in sys.argv[1:]))
