"""Validate partial updates. Null means unmentioned; clear_slots is explicit deletion."""
import math
import re
from decimal import Decimal, InvalidOperation
from .requirement_contract import validate_requirements, ASPECTS

SLOT_NAMES = ('category', 'size_space', 'price_range', 'color', 'material', 'style',
              'brand', 'free_text', 'product_size_text', 'retrieval_query', 'item_role', 'named_size',
              'excluded_brands', 'requirements', 'parent_product', 'compatible_with')
HARD_FIELDS = {'color', 'brand', 'material'}


def parse_price_range(value):
    if not isinstance(value, str) or not re.fullmatch(r'\s*\d+(?:\.\d+)?\s*-\s*\d+(?:\.\d+)?\s*', value):
        return None
    try:
        lo, hi = (Decimal(v.strip()) for v in value.split('-'))
        if lo < 0 or hi < lo or hi > Decimal('1000000000000'):
            return None
        return lo, hi
    except InvalidOperation:
        return None


def validate_update(data):
    if not isinstance(data, dict):
        return {}
    result = {}
    for field in SLOT_NAMES:
        value = data.get(field)
        if field == 'requirements':
            rows = validate_requirements(value)
            if rows is not None:
                result[field] = rows
            continue
        if field == 'excluded_brands':
            if isinstance(value, list):
                result[field] = list(dict.fromkeys(v.strip() for v in value[:20]
                    if isinstance(v, str) and 0 < len(v.strip()) <= 100))
            continue
        if not isinstance(value, str) or not value.strip() or len(value) > 1000:
            continue
        value = value.strip()
        if value.lower() == 'null':
            continue
        if field == 'price_range':
            pair = parse_price_range(value)
            if pair is None:
                continue
            value = '-'.join(format(v, 'f') for v in pair)
        if field == 'item_role' and value not in ('primary', 'accessory', 'any'):
            continue
        result[field] = value
    for key, allowed in [('clear_slots', set(SLOT_NAMES)), ('hard_constraints', HARD_FIELDS),
                         ('soft_constraints', HARD_FIELDS), ('clear_requirement_aspects', ASPECTS)]:
        value = data.get(key)
        if isinstance(value, list):
            filtered = list(dict.fromkeys(v for v in value if isinstance(v, str) and v in allowed))
            if filtered:
                result[key] = filtered
    # Explicit deletion wins over a stale echoed value; an explicit downgrade wins
    # over an inconsistent hard flag from the model in the same partial update.
    cleared = set(result.get('clear_slots', []))
    softened = set(result.get('soft_constraints', []))
    for field in cleared:
        result.pop(field, None)
    for key, excluded in [('hard_constraints', cleared | softened), ('soft_constraints', cleared)]:
        if key in result:
            result[key] = [field for field in result[key] if field not in excluded]
    return result
