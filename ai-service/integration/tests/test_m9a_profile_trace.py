"""M9A offline boundaries. Synthetic files/state only, no live grants or models."""
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from aiu04.guard import GuardError, ScriptedClient, FakeReply
from aiu07.session_policy import (DEMO3, M9A5, PUBLICATION_MODE, SessionWindow,
                                  PublicationPin, check_capacity, validate_policy, manifest_profile)
from aiu07.parity_trace import ParityTrace


def policy(profile):
    return dict(schema=profile.policy_schema, window_seconds=profile.window_seconds,
                max_paid_turns=profile.paid_turns, max_posts=profile.posts,
                max_usd=str(profile.usd), max_metadata_gets=profile.metadata,
                publication_mode=PUBLICATION_MODE, auto_renew=False)


class ProfileTests(unittest.TestCase):
    def test_closed_profiles_no_implicit_upgrade(self):
        validate_policy(policy(DEMO3))
        validate_policy(policy(M9A5), profile=M9A5)
        with self.assertRaises(GuardError):validate_policy(policy(M9A5))
        with self.assertRaises(GuardError):validate_policy(policy(DEMO3), profile=M9A5)
        with self.assertRaises(GuardError):validate_policy(policy(M9A5), profile=replace(M9A5, posts=999))
        with self.assertRaises(GuardError):manifest_profile(dict(scope=DEMO3.scope, policy=policy(M9A5)))

    def test_five_turn_liability_boundary(self):
        for turn in range(1, 6):
            check_capacity(paid_turns=turn, posts=2*(turn-1), liability_usd=Decimal('.03')*(turn-1),
                           phases=('extraction', 'verifier'), profile=M9A5)
        for change in (dict(paid_turns=6), dict(posts=9), dict(liability_usd=Decimal('.12000001'))):
            args = dict(paid_turns=5, posts=8, liability_usd=Decimal('.12'), phases=('extraction', 'verifier'), profile=M9A5)
            with self.assertRaises(GuardError):check_capacity(**dict(args, **change))
        with self.assertRaises(GuardError):
            check_capacity(paid_turns=4, posts=0, liability_usd=Decimal(0), phases=('verifier',))

    def test_dual_clock_and_fx_not_extended_by_default(self):
        now = datetime(2026, 11, 5, tzinfo=timezone.utc)
        demo, research = SessionWindow(now, 100), SessionWindow(now, 100, M9A5)
        with self.assertRaises(GuardError):demo.check(now+timedelta(seconds=1800), 1900)
        research.check(now+timedelta(seconds=3599), 3699)
        with self.assertRaises(GuardError):research.check(now+timedelta(seconds=3600), 3700)
        with self.assertRaises(GuardError):research.check(now+timedelta(seconds=1), 3700)
        pin = PublicationPin('00000000-0000-0000-0000-000000000001', 1, 2, 'a'*64, 'b'*64,
                             '00000000-0000-0000-0000-000000000002', now+timedelta(seconds=2000))
        pin.check(pin, now, now)
        with self.assertRaises(GuardError):pin.check(pin, now, now, profile=M9A5)

    def test_model_permit_requires_research_scope_and_caps(self):
        from aiu07 import model_window as models
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); path=root/'research01/approval.json'; path.parent.mkdir()
            manifest=dict(run_id='research01', scope=M9A5.scope, policy=policy(M9A5),
                          catalog=dict(version='fixture'), deployment='REHEARSAL', source_pins={'fixture':'a'*64})
            permit=dict(approved=True, scope='M9A_SESSION_MODEL_PHASES', manifest_sha256='b'*64,
                        generation='fixture', deployment='REHEARSAL', source_pins=manifest['source_pins'],
                        max_minilm_starts=6, max_bge_starts=5, window_seconds=3600,
                        paid=False, auto_renew=False, basis='Synthetic offline fixture only')
            with patch.object(models, 'MODEL_ROOT', root):
                path.write_text(json.dumps(permit), encoding='utf-8')
                models.read_model_permit(path, manifest, 'b'*64)
                for change in (dict(scope='AIU07_SESSION_MODEL_PHASES'), dict(max_bge_starts=3),
                               dict(window_seconds=1800), dict(auto_renew=True), dict(manifest_sha256='c'*64)):
                    path.write_text(json.dumps(dict(permit, **change)), encoding='utf-8')
                    with self.assertRaises(GuardError):models.read_model_permit(path, manifest, 'b'*64)

    def test_research_grant_five_durable_claims_and_demo_approval_rejected(self):
        from copy import deepcopy
        from uuid import uuid4
        import test_aiu07_authorization as fixtures
        from aiu07 import authorization as sessions
        from aiu07 import model_window as models
        from aiu07.runtime_evidence import SessionRuntimeEvidence
        from aiu04.needs import empty_state
        f=fixtures.SessionAuthorizationTests('test_arbitrary_message_selected_owner_atomic_reserve_dispatch')
        f.setUp();self.addCleanup(f.doCleanups)
        from types import SimpleNamespace
        sessions.SessionGrant._schema(SimpleNamespace(manifest=f.manifest,path=f.path,approval_path=f.approval))
        root=f.root.parent/'research05';root.mkdir()
        manifest=deepcopy(f.manifest)
        manifest.update(schema='m9a-session-grant-v1',scope=M9A5.scope,run_id='research05',policy=policy(M9A5),
                        serial_model_permit=str(models.MODEL_ROOT/'research05/approval.json'))
        path=root/'manifest.json';path.write_text(json.dumps(manifest),encoding='utf-8')
        approval=root/'approval.json'
        approval_value=dict(approved=True,scope=M9A5.scope,manifest_sha256=sessions.legacy.sha(path),
                            approved_at_utc=f.f.now.isoformat())
        approval.write_text(json.dumps(approval_value),encoding='utf-8')
        evidence=object.__new__(SessionRuntimeEvidence);evidence.manifest=manifest;evidence.profile=M9A5
        grant=sessions.SessionGrant(path,approval,evidence,clock=lambda:f.f.now,profile='M9A5')
        grant.activate()
        sid=f.store.create_session(f.binding,empty_state())
        owner=dict(f.owner,manifest_sha256=grant.manifest_sha,sid_sha256=hashlib.sha256(sid.encode()).hexdigest())
        (root/'owner.json').write_text(json.dumps(owner),encoding='utf-8')
        permit=Path(manifest['serial_model_permit']);permit.parent.mkdir()
        permit.write_text(json.dumps(dict(approved=True,scope='M9A_SESSION_MODEL_PHASES',
                          manifest_sha256=grant.manifest_sha,generation=manifest['catalog']['version'],
                          deployment='REHEARSAL',source_pins=manifest['source_pins'],max_minilm_starts=6,
                          max_bge_starts=5,window_seconds=3600,paid=False,auto_renew=False,
                          basis='Synthetic offline fixture only')),encoding='utf-8')
        window=models.SessionModelWindow(grant)
        window.claim_minilm(manifest['catalog']['version'],manifest['catalog']['proof_sha256'])
        for n in range(5):
            tid=str(uuid4());message='fixture research turn '+str(n)
            _,revision=f.store.claim(sid,f.binding,tid,hashlib.sha256(message.encode()).hexdigest())
            grant.authorize_turn(f.binding,sid,tid,message,['FIXED_VND'],['extraction','verifier'])
            window.claim_minilm(manifest['catalog']['version'],manifest['catalog']['proof_sha256'])
            window.claim('a'*64)
            # Releasing a synthetic authorization context does not refund its
            # durable paid-attempt claim. No provider/budget/model call occurs.
            grant._context.set(None)
            f.store.finish(sid,f.binding,tid,revision,outcome='COMMITTED',state=empty_state(),result_hash='a'*64)
        self.assertEqual(len(grant._claims),5)
        self.assertEqual(window.counts,dict(minilm=6,bge=5))
        with self.assertRaisesRegex(GuardError,'COLD_CAP'):window.claim('b'*64)
        tid=str(uuid4());message='sixth fixture turn'
        f.store.claim(sid,f.binding,tid,hashlib.sha256(message.encode()).hexdigest())
        with self.assertRaisesRegex(GuardError,'TURN_CAP'):
            grant.authorize_turn(f.binding,sid,tid,message,['FIXED_VND'],['extraction','verifier'])
        second=root.parent/'research06';second.mkdir()
        manifest.update(run_id='research06',serial_model_permit=str(models.MODEL_ROOT/'research06/approval.json'))
        path2=second/'manifest.json';path2.write_text(json.dumps(manifest),encoding='utf-8')
        evidence.manifest=manifest
        approval2=second/'approval.json';approval2.write_text(json.dumps(dict(approval_value,scope=DEMO3.scope,
                      manifest_sha256=sessions.legacy.sha(path2))),encoding='utf-8')
        with self.assertRaisesRegex(GuardError,'EXACT_APPROVAL'):
            sessions.SessionGrant(path2,approval2,evidence,clock=lambda:f.f.now,profile='M9A5')


class TraceTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.inputs=[hashlib.sha256(str(i).encode()).hexdigest() for i in range(5)]
        self.case=dict(schema='m9a-trace-case-v1', synthetic=True, case_id='IP01', input_sha256=self.inputs)
        self.trace=ParityTrace(Path(self.temp.name), self.case, run_id='fixture01', engine_sha256='a'*64, config_epoch='fixture-config')

    def begin(self, n=0, **changes):
        self.trace('begin', **dict(dict(sid='fixture-context',tid='turn-'+str(n), message_sha256=self.inputs[n], context_revision=n), **changes))

    def test_five_same_context_append_only_and_raw_vs_selected(self):
        for n in range(5):
            self.begin(n)
            self.trace('rrf',ids=['P2','P1'])
            self.trace('ranked',ids=['P2','P1'])
            self.trace('search_rank',ids=['P2','P1'])
            self.trace('result',outcome='SUCCESS',action='SEARCH_PRODUCTS',ids=['P1'],warnings=[],
                       context_revision=n+1,catalog_version='fixture',fx_snapshot_id=None,
                       slots={},hard=[],ranking_mode='hybrid_bge',verifier_status='COMPLETE',matches={'P1':'hard_match'})
            self.trace('committed',context_revision=n+1)
        records=[json.loads(p.read_text()) for p in self.trace.root.glob('*.json')]
        self.assertEqual(len([r for r in records if r['event']=='committed']),5)
        self.assertEqual(next(r['data']['ids'] for r in records if r['event']=='ranked'), ['P2','P1'])
        self.assertEqual(next(r['data']['ids'] for r in records if r['event']=='result'), ['P1'])
        self.assertNotIn('fixture-context',json.dumps(records))
        with self.assertRaises(ValueError):self.begin(0)

    def test_context_swap_input_drift_or_unresolved_cannot_continue(self):
        self.begin()
        with self.assertRaisesRegex(ValueError,'UNRESOLVED'):self.begin(1)
        self.trace('committed',context_revision=1)
        with self.assertRaises(ValueError):self.begin(1,sid='another-demo')
        with self.assertRaises(ValueError):self.begin(1,message_sha256='b'*64)

    def test_bound_allowlist_and_write_failure(self):
        self.begin()
        with self.assertRaises(ValueError):self.trace('rrf',ids=['P1'],password='fixture-never-written')
        with self.assertRaises(ValueError):self.trace('unknown',anything='fixture')
        with self.assertRaisesRegex(ValueError,'BOUND'):self.trace('needs',slots={'fixture':'x'*65536},hard=[])
        with patch.object(Path,'open',side_effect=OSError('synthetic failure')):
            with self.assertRaises(OSError):self.trace('ranked',ids=['P1'])


