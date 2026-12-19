"""Reject obvious accessories misplaced in primary-appliance catalog categories.

This is a retrieval guard, not a rewrite of source labels or proof of all data quality.
"""
import re

RULES = {
    'Rice Cookers': (r'\brice\b.{0,90}\bcookers?\b', r'rice\s*wash|washing\s*tool|replacement|inner\s*pot|steamer\s*basket'),
    'Air Fryers': (r'\bair\s*fryers?\b', r'liners?|replacement|accessor(?:y|ies)|rack\s+for'),
    'Electric Kettles': (r'\bkettles?\b', r'replacement|cover\s+for|filter\s+for'),
    'Robotic Vacuums': (r'\brobot(?:ic)?\b|\broomba\b', r'replacement|accessor(?:y|ies)|filter\s+for|brush\s+for'),
}


def is_eligible_product(product):
    rule = RULES.get(product.get('leaf_category'))
    if not rule:
        return True
    title = product.get('title') or ''
    # A complete appliance sold together with an accessory kit is still an appliance.
    # Check the primary item before '+'; an accessory sold alone remains excluded.
    title = re.split(r'\s+\+\s+', title, maxsplit=1)[0]
    positive, negative = rule
    return bool(re.search(positive, title, re.I)) and not re.search(negative, title, re.I)
