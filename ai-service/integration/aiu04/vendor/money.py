"""Pure money parser extracted without config/CSV imports."""
import re
from decimal import Decimal

AMOUNT = re.compile(r'(?<![\w.,])(?P<n>\d+(?:[.,]\d+)*)\s*(?P<u>triệu|trieu|nghìn|nghin|ngàn|ngan|tỷ|ty|tr|k|vnd|vnđ|đồng|đ)(?!\w)', re.I)

MULTIPLIERS = {'triệu': 1000000, 'trieu': 1000000, 'tr': 1000000, 'k': 1000,
               'nghìn': 1000, 'nghin': 1000, 'ngàn': 1000, 'ngan': 1000, 'tỷ': 1000000000, 'ty': 1000000000}

def money_number(raw, unit):
    # 500.000đ / 1,500,000 VND are thousands groups; 1,5 triệu is decimal.
    if re.fullmatch(r'\d{1,3}(?:[.,]\d{3})+', raw):
        raw = raw.replace('.', '').replace(',', '')
    elif raw.count('.') + raw.count(',') <= 1:
        raw = raw.replace(',', '.')
    else:
        raise ValueError('ambiguous money separators')
    return Decimal(raw) * MULTIPLIERS.get(unit.casefold(), 1)

def explicit_budget(message):
    """Return an unambiguous VND interval, otherwise None (never an invented budget)."""
    text = message.casefold()
    amounts = list(AMOUNT.finditer(text))
    if re.search(r'không\s+(?:cần\s+)?giới hạn|bỏ\s+(?:giới hạn\s+)?(?:giá|ngân sách)', text):
        return None
    if len(amounts) == 1:
        m = amounts[0]
        prefix = text[max(0, m.start()-50):m.start()]
        # Unit inherited in "200-300k" or "từ 200 đến 300k".
        lower = re.search(r'(\d+(?:[.,]\d+)*)\s*(?:-|–|đến|tới)\s*$', prefix)
        hi = money_number(m['n'], m['u'])
        if lower:
            lo = money_number(lower[1], m['u'])
        elif re.search(r'(?:không dưới|không nhỏ hơn)\s*$', prefix):
            lo, hi = hi, Decimal('1000000000000')
        elif re.search(r'không\s+.+\b(?:dưới|trên|ít hơn|hơn)\s*$', prefix):
            return None
        elif re.search(r'(?:không quá|không trên|không lớn hơn|tối đa|dưới|ít hơn|(?:giá|ngân sách|tầm|khoảng)\s*)\s*$', prefix) or AMOUNT.fullmatch(text.strip()):
            lo = Decimal(0)
        elif re.search(r'(?:tối thiểu|ít nhất|trên|hơn)\s*$', prefix):
            lo, hi = hi, Decimal('1000000000000')
        else:
            return None
    elif len(amounts) == 2:
        a, b = amounts
        if not re.fullmatch(r'\s*(?:-|–|đến|tới)\s*', text[a.end():b.start()]):
            return None
        lo, hi = money_number(a['n'], a['u']), money_number(b['n'], b['u'])
    else:
        return None
    if not 0 <= lo <= hi <= 1000000000000:
        return None
    return f'{lo:f}-{hi:f}'
