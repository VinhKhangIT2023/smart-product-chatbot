"""Restated evidence must not make previously shown products new again."""
from copy import deepcopy
import unittest
from aiu04.needs import empty_state, reduce_needs


class SameRequirementScopeTests(unittest.TestCase):
    def setUp(self):
        self.state=empty_state()
        self.state['slots'].update(category='cốc',retrieval_query='11 oz coffee mug',requirements=[
            dict(aspect='size',value='11 oz',polarity='include',required=True,source='dung tích 11 oz')])
        self.state.update(shown=['A','B'],last_ids=['A','B'])

    def reduce(self,update,message):
        return reduce_needs(self.state,update,message,brands=[],resolve_categories=lambda _:['mugs'])

    def test_new_quote_keeps_scope_and_updates_grounded_provenance(self):
        row=dict(self.state['slots']['requirements'][0],source='giữ nguyên nhu cầu 11 oz')
        result=self.reduce(dict(requirements=[row]),'giữ nguyên nhu cầu 11 oz, cho xem mẫu khác')
        self.assertEqual(result['shown'],['A','B'])
        self.assertEqual(result['slots']['requirements'][0]['source'],row['source'])
        self.assertEqual(self.state['slots']['requirements'][0]['source'],'dung tích 11 oz')

    def test_actual_criterion_changes_reset_scope(self):
        for field,value in [('value','15 oz'),('required',False),('polarity','exclude')]:
            row=dict(self.state['slots']['requirements'][0],source='đổi yêu cầu')
            row[field]=value
            with self.subTest(field=field):
                result=self.reduce(dict(requirements=[row]),'đổi yêu cầu')
                self.assertEqual(result['shown'],[])
                self.assertEqual(result['last_ids'],[])
        self.assertEqual(self.reduce(dict(clear_requirement_aspects=['size']),'bỏ dung tích')['shown'],[])
        self.assertEqual(self.reduce(dict(retrieval_query='large coffee mug'),'tìm cốc lớn')['shown'],[])


if __name__=='__main__':unittest.main()