class PreflightProfileTests(unittest.TestCase):
    def setUp(self):
        import importlib.util
        path=Path(__file__).resolve().parents[2]/'scripts/aiu07_preflight.py'
        spec=importlib.util.spec_from_file_location('m9a_preflight_module_only',path)
        self.module=importlib.util.module_from_spec(spec);spec.loader.exec_module(self.module)

    def test_explicit_profile_cannot_widen_maintenance_or_operator(self):
        self.assertIs(self.module.profile_for_role('M9A5','session'),M9A5)
        for role in ('maintenance','rollback','migration','operator'):
            self.assertIs(self.module.profile_for_role('DEMO3',role),DEMO3)
            with self.assertRaisesRegex(GuardError,'ROLE_REQUIRED'):self.module.profile_for_role('M9A5',role)

    def test_exact_synthetic_five_case_and_manual_operator_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);path=root/'manifest.json';case_path=root/'parity-case.json'
            case=dict(schema='m9a-trace-case-v1',synthetic=True,case_id='IP01',input_sha256=['a'*64]*5)
            case_path.write_text(json.dumps(case),encoding='utf-8')
            approved=dict(operator_kind='USER_WEBSITE',parity_case_sha256=hashlib.sha256(case_path.read_bytes()).hexdigest())
            self.module.research_case_check(M9A5,approved,path,dict(run_id='fixture01'))
            self.assertFalse((root/'parity-trace').exists())
            with self.assertRaisesRegex(GuardError,'USER_WEBSITE_ONLY'):
                self.module.research_case_check(M9A5,dict(approved,operator_kind='AGENT_SMOKE'),path,dict(run_id='fixture01'))
            with self.assertRaisesRegex(GuardError,'EXACT_CASE_APPROVAL'):
                self.module.research_case_check(M9A5,dict(approved,parity_case_sha256='b'*64),path,dict(run_id='fixture01'))
            case['synthetic']=False;case_path.write_text(json.dumps(case),encoding='utf-8')
            approved['parity_case_sha256']=hashlib.sha256(case_path.read_bytes()).hexdigest()
            with self.assertRaisesRegex(ValueError,'CASE_INVALID'):
                self.module.research_case_check(M9A5,approved,path,dict(run_id='fixture01'))


