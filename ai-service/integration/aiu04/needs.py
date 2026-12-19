"""C4-A reducer; no SQL, CSV, model, clock, client, or mutable module state."""
from copy import deepcopy
import re
from .vendor.slot_schema import SLOT_NAMES, validate_update
from .vendor.requirement_contract import grounded_updates, merge_requirements, normalized
from .vendor.money import explicit_budget


def empty_state():
    return dict(slots=dict.fromkeys(SLOT_NAMES),hard=[],shown=[],last_ids=[],last_relaxed={},history=[],asked=[],questions=0,ended=False)


def search_needs(slots, hard):
    # Evidence provenance may change when the customer restates a requirement.
    # Preserve that provenance in state, but it does not change the search scope.
    scope=deepcopy(slots)
    if scope.get('requirements'):
        scope['requirements']=[{k:v for k,v in row.items() if k!='source'} for row in scope['requirements']]
    return scope,list(hard)


def literal_edits(message, brands):
    result={}
    try: price=explicit_budget(message)
    except (ValueError,ArithmeticError): price=None
    if price: result['price_range']=price
    brands=sorted({b for b in brands if isinstance(b,str) and b.strip()},key=len,reverse=True)
    for match in re.finditer(r'\b(?:hãng|thương hiệu)\s+([^,.;!?\n]+)',message,re.I):
        prefix=message[max(0,match.start()-25):match.start()]
        if re.search(r'(?:không(?:\s+lấy|\s+phải|\s+cần)?|tránh)\s*$',prefix,re.I): continue
        value=match[1].strip()
        for brand in brands:
            if re.match(re.escape(brand)+r'(?!\w)',value,re.I): result['brand']=brand; break
    exclusions=[]
    for match in re.finditer(r'\b(?:không(?:\s+(?:lấy|chọn|mua|phải))?|tránh|loại(?:\s+bỏ)?)\s+(?:(?:hãng|thương hiệu)\s+)?([^,.;!?\n]+)',message,re.I):
        for brand in brands:
            if re.match(re.escape(brand)+r'(?!\w)',match[1].strip(),re.I): exclusions.append(brand); break
    if exclusions: result['excluded_brands']=list(dict.fromkeys(exclusions))
    return result


def same_kind(old, update, resolve_categories):
    if old.get('item_role') in ('primary','accessory') and update.get('item_role') in ('primary','accessory') and old['item_role']!=update['item_role']:
        return False
    if normalized(old.get('category') or '')==normalized(update['category']): return True
    def identities(slots):
        return {normalized(r['value']) for r in slots.get('requirements') or [] if r['aspect']=='product_type' and r['polarity']=='include'}
    if identities(old)&identities(update): return True
    return bool(set(resolve_categories(old.get('category') or '')) & set(resolve_categories(update['category'])))


def reduce_needs(previous, extracted, message, *, brands, resolve_categories):
    state=deepcopy(previous)
    proposed=deepcopy(extracted)
    explicit=literal_edits(message,brands)
    for key,value in explicit.items():
        if key=='excluded_brands': value=list(dict.fromkeys((proposed.get(key) or [])+value))
        proposed[key]=value
        if key in (proposed.get('clear_slots') or []): proposed['clear_slots'].remove(key)
    update=validate_update(proposed)
    if 'requirements' in update: update['requirements']=grounded_updates(update['requirements'],message)
    if update.get('category') and state['slots'].get('category') and not same_kind(state['slots'],update,resolve_categories):
        state=empty_state() | dict(history=state['history'])
    before=search_needs(state['slots'],state['hard'])
    hard=set(state['hard']); slots=state['slots']
    clear_aspects=set(update.get('clear_requirement_aspects',[]))
    aspects=dict(color='color',material='material',brand='brand',named_size='size',product_size_text='size',compatible_with='compatibility',parent_product='compatibility')
    for key in update.get('clear_slots',[]):
        slots[key]=None; hard.discard(key)
        if key in aspects: clear_aspects.add(aspects[key])
        state['asked']=list(dict.fromkeys(state['asked']+[key]))
    for key in SLOT_NAMES:
        if key not in update: continue
        if key=='requirements': continue
        slots[key]=list(dict.fromkeys((slots.get(key) or [])+update[key])) if key=='excluded_brands' else update[key]
    slots['requirements']=merge_requirements(slots.get('requirements'),update.get('requirements',[]),clear_aspects) or None
    for key in update.get('soft_constraints',[]):
        hard.discard(key)
        for requirement in slots.get('requirements') or []:
            if requirement['aspect']==key: requirement['required']=False
    for key in update.get('hard_constraints',[]):
        if slots.get(key): hard.add(key)
    if str(slots.get('brand') or '').casefold() in {b.casefold() for b in slots.get('excluded_brands') or []}:
        slots['brand']=None; hard.discard('brand')
    state['hard']=sorted(hard)
    if before!=search_needs(slots,state['hard']):
        state['shown']=[]; state['last_ids']=[]; state['last_relaxed']={}
        if 'retrieval_query' not in update: slots['retrieval_query']=None
    return state
