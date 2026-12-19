"""Explicit exclusions and identity constraints; never silently relaxed."""
import re
import unicodedata


def accepts(product, slots):
    title = str(product.get('title') or '')
    brand = str(product.get('brand') or '').strip().casefold()
    for excluded in slots.get('excluded_brands') or []:
        if brand == excluded.strip().casefold():
            return False
        # Covers unknown/missing manufacturer metadata without substring matches.
        if not brand and re.search(r'(?<!\w)' + re.escape(excluded) + r'(?!\w)', title, re.I):
            return False
    named = slots.get('named_size')
    if named:
        text = ' '.join(str(product.get(k) or '') for k in ('title','size_raw'))
        if not re.search(r'(?<!\w)' + re.escape(named) + r'(?!\w)', text, re.I):
            return False
        if named.casefold() == 'twin' and re.search(r'\btwin\s+xl\b', text, re.I) and not re.search(r'\btwin\b(?!\s+xl)', text, re.I):
            return False
        if named.casefold() == 'king':
            ordinary = re.sub(r'\b(?:california|cal\.?|eastern california)\s+king\b', '', text, flags=re.I)
            if not re.search(r'\bking\b', ordinary, re.I):
                return False
    query = str(slots.get('retrieval_query') or '')
    category=unicodedata.normalize('NFKD',str(slots.get('category') or '').casefold().replace('đ','d'))
    category=''.join(c for c in category if not unicodedata.combining(c))
    if all(re.search(pattern,category) for pattern in (r'\bdao\b',r'\b(?:thia|muong)\b',r'\bnia\b')):
        evidence=title+' '+str(product.get('features') or '')
        if not all(re.search(pattern,evidence,re.I) for pattern in (r'\bkn(?:ife|ives)\b',r'\bforks?\b',r'\bspoons?\b')):
            return False
    if re.search(r'\bmay pha ca phe\b',category) and re.search(r'\bfrench press\b|\bpour.over\b|\bcoffee (?:mat|filter paper)\b',title,re.I):
        return False
    if slots.get('item_role') == 'primary' and re.search(r'vacuum|blender|air fryer|kettle|rice cooker|coffee maker|coffee machine', query, re.I):
        primary_title = re.split(r'\s+\+\s+', title, maxsplit=1)[0]
        if re.search(r'\breplacement\b|\b(?:filters?|bags?|liners?|covers?|gaskets?|blades?)\b.{0,40}\bfor\b', primary_title, re.I):
            return False
    # Explicit negative components have a deterministic veto in addition to the
    # semantic audit. A missing word is NOT proof that the component is absent.
    evidence = title + ' ' + str(product.get('features') or '')
    components = {'mug': r'\bmugs?\b', 'desk': r'\bdesks?\b', 'legs': r'\blegs?\b',
                  'handle': r'\bhandles?\b', 'wheels': r'\b(?:wheels?|casters?)\b'}
    for requirement in slots.get('requirements') or []:
        if not requirement.get('required') or requirement.get('polarity') != 'exclude':
            continue
        for name, pattern in components.items():
            if not re.search(pattern, requirement.get('value', ''), re.I):
                continue
            for match in re.finditer(pattern, evidence, re.I):
                before = evidence[max(0, match.start()-40):match.start()]
                after = evidence[match.end():match.end()+25]
                if re.search(r'(?:without|no|exclude[sd]?|does not (?:include|have))\s+(?:a\s+|any\s+)?$', before, re.I):
                    continue
                if re.match(r'\s*(?:are |is )?(?:not included|not supplied|sold separately)', after, re.I):
                    continue
                return False
    return True
