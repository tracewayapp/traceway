"""Compare Go and Rust instant and range evaluation on identical gauge and counter data."""
from contextlib import contextmanager, nullcontext
import json
import math
from pathlib import Path
import secrets
import tempfile
from urllib.parse import urlencode

from server import AT, metrics, serve


def examples():
    for name in """abs absent acos acosh asin asinh atan atanh ceil cos cosh days_in_month
                   day_of_month day_of_week day_of_year deg exp floor histogram_avg histogram_count
                   histogram_sum histogram_stddev histogram_stdvar hour ln log10 log2 minute month
                   rad round scalar sgn sin sinh sort sort_desc sqrt tan tanh timestamp year""".split():
        yield f"{name}(temp)"
    for name in """absent_over_time avg_over_time changes count_over_time delta deriv first_over_time
                   idelta increase irate last_over_time max_over_time min_over_time present_over_time
                   rate resets stddev_over_time stdvar_over_time sum_over_time""".split():
        yield f"{name}(temp[5s])"
    for name in "increase rate irate idelta delta changes resets deriv sum_over_time".split():
        yield f"{name}(requests[5s])"
    for name in "sum avg min max count group stddev stdvar".split():
        yield f"{name} without(room) (temp)"
    for mode in ("anchored","smoothed"):
        for period in ("1s","5s"):
            for name in ("rate","increase","delta","changes","resets","sum_over_time"):
                yield f"{name}(requests[{period}] {mode} offset 500ms)"
        yield f"temp[2s] offset 500ms {mode}"
        yield f"rate(temp[1s] {mode})+rate(requests[2s])"
        yield f"sum(rate(temp[1s] {mode}))"
        yield f"temp[1s] {mode} offset -1m"
    for op in "+ - * / % ^ atan2 == != > >= < <= and or unless".split():
        yield f"temp {op} temp"
    yield from [
        "pi()", "time()", "vector(5)", "clamp(temp,0,1)", "clamp_min(temp,1)", "clamp_max(temp,1)",
        "histogram_quantile(0.9,temp)", "histogram_fraction(0,1,temp)", "predict_linear(temp[5s],10)",
        "quantile_over_time(0.5,temp[5s])", 'label_join(temp,"id","-","room","server_name")',
        'label_replace(temp,"to","$1","room","(.*)")', 'count_values("v",temp)',
        "topk(1,temp)", "bottomk(1,temp)", "quantile(0.5,temp)", "absent(missing{room=\"A\"})",
        "sum(rate(temp[1m]))", "temp @ start()", "temp @ end()", "temp offset -1s",
        "max_over_time((-temp)[4s:1s])", "sum_over_time((temp offset 1s)[3s:1s])",
        "temp > bool 0", "scalar(temp)+1", "sum(temp) + ignoring(room) group_left() vector(2)",
        "sum by(room)(temp) > bool on(room) avg by(room)(temp)",
        "first_over_time(temp[3s] offset 1s)", "round(temp,0.01)", "timestamp((temp))",
        "temp[3s]", '"hello"', "min_over_time((temp)[2s:1s])", "absent_over_time(missing[1m])",
        "min(vector(0/0))", "max(vector(0/0))", "sqrt(vector(-1))", "sgn(vector(0/0))",
        "vector(-1)^0.5", "sum(vector(+Inf))", "vector(1)/0", "round(vector(-1.5))",
        "temp offset 1d", "temp[1s] offset 1m", "vector(2) == bool 2",
        "first_over_time(temp[1s])", "clamp(temp,3,2)", "quantile(-1,temp)", "quantile(2,temp)",
        "mad_over_time(temp[5s])", "ts_of_last_over_time(temp[3s])", "ts_of_min_over_time(temp[3s])",
        "double_exponential_smoothing(temp[5s],0.1,0.2)", "info(temp)", "sort_by_label(temp,\"room\")",
        "limitk(1,temp)", "limit_ratio(0.1,temp)", "temp + fill(0) missing", "temp[5s] anchored",
        "temp[5s] smoothed", "rate(temp[5s] anchored)", "sum(temp offset -2s)",
        "start()", "end()", "step()", "range()", "time() > bool 0", "vector(time())",
        "sum_over_time((temp[5s]))", "temp[3s:1s]", "time()-timestamp(temp)", "count_over_time(temp[30s])",
    ]


def compare(a,b):
    if a==b:
        return True
    if isinstance(a,dict) and isinstance(b,dict):
        return a.keys()==b.keys() and all(compare(a[k],b[k]) for k in a)
    if isinstance(a,list) and isinstance(b,list):
        return len(a)==len(b) and all(compare(x,y) for x,y in zip(a,b))
    if isinstance(a,str) and isinstance(b,str):
        try:
            return math.isclose(float(a),float(b),rel_tol=1e-12,abs_tol=1e-14)
        except ValueError:
            pass
    return False


@contextmanager
def seeded(binary,pgch=False):
    from storage import databases
    with (databases() if pgch else nullcontext({})) as settings, tempfile.TemporaryDirectory() as folder, \
            serve(binary,Path(folder),secrets.token_hex(32),settings=settings) as c:
        c.register()
        c.call("POST","otel/v1/metrics",metrics(),token=c.ingest)
        body=metrics()
        series=body["resourceMetrics"][0]["scopeMetrics"][0]["metrics"][0]
        series.update(name="requests",unit="1",sum=dict(isMonotonic=True,aggregationTemporality=2,**series.pop("gauge")))
        for i,row in enumerate(series["sum"]["dataPoints"]):
            row["asDouble"]=[10,20,2][i]
        c.call("POST","otel/v1/metrics",body,token=c.ingest)
        yield c


def evaluate(c,endpoint,expr):
    query=urlencode(dict(query=expr,time=AT+2,start=AT,end=AT+3,step=1))
    path=f"/api/prometheus/{c.project}/api/v1/{endpoint}?{query}"
    c.conn.request("GET",path,headers={"Authorization":"Bearer "+c.token})
    response=c.conn.getresponse()
    payload=json.loads(response.read())
    return [response.status,payload.get("data",payload.get("errorType"))]


def run(go,rust,pgch=False):
    tests=0
    failed=0
    with seeded(go,pgch) as reference, seeded(rust,pgch) as candidate:
        for expr in examples():
            for endpoint in ["query","query_range"]:
                a,b=[evaluate(c,endpoint,expr) for c in [reference,candidate]]
                tests+=1
                if not compare(a,b):
                    failed+=1
                    print(endpoint,expr,str(a)[:180],str(b)[:180])
    print(f"{tests} PromQL evaluations, {failed} differences")
    if failed:
        raise SystemExit(1)


if __name__=="__main__":
    import argparse
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pgch",action="store_true",help="start two independent PostgreSQL and ClickHouse pairs")
    parser.add_argument("go")
    parser.add_argument("rust")
    run(**vars(parser.parse_args()))
