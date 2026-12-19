"""Handoff v3.2 catalog-aware question policy, adapted to durable v2 state/VND.

Reference: Ban_Giao_ChatBox_2026-10-18/GOI_CAP_NHAT/System_ChatBox/
src/dialogue_policy.py. Questions come from the evidence audit; the only
deterministic fallback in that policy is a meaningful candidate price spread.
Do not replace it with a fixed list of missing-slot questions.
"""
from decimal import Decimal
import re

from .vendor.requirement_contract import normalized


def next_question(state, products, audit, message):
    if re.search(r'không (?:cần )?hỏi thêm|đừng hỏi|khong hoi them', message, re.I) or state['questions'] >= 2:
        return None, None
    # Existing sessions stored literal questions, whereas the handoff stores
    # normalized clarify keys. Accept both without rewriting historical state.
    asked = set(state['asked'])
    asked.update('clarify:' + normalized(value) for value in state['asked'] if value.endswith('?'))
    question = audit.get('question')
    if question:
        key = 'clarify:' + normalized(question)
        if key not in asked and not any(question in m['content'] for m in state['history'][-6:]):
            return key, question
    if len(products) >= 2 and not state['slots'].get('price_range') and 'price_range' not in asked:
        # Use the authoritative selling prices, including fixed-VND products;
        # the handoff's USD estimate is not the integrated pricing contract.
        prices = [p['effective_price_vnd'] for p in products if p.get('effective_price_vnd', 0) > 0]
        if len(prices) >= 2 and max(prices) >= Decimal(min(prices)) * Decimal('1.5'):
            return 'price_range', 'Bạn muốn giới hạn ngân sách khoảng bao nhiêu để mình chọn sát hơn?'
    return None, None
