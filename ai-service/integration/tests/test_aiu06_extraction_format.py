"""Prompt/strict-parser/shape telemetry fixtures, not real model evidence."""
import hashlib
import json
import unittest
from aiu04.extraction import extract,output_contract,format_diagnostic,ExtractionFormatError
from aiu04.guard import FakeReply
from aiu04.needs import empty_state
from aiu04.protocol import extracted_update
from aiu04.verifier import ParseError
from aiu04.vendor.slot_schema import SLOT_NAMES
import test_aiu04_engine as engine_fixture


class ExtractionFormatTests(unittest.TestCase):
    def test_valid_existing_contract_remains_strings_lists_and_nullable(self):
        update=dict(category='cốc',retrieval_query='ceramic mug',price_range='0-500000',color=None,excluded_brands=[],requirements=[dict(aspect='product_type',value='cốc',polarity='include',required=True,source='cốc')],soft_constraints=['color'])
        self.assertEqual(extracted_update(json.dumps(update,ensure_ascii=False)),update)
        contract=output_contract();self.assertFalse(contract['additionalProperties'])
        self.assertEqual(set(contract['properties']),set(SLOT_NAMES)|{'clear_slots','hard_constraints','soft_constraints','clear_requirement_aspects'})
        self.assertEqual(contract['properties']['requirements']['items']['properties']['required']['type'],'boolean')

    def test_prompt_describes_current_schema_without_changing_user_or_history(self):
        class Turn:
            def call(self,phase,messages):self.phase,self.messages=phase,messages;return '{"category":"cốc"}'
        turn=Turn();state=empty_state();message='cần cốc'
        self.assertEqual(extract(message,state,turn),dict(category='cốc'))
        payload=json.loads(turn.messages[-1]['content']);self.assertEqual(payload['latest_user_message'],message)
        self.assertEqual(payload['current_needs'],state['slots']);self.assertEqual(payload['output_contract'],output_contract())
        self.assertNotIn('response_format',payload);self.assertEqual(turn.phase,'extraction')

    def test_invalid_wrappers_objects_numbers_and_currency_remain_rejected(self):
        for value in (dict(slots=dict(category='cốc')),dict(price_range={'max':500000}),dict(price_range=500000),dict(price_range='0-500000 VND'),dict(hard_constraints=True)):
            with self.subTest(value=value),self.assertRaisesRegex(ParseError,'EXTRACTION_SCHEMA_INVALID'):extracted_update(json.dumps(value))

    def test_format_diagnostic_never_contains_values_or_unknown_names(self):
        raw=json.dumps({'PRIVATE_OWNER_TOKEN_SENTINEL':dict(value='PRIVATE_USER_VALUE_SENTINEL'),'price_range':dict(max='PRIVATE_PRICE_SENTINEL')})
        diagnostic=format_diagnostic(raw);encoded=json.dumps(diagnostic)
        self.assertEqual(diagnostic['response_sha256'],hashlib.sha256(raw.encode()).hexdigest())
        self.assertEqual(diagnostic['unknown_key_count'],1);self.assertEqual(diagnostic['fields']['price_range']['type'],'dict');self.assertFalse(diagnostic['price_range_valid'])
        for token in ('PRIVATE_OWNER_TOKEN_SENTINEL','PRIVATE_USER_VALUE_SENTINEL','PRIVATE_PRICE_SENTINEL'):self.assertNotIn(token,encoded)
        invalid=format_diagnostic('PRIVATE_NON_JSON_SENTINEL');self.assertFalse(invalid['json_valid']);self.assertNotIn('PRIVATE_NON_JSON_SENTINEL',json.dumps(invalid))

    def test_engine_records_only_shape_and_keeps_failed_cost_and_public_schema(self):
        case=engine_fixture.EngineTests();case.setUp();self.addCleanup(case.doCleanups)
        observations=[];case.engine.format_observer=lambda tid,diagnostic:observations.append(diagnostic)
        result=case.run_turn('cần mug',[FakeReply('{"slots":{"category":"PRIVATE_VALUE"}}')])
        self.assertEqual(result['outcome'],'FAILED');self.assertEqual(result['error_code'],'EXTRACTION_SCHEMA_INVALID');self.assertEqual(result['trace']['dispatches'],1)
        self.assertEqual(len(observations),1);self.assertNotIn('PRIVATE_VALUE',json.dumps(observations))
        self.assertNotIn('diagnostic',result['trace']);self.assertEqual(case.budget.summary()['used'],'0.0001')

    def test_secondary_diagnostic_io_error_does_not_replace_schema_failure(self):
        case=engine_fixture.EngineTests();case.setUp();self.addCleanup(case.doCleanups)
        def unavailable(*args):raise OSError('PRIVATE_FILESYSTEM_SENTINEL')
        case.engine.format_observer=unavailable
        with self.assertWarnsRegex(RuntimeWarning,'FORMAT_DIAGNOSTIC_IO_ERROR_OSError'):
            result=case.run_turn('cần mug',[FakeReply('{"slots":{}}')])
        self.assertEqual(result['error_code'],'EXTRACTION_SCHEMA_INVALID');self.assertEqual(result['outcome'],'FAILED');self.assertEqual(case.budget.summary()['used'],'0.0001')

