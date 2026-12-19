"""Internal v2 seam, not an HTTP capture or web consumer implementation."""
import json
import re
import math
from decimal import Decimal,InvalidOperation
from uuid import UUID
from .vendor.slot_schema import SLOT_NAMES, HARD_FIELDS, validate_update
from .vendor.requirement_contract import ASPECTS, validate_requirements
from .verifier import ParseError, strict_json

ACTIONS={'ASK_HARD_SLOT','ASK_SOFT_SLOT','SEARCH_PRODUCTS','END_SESSION','PRODUCT_DETAILS',
    'CLARIFY_PRODUCT','CLARIFY_CATEGORY','CLARIFY_COLOR','CLARIFY_MATERIAL','CLARIFY_NEED','CATALOG_EXHAUSTED','RETRY'}
OUTCOMES={'SUCCESS','REJECTED','FAILED','UNKNOWN'}
WARNINGS={'PARTIAL_VERIFICATION','RERANKER_OFF_CPU_CHECKPOINT','GLOBAL_TYPE_AUDIT',
    'NEAR_MATCH','NO_VERIFIED_MATCH','MISSING_CATALOG_FACTS','SCOPED_EXHAUSTED','CONTEXT_CHANGED'}


def extracted_update(raw):
    data=strict_json(raw)
    commands={'clear_slots':set(SLOT_NAMES),'hard_constraints':HARD_FIELDS,'soft_constraints':HARD_FIELDS,'clear_requirement_aspects':ASPECTS}
    if not isinstance(data,dict) or set(data)-set(SLOT_NAMES)-set(commands):raise ParseError('EXTRACTION_SCHEMA_INVALID')
    for key,value in data.items():
        if value is None:continue
        if key in commands:
            if not isinstance(value,list) or len(value)>24 or any(not isinstance(v,str) or v not in commands[key] for v in value):raise ParseError('EXTRACTION_SCHEMA_INVALID')
        elif key=='requirements':
            if not isinstance(value,list) or len(value)>24 or validate_requirements(value)!=value:raise ParseError('EXTRACTION_REQUIREMENT_INVALID')
        elif key=='excluded_brands':
            if not isinstance(value,list) or len(value)>20 or any(not isinstance(v,str) or not 1<=len(v.strip())<=100 for v in value):raise ParseError('EXTRACTION_SCHEMA_INVALID')
        elif not isinstance(value,str) or not 1<=len(value)<=1000:raise ParseError('EXTRACTION_SCHEMA_INVALID')
    validated=validate_update(data)
    for key in SLOT_NAMES:
        if data.get(key) not in (None,'','null') and key not in validated and key not in validated.get('clear_slots',[]):
            raise ParseError('EXTRACTION_SCHEMA_INVALID')
    # Keep conflicts for the reducer, which applies literal precedence first.
    return data


