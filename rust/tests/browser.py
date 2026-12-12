"""Run a real Chromium spec using an already installed docker/playwright harness."""
import os
from pathlib import Path
import secrets
import subprocess
import time
import unittest
from urllib.parse import urlencode

from server import fresh, PAGE


class Browser(unittest.TestCase):
    def exercise(self,mode):
        secret = secrets.token_hex(32)
        cfg = dict(SYNTHETICS_PLAYWRIGHT_DIR=os.environ['SYNTHETICS_PLAYWRIGHT_DIR'],
                   PLAYWRIGHT_BROWSERS_PATH=os.environ.get('PLAYWRIGHT_BROWSERS_PATH',str(Path.home()/'.cache/ms-playwright')),
                   SYNTHETICS_BROWSER_SANDBOX='auto')
        c = self.enterContext(fresh(**cfg,SYNTHETICS_RUNNER_SECRET=secret,SYNTHETICS_BROWSER_MODE=mode))
        c.register()
        if mode=='remote':
            env = dict(PATH=os.environ['PATH'],**cfg,TRACEWAY_RUNNER_SECRET=secret,TRACEWAY_RUNNER_NAME='fixture',
                       RUNNER_WORKERS='1',TRACEWAY_URL=f'http://127.0.0.1:{c.conn.port}')
            p = subprocess.Popen([os.environ['RUNNER']],env=env)
            self.addCleanup(p.wait,10)
            self.addCleanup(p.terminate)
        for status in ['up','down']:
            script = """
                const {test, expect} = require('@playwright/test')
                test('checkout', async ({page}) => {
                    expect(process.env.JWT_SECRET).toBeUndefined()
                    expect(process.env.TRACEWAY_RUNNER_SECRET).toBeUndefined()
                    await page.setContent('<title>Shop</title>')
                    expect(await page.title()).toBe(process.env.EXPECT)
                })
            """
            check = dict(name='Browser-'+status,checkType='browser',intervalSeconds=3600,timeoutSeconds=30,
                         failureThreshold=1,config=dict(script=script,env=dict(EXPECT='Shop' if status=='up' else 'Sale')))
            row = c.call('POST','synthetics/checks',check,scoped=True,status=201)
            path = 'synthetics/checks/'+str(row['id'])
            c.call('POST',path+'/run',{},scoped=True)
            deadline = time.time()+48
            while not (rows:=c.call('POST',path+'/results',PAGE,scoped=True)['data']):
                self.assertLess(time.time(),deadline)
                time.sleep(.25)
            row = rows[0]
            self.assertEqual(row['status'],status,row)
            if status=='down':
                self.assertIn('checkout',row['errorMessage'])
                data = c.call('GET','synthetics/screenshot?'+urlencode(dict(key=row['screenshotKey'])),scoped=True)
                self.assertTrue(data.startswith(b'\x89PNG'))

    def test_embedded(self):
        self.exercise('embedded')

    def test_remote(self):
        self.exercise('remote')


if __name__ == '__main__':
    unittest.main()
