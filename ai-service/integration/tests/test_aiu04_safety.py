from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from dataclasses import replace
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
import time
import unittest

from aiu04.context import Binding, ContextStore, ContextError, CleanupWorker
from aiu04.guard import SyntheticBudget, GuardedTurn, GuardError, CallSpec, FakeReply, ScriptedClient
from aiu04.needs import empty_state, reduce_needs


BINDING=Binding('opaque-fixture-owner',1,'aiu04-fixture','fixture-config','fixture-generation',6)


class Clock:
    def __init__(self): self.now=100000.
    def __call__(self): return self.now


class ContextTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.path=Path(self.temp.name)/'context.sqlite'
        self.clock=Clock(); self.store=ContextStore(self.path,create=True,clock=self.clock)
        self.sid=self.store.create_session(BINDING,dict(shown=[],text='fixture hội thoại'))

    def test_restart_in_ttl_and_activity_extends_ttl(self):
        self.clock.now+=86399
        self.store.claim(self.sid,BINDING,'turn1','hash')
        self.store.finish(self.sid,BINDING,'turn1',0,outcome='COMMITTED',state={'shown':['sku']})
        restarted=ContextStore(self.path,clock=self.clock)
        self.clock.now+=86399
        self.assertEqual(restarted.load(self.sid,BINDING),({'shown':['sku']},1))
        self.clock.now+=1
        with self.assertRaisesRegex(ContextError,'CONTEXT_LOST'): restarted.load(self.sid,BINDING)

    def test_each_binding_boundary_fences_old_context(self):
        for key,value in dict(owner_boundary='other',security_revision=2,engine_epoch='rollback-engine',config_epoch='other-config',generation='other-generation',publication_revision=7).items():
            with self.subTest(key=key),self.assertRaisesRegex(ContextError,'CONTEXT_LOST'):
                self.store.load(self.sid,replace(BINDING,**{key:value}))

    def test_failed_and_rejected_turns_do_not_advance_state(self):
        for outcome in ('FAILED','REJECTED'):
            self.store.claim(self.sid,BINDING,outcome,'hash')
            self.store.finish(self.sid,BINDING,outcome,0,outcome=outcome,state={'shown':['bad']})
            self.assertEqual(self.store.load(self.sid,BINDING)[0]['shown'],[])

    def test_claim_dedupe_busy_and_message_conflict(self):
        self.store.claim(self.sid,BINDING,'t1','hash')
        for tid,msg,code in [('t1','hash','TURN_ALREADY_CLAIMED'),('t1','changed','TURN_CONFLICT'),('t2','hash','CONTEXT_BUSY_OR_UNKNOWN')]:
            with self.assertRaisesRegex(ContextError,code):self.store.claim(self.sid,BINDING,tid,msg)

    def test_after_dispatch_crash_cannot_commit_late_or_replay(self):
        self.store.claim(self.sid,BINDING,'t1','hash'); self.store.dispatched(self.sid,'t1')
        self.clock.now+=121; self.store.cleanup()
        with self.assertRaisesRegex(ContextError,'TURN_COMMIT_FENCE'):
            self.store.finish(self.sid,BINDING,'t1',0,outcome='COMMITTED',state={})
        with self.assertRaisesRegex(ContextError,'TURN_ALREADY_UNKNOWN'):self.store.claim(self.sid,BINDING,'t1','hash')
        with self.assertRaisesRegex(ContextError,'CONTEXT_BUSY_OR_UNKNOWN'):self.store.claim(self.sid,BINDING,'t2','hash')

    def test_crash_after_commit_before_response_has_committed_journal(self):
        self.store.claim(self.sid,BINDING,'t1','hash')
        self.store.finish(self.sid,BINDING,'t1',0,outcome='COMMITTED',state={'shown':['sku']},result_hash='digest-only')
        restarted=ContextStore(self.path,clock=self.clock)
        with self.assertRaisesRegex(ContextError,'TURN_ALREADY_COMMITTED'):restarted.claim(self.sid,BINDING,'t1','hash')
        self.assertEqual(restarted.load(self.sid,BINDING)[0]['shown'],['sku'])

    def test_cleanup_idle_removes_session_and_turns_and_stops(self):
        self.store.claim(self.sid,BINDING,'t1','hash'); self.clock.now+=86401
        worker=CleanupWorker(self.store,interval=.01); worker.start(); self.addCleanup(worker.stop)
        for _ in range(100):
            with closing(sqlite3.connect(self.path)) as db: count=db.execute('SELECT COUNT(*) FROM sessions').fetchone()[0]
            if not count:break
            time.sleep(.01)
        worker.stop()
        self.assertFalse(worker.status()['running']); self.assertIsNone(worker.error)
        with closing(sqlite3.connect(self.path)) as db:
            self.assertEqual(db.execute('SELECT COUNT(*) FROM turns').fetchone()[0],0)

    def test_concurrent_claim_only_one_turn_acquires_session(self):
        def claim(i):
            try:self.store.claim(self.sid,BINDING,str(i),'hash');return 'CLAIMED'
            except ContextError:return 'BLOCKED'
        with ThreadPoolExecutor(max_workers=8) as pool:outcomes=list(pool.map(claim,range(8)))
        self.assertEqual(outcomes.count('CLAIMED'),1)

    def test_missing_corrupt_and_rollback_never_recreate(self):
        before=self.path.read_bytes()
        self.store.claim(self.sid,BINDING,'t1','hash')
        self.path.write_bytes(before)
        with self.assertRaisesRegex(ContextError,'CONTEXT_ROLLBACK_OR_CRASH_FENCE'):ContextStore(self.path,clock=self.clock)
        self.path.write_bytes(b'corrupt fixture')
        with self.assertRaisesRegex(ContextError,'CONTEXT_STORE_UNAVAILABLE'):ContextStore(self.path,clock=self.clock)
        self.path.unlink()
        with self.assertRaisesRegex(ContextError,'CONTEXT_STORE_MISSING'):ContextStore(self.path,clock=self.clock)
        self.assertFalse(self.path.exists())

    def test_crash_between_commit_and_witness_fails_closed(self):
        def fail(*args):raise OSError('fixture crash')
        self.store._write_witness=fail
        with self.assertRaisesRegex(ContextError,'CONTEXT_STORE_UNAVAILABLE'):self.store.claim(self.sid,BINDING,'t1','hash')
        with self.assertRaisesRegex(ContextError,'CONTEXT_ROLLBACK_OR_CRASH_FENCE'):ContextStore(self.path,clock=self.clock)


class GuardTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.addCleanup(self.temp.cleanup)
        self.path=Path(self.temp.name)/'synthetic.sqlite';self.clock=Clock()
        self.budget=SyntheticBudget(self.path,create=True,cap='0.003')

    def turn(self,replies,specs=None,**kw):
        self.client=ScriptedClient(replies)
        return GuardedTurn(self.budget,self.client,specs or [CallSpec('extraction'),CallSpec('verifier')],deadline=self.clock()+95,before_dispatch=lambda:None,clock=self.clock,**kw)

    def test_atomic_whole_branch_reservation_blocks_concurrent_branch(self):
        barrier=threading.Barrier(2)
        def reserve(_):
            barrier.wait()
            try:return self.budget.reserve([CallSpec('extraction'),CallSpec('verifier')])[0]
            except GuardError:return None
        with ThreadPoolExecutor(max_workers=2) as pool:rows=list(pool.map(reserve,range(2)))
        self.assertEqual(sum(x is not None for x in rows),1)
        self.assertEqual(self.budget.summary()['used'],'0.002')

    def test_settle_each_call_release_only_undispatched(self):
        turn=self.turn([FakeReply('{}')]);turn.call('extraction',[dict(role='user',content='fixture')]);turn.close()
        self.assertEqual(self.budget.summary()['states'],['COMPLETED','RELEASED'])
        self.assertEqual(self.budget.summary()['used'],'0.0001')

    def test_timeout_after_dispatch_keeps_liability_and_no_retry(self):
        turn=self.turn([TimeoutError()])
        with self.assertRaises(TimeoutError):turn.call('extraction',[dict(role='user',content='fixture')])
        turn.close()
        self.assertEqual(self.budget.summary()['states'],['UNKNOWN','RELEASED'])
        self.assertEqual(len(self.client.calls),1)
        with self.assertRaises(GuardError):turn.call('extraction',[dict(role='user',content='fixture')])
        self.assertEqual(len(self.client.calls),1)

    def test_deadline_and_input_bounds_before_dispatch_release_all(self):
        turn=self.turn([]);self.clock.now+=96
        with self.assertRaisesRegex(GuardError,'DEADLINE_BEFORE_DISPATCH'):turn.call('extraction',[dict(role='user',content='fixture')])
        turn.close();self.assertEqual(len(self.client.calls),0)
        turn=self.turn([])
        with self.assertRaisesRegex(GuardError,'INPUT_BOUND_EXCEEDED'):turn.call('extraction',[dict(role='user',content='x'*49000)])
        turn.close();self.assertEqual(self.budget.summary()['used'],'0')

    def test_unknown_survives_restart_and_cap_cannot_be_renewed(self):
        turn=self.turn([TimeoutError()])
        with self.assertRaises(TimeoutError):turn.call('extraction',[dict(role='user',content='fixture')])
        turn.close()
        reopened=SyntheticBudget(self.path,cap='0.003')
        self.assertEqual(reopened.summary()['used'],'0.001')
        with self.assertRaisesRegex(GuardError,'SYNTHETIC_LEDGER_IDENTITY_INVALID'):SyntheticBudget(self.path,cap='1')

    def test_paid_client_and_unsupported_ceiling_are_blocked(self):
        with self.assertRaisesRegex(GuardError,'D3B_LIVE_NOT_APPROVED'):
            GuardedTurn(self.budget,object(),[CallSpec('extraction')],deadline=1,before_dispatch=lambda:None)
        with self.assertRaisesRegex(GuardError,'CALL_PLAN_INVALID'):self.turn([],[CallSpec('extraction',output_tokens=1801)])

    def test_bad_usage_or_cost_retains_unknown_bound(self):
        turn=self.turn([FakeReply('{}',cost='0.002')])
        with self.assertRaisesRegex(GuardError,'ACCOUNTING_INVALID'):turn.call('extraction',[dict(role='user',content='fixture')])
        turn.close();self.assertEqual(self.budget.summary()['states'],['UNKNOWN','RELEASED'])
        with self.assertRaisesRegex(GuardError,'ACCOUNTING_UNSAFE'):self.budget.reserve([CallSpec('extraction')])


