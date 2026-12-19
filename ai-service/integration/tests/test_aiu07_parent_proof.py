"""Exact parent-proof parser regression; no model, SQL or provider."""
from decimal import Decimal
import hashlib
import json
import unittest

from aiu07.fresh_phase import require_parent_proof, require_v3_parent_base
from aiu06.serial_runtime import SerialError
from src.catalog_validation import raw_json, CatalogInvalid


class ParentProofTests(unittest.TestCase):
    BODY = (b'{"proof_schema_version":"catalog-proof-v1","product_index":'
            b'{"input_vector_max_abs_tolerance":2e-7,"input_vector_min_cosine":0.999999999999}}')

    def test_verifier_decimal_result_matches_same_original_bytes(self):
        verified=raw_json(self.BODY)
        self.assertIsInstance(verified['product_index']['input_vector_max_abs_tolerance'],Decimal)
        self.assertNotEqual(verified,json.loads(self.BODY))  # Original failure.
        require_parent_proof(verified,self.BODY)

    def test_tiny_numeric_change_is_still_rejected_without_tolerance(self):
        verified=raw_json(self.BODY)
        verified['product_index']['input_vector_max_abs_tolerance']+=Decimal('0.000000000000000001')
        with self.assertRaisesRegex(SerialError,'MAINTENANCE_PARENT_PROOF_CHANGED'):
            require_parent_proof(verified,self.BODY)

    def test_changed_proof_identity_is_rejected(self):
        verified=raw_json(self.BODY)
        verified['proof_schema_version']='catalog-proof-v2'
        with self.assertRaisesRegex(SerialError,'MAINTENANCE_PARENT_PROOF_CHANGED'):
            require_parent_proof(verified,self.BODY)

    def test_duplicate_json_keys_are_not_normalized_away(self):
        with self.assertRaises(CatalogInvalid):
            require_parent_proof({'a':2},b'{"a":1,"a":2}')


class HistoricalV3ParentTests(unittest.TestCase):
    BASE = b'{"proof_schema_version":"catalog-proof-v2","version":"historical","tolerance":2e-7}'

    def envelope(self):
        # Historical source pins intentionally differ from the new launcher.
        proof=json.loads(self.BASE)
        proof.update(proof_schema_version='catalog-proof-v3',
                     base_retrieval_proof_sha256=hashlib.sha256(self.BASE).hexdigest(),
                     reranker={'historical_source_pin':'old-entry-hash-not-recertified'})
        return proof

    def test_unchanged_historical_envelope_keeps_exact_base_binding(self):
        require_v3_parent_base(json.dumps(self.envelope()).encode(),self.BASE)

    def test_changed_base_bytes_or_binding_are_rejected(self):
        body=json.dumps(self.envelope()).encode()
        with self.assertRaisesRegex(SerialError,'PARENT_BASE_CHANGED'):
            require_v3_parent_base(body,self.BASE.replace(b'2e-7',b'2.0e-7'))
        proof=self.envelope();proof['version']='different'
        with self.assertRaisesRegex(SerialError,'PARENT_BASE_CHANGED'):
            require_v3_parent_base(json.dumps(proof).encode(),self.BASE)

    def test_unexpected_envelope_fields_or_schema_are_rejected(self):
        for change in ({'extra':True},{'proof_schema_version':'catalog-proof-v2'}):
            proof=self.envelope();proof.update(change)
            with self.assertRaisesRegex(SerialError,'PARENT_BASE_CHANGED'):
                require_v3_parent_base(json.dumps(proof).encode(),self.BASE)

    def test_duplicate_parent_keys_are_rejected(self):
        with self.assertRaises(CatalogInvalid):
            require_v3_parent_base(b'{"a":1,"a":2}',self.BASE)
