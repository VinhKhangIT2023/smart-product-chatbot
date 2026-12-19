"""Synthetic receipt boundaries only: no callback, HTTP, credentials or model."""
from copy import deepcopy
from pathlib import Path
import json
import tempfile
import unittest
from unittest.mock import patch
from aiu04.guard import GuardError
from aiu07 import callback_evidence as cb


class CallbackEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.root=Path(self.temp.name);webroot=self.root/'web-platform'
        for name in cb.SCRIPTS:
            p=webroot/'scripts'/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_text('fixture')
        self.policy=dict(schema='aiu07-demo-callback-v1',maximum_recoveries=3,
                         source_pins={n:cb.auth.sha(webroot/'scripts'/n) for n in cb.SCRIPTS})
        self.approval=dict(callback_policy=self.policy)
        self.web=dict(pid=111,manifest_sha256='fixture-session',sha256='fixture-jar')
        self.run_id='da2bd1d2-7f16-4cff-b62c-1463a5ee9441'
        self.base=webroot/'tmp/payment-callback';self.run=self.base/self.run_id
        self.run.mkdir(parents=True)
        self.supervisor=dict(run_id=self.run_id,pid=222,web_pid=111,started_utc='fixture',
                             script_sha256=self.policy['source_pins']['run-payment-callback-local.ps1'])
        self.state=dict(state='RUNNING_OWNED_PAIR',pair_receipt='callback-process-managed0.json',bridge_pid=333,agent_pid=444)
        routes={'/admin/users':404,'/auth/login':404,'/api/admin/media/test':404,
                '/payments/vnpay/return':200,'/payments/vnpay/ipn':200}
        self.pair=dict(supervisor_pid=222,bridge_pid=333,agent_pid=444,bridge_start_utc='fixture',agent_start_utc='fixture',
            bridge_script_sha256=self.policy['source_pins']['callback_bridge.py'],
            agent_exe_sha256='d339bcbd0713233337e860163f5249eea679cf26750a5700510dbc241d201748',
            lifetime='OWNED_WEB_SESSION',web8080_public=False,inspection_enabled=False,raw_logging_enabled=False,
            local_checks=routes,https_public_checks=deepcopy(routes))
        realsha=cb.auth.sha
        def sha(path):
            return self.pair['agent_exe_sha256'] if Path(path).name=='ngrok.exe' else realsha(path)
        for obj,name,value in ((cb.auth,'PRODUCT',self.root),(cb.auth,'process_time',lambda _:123),
                               (cb.auth,'iso_process_time',lambda _:123),(cb.auth,'python_processes',lambda:{333:222}),
                               (cb.auth,'sha',sha)):
            p=patch.object(obj,name,value);p.start();self.addCleanup(p.stop)
        self.save()

    def save(self):
        for path,value in ((self.base/'current.json',self.supervisor),(self.run/'supervisor.json',self.supervisor),
                           (self.run/'web.json',self.web),(self.run/'status.json',self.state),
                           (self.run/'callback-process-managed0.json',self.pair)):
            path.write_text(json.dumps(value),encoding='utf-8')

    def verify(self):return cb.callback_callers(self.approval,self.web,require_running=True)

    def test_activation_checks_policy_without_requiring_a_future_pid(self):
        self.assertEqual(set(),cb.callback_callers(self.approval,None,require_running=False))

    def test_exact_owned_ready_pair_is_the_only_added_python(self):
        self.assertEqual({333},self.verify())

    def test_other_web_or_jar_or_session_is_rejected(self):
        for name,value in (('pid',999),('sha256','other-jar'),('manifest_sha256','other-session')):
            changed=dict(self.web,**{name:value})
            with self.subTest(name=name),self.assertRaises(GuardError):
                cb.callback_callers(self.approval,changed,require_running=True)

    def test_source_drift_and_extra_policy_authority_are_rejected(self):
        self.policy['maximum_recoveries']=4
        with self.assertRaises(GuardError):self.verify()
        self.policy['maximum_recoveries']=3
        (self.root/'web-platform/scripts/callback_bridge.py').write_text('changed')
        with self.assertRaises(GuardError):self.verify()

    def test_reused_pid_or_foreign_parent_is_rejected(self):
        for name,value in (('process_time',lambda _:456),('python_processes',lambda:{333:999})):
            with patch.object(cb.auth,name,value),self.assertRaises(GuardError):self.verify()

    def test_stop_or_pending_or_unbounded_receipt_is_rejected(self):
        for value in ('STARTING','STOPPED'):
            self.state['state']=value;self.save()
            with self.assertRaises(GuardError):self.verify()
        self.state['state']='RUNNING_OWNED_PAIR';self.save()
        (self.run/'stop.requested').touch()
        with self.assertRaises(GuardError):self.verify()

    def test_public_route_and_inspection_cannot_expand(self):
        for field,value in (('web8080_public',True),('inspection_enabled',True),('lifetime','ALWAYS_ON')):
            original=self.pair[field];self.pair[field]=value;self.save()
            with self.subTest(field=field),self.assertRaises(GuardError):self.verify()
            self.pair[field]=original
        self.pair['https_public_checks']['/admin/users']=200;self.save()
        with self.assertRaises(GuardError):self.verify()
