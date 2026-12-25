"""PromQL functions, label preservation, subqueries and root result types."""
import unittest
import queries
from server import AT, iso, metrics


class Expressions(unittest.TestCase):
    api = queries.Queries.api
    setUp = queries.Queries.setUp
    kind = 'promql'

    def test_functions(self):
        tags = dict(room='A',server_name='orders')
        labels = dict(__name__='temp',**tags)
        for q,metric,val in [
            ('topk(1,temp)',labels,'2'),('bottomk(1,temp)',labels,'2'),
            ('quantile by(room)(0.5,temp)',{'room':'A'},'2'),
            ('count_values("degree",temp)',{'degree':'2'},'1'),
            ('deriv(temp[4s])',tags,'1'), ('predict_linear(temp[5s],6)',tags,'8'),
            ('round(temp,3)',tags,'3'),('last_over_time(temp[4s])',labels,'2'),
            ('absent(temp{room="B"})',dict(room='B'),'1'),
            ('absent_over_time(missing{room="C"}[1m])',dict(room='C'),'1'),
            ('label_replace(temp,"host","$1","room","(.*)")',dict(host='A',**labels),'2'),
            ('label_join(temp,"host","-","room","server_name")',dict(host='A-orders',**labels),'2'),
            ('timestamp(temp offset 1s)',tags,str(AT+1)),
            ('day_of_month(vector(0))',{},'1'),('minute()',{},str((AT+2)//60%60)),
            ('sgn(-temp)',tags,'-1'),('sort(temp)',labels,'2'),
            ('asin(vector(0))',{},'0'),('-temp',tags,'-2'),
            ('sum_over_time((temp+1)[3s:1s])',tags,'6'),
            ('sum_over_time((temp offset 1s)[3s:1s])',tags,'1')]:
            with self.subTest(q=q):
                self.assertEqual(self.api('query',q)['result'],[dict(metric=metric,value=[AT+2,val])])
        self.assertEqual(self.api('query','temp[5s]'),dict(resultType='matrix',
            result=[dict(metric=labels,values=[[AT,'0'],[AT+1,'1'],[AT+2,'2']])]))
        self.assertEqual(self.api('query','"hello"'),dict(resultType='string',result=[AT+2,'hello']))
        self.assertEqual(self.api('query','pi()'),dict(resultType='scalar',result=[AT+2,'3.141592653589793']))
        self.assertEqual(self.api('query','absent(temp)')['result'],[])
        self.assertEqual(self.api('query','absent_over_time(temp[1m])')['result'],[])
        self.assertEqual(self.api('query_range','sum_over_time((temp+1)[2s:1s])')['result'][0]['values'],
                         [[AT,'1'],[AT+1,'3'],[AT+2,'5'],[AT+3,'6']])

    def test_ranking(self):
        body = metrics()
        points = body['resourceMetrics'][0]['scopeMetrics'][0]['metrics'][0]['gauge']['dataPoints']
        for point in points:
            point['attributes'][0]['value']['stringValue']='B'
            point['asDouble'] += 2
        self.c.call('POST','otel/v1/metrics',body,token=self.c.ingest)
        for q,order in [('sort(temp)','AB'),('sort_desc(temp)','BA'),('topk(2,temp)','BA'),
                        ('topk(1,temp)','B'),('bottomk(1,temp)','A')]:
            with self.subTest(q=q):
                self.assertEqual(''.join(i['metric']['room'] for i in self.api('query',q)['result']),order)
        self.assertEqual(self.api('query','quantile(0.25,temp)')['result'][0]['value'][1],'2.5')

    def test_refusals(self):
        """What the parser cannot read is the fault of the query."""
        for query in ['up[x]', 'up[1x]', 'rate(up[5mx])', 'up offset 1x', 'up[5m:x]', 'up[max]', 'up offset -2X',
                      '{a=~".*"}', '{a=~""}', '{a=~"x|"}', '{a!~"x"}', '{}', '{a=""}']:
            with self.subTest(query=query):
                self.api('query', query, status=400)
                item = dict(type='promql', query=query, aggregation='avg')
                self.c.call('POST', 'metrics/query', dict(queries=[item], intervalMinutes=1, **{
                    'from': iso(AT), 'to': iso(AT+60)}), scoped=True, status=422)
        for query in ['{room!~""}', '{room=~".+"}', '{room!~".*", __name__=~"t.*"}', 'temp{room=~".*"}', 'temp offset 0x1']:
            with self.subTest(query=query):
                self.api('query', query)


if __name__ == '__main__':
    unittest.main()
