"""Compare Go LogQL against the Rust API on the same OTLP log stream."""
import json
import sys
from urllib.parse import urlencode

from prom_compare import seeded, compare
from server import AT, logs


def queries():
    stream = '{service_name="orders"}'
    for stage in ('', ' |= "Order 2"', ' != "Order 2"', ' |~ "Order (1|2)"', ' !~ "Order (1|2)"',
                  ' | region="South"', ' | ms>=1', ' | ms < 2', ' | ms!="0"',
                  ' | regexp "Order (?P<num>[0-9]+)" | num="2"', ' | pattern "Order <num>" | num="1"',
                  ' | line_format "{{.region | upper}} {{__line__}}"', ' | logfmt | ms = "2"',
                  ' | keep region', ' | drop region', ' | json | __error__!=""',
                  ' | logfmt --keep-empty', ' | label_format region="{{.region}}x", lvl=detected_level',
                  ' | regexp "Order (?P<ms>[0-9])"', ' | json | drop __error__, __error_details__'):
        yield "query_range", stream+stage
    for expr in ('count_over_time(@[1m])', 'sum by (detected_level) (count_over_time(@[1m]))',
                 'sum by (region) (count_over_time(@[1m]))', 'sum by (region) (sum_over_time(@ | unwrap ms [1m]))',
                 'max(count_over_time(@ | label_format area=region [1m]))',
                 'avg_over_time(@ | unwrap ms [1m]) by (region)',
                 'sum by (region, detected_level) (bytes_over_time(@ |= "Order" [2s]))',
                 'sum by (service_name) (rate(@ != "Order 1" [3s]))',
                 'stddev_over_time(@ | unwrap ms [1m]) by (service_name)',
                 'first_over_time(@ | unwrap ms [1m]) by (region)',
                 'last_over_time(@ | unwrap ms | ms > 0 [1m]) by (region)',
                 'sum(count_over_time(@[2s] offset -1s))',
                 'sum by (severity_number) (count_over_time(@[1m]))',
                 'vector(1) + sum(count_over_time(@[1m]))'):
        for endpoint in ('query','query_range'):
            yield endpoint,expr.replace('@',stream)
    for expr in ('count_over_time(@[1m])', 'bytes_rate(@[1m])','bytes_over_time(@[1m])','rate(@[1m])',
                 'count_over_time(@[2s])', 'count_over_time(@[1m] offset 1s)',
                 'count_over_time(@ |= "Order 2" [1m])', 'count_over_time(@ | ms>0 [1m])',
                 'absent_over_time(@ |= "missing" [1m])','rate(@ | unwrap ms [1m])',
                 'sum_over_time(@ | unwrap ms [1m])','avg_over_time(@ | unwrap ms [1m])',
                 'max_over_time(@ | unwrap ms [1m])','min_over_time(@ | unwrap ms [1m])',
                 'quantile_over_time(0.5,@ | unwrap ms [1m])'):
        for fn in ('sum','sum by(service_name)','max','count'):
            for endpoint in ('query','query_range'):
                yield endpoint, fn+'('+expr.replace('@',stream)+')'


def query(c,endpoint,expr):
    args=urlencode(dict(query=expr,time=AT+2,start=AT,end=AT+3,step=1))
    path=f"/api/loki/{c.project}/loki/api/v1/{endpoint}?{args}"
    c.conn.request("GET",path,headers={"Authorization":"Bearer "+c.token})
    response=c.conn.getresponse()
    raw=response.read()
    if response.status!=200:
        return [response.status]
    data=json.loads(raw)["data"]
    # The Go evaluator iterates sampleGroups, a map. Only unordered
    # aggregate vectors in this corpus can vary across identical requests.
    if data["resultType"]=="vector":
        data["result"].sort(key=lambda row: sorted(row["metric"].items()))
    return [response.status,data["resultType"],data["result"]]


def run(go,rust,pgch=False):
    mismatches=0
    accepted=0
    with seeded(go) as a, seeded(rust,pgch) as b:
        for c in (a,b):
            c.call("POST","otel/v1/logs",logs(3),token=c.ingest)
        for i,(endpoint,expr) in enumerate(queries(),1):
            left,right=[query(c,endpoint,expr) for c in (a,b)]
            accepted+=left[0]==200
            if not compare(left,right):
                print(endpoint,expr,str(left)[:300],str(right)[:300])
                mismatches+=1
    print(f"{i} LogQL evaluations, {accepted} successful Go responses, {mismatches} differences")
    if mismatches or accepted!=i:
        raise SystemExit(1)


if __name__=="__main__":
    run(*sys.argv[1:3],pgch="--pgch" in sys.argv)
