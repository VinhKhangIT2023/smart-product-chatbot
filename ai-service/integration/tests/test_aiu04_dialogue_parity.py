"""Compare against the delivered policy, then exercise the integrated engine.

No provider/model/database service is started. Scripted provider responses test
orchestration and question context, not real model understanding.
"""
from copy import deepcopy
from dataclasses import replace
import json
from pathlib import Path
import runpy
import sys
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import patch

from aiu03.fixtures import ADMIN
from aiu04.context import ContextStore, ContextError
from aiu04.dialogue import next_question
from aiu04.guard import FakeReply
from aiu04.needs import empty_state, reduce_needs
from aiu04.vendor.requirement_contract import normalized
from test_aiu03_query import row
import test_aiu04_engine as engine_fixture

audit = engine_fixture.audit


REFERENCE = (Path(__file__).resolve().parents[3] / 'Ban_Giao_ChatBox_2026-10-18'
             / 'BACKEND_DAY_DU_THAM_KHAO/System_ChatBox/src/dialogue_policy.py')


class PolicyParityTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        dependency = ModuleType('src.requirement_contract')
        dependency.normalized = runpy.run_path(str(REFERENCE.with_name('requirement_contract.py')))['normalized']
        with patch.dict(sys.modules, {'src.requirement_contract': dependency}):
            cls.reference = staticmethod(runpy.run_path(str(REFERENCE))['next_question'])

    def compare(self, state, prices, question=None, message='Tôi cần tư vấn'):
        session = SimpleNamespace(slots=deepcopy(state['slots']), asked_slots=set(state['asked']),
                                  soft_slots_asked=state['questions'], history=deepcopy(state['history']))
        trace = {'question': question}
        expected = self.reference(session, [dict(price=p) for p in prices], trace, message)
        before = deepcopy(state)
        actual = next_question(state, [dict(effective_price_vnd=p) for p in prices], trace, message)
        self.assertEqual(actual, expected)
        self.assertEqual(state, before)
        return actual

    def test_audit_question_for_any_need_precedes_price_fallback(self):
        for question in ('Bạn cần phụ kiện cho model máy nào?', 'Bạn thích chất liệu nào?',
                         'Bạn cần cốc dùng ở nhà hay mang đi?', 'Bạn cần dung tích khoảng bao nhiêu?',
                         'Bạn cần bộ gồm những món nào?', 'Bạn thích màu nào?'):
            with self.subTest(question=question):
                self.assertEqual(self.compare(empty_state(), [100000, 200000], question)[1], question)

    def test_opt_out_and_two_question_limit_match_reference(self):
        for message in ('Không hỏi thêm', 'không cần hỏi thêm', 'Đừng hỏi', 'khong hoi them'):
            with self.subTest(message=message):
                self.assertEqual(self.compare(empty_state(), [1, 2], 'Bạn thích màu nào?', message), (None, None))
        state = empty_state(); state['questions'] = 2
        self.assertEqual(self.compare(state, [1, 2], 'Bạn thích màu nào?'), (None, None))

    def test_normalized_repeat_and_history_repeat_fall_through_like_reference(self):
        state = empty_state(); question = 'Bạn thích màu nào?'
        state['asked'] = ['clarify:' + normalized(question.upper())]
        self.assertEqual(self.compare(state, [100000, 200000], question)[0], 'price_range')
        state['asked'] = []
        state['history'] = [dict(role='assistant', content='Thẻ dài\n\n' + question)]
        self.assertEqual(self.compare(state, [100000, 100000], question), (None, None))

    def test_budget_fallback_uses_real_spread_and_is_not_a_fixed_missing_slot_form(self):
        for prices, expected in (([], False), ([100000], False), ([0, 200000], False),
                                 ([100000, 149999], False), ([100000, 150000], True),
                                 ([308499, 617256], True)):
            with self.subTest(prices=prices):
                self.assertEqual(self.compare(empty_state(), prices)[0] == 'price_range', expected)
        for known, asked in (('0-500000', []), (None, ['price_range'])):
            state = empty_state(); state['slots']['price_range'] = known; state['asked'] = asked
            self.assertEqual(self.compare(state, [100000, 200000]), (None, None))

    def test_legacy_literal_question_keys_still_prevent_repetition(self):
        state = empty_state(); state['asked'] = ['Bạn thích màu nào?']
        self.assertEqual(next_question(state, [], dict(question='BẠN THÍCH MÀU NÀO?'), 'Tư vấn'), (None, None))

    def test_clear_budget_and_new_category_preserve_reference_asking_semantics(self):
        state = empty_state(); state['slots'].update(category='mug', price_range='0-500000')
        state['asked'] = ['price_range']; state['questions'] = 1
        cleared = reduce_needs(state, dict(clear_slots=['price_range']), 'Không giới hạn ngân sách',
                               brands=[], resolve_categories=lambda value: [value])
        self.assertEqual(self.compare(cleared, [100000, 200000]), (None, None))
        changed = reduce_needs(cleared, dict(category='vacuum'), 'Tôi cần máy hút bụi',
                               brands=[], resolve_categories=lambda value: [value])
        self.assertEqual(changed['questions'], 0)
        self.assertEqual(changed['asked'], [])


