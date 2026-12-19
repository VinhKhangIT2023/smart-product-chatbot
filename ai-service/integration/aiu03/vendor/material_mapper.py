"""Conservative exact material mapping. Mixtures do not count as a pure material."""
import re
import unicodedata

ALIASES = {
    'cotton': 'cotton', 'bong': 'cotton', 'vai cotton': 'cotton', 'vai bong': 'cotton',
    'go': 'wood', 'go tu nhien': 'wood', 'wood': 'wood',
    'nhua': 'plastic', 'plastic': 'plastic', 'inox': 'stainless steel', 'thep khong gi': 'stainless steel',
    'stainless steel': 'stainless steel', 'thuy tinh': 'glass', 'glass': 'glass',
    'gom': 'ceramic', 'ceramic': 'ceramic', 'su': 'porcelain', 'porcelain': 'porcelain',
    'kim loai': 'metal', 'metal': 'metal', 'nhom': 'aluminum', 'aluminum': 'aluminum',
    'silicone': 'silicone', 'polyester': 'polyester', 'polypropylene': 'polypropylene',
    'len': 'wool', 'wool': 'wool', 'linen': 'linen', 'lanh': 'linen',
    'cao su': 'rubber', 'rubber': 'rubber', 'tre': 'bamboo', 'bamboo': 'bamboo',
    'vai': 'fabric', 'fabric': 'fabric', 'microfiber': 'microfiber', 'canvas': 'canvas',
    'acrylic': 'acrylic', 'lucite': 'acrylic', 'mica': 'acrylic',
    'gang': 'cast iron', 'cast iron': 'cast iron', 'da': 'leather', 'leather': 'leather',
    'vinyl': 'vinyl', 'stoneware': 'stoneware', 'su xuong': 'bone china', 'bone china': 'bone china',
    'lua': 'silk', 'lua tu nhien': 'silk', 'silk': 'silk', 'satin': 'satin',
}


def resolve_material(value):
    if not isinstance(value, str):
        return None
    text = unicodedata.normalize('NFKD', value.casefold().replace('đ', 'd'))
    text = ''.join(c for c in text if not unicodedata.combining(c))
    return ALIASES.get(re.sub(r'\s+', ' ', text).strip())
