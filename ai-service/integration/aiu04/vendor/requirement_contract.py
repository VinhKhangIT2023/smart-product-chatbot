"""Validated, evidence-bearing user requirements, independent of ranking scores."""
import re
import unicodedata

ASPECTS = {'product_type', 'brand', 'material', 'color', 'size', 'compatibility',
           'bundle', 'theme', 'origin', 'use_case', 'feature'}
SINGLE_ASPECTS = ASPECTS - {'feature', 'bundle'}


def normalized(value):
    value = unicodedata.normalize('NFKD', str(value).casefold().replace('đ', 'd'))
    return re.sub(r'\s+', ' ', ''.join(c for c in value if not unicodedata.combining(c))).strip()


def validate_requirements(value):
    if not isinstance(value, list):
        return None
    rows, seen = [], set()
    for item in value[:24]:
        if not isinstance(item, dict) or item.get('aspect') not in ASPECTS:
            continue
        if item.get('polarity') not in ('include', 'exclude') or type(item.get('required')) is not bool:
            continue
        if not all(isinstance(item.get(k), str) and 0 < len(item[k].strip()) <= 400 for k in ('value', 'source')):
            continue
        row = {k: item[k].strip() if isinstance(item[k], str) else item[k]
               for k in ('aspect', 'value', 'polarity', 'required', 'source')}
        key = (row['aspect'], normalized(row['value']), row['polarity'])
        if key not in seen:
            rows.append(row)
            seen.add(key)
    return rows


def grounded_updates(rows, message):
    """A new requirement must cite the latest user message, never assistant cards."""
    text = normalized(message)
    return [r for r in rows if normalized(r['source']) in text]


def merge_requirements(old, edits, clear_aspects=()):
    replace = set(clear_aspects) | {r['aspect'] for r in edits if r['aspect'] in SINGLE_ASPECTS}
    rows = [r for r in (old or []) if r['aspect'] not in replace]
    keys = {(r['aspect'], normalized(r['value']), r['polarity']) for r in rows}
    for row in edits:
        key = (row['aspect'], normalized(row['value']), row['polarity'])
        if key not in keys:
            rows.append(row)
            keys.add(key)
    return rows[-24:]
