"""Reproduce paid02's guarded clarification without another provider call."""
import json
import unittest
from aiu04.guard import FakeReply
import test_aiu04_engine as fixture


class LiteralSizeFixtureTests(unittest.TestCase):
    def setUp(self):
        self.f=fixture.EngineTests('test_end_skips_all_provider_calls');self.f.setUp();self.addCleanup(self.f.doCleanups)

    def test_unitless_dimension_from_fixture_title_must_clarify_before_ranking(self):
        result=self.f.run_turn('Tôi muốn tìm Decorative Wrap20X28 Butterflies, giấy trang trí và gói quà, ngân sách tối đa 500000 VND.',
            [FakeReply(json.dumps(dict(category='giấy trang trí và gói quà',product_size_text='20X28',retrieval_query='Decorative Wrap 20X28 Butterflies gift wrapping paper')))])
        self.assertEqual(result['action'],'ASK_HARD_SLOT');self.assertEqual(result['outcome'],'SUCCESS')
        self.assertIn('đơn vị',result['reply']);self.assertEqual(self.f.ranker.calls,0)
        self.assertEqual([c['phase'] for c in self.f.client.calls],['extraction'])

    def test_clear_type_without_size_reaches_the_unchanged_ranking_and_verifier(self):
        rows=self.f.q.details([fixture.ADMIN],['FIXED_VND'])
        result=self.f.run_turn('Tôi muốn mua cốc uống cà phê, ngân sách tối đa 500000 VND. Tôi không có yêu cầu kích thước.',
            [FakeReply(json.dumps(dict(category='mug',retrieval_query='coffee mug'))),fixture.audit(rows)])
        self.assertEqual((result['outcome'],result['action']),('SUCCESS','SEARCH_PRODUCTS'))
        self.assertEqual(self.f.ranker.calls,1);self.assertEqual([c['phase'] for c in self.f.client.calls],['extraction','verifier'])