class DialogueEngineTests(unittest.TestCase):
    def setUp(self):
        engine_fixture.EngineTests.setUp(self)
        self.payloads = []
        dispatch = self.client.dispatch
        def capture(phase, messages, **kwargs):
            self.payloads.append((phase, deepcopy(messages)))
            return dispatch(phase, messages, **kwargs)
        self.client.dispatch = capture

    run_turn = engine_fixture.EngineTests.run_turn

    def use_two_products(self):
        other = '22222222-2222-4222-8222-222222222222'
        self.q = self.owner.view([row(), dict(row(other), effective_price_vnd=50000)])
        self.engine.query = self.q; self.ranker.q = self.q
        self.binding = replace(self.binding, generation=self.q.version)
        self.engine.binding = self.binding
        self.sid = self.engine.new_session()
        return self.q.details([ADMIN, other], ['FIXED_VND'])

    def test_proactive_question_answer_restart_and_dedupe(self):
        products = self.use_two_products()
        first = self.run_turn('Tôi cần mug', [FakeReply('{"category":"mug"}'), audit(products)])
        self.assertTrue(first['reply'].endswith('Bạn muốn giới hạn ngân sách khoảng bao nhiêu để mình chọn sát hơn?'))
        self.assertEqual(len(first['recommended_products']), 2)
        self.engine.store = ContextStore(self.store.path)
        calls = len(self.client.calls)
        with self.assertRaisesRegex(ContextError, 'TURN_ALREADY_COMMITTED'):
            self.engine.execute(self.sid, '1', 'Tôi cần mug', ['FIXED_VND'])
        self.assertEqual(len(self.client.calls), calls)
        second = self.run_turn('Dưới 30k', [FakeReply('{"price_range":"0-30000"}'), audit(products[:1])])
        self.assertEqual(second['slots']['price_range'], '0-30000')
        self.assertEqual([p['product_id'] for p in second['recommended_products']], [ADMIN])
        payload = json.loads(self.payloads[-2][1][1]['content'])
        self.assertEqual(payload['reference_history'][-1]['content'], first['reply'].split('\n\n')[-1])

    def test_general_clarification_without_cards_then_short_answer(self):
        products = self.q.details([ADMIN], ['FIXED_VND'])
        question = 'Bạn thích màu nào?'
        first = self.run_turn('Tôi cần mug', [FakeReply('{"category":"mug"}'), audit(products, status='uncertain', question=question)])
        self.assertEqual(first['action'], 'CLARIFY_NEED'); self.assertFalse(first['recommended_products'])
        self.assertTrue(first['reply'].endswith(question))
        second = self.run_turn('Màu trắng', [FakeReply('{"color":"white"}'), audit(products)])
        self.assertEqual(second['slots']['color'], 'white')
        self.assertEqual(second['slots']['category'], 'mug')
        payload = json.loads(self.payloads[-2][1][1]['content'])
        self.assertEqual(payload['reference_history'][-1]['content'], question)

    def test_audit_receives_remaining_questions_known_needs_and_prior_question(self):
        products=self.q.details([ADMIN],['FIXED_VND'])
        question='Bạn cần dùng cốc ở đâu?'
        self.run_turn('Tôi cần mug',[FakeReply('{"category":"mug"}'),audit(products,question=question)])
        self.run_turn('Tại văn phòng, dưới 500k',[FakeReply('{"free_text":"văn phòng","price_range":"0-500000"}'),audit(products)])
        system=self.payloads[-1][1][0]['content'];payload=json.loads(self.payloads[-1][1][1]['content'])
        self.assertIn('CHỌN CÂU HỎI TƯ VẤN TIẾP THEO',system)
        self.assertEqual(payload['clarification_context']['remaining_questions'],1)
        self.assertIn(question,payload['clarification_context']['recent_questions'])
        self.assertEqual(payload['needs']['price_range'],'0-500000')
        self.assertFalse(payload['clarification_context']['no_more_questions'])

    def test_two_question_cap_survives_restart_and_keeps_recommendations(self):
        products = self.q.details([ADMIN], ['FIXED_VND'])
        turns = (('Tôi cần mug', '{"category":"mug"}', 'Bạn thích màu nào?'),
                 ('Màu trắng', '{"color":"white"}', 'Bạn thích chất liệu nào?'),
                 ('Gốm', '{"material":"ceramic"}', 'Bạn cần dùng ở đâu?'))
        for index, (message, update, question) in enumerate(turns):
            self.engine.store = ContextStore(self.store.path)
            result = self.run_turn(message, [FakeReply(update), audit(products, question=question)])
            self.assertEqual(result['outcome'], 'SUCCESS')
            self.assertEqual(result['reply'].endswith(question), index < 2)
            self.assertTrue(result['recommended_products'])


if __name__ == '__main__':
    unittest.main()
