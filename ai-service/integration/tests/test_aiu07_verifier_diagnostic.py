import json,unittest
from types import SimpleNamespace
from aiu04.verifier import verify,ParseError


class VerifierDiagnosticTests(unittest.TestCase):
    def invoke(self,items):
        products=[dict(product_id='sku',title='PRIVATE_CATALOG_TEXT',effective_price_vnd=100)]
        return verify(products,{},'PRIVATE_USER_MESSAGE',SimpleNamespace(call=lambda *a:json.dumps(dict(items=items,question=None))))

    def test_valid_verbatim_evidence_keeps_the_existing_result(self):
        item=dict(product_id='sku',status='suitable',reason='ok',evidence=[dict(field='title',quote='PRIVATE_CATALOG_TEXT')],missing=[])
        selected,audit=self.invoke([item]);self.assertEqual(selected[0]['product_id'],'sku');self.assertEqual(audit['status'],'COMPLETE')

    def test_empty_response_items_is_still_rejected_with_counts_only(self):
        with self.assertLogs('aiu04.verifier',level='WARNING') as logs,self.assertRaisesRegex(ParseError,'VERIFIER_UNAVAILABLE'):
            self.invoke([])
        message=logs.output[0];self.assertIn('"item_count": 0',message);self.assertNotIn('PRIVATE_',message)

    def test_invalid_quote_is_not_normalized_or_accepted_and_logs_no_text(self):
        item=dict(product_id='sku',status='suitable',reason='ok',evidence=[dict(field='title',quote='PRIVATE_HALLUCINATED_QUOTE')],missing=[])
        with self.assertLogs('aiu04.verifier',level='WARNING') as logs,self.assertRaisesRegex(ParseError,'VERIFIER_UNAVAILABLE'):
            self.invoke([item])
        message=logs.output[0];self.assertIn('"not_verbatim": 1',message);self.assertNotIn('PRIVATE_',message)

    def test_missing_fields_and_unknown_ids_remain_rejected(self):
        items=[dict(product_id='sku'),dict(product_id='other')]
        with self.assertLogs('aiu04.verifier',level='WARNING') as logs,self.assertRaisesRegex(ParseError,'VERIFIER_UNAVAILABLE'):
            self.invoke(items)
        message=logs.output[0];self.assertIn('"item_fields_invalid": 1',message);self.assertIn('"unknown_or_duplicate_id": 1',message)
