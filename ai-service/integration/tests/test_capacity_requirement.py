import json,unittest
from aiu04.guard import FakeReply
from aiu04.extraction import capacity_requirement
import test_aiu04_engine as fixture
from aiu03.fixtures import ADMIN

class CapacityTests(unittest.TestCase):
    setUp=fixture.EngineTests.setUp
    run_turn=fixture.EngineTests.run_turn

    def test_capacity_is_kept_as_requirement_instead_of_geometric_clarification(self):
        message='Tôi muốn cốc dung tích khoảng 11 oz.'
        requirement=dict(aspect='size',value='khoảng 11 oz',polarity='include',required=True,source=message)
        update=dict(category='mug',product_size_text='khoảng 11 oz',requirements=[requirement])
        result=self.run_turn(message,[FakeReply(json.dumps(update,ensure_ascii=False)),fixture.audit(self.q.details([ADMIN],['FIXED_VND']))])
        self.assertEqual(result['outcome'],'SUCCESS')
        self.assertEqual(result['action'],'SEARCH_PRODUCTS')
        self.assertIsNone(result['slots']['product_size_text'])
        self.assertIn(requirement,result['slots']['requirements'])
        self.assertEqual(len(self.client.calls),2)

    def test_volume_units_require_same_grounded_quantity_and_preserve_other_dimensions(self):
        for value in ('khoảng 11 oz','tối đa 350 ml','1.5 l','2 lít','25 cl','12 fl oz'):
            requirement=dict(aspect='feature',value=value)
            self.assertTrue(capacity_requirement(value,[requirement]),value)
            self.assertFalse(capacity_requirement(value,[]),value)
            self.assertFalse(capacity_requirement(value,[dict(aspect='feature',value='other')]),value)
        self.assertFalse(capacity_requirement('11 oz và 12 cm',[dict(aspect='size',value='11 oz và 12 cm')]))
        self.assertFalse(capacity_requirement('20 x 30 cm',[dict(aspect='size',value='20 x 30 cm')]))

    def test_ungrounded_volume_is_not_silently_dropped(self):
        update=dict(category='mug',product_size_text='11 oz',requirements=[dict(aspect='size',value='11 oz',polarity='include',required=True,source='ASSISTANT_ONLY')])
        result=self.run_turn('Tôi muốn cốc',[FakeReply(json.dumps(update))])
        self.assertEqual(result['action'],'ASK_HARD_SLOT')
        self.assertEqual(result['slots']['product_size_text'],'11 oz')
        self.assertFalse(result['slots']['requirements'])
