"""Resolve references to shown products without consuming new shopping criteria."""
import re

REFERENCE = re.compile(r'(?:mẫu|cái|sản phẩm)\s*(?:thứ\s*)?(\d+|đầu(?: tiên)?|một|hai|ba|bốn|năm)\b', re.I)
ORDINALS = {'đầu': 1, 'đầu tiên': 1, 'một': 1, 'hai': 2, 'ba': 3, 'bốn': 4, 'năm': 5}


def detail_references(message, products):
    """None means new criteria/other intent; [] means an unresolved product reference."""
    if re.search(r'\b(đổi|chuyển|tìm|mua|ưu tiên|bắt buộc|ngân sách|xem thêm|bỏ|không cần)\b', message, re.I):
        return None
    references = list(REFERENCE.finditer(message))
    ids = [p['product_id'] for p in products if re.search(r'(?<!\w)' + re.escape(str(p['product_id'])) + r'(?!\w)', message, re.I)]
    question = bool(re.search(r'giá bao nhiêu|chi tiết|so sánh|chất liệu|kích thước|thông tin|màu gì|hãng gì|giá', message, re.I))
    if not question:
        return None
    if ids:
        return ids
    if references:
        numbers = [int(m[1]) if m[1].isdigit() else ORDINALS[m[1].casefold()] for m in references]
        compact_compare = re.search(r'(?:mẫu|cái|sản phẩm)\s*(\d+)\s*(?:và|&)\s*(\d+)', message, re.I)
        if compact_compare:
            numbers = [int(compact_compare[1]), int(compact_compare[2])]
        if any(n < 1 or n > len(products) for n in numbers):
            return []
        return list(dict.fromkeys(products[n-1]['product_id'] for n in numbers))
    # Budget bounds without a specific previous product refer to a new search.
    if re.search(r'giá\s+(?:dưới|trên|từ|khoảng|tầm|tối đa)|(?:dưới|trên)\s*\d', message, re.I):
        return None
    if re.search(r'giá bao nhiêu|so sánh', message, re.I):
        return [p['product_id'] for p in products]
    # A mention of details can describe a new requirement (transparent material
    # that does not hide an object's details). Require a request to VIEW details
    # before bypassing extraction in a message without a product reference.
    if (re.search(r'\b(?:xem|cho\s+(?:tôi|mình)\s+(?:xem|biết)|hiển thị)\s+(?:thêm\s+)?(?:thông tin\s+)?chi tiết\b', message, re.I)
            or re.fullmatch(r'\s*chi tiết(?:\s+sản phẩm)?[.!? ]*', message, re.I)
            or re.search(r'\bchi tiết\b[^.!?]*(?:như thế nào|ra sao|không)\s*\?', message, re.I)):
        return [p['product_id'] for p in products]
    return None
