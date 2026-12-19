"""AIU-05 admission/capability seams; all requests/providers are synthetic."""
from datetime import datetime,timezone
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
import test_aiu04_http as fixture
from aiu04.http import create_app
from aiu04.guard import CallSpec
from aiu04.shared_accounting import create_fixture


class WebBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.f=fixture.HttpTests();self.f.setUp();self.addCleanup(self.f.doCleanups)
        old=self.f.app
        # Keep the engine factory explicit. No capability field grants paid authority.
        from aiu04.engine import Engine,engine_sha
        def factory(binding):return Engine(store=self.f.store,query=self.f.q,ranker=self.f.rank,budget=self.f.budget,client=self.f.client,binding=binding,catalog_fence=lambda b:b.publication_revision==6)
        self.status=lambda:dict(engine_version='aiu04-cpu-v1',engine_sha256=engine_sha(),catalog_version=self.f.q.version,ai_revision=6,fx_snapshot_id=None,artifact_identity={'fixture':'SYNTHETIC_ONLY'},allowed_pricing_modes=['FIXED_VND'])
        self.f.app=create_app(token='t'*43,store=self.f.store,engine_factory=factory,engine_epoch='fixture-engine',config_epoch='fixture-config',catalog_status=self.status,local_admission=self.f.budget.local_admission)

    def test_admission_and_capability_are_authenticated_no_origin_and_zero_dispatch(self):
        before=hashlib.sha256(self.f.budget.path.read_bytes()).hexdigest()
        for path in ('/chat/admission','/chat/capabilities'):
            self.assertEqual(self.f.request(path,method='GET',headers={}).status_code,401)
            self.assertEqual(self.f.request(path,method='GET',headers=self.f.auth|{'Origin':'http://fixture'}).status_code,403)
            self.assertEqual(self.f.request(path,method='GET').status_code,200)
        self.assertEqual(self.f.request('/chat/admission',method='GET').json()['code'],'READY')
        self.assertEqual(before,hashlib.sha256(self.f.budget.path.read_bytes()).hexdigest());self.assertFalse(self.f.client.calls)

    def test_synthetic_reservations_and_unsafe_flag_are_not_ignored(self):
        branch,_=self.f.budget.reserve([CallSpec('extraction',synthetic_bound='0.08')])
        self.assertFalse(self.f.request('/chat/admission',method='GET').json()['available'])
        self.f.budget.release(branch)
        self.assertTrue(self.f.request('/chat/admission',method='GET').json()['available'])
        with self.f.budget._connect() as db:db.execute('UPDATE policy SET unsafe=1')
        self.assertEqual(self.f.request('/chat/admission',method='GET').json()['code'],'ACCOUNTING_UNSAFE')

    def test_shared_local_admission_includes_reserved_branch_and_old_unresolved(self):
        clock=lambda:datetime.now(timezone.utc)
        budget=create_fixture(Path(self.f.temp.name)/'shared.sqlite',clock)
        before=hashlib.sha256(budget.path.read_bytes()).hexdigest()
        self.assertEqual(budget.local_admission(),dict(available=True,code='READY'))
        self.assertEqual(before,hashlib.sha256(budget.path.read_bytes()).hexdigest())
        with budget.legacy._connect() as db:
            db.execute("INSERT INTO calls VALUES('old-outside','UNKNOWN','1.99',NULL)")
        self.assertEqual(budget.local_admission()['code'],'STANDING_BUDGET_EXHAUSTED')

    def test_shared_admission_enforces_call_slots_cooldown_unsafe_without_writes(self):
        budget=create_fixture(Path(self.f.temp.name)/'shared.sqlite',lambda:datetime.now(timezone.utc))
        with budget.legacy._connect() as db:db.execute('UPDATE standing_control SET unsafe_cost=1')
        self.assertEqual(budget.local_admission()['code'],'ACCOUNTING_UNSAFE')
        with budget.legacy._connect() as db:
            db.execute('UPDATE standing_control SET unsafe_cost=0,paused_until_utc=?',('2999-01-01T00:00:00+00:00',))
        self.assertEqual(budget.local_admission()['code'],'STANDING_PROVIDER_COOLDOWN')

    def test_capability_distinguishes_ai_epoch_from_web_and_does_not_suggest_budget(self):
        result=self.f.request('/chat/capabilities',method='GET').json()
        self.assertEqual(result['ai_revision'],6)
        self.assertNotIn('publication_revision',result);self.assertNotIn('available',result)
        self.assertEqual(result['provider_mode'],'SYNTHETIC_NO_PAID_GRANT')
        self.assertEqual(len(result['engine_sha256']),64)

    def test_missing_admission_reader_is_unavailable_not_free_grant(self):
        self.f.app=create_app(token='t'*43,store=self.f.store,engine_factory=lambda _:None,engine_epoch='fixture-engine',config_epoch='fixture-config')
        self.assertFalse(self.f.request('/chat/admission',method='GET').json()['available'])