class NeedsTests(unittest.TestCase):
    def apply(self,state,data,message='fixture'):
        return reduce_needs(state,data,message,brands=['Maker','Other'],resolve_categories=lambda c:{'mug':['Mugs'],'cup':['Mugs'],'chair':['Chairs']}.get(c,[]))

    def test_literal_new_budget_beats_model_echo_clear_and_brand_exclusion_wins(self):
        state=self.apply(empty_state(),dict(category='mug',price_range='0-10'), 'mug')
        state=self.apply(state,dict(price_range='0-10',clear_slots=['price_range'],brand='Maker',hard_constraints=['brand']), 'ngân sách dưới 500k, không hãng Maker')
        self.assertEqual(state['slots']['price_range'],'0-500000')
        self.assertIsNone(state['slots']['brand']);self.assertNotIn('brand',state['hard'])

    def test_clear_wins_set_soft_wins_hard_and_clears_requirement(self):
        state=self.apply(empty_state(),dict(color='red',hard_constraints=['color'],requirements=[dict(aspect='color',value='red',polarity='include',required=True,source='red')]),'red')
        state=self.apply(state,dict(color='blue',clear_slots=['color'],hard_constraints=['color'],soft_constraints=['color']))
        self.assertIsNone(state['slots']['color']);self.assertFalse(state['slots']['requirements']);self.assertEqual(state['hard'],[])

    def test_soft_downgrade_preserves_other_requirements_and_shown_resets(self):
        state=self.apply(empty_state(),dict(material='wood',hard_constraints=['material'],requirements=[dict(aspect='material',value='wood',polarity='include',required=True,source='wood')]),'wood')
        state['shown']=['old'];state=self.apply(state,dict(soft_constraints=['material'],hard_constraints=['material']))
        self.assertEqual(state['hard'],[]);self.assertFalse(state['slots']['requirements'][0]['required']);self.assertEqual(state['shown'],[])

    def test_kind_change_resets_but_synonyms_keep_prior_needs(self):
        state=self.apply(empty_state(),dict(category='mug',brand='Maker'))
        same=self.apply(state,dict(category='cup'));self.assertEqual(same['slots']['brand'],'Maker')
        different=self.apply(state,dict(category='chair'));self.assertIsNone(different['slots']['brand'])

    def test_ungrounded_requirement_and_room_size_are_not_product_facts(self):
        state=self.apply(empty_state(),dict(size_space='phòng 2m x 3m',requirements=[dict(aspect='material',value='wood',polarity='include',required=True,source='wood')]),'phòng 2m x 3m')
        self.assertFalse(state['slots']['requirements']);self.assertIsNone(state['slots']['product_size_text'])


if __name__=='__main__':unittest.main()
