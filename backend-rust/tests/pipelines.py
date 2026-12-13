"""LogQL comparisons for the separate logql server."""
import unittest
import queries
from server import AT


class Pipelines(unittest.TestCase):
    api = queries.Queries.api
    setUp = queries.Queries.setUp
    kind = 'logql'
    stream = '{service_name="orders"}'

    def test_stages(self):
        for stages,body in [
            ('| pattern "Order <num>" | num="2"', 'Order 2'),
            ('|> "Order <_>" | ms=2','Order 2'),
            ('| ms=2 | line_format "{{.region | upper}} {{__line__}}"','SOUTH Order 2'),
            ('| ms=2 | line_format `{{ lower .region }}`', 'south'),
            ('|= `Order 2` | label_format text="{{.region}}-{{.ms}}" | line_format "{{.text}}"','South-2')]:
            with self.subTest(stages=stages):
                row,=self.api('query_range',self.stream+' '+stages)['result']
                self.assertEqual(row['values'],[[str((AT+2)*10**9),body]])
        row,=self.api('query_range',self.stream+' | label_format place=region | keep place,service_name')['result']
        self.assertEqual(row['stream'],dict(place='South',service_name='orders'))
        self.assertEqual(len(row['values']),3)
        for row in self.api('query_range',self.stream+' | drop ms,region')['result']:
            self.assertTrue({'ms','region'}.isdisjoint(row['stream']))

    def test_aggregate(self):
        for q,value in [('sum(bytes_over_time(@[1m]))','21'),('sum(bytes_rate(@[1m]))','0.35'),
                        ('sum(count_over_time(@[1m])) / sum(count_over_time(@ |= "Order 2" [1m]))','3'),
                        ('sum(rate(@ | unwrap ms [1m]))','0.05'),
                        ('sum(count_over_time(@[1m] offset 1s))','2'),
                        ('sum(count_over_time(@ | keep region [1m]))','3')]:
            with self.subTest(q=q):
                rows=self.api('query',q.replace('@',self.stream))['result']
                self.assertEqual(rows,[dict(metric={},value=[AT+2,value])])
        for q,value in [('sum_over_time(@ | unwrap ms [1m]) by (service_name)','3'),
                        ('absent_over_time(@ |= "X" [1m])','1')]:
            self.assertEqual(self.api('query',q.replace('@',self.stream))['result'],
                             [dict(metric=dict(service_name='orders'),value=[AT+2,value])])


if __name__ == '__main__':
    unittest.main()