class EngineTraceTests(unittest.TestCase):
    def setUp(self):
        import test_aiu04_engine as fixture
        self.f=fixture.EngineTests('test_end_skips_all_provider_calls');self.f.setUp()
        self.addCleanup(self.f.doCleanups)
        self.fixture=fixture

    def test_real_engine_five_turn_state_and_trace(self):
        f=self.f; events=[]
        f.engine.parity_observer=lambda event,**data:events.append((event,data))
        f.client.replies={'extraction':[FakeReply('{"category":"mug"}')]+[FakeReply('{}') for _ in range(4)],
                          'verifier':[self.fixture.audit(f.q.details([self.fixture.ADMIN],['FIXED_VND']))]}
        for i in range(5):
            result=f.engine.execute(f.sid,str(i+1),'mug' if i==0 else 'vẫn nhu cầu cũ',['FIXED_VND'])
            self.assertEqual(result['outcome'],'SUCCESS')
            self.assertEqual(result['trace']['context_revision'],i+1)
            self.assertEqual(result['slots']['category'],'mug')
        self.assertEqual(len([e for e in events if e[0]=='committed']),5)
        self.assertTrue(any(e[0]=='search_rank' for e in events))
        state,revision=f.store.load(f.sid,f.binding)
        self.assertEqual(revision,5);self.assertEqual(len(state['history']),6)

    def test_trace_failure_cannot_report_success_or_commit(self):
        f=self.f
        def observer(event,**data):
            if event=='result':raise OSError('synthetic trace failure')
        f.engine.parity_observer=observer
        result=f.engine.execute(f.sid,'1','cảm ơn',['FIXED_VND'])
        self.assertNotEqual(result['outcome'],'SUCCESS')
        self.assertEqual(f.store.load(f.sid,f.binding)[1],0)


if __name__=='__main__':unittest.main()
