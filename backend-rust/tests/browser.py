"""Run a real Chromium spec using an already installed docker/playwright harness."""
from contextlib import closing
import os
from pathlib import Path
import secrets
import signal
import socket
import sqlite3
import subprocess
import tempfile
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


class Stop(unittest.TestCase):
    """A stand-in for Playwright that never ends, so this needs Node and no browser."""

    def test_no_script_outlives_its_process(self):
        for mode in ['remote', 'embedded']:
            with self.subTest(mode=mode):
                self.stop(mode)

    def stop(self, mode):
        harness = Path(self.enterContext(tempfile.TemporaryDirectory()))
        cli = harness/'node_modules/@playwright/test/cli.js'
        cli.parent.mkdir(parents=True)
        cli.write_text("require('fs').writeFileSync(process.env.STARTED, String(process.pid)); setInterval(() => {}, 1000)")
        started = harness/'started'
        secret = secrets.token_hex(32)
        cfg = dict(SYNTHETICS_PLAYWRIGHT_DIR=str(harness), SYNTHETICS_BROWSER_SANDBOX='off')
        c = self.enterContext(fresh(**cfg, SYNTHETICS_RUNNER_SECRET=secret, SYNTHETICS_BROWSER_MODE=mode))
        c.register()
        process = c.process
        if mode == 'remote':
            # Never answers, so the runner lives on for seconds after the signal.
            silent = self.enterContext(socket.create_server(('127.0.0.1', 0)))
            process = subprocess.Popen([os.environ['RUNNER']], env=dict(
                PATH=os.environ['PATH'], **cfg, TRACEWAY_RUNNER_SECRET=secret, TRACEWAY_RUNNER_NAME='fixture',
                TRACEWAY_RUNNER_MONITORING=f'token@http://127.0.0.1:{silent.getsockname()[1]}',
                TRACEWAY_URL=f'http://127.0.0.1:{c.conn.port}'))
            self.addCleanup(process.wait, 10)
            self.addCleanup(process.kill)
        check = dict(name='Endless', checkType='browser', intervalSeconds=3600, timeoutSeconds=60, failureThreshold=1,
                     config=dict(script='//', env=dict(STARTED=str(started))))
        path = 'synthetics/checks/'+str(c.call('POST', 'synthetics/checks', check, scoped=True, status=201)['id'])
        c.call('POST', path+'/run', {}, scoped=True)
        deadline = time.time()+30
        while not (started.exists() and started.read_text()):
            self.assertLess(time.time(), deadline)
            time.sleep(.05)
        if mode == 'remote':
            self.assertEqual(c.call('POST', path+'/results', PAGE, scoped=True)['data'], [])
        # A run that nobody has started yet.
        second = 'synthetics/checks/'+str(c.call('POST', 'synthetics/checks', check, scoped=True, status=201)['id'])
        process.send_signal(signal.SIGTERM)
        if mode == 'remote':
            c.call('POST', second+'/run', {}, scoped=True)
        self.assertEqual(process.wait(20), -signal.SIGTERM)
        self.assertFalse(Path('/proc', started.read_text()).exists())
        self.assertEqual(list((harness/'.runs').iterdir()), [])
        if mode == 'remote':
            # A script that was stopped says nothing about the site.
            self.assertEqual(c.call('POST', path+'/results', PAGE, scoped=True)['data'], [])
            with closing(sqlite3.connect(c.directory/'traceway.db')) as db:
                runs = db.execute('SELECT status FROM check_runs WHERE check_id=?', [second.rsplit('/')[-1]]).fetchall()
            self.assertEqual(runs, [('queued',)], 'a runner that stops takes no more work')


if __name__ == '__main__':
    unittest.main()
