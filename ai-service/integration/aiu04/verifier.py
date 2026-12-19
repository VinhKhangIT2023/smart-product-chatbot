"""Strict catalog quotes; partial audits never turn missing evidence into PASS."""
from collections import Counter
import hashlib
import json
import logging
from .vendor.audit_prompt import FIELDS, PROMPT


class ParseError(RuntimeError):
    pass


def strict_json(raw, *, limit=65536):
    if not isinstance(raw,str) or len(raw.encode('utf-8'))>limit: raise ParseError('JSON_BOUND_INVALID')
    def pairs(rows):
        result={}
        for key,value in rows:
            if key in result: raise ParseError('JSON_DUPLICATE_KEY')
            result[key]=value
        return result
    try:
        return json.loads(raw,object_pairs_hook=pairs,parse_constant=lambda _: (_ for _ in ()).throw(ParseError('JSON_NONFINITE')))
    except (ValueError,RecursionError,UnicodeError): raise ParseError('JSON_INVALID') from None


def evidence_rows(products):
    rows=[]
    for p in products:
        row={key:p.get(key) for key in ('product_id','catalog_version','fx_snapshot_id','effective_price_vnd','pricing_mode')}
        row['source_price_usd']=str(p['source_price_usd']) if p.get('source_price_usd') is not None else None
        for field in FIELDS:
            cap=3200 if field=='features' else 1800 if field=='description' else 1000
            row[field]=str(p.get(field) or '')[:cap]
        rows.append(row)
    return rows


def verify(products,slots,message,turn,*,dialogue_state=None):
    evidence=evidence_rows(products[:12])
    prompt=PROMPT;payload=dict(needs=slots,latest_user_message=message,products=evidence)
    if dialogue_state is not None:
        from .clarification import GUIDANCE,context
        prompt+=GUIDANCE;payload['clarification_context']=context(dialogue_state,message)
    raw=turn.call('verifier',[dict(role='system',content=prompt),dict(role='user',content=json.dumps(payload,ensure_ascii=False))])
    data=strict_json(raw)
    if not isinstance(data,dict) or set(data)-{'items','question'} or not isinstance(data.get('items'),list) or len(data['items'])>24:
        raise ParseError('VERIFIER_SCHEMA_INVALID')
    counts=Counter(r.get('product_id') for r in data['items'] if isinstance(r,dict) and isinstance(r.get('product_id'),str))
    expected={r['product_id']:r for r in evidence}
    accepted=[]; checks=[]; invalid=set(expected)-set(counts)
    rejected=Counter();quote_rejected=Counter()
    for item in data['items']:
        if not isinstance(item,dict): invalid.add('MALFORMED'); rejected['item_not_object']+=1; continue
        pid=item.get('product_id')
        if not isinstance(pid,str) or pid not in expected or counts[pid]!=1:
            invalid.add('UNKNOWN_OR_DUPLICATE'); rejected['unknown_or_duplicate_id']+=1; continue
        quotes=item.get('evidence'); missing=item.get('missing',[])
        valid=(item.get('status') in ('exact','suitable','uncertain','conflict')
            and isinstance(item.get('reason'),str) and len(item['reason'])<=600
            and isinstance(missing,list) and len(missing)<=12 and all(isinstance(m,str) and len(m)<=200 for m in missing)
            and isinstance(quotes,list) and 1<=len(quotes)<=8)
        if not valid:rejected['item_fields_invalid']+=1
        if valid:
            valid=all(isinstance(q,dict) and set(q)=={'field','quote'} and q['field'] in FIELDS
                and isinstance(q['quote'],str) and 1<=len(q['quote'])<=500 and q['quote'].strip()
                and q['quote'] in expected[pid][q['field']] for q in quotes)
            if not valid:
                rejected['evidence_invalid']+=1
                for q in quotes:
                    if not isinstance(q,dict) or set(q)!={'field','quote'}:quote_rejected['structure']+=1
                    elif q['field'] not in FIELDS:quote_rejected['field']+=1
                    elif not isinstance(q['quote'],str) or not 1<=len(q['quote'])<=500 or not q['quote'].strip():quote_rejected['bounds']+=1
                    elif q['quote'] not in expected[pid][q['field']]:quote_rejected['not_verbatim']+=1
        if not valid: invalid.add(pid); continue
        status='uncertain' if missing and item['status'] in ('exact','suitable') else item['status']
        checks.append(dict(product_id=pid,status=status,evidence=quotes,missing=missing))
        if status in ('exact','suitable'): accepted.append(pid)
    if not checks:
        # Content-free diagnostics only. Keep the rejection and public code;
        # never log prompts, product text, provider responses or user messages.
        logging.getLogger(__name__).warning('VERIFIER_AUDIT_REJECTED %s',json.dumps(dict(
            response_sha256=hashlib.sha256(raw.encode('utf-8')).hexdigest(),expected_count=len(expected),
            item_count=len(data['items']),valid_count=0,rejections=dict(rejected),quote_rejections=dict(quote_rejected)),sort_keys=True))
        raise ParseError('VERIFIER_UNAVAILABLE')
    question=data.get('question')
    if question is not None and (not isinstance(question,str) or not 8<=len(question)<=240 or question.count('?')!=1 or not question.endswith('?') or '\n' in question):
        raise ParseError('VERIFIER_QUESTION_INVALID')
    # Match handoff semantics: exact satisfies known preferences; suitable may
    # omit soft preferences. Stable sorting retains retrieval order per class.
    # Only already validated evidence is eligible; never pad or cross SKU facts.
    priority={r['product_id']: 0 if r['status']=='exact' else 1 for r in checks}
    selected=sorted((p for p in products if p['product_id'] in accepted),
                    key=lambda p:priority[p['product_id']])[:5]
    return selected,dict(status='PARTIAL' if invalid else 'COMPLETE',items=checks,question=question)
