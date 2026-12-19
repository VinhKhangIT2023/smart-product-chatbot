"""Serial paid schema remains closed without a separate exact paid grant."""
from copy import deepcopy
import json
import hashlib
import os
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from aiu04.guard import GuardError
from aiu06.authorization import LiveGrant,RuntimeEvidence,sha,ISOLATED_CALLERS,isolated_callers,runtime_sources
from aiu06.serial_identity import identity
from aiu06.serial_live import SerialRuntimeEvidence
import test_aiu06_authorization as fixture


class SerialLiveTests(unittest.TestCase):
    def setUp(self):
        self.f=fixture.AuthorizationTests('test_exact_window_atomic_reservation_dispatch_and_no_http_replay')
        self.f.setUp();self.addCleanup(self.f.doCleanups)
        self.m=deepcopy(self.f.manifest)
        self.m.update(schema='aiu06-paid-grant-v2-serial',window_seconds=1800,bge_identity=identity(),
            runtime_receipts=dict(ai='fixture',web='fixture'),serial_model_permit=str(fixture.auth.AI/'tmp/aiu-staging/aiu06/serial/product/unit/approval.json'),
            timing=dict(ai_whole_seconds=420,web_whole_seconds=435,web_http_seconds=430,context_lease_seconds=480,web_lease_seconds=480,bge_score_seconds=40))
        self.save()

    def save(self):
        self.f.path.write_text(json.dumps(self.m),encoding='utf-8')
        self.f.approval.write_text(json.dumps(dict(approved=True,scope='AIU06_PAID_SMOKE',manifest_sha256=sha(self.f.path),approved_at_utc=self.f.now.isoformat())),encoding='utf-8')

    def test_long_window_still_requires_exact_new_manifest_and_expires(self):
        # The resident fixture already consumed its activation. Use a fresh
        # private context/window, never delete or reset that single-use marker.
        from aiu04.context import ContextStore
        root=self.f.root.parent/'fixture420';root.mkdir()
        self.f.path=root/'manifest.json';self.f.approval=root/'approval.json'
        self.m.update(run_id='fixture420',context_path=str(root/'context.sqlite'))
        ContextStore(root/'context.sqlite',create=True,turn_lease_seconds=480)
        self.save()
        evidence=self.evidence()
        with patch.object(SerialRuntimeEvidence,'verify'):
            grant=LiveGrant(self.f.path,self.f.approval,evidence,clock=lambda:self.f.now)
            grant.activate()
        from datetime import timedelta
        self.assertEqual((grant.expires-self.f.now).total_seconds(),1800)
        self.assertEqual((grant.MAX_CALLS,str(grant.MAX_USD),grant.MAX_METADATA),(5,'0.08',18))
        self.f.now+=timedelta(seconds=1801)
        with self.assertRaisesRegex(GuardError,'WINDOW_CLOSED'):grant._window()

    def test_old_timing_short_window_and_arbitrary_long_window_rejected(self):
        original=deepcopy(self.m)
        for change in (dict(window_seconds=900),dict(window_seconds=3600),
            dict(timing=dict(ai_whole_seconds=180,web_whole_seconds=195,web_http_seconds=190,context_lease_seconds=240,web_lease_seconds=240,bge_score_seconds=40))):
            self.m=dict(original,**change);self.save()
            with self.subTest(change=change),self.assertRaises(GuardError):
                LiveGrant(self.f.path,self.f.approval,self.evidence(),clock=lambda:self.f.now)

    def evidence(self):
        value=object.__new__(SerialRuntimeEvidence);value.manifest=deepcopy(self.m)
        return value

    def test_resident_evidence_cannot_authorize_serial_and_unactivated_serial_cannot_spend(self):
        with self.assertRaisesRegex(GuardError,'CONCRETE_EVIDENCE'):
            LiveGrant(self.f.path,self.f.approval,RuntimeEvidence(self.m,None,None),clock=lambda:self.f.now)
        grant=LiveGrant(self.f.path,self.f.approval,self.evidence(),clock=lambda:self.f.now)
        with self.assertRaisesRegex(GuardError,'WINDOW_CLOSED'):grant.prepare_spend()
        with self.assertRaisesRegex(GuardError,'HTTP_SCOPE_REQUIRED'):grant.before_http('POST','/chat/completions',{})
        self.assertEqual(grant.posts,0)

    def test_serial_timing_pin_and_concrete_identity_are_mandatory(self):
        original=deepcopy(self.m)
        for field,value in (('timing',{}),('bge_identity',{}),('runtime_receipts',dict(ai='fixture',web='fixture',bge='fixture'))):
            self.m=dict(original,**{field:value});self.save()
            with self.subTest(field=field),self.assertRaises(GuardError):LiveGrant(self.f.path,self.f.approval,self.evidence(),clock=lambda:self.f.now)

    def test_profile_cannot_enable_paid_composition_with_an_offline_model_permit(self):
        from aiu04.http import create_app
        from aiu06.serial_product import SerialProduct
        product=object.__new__(SerialProduct)
        with self.assertRaisesRegex(ValueError,'CONCRETE_GRANT_REQUIRED'):
            create_app(token='t'*43,store=self.f.store,engine_factory=None,engine_epoch='unit',config_epoch='unit',
                composition='BGE_SERIAL_LIVE',serial_ready=product.ready,live_grant=None)

    def test_native_evidence_blocks_any_model_process_during_paid_http(self):
        import aiu06.serial_live as live
        from aiu06.serial_product import SerialProduct
        ts='2026-10-29T01:00:00+00:00'
        proof=self.f.root/'tmp/aiu-staging/aiu03/artifacts/proof.json'
        proof.parent.mkdir(parents=True);proof.write_bytes(b'UNIT_FIXTURE')
        source=Path(self.m['files']['engine']['path'])
        self.m.update(legacy_process=dict(pid=1,started_at_utc=ts),
            retained_python=[dict(pid=1,started_at_utc=ts,script=str(source),script_sha256=sha(source))],
            catalog=dict(version=self.f.binding.generation,manifest_sha256='a'*64,ai_revision=9,proof_path=str(proof),proof_sha256=sha(proof)))
        ai=self.f.root/'ai.json';web=self.f.root/'web.json'
        ai.write_text(json.dumps(dict(pid=os.getpid(),started_at_utc=ts,role='engine',paid=True,manifest_sha256=sha(self.f.path))))
        web.write_text(json.dumps(dict(pid=42,started_at_utc=ts,artifact=str(source),sha256=sha(source),mode='GUARDED_SHARED_LEDGER',composition='BGE_SERIAL_LIVE')))
        self.m['runtime_receipts']=dict(ai=str(ai),web=str(web))
        product=object.__new__(SerialProduct);product.identity=dict(reranker=self.m['bge_identity'])
        product.artifacts=SimpleNamespace(window=SimpleNamespace(path=Path(self.m['serial_model_permit'])))
        control=SimpleNamespace(pointer=lambda:dict(active_version=self.f.binding.generation,manifest_sha256='a'*64,revision=9))
        evidence=SerialRuntimeEvidence(self.m,control,product)
        with (patch.object(live,'AI',self.f.root),patch.object(live,'process_time',return_value=live.iso_process_time(ts)),
                patch.object(live,'python_processes',return_value={1:0,os.getpid():0}) as processes,
                patch.object(SerialProduct,'ready',return_value=True),
                patch('aiu06.serial_product_window.read_permit',return_value=(Path(self.m['serial_model_permit']),{},None))):
            evidence.verify(need_web=True)
            processes.return_value={1:0,os.getpid():0,999:os.getpid()}
            with self.assertRaisesRegex(GuardError,'UNREVIEWED_PYTHON_CALLER'):evidence.verify(need_web=True)

    def isolated(self):
        self.m.update(caller_mode=ISOLATED_CALLERS,legacy_process=None,retained_python=[],driver='serial-http-no-browser')

    def test_isolated_requires_explicit_serial_http_mode_and_no_retained_caller(self):
        self.isolated();self.save()
        grant=LiveGrant(self.f.path,self.f.approval,self.evidence(),clock=lambda:self.f.now)
        self.assertEqual(grant.posts,0)
        original=deepcopy(self.m)
        for field,value in (('schema','aiu06-paid-grant-v1'),('driver','browser'),
                            ('legacy_process',{'pid':1}),('retained_python',[{'pid':1}])):
            changed=dict(original,**{field:value})
            with self.subTest(field=field),self.assertRaisesRegex(GuardError,'ISOLATED_CALLER_SCOPE'):
                isolated_callers(changed)
        changed=dict(original);del changed['caller_mode']
        with self.assertRaisesRegex(GuardError,'CALLER_INVENTORY_REQUIRED'):isolated_callers(changed)

    def test_switch_to_isolated_cannot_reuse_prior_approval(self):
        self.isolated()
        # Deliberately retain the previous manifest's approval hash.
        self.f.path.write_text(json.dumps(self.m),encoding='utf-8')
        with self.assertRaisesRegex(GuardError,'APPROVAL'):
            LiveGrant(self.f.path,self.f.approval,self.evidence(),clock=lambda:self.f.now)

    def test_source_inventory_covers_both_helpers_and_installed_reader(self):
        ai=fixture.auth.AI
        paths=runtime_sources()
        for path in (ai/'System_ChatBox/src/conservative_accounting.py',
                     ai/'System_ChatBox/src/standing_budget.py',
                     ai/'System_ChatBox/src/development_budget.py',
                     ai/'integration/aiu06/conservative_accounting_reader.py'):
            self.assertIn(path,paths)

    def test_isolated_native_inventory_allows_only_self_and_no_dummy_legacy(self):
        import aiu06.serial_live as live
        from aiu06.serial_product import SerialProduct
        self.isolated();self.save()
        ts='2026-10-29T01:00:00+00:00'
        proof=self.f.root/'tmp/aiu-staging/aiu03/artifacts/isolated-proof.json'
        proof.parent.mkdir(parents=True);proof.write_bytes(b'UNIT_FIXTURE')
        source=Path(self.m['files']['engine']['path'])
        self.m['catalog']=dict(version=self.f.binding.generation,manifest_sha256='a'*64,ai_revision=9,
                               proof_path=str(proof),proof_sha256=sha(proof))
        ai=self.f.root/'isolated-ai.json';web=self.f.root/'isolated-web.json'
        ai.write_text(json.dumps(dict(pid=os.getpid(),started_at_utc=ts,role='engine',paid=True,manifest_sha256=sha(self.f.path))))
        web.write_text(json.dumps(dict(pid=42,started_at_utc=ts,artifact=str(source),sha256=sha(source),
                                       mode='GUARDED_SHARED_LEDGER',composition='BGE_SERIAL_LIVE')))
        self.m['runtime_receipts']=dict(ai=str(ai),web=str(web))
        product=object.__new__(SerialProduct);product.identity=dict(reranker=self.m['bge_identity'])
        product.artifacts=SimpleNamespace(window=SimpleNamespace(path=Path(self.m['serial_model_permit'])))
        control=SimpleNamespace(pointer=lambda:dict(active_version=self.f.binding.generation,manifest_sha256='a'*64,revision=9))
        evidence=SerialRuntimeEvidence(self.m,control,product)
        with (patch.object(live,'AI',self.f.root),patch.object(live,'process_time',return_value=live.iso_process_time(ts)) as times,
              patch.object(live,'python_processes',return_value={os.getpid():0}) as processes,
              patch.object(SerialProduct,'ready',return_value=True),
              patch('aiu06.serial_product_window.read_permit',return_value=(Path(self.m['serial_model_permit']),{},None))):
            evidence.verify(need_web=True)
            self.assertEqual({call.args[0] for call in times.call_args_list},{os.getpid(),42})
            for extra in (1,999):
                processes.return_value={os.getpid():0,extra:os.getpid()}
                with self.subTest(extra=extra),self.assertRaisesRegex(GuardError,'UNREVIEWED_PYTHON_CALLER'):
                    evidence.verify(need_web=True)
