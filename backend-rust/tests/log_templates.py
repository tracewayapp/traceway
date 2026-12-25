"""Known-answer cases from the separate LogQL branch."""
import unittest
import os
from urllib.parse import urlencode
import queries
from server import AT, logs


class Templates(unittest.TestCase):
    api = queries.Queries.api
    setUp = queries.Queries.setUp
    kind = "logql"

    def test_templates(self):
        for expression,expected in [
            ('__line__','Order 2'), ('__timestamp__ | unixEpoch',str(AT+2)),
            ('__timestamp__ | unixEpochMillis',str((AT+2)*1000)),
            ('__timestamp__ | unixEpochNanos',str((AT+2)*10**9)),
            ('.region | ToLower','south'), ('ToUpper .region','SOUTH'),
            ('Replace .region "o" "oo" 1','Soouth'), ('Trim .region "Sh"','out'),
            ('TrimLeft .region "So"','uth'), ('TrimRight .region "th"','Sou'),
            ('TrimPrefix .region "So"','uth'), ('TrimSuffix .region "th"','Sou'),
            ('TrimSpace "  a  "','a'), ('"  hi  " | trim','hi'),
            ('"one word" | title','One Word'), ('.region | trimAll "Sh"','out'),
            ('.region | trimPrefix "So"','uth'), ('.region | trimSuffix "th"','Sou'),
            ('.region | replace "o" "a"','Sauth'), ('.region | contains "ou"','true'),
            ('.region | hasPrefix "S"','true'), ('.region | hasSuffix "x"','false'),
            ('.ms | repeat 3','222'), ('trunc -2 .region','th'),
            ('substr 1 4 .region','out'), ('.ms | indent 2','  2'), ('.ms | nindent 2','\n  2'),
            ('alignLeft 4 .ms','2   '),('alignRight 4 .ms','   2'),
            ('.missing | default "none"','none'), ('count "o" .region','1'),
            ('regexReplaceAll "S(o)" .region "$1"','outh'),
            ('regexReplaceAllLiteral "S(o)" .region "$1"','$1uth'),
            ('printf "%s:%03d" .region (int .ms)','South:002'),
            ('__line__ | urlencode','Order+2'), ('urldecode "a+b"','a b'),
            ('.region | b64enc','U291dGg='), ('b64dec "U291dGg="','South'),
            ('int "2.7"','2'), ('float64 "2.70"','2.7'),
            ('add .ms 4','6'), ('sub 10 .ms','8'), ('mul 3 .ms','6'), ('div 7 .ms','3'),
            ('mod 7 .ms','1'), ('div .ms 0','0'), ('addf .ms 0.5','2.5'),
            ('subf .ms 0.5','1.5'), ('mulf .ms 0.5','1'), ('divf 5 .ms','2.5'),
            ('max .ms 8','8'), ('min .ms 8','2'), ('maxf .ms 2.5','2.5'), ('minf .ms 0.5','0.5'),
            ('ceil 1.1','2'), ('floor 1.9','1'), ('round -1.5','-2'),
            ('"1735689600" | unixToTime | date "2006-01-02"','2025-01-01'),
            ('toDate "2006-01-02" "2025-01-01" | unixEpoch','1735689600'),
            ('toDateInZone "2006-01-02" "America/New_York" "2025-01-01" | unixEpoch','1735707600'),
            ('if eq .ms "2"}}yes{{else}}no{{end','yes'),
        ]:
            with self.subTest(expression=expression):
                q='{service_name="orders"} | ms=2 | line_format `{{'+expression+'}}`'
                result,=self.api("query_range",q)["result"]
                self.assertEqual(result["values"][0][1],expected)

    def test_characters(self):
        v,msg='"héllño"','"a界🚀"'
        for expression,expected in [
            (f'trunc 0 {v}',''), (f'trunc 2 {v}','hé'), (f'trunc -2 {v}','ño'),
            (f'trunc 6 {v}','héllño'), (f'trunc -6 {v}','héllño'), (f'trunc -99 {v}','héllño'),
            ('trunc -1 ""',''), ('trunc -2 "hello"','lo'), ('substr 1 4 "hello"','ell'),
            (f'{msg} | trunc -2','界🚀'), (f'{msg} | substr 1 3','界🚀'),
            (f'substr 0 2 {v}','hé'), (f'substr 1 5 {v}','éllñ'), (f'substr 4 -1 {v}','ño'),
            (f'substr -1 2 {v}','hé'), (f'substr -1 -1 {v}',''), (f'substr 4 99 {v}','ño'),
            (f'substr 2 2 {v}',''), (f'substr 6 9 {v}',''), (f'substr 7 -1 {v}',''),
            (f'substr 3 2 {v}',''), (f'printf "%.2s|%5.1s" {v} {msg}','hé|    a'),
        ]:
            with self.subTest(expression=expression):
                q='{service_name="orders"} | ms=2 | line_format `{{'+expression+'}}`'
                result,=self.api("query_range",q)["result"]
                self.assertEqual(result["values"][0][1],expected)
        data=logs(1)
        count=65536//2+1
        row=data["resourceLogs"][0]["scopeLogs"][0]["logRecords"][0]
        row["timeUnixNano"]=str(int(row["timeUnixNano"])+7)
        row["body"]["stringValue"]="é"*count
        self.c.call("POST","otel/v1/logs",data,token=self.c.ingest)
        for expression in [f'__line__ | trunc -{count}',f'__line__ | substr 0 {count}']:
            with self.subTest(expression=expression):
                q='{service_name="orders"} |= "éé" | line_format `{{'+expression+'}}`'
                result,=self.api("query_range",q)["result"]
                self.assertIn("more than 65536 bytes",result["stream"]["__error_details__"])

    def test_limits(self):
        for expression,description in [('printf "%1001s" .region','over 1000'),
                                       ('repeat 1000 (repeat 1000 .region)','more than 65536 bytes')]:
            q='{service_name="orders"} | ms=2 | line_format `{{'+expression+'}}`'
            result,=self.api("query_range",q)["result"]
            self.assertEqual(result["stream"]["__error__"],"TemplateFormatErr")
            self.assertIn(description,result["stream"]["__error_details__"])
            self.assertEqual(result["values"][0][1],"Order 2")
            self.assertEqual(self.api("query_range",q+' | __error__=""')["result"],[])
        self.api("query_range",'{service_name="orders"} | line_format `{{unknown .region}}`',status=400)

    def test_boundaries(self):
        c=self.c
        data=logs(6)
        start=(AT+10)*10**9
        offsets=[0,100,500000000,1000000000,1000000100,2000000000]
        for row,t in zip(data["resourceLogs"][0]["scopeLogs"][0]["logRecords"],offsets):
            row["timeUnixNano"]=str(start+t)
        c.call("POST","otel/v1/logs",data,token=c.ingest)
        duck=(c.directory/"traceway_telemetry.duckdb").exists()
        ch="CLICKHOUSE_HTTP_URL" in os.environ.get("TEST_DATABASES","")
        for a,b,sqlite,duckdb,clickhouse in [
            (0,2000000000,"01234","01234","01234"),
            (0,1000000000,"012","012","012"),
            (100,1000000100,"123","234","123"),
            (0,0,"","",""), (0,100,"0","01","0"),
            (500000000,1000000000,"2","2","2"),
            (0,1500000000,"01234","01234","01234")]:
            with self.subTest(start=a,end=b):
                params=urlencode(dict(start=start+a,end=start+b,query='{service_name="orders"}'))
                groups=c.call("GET",f"loki/{c.project}/loki/api/v1/query_range?"+params)["data"]["result"]
                actual=sorted(v[1][-1] for g in groups for v in g["values"])
                self.assertEqual("".join(actual),clickhouse if ch else duckdb if duck else sqlite)

        wide=logs(5)
        for row,t in zip(wide["resourceLogs"][0]["scopeLogs"][0]["logRecords"],[0,299,300,1500,1799]):
            row["timeUnixNano"]=str((AT-1800+t)*10**9)
            row["body"]["stringValue"]="Window "+str(t)
        c.call("POST","otel/v1/logs",wide,token=c.ingest)
        for direction,expected in [("forward",[0,299,300,1500]),("backward",[1799,1500,300,299])]:
            params=urlencode(dict(start=AT-1800,end=AT,direction=direction,limit=4,
                                  query='{service_name="orders"} |= "Window"'))
            groups=c.call("GET",f"loki/{c.project}/loki/api/v1/query_range?"+params)["data"]["result"]
            actual=sorted(int(v[1].split()[1]) for g in groups for v in g["values"])
            self.assertEqual(actual,sorted(expected))

    def test_parsers(self):
        data=logs(3)
        rows=data['resourceLogs'][0]['scopeLogs'][0]['logRecords']
        for row,body in zip(rows,['{"obj":{"ids":["checkout"]},"_entry":"ok","field":"api"}',
                                 'took=25ms size=2KiB msg="work done"', '\x1b[31mred\x1b[0m']):
            row["timeUnixNano"]=str(int(row["timeUnixNano"])-100000000 if body.startswith("\x1b") else int(row["timeUnixNano"])+100)
            row["body"]["stringValue"]=body
        self.c.call('POST','otel/v1/logs',data,token=self.c.ingest)
        for stage,expected in [
            ('|= "_entry" | unpack | line_format "{{.field}} {{__line__}}"','api ok'),
            ('|= "_entry" | json first="obj.ids[0]" | line_format "{{.first}}"','checkout'),
            ('|= "took=" | logfmt elapsed="took",msg | line_format "{{.elapsed}} {{.msg}}"','25ms work done'),
            ('|= "took=" | logfmt | took > 20ms and size >= 2KiB | line_format "{{.msg}}"','work done'),
            ('|= "red" | decolorize','red'),
            ('|= "none" or "Order 2"','Order 2'),
            ('| ms=2 and region="South" |~ "Order"','Order 2'),
        ]:
            with self.subTest(stage=stage):
                q='{service_name="orders"} '+stage
                result,=self.api("query_range",q)["result"]
                self.assertEqual(result["values"][0][1],expected)
        for expr,expected in [('duration(took)','0.025'),('bytes(size)','2048')]:
            query='sum(sum_over_time({service_name="orders"} |= "took=" | logfmt | unwrap '+expr+' [1m]))'
            self.assertEqual(self.api("query",query)["result"][0]["value"][1],expected)


if __name__=="__main__":
    unittest.main()
