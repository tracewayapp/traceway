"""Use an unreachable loopback proxy and read the queued verification in the isolated test DB."""
import re
import socket
import sqlite3
import unittest
from server import fresh


class Sms(unittest.TestCase):
    def test_verification(self):
        proxy = self.enterContext(socket.socket())
        proxy.bind(('127.0.0.1',0))
        c = self.enterContext(fresh(TWILIO_ACCOUNT_SID='test',TWILIO_AUTH_TOKEN='test',
                                    TWILIO_FROM_NUMBER='+12025550129',
                                    HTTPS_PROXY=f'http://127.0.0.1:{proxy.getsockname()[1]}'))
        c.register()
        self.assertTrue(c.call('GET','contact-methods')['smsEnabled'])
        def sms(phone):
            return dict(methodType='sms',config=dict(phoneNumber=phone))
        c.call('POST','contact-methods',sms('abc'),status=422)
        m = c.call('POST','contact-methods',sms('+12025550123'),status=201)
        self.assertFalse(m['verified'])
        self.assertNotIn('verificationCodeHash',m)
        path = 'contact-methods/'+str(m['id'])
        c.call('POST',path+'/test',status=422)
        def verify(code,status=422):
            return c.call('POST',path+'/verify',dict(code=code),status=status)
        for _ in range(5):
            self.assertIn('not correct',verify('wrong')['error'])
        self.assertIn('Too many',verify('wrong')['error'])
        c.call('POST',path+'/resend-code')
        db = sqlite3.connect(c.directory/'traceway.db')
        self.addCleanup(db.close)
        body, = db.execute("SELECT message FROM notification_outbox WHERE kind='verification' ORDER BY id DESC LIMIT 1").fetchone()
        code = re.search(r'code is (\d{6})',str(body))[1]
        self.assertEqual(verify(' '+code+' ',200),dict(verified=True))
        self.assertTrue(c.call('GET','contact-methods')['methods'][0]['verified'])
        c.call('POST',path+'/resend-code',status=422)
        self.assertFalse(c.call('PUT',path,sms('+12025550124'))['verified'])
        c.call('DELETE',path)

    def test_disabled(self):
        c = self.enterContext(fresh())
        c.register()
        self.assertFalse(c.call('GET','contact-methods')['smsEnabled'])
        self.assertIn('Twilio',c.call('POST','contact-methods',dict(methodType='sms',
                      config=dict(phoneNumber='+12025550123')),status=422)['error'])


if __name__ == '__main__':
    unittest.main()