def encode_result(result):
    if (set(result)!={'protocol_version','session_id','outcome','action','reply','slots','hard_constraints','recommended_products','warnings','trace','error_code'}
            or result['protocol_version']!=2 or result['outcome'] not in OUTCOMES or result['action'] not in ACTIONS
            or not isinstance(result['reply'],str) or len(result['reply'])>12000
            or not isinstance(result['warnings'],list) or set(result['warnings'])-WARNINGS
            or not isinstance(result['recommended_products'],list) or len(result['recommended_products'])>5
            or not isinstance(result['slots'],dict) or set(result['slots'])!=set(SLOT_NAMES)
            or not isinstance(result['hard_constraints'],list) or set(result['hard_constraints'])-HARD_FIELDS):
        raise ParseError('ENGINE_RESULT_INVALID')
    if result['outcome']!='SUCCESS' and (result['action']!='RETRY' or result['recommended_products']):raise ParseError('ENGINE_FAILURE_INVALID')
    try:
        if str(UUID(result['session_id']))!=result['session_id']:raise ValueError()
    except (ValueError,TypeError,AttributeError):raise ParseError('SESSION_ID_INVALID') from None
    if result['outcome']=='SUCCESS' and result['error_code'] is not None:raise ParseError('ENGINE_FAILURE_INVALID')
    if result['error_code'] is not None and (not isinstance(result['error_code'],str) or not re.fullmatch('[A-Za-z0-9_]{1,80}',result['error_code'])):raise ParseError('ERROR_CODE_INVALID')
    for key,value in result['slots'].items():
        if value is None:continue
        if key=='requirements':
            if validate_requirements(value)!=value:raise ParseError('SLOT_SNAPSHOT_INVALID')
        elif key=='excluded_brands':
            if not isinstance(value,list) or len(value)>20 or any(not isinstance(v,str) or not 1<=len(v)<=100 for v in value):raise ParseError('SLOT_SNAPSHOT_INVALID')
        elif not isinstance(value,str) or not 1<=len(value)<=1000:raise ParseError('SLOT_SNAPSHOT_INVALID')
    allowed_trace={'engine_version','engine_sha256','config_epoch','catalog_version','publication_revision','fx_snapshot_id',
        'artifact_identity','ranking_mode','verifier_status','evidence','dispatches','context_revision','layer','provider_usage'}
    if not isinstance(result['trace'],dict) or set(result['trace'])-allowed_trace:raise ParseError('TRACE_ALLOWLIST_INVALID')
    trace=result['trace']
    usage=trace.get('provider_usage',[])
    if not isinstance(usage,list) or len(usage)>2:raise ParseError('PROVIDER_TRACE_INVALID')
    from .provider import MODEL,ENDPOINT,CEILINGS,CONTEXT
    for call in usage:
        fields={'phase','model','endpoint','prompt_tokens','completion_tokens','actual_cost_usd','state','generation_id','provider_http_decode_ms','max_tokens'}
        if not isinstance(call,dict) or set(call)!=fields or call.get('phase') not in CEILINGS:raise ParseError('PROVIDER_TRACE_INVALID')
        if (call['model']!=MODEL or call['endpoint']!=ENDPOINT or call['state']!='COMPLETED'
                or type(call['prompt_tokens']) is not int or not 0<=call['prompt_tokens']<=CONTEXT
                or type(call['completion_tokens']) is not int or not 0<=call['completion_tokens']<=CEILINGS[call['phase']]
                or call['max_tokens']!=CEILINGS[call['phase']]
                or type(call['provider_http_decode_ms']) not in (int,float) or not math.isfinite(call['provider_http_decode_ms']) or not 0<=call['provider_http_decode_ms']<=95000):
            raise ParseError('PROVIDER_TRACE_INVALID')
        if call['generation_id'] is not None and (not isinstance(call['generation_id'],str) or not re.fullmatch('[A-Za-z0-9_-]{1,128}',call['generation_id'])):raise ParseError('PROVIDER_TRACE_INVALID')
        try:
            cost=Decimal(call['actual_cost_usd'])
            if not isinstance(call['actual_cost_usd'],str) or not cost.is_finite() or cost<0:raise ValueError()
        except (InvalidOperation,ValueError,TypeError):raise ParseError('PROVIDER_TRACE_INVALID') from None
    if (not re.fullmatch('[0-9a-f]{64}',trace.get('engine_sha256',''))
            or type(trace.get('dispatches')) is not int or not 0<=trace['dispatches']<=2
            or type(trace.get('context_revision')) is not int or trace['context_revision']<0
            or trace.get('verifier_status') not in ('NOT_RUN','COMPLETE','PARTIAL')
            or trace.get('ranking_mode') not in ('not_run','hybrid_rrf','hybrid_bge')
            or not isinstance(trace.get('evidence'),list) or len(trace['evidence'])>12):raise ParseError('TRACE_SCHEMA_INVALID')
    identity=trace.get('artifact_identity')
    artifact_keys={'artifact_ref','proof_sha256','retrieval_config','retrieval_code','model_files'}
    bge_keys=artifact_keys|{'base_retrieval_proof_sha256','reranker'}
    if not isinstance(identity,dict) or set(identity) not in ({'fixture'},artifact_keys,bge_keys):raise ParseError('ARTIFACT_IDENTITY_INVALID')
    if 'fixture' in identity:
        if not isinstance(identity['fixture'],str) or not re.fullmatch('[A-Z_]{1,100}',identity['fixture']):raise ParseError('ARTIFACT_IDENTITY_INVALID')
    else:
        for field in ('proof_sha256','model_files'):
            if not isinstance(identity[field],str) or not re.fullmatch('[0-9a-f]{64}',identity[field]):raise ParseError('ARTIFACT_IDENTITY_INVALID')
        if not isinstance(identity['retrieval_code'],dict) or len(identity['retrieval_code'])>10 or any(not isinstance(h,str) or not re.fullmatch('[0-9a-f]{64}',h) for h in identity['retrieval_code'].values()):raise ParseError('ARTIFACT_IDENTITY_INVALID')
        serial=trace.get('engine_version')=='aiu06-bge-serial-v1'
        if serial:
            from aiu06.serial_identity import BASE_CONFIG as CONFIG
        else:
            from aiu03.retrieval import CONFIG
        if identity['retrieval_config']!=CONFIG:raise ParseError('ARTIFACT_CONFIG_INVALID')
        if set(identity)==bge_keys:
            if serial:
                from aiu06.serial_identity import identity as serial_identity
                expected_reranker=serial_identity()
            else:
                from aiu06.retrieval import MODEL as BGE_MODEL,REVISION,RANK_CONFIG,code_hashes,pinned_model_digest
                from pathlib import Path
                files=json.loads((Path(__file__).parents[1]/'aiu06/bge-model-files.json').read_text(encoding='utf-8'))
                expected_reranker=dict(model=BGE_MODEL,revision=REVISION,config=RANK_CONFIG,
                    code_sha256=code_hashes(),model_files_sha256=pinned_model_digest(files))
            matches=identity['reranker']==expected_reranker
            if serial and not matches:
                from .retained_artifacts import is_dialogue_parent
                matches=is_dialogue_parent(identity)
            if (not re.fullmatch('[0-9a-f]{64}',identity.get('base_retrieval_proof_sha256','')) or
                    not matches):raise ParseError('ARTIFACT_BGE_PIN_INVALID')
            if trace.get('engine_version')!=('aiu06-bge-serial-v1' if serial else 'aiu06-bge-v1') or trace.get('layer') not in ('GUARDED_PROVIDER','SYNTHETIC_PROVIDER_BGE'):
                raise ParseError('ARTIFACT_BGE_MODE_INVALID')
        elif trace.get('ranking_mode')=='hybrid_bge' or trace.get('layer')=='SYNTHETIC_PROVIDER_BGE':raise ParseError('ARTIFACT_BGE_MODE_INVALID')
    for item in trace['evidence']:
        if (not isinstance(item,dict) or set(item)!={'product_id','status','evidence','missing'}
                or item['status'] not in ('exact','suitable','uncertain','conflict') or not isinstance(item['evidence'],list)
                or not 1<=len(item['evidence'])<=8 or not isinstance(item['missing'],list) or len(item['missing'])>12):raise ParseError('TRACE_EVIDENCE_INVALID')
        from .vendor.audit_prompt import FIELDS
        if any(not isinstance(q,dict) or set(q)!={'field','quote'} or q['field'] not in FIELDS or not isinstance(q['quote'],str) or not 1<=len(q['quote'])<=500 for q in item['evidence']):raise ParseError('TRACE_EVIDENCE_INVALID')
    if len(json.dumps(result['trace'],ensure_ascii=False,allow_nan=False).encode())>65536:raise ParseError('TRACE_BOUND_INVALID')
    for p in result['recommended_products']:
        allowed={'product_id','content_revision','catalog_version','fx_snapshot_id','source_price_usd','effective_price_vnd','pricing_mode',
            'title','brand','material','color','match_type','relaxed_constraint','evidence'}
        if (not isinstance(p,dict) or set(p)-allowed or type(p.get('effective_price_vnd')) is not int
                or p['effective_price_vnd']<=0 or p.get('match_type') not in ('hard_match','near')
                or p.get('catalog_version')!=result['trace']['catalog_version']):raise ParseError('CARD_FACTS_INVALID')
    try:body=json.dumps(result,ensure_ascii=False,separators=(',',':'),allow_nan=False).encode('utf-8')
    except (ValueError,TypeError,UnicodeError):raise ParseError('ENGINE_ENCODING_INVALID') from None
    if len(body)>1024*1024:raise ParseError('ENGINE_RESPONSE_BOUND')
    return body
