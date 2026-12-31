import unittest
from server import fresh


class ImportPreview(unittest.TestCase):
    def test_preview(self):
        c = self.enterContext(fresh(EMAIL_PREVIEW_ENABLED='true'))
        index = c.call('GET','email-preview')
        self.assertIn(b'Email previews',index)
        for template in ['test','alert','ai_flagged','check_down','check_recovered','new_error',
                         'error_regression','page','invitation','password_reset']:
            path = 'email-preview/'+template
            self.assertIn(path.encode(),index)
            self.assertIn(b'Traceway',c.call('GET',path))
            self.assertTrue(c.call('GET',path+'?format=text').startswith(b'Subject: '))
        c.call('GET','email-preview/unknown',status=404)

    def test_grafana(self):
        c = self.enterContext(fresh())
        c.register()
        def upload(panels,status=201):
            return c.call('POST','dashboards/import/grafana',dict(grafana=dict(dashboard=dict(
                title='Infra',panels=panels))),scoped=True,status=status)
        panels = [dict(type='row',panels=[
            dict(type='timeseries',title='CPU',gridPos=dict(w=16,h=10),fieldConfig=dict(defaults=dict(unit='percent')),
                 targets=[dict(expr='rate(cpu{env="test,1",host=~"$server"}[$__rate_interval])',legendFormat='busy'),
                          dict(expr='hide',hide=True)]),
            dict(type='gauge',title='Memory',targets=[dict(expr='mem[5m]')]),
            dict(type='text',title='Notes')])]
        result = upload(panels)
        self.assertIn('Dropped',result['warnings'][0])
        self.assertTrue(any('unsupported' in w for w in result['warnings']))
        item = result['dashboard']
        self.assertEqual(item['name'],'Infra')
        board = c.call('GET','dashboards/'+str(item['id']),scoped=True)
        chart, gauge = board['widgets']
        self.assertEqual(chart['config'],dict(unit='%',size='md',colSpan=3,sources=[
            dict(type='promql',query='rate(cpu{env="test,1"}[$__rate_interval])',label='busy')]))
        self.assertEqual(gauge['config']['sources'],[dict(type='metric',name='mem',aggregation='last')])
        self.assertEqual(upload(panels)['dashboard']['name'],'Infra (imported)')
        upload([],422)

    def test_a_panel_that_cannot_be_read_costs_a_warning(self):
        c = self.enterContext(fresh())
        c.register()
        panels = [dict(type='timeseries', title=title, targets=[dict(expr=expr)])
                  for title, expr in [('Broken', 'rate(up[[[max_interval]]])'), ('Fine', 'rate(up{job!~""}[5m])')]]
        result = c.call('POST', 'dashboards/import/grafana', dict(grafana=dict(title='Old', panels=panels)),
                        scoped=True, status=201)
        self.assertTrue(result['warnings'])
        board = c.call('GET', f"dashboards/{result['dashboard']['id']}", scoped=True)
        self.assertIn('rate(up{job!~""}[5m])', str(board['widgets']))


if __name__ == '__main__':
    unittest.main()
