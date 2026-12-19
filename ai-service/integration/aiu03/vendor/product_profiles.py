"""Short, factual retrieval profiles; raw catalog remains the response authority."""
import re


def compact_profile(product):
    # Identity appears BEFORE optional prose, including for very verbose products.
    parts = [f"Type: {product.get('leaf_category') or ''}",
             f"Brand: {product.get('brand') or 'unknown'}",
             f"Title: {str(product.get('title') or '')[:420]}"]
    for key in ('material', 'color', 'size_raw', 'product_dimensions_raw'):
        value = str(product.get(key) or '').strip()
        if value:
            parts.append(f'{key}: {value[:100]}')
    feature = re.sub(r'\s+', ' ', str(product.get('features') or ''))
    if feature:
        parts.append('Features: ' + feature[:450])
    return '\n'.join(parts)


def tokens(text):
    return re.findall(r'[\w]+', str(text).casefold())


def embedding_profile(product, tokenizer, max_tokens=128):
    """Allocate the short encoder's window, instead of truncating at random.

    BM25 and BGE retain the longer compact_profile. The dense encoder reserves
    space for type/brand/attributes and uses the rest for the product title.
    """
    def short(value, budget):
        ids=tokenizer.encode(str(value or ''),add_special_tokens=False)
        return tokenizer.decode(ids[:budget],skip_special_tokens=True)
    identity='; '.join([
        'Type: '+short(product.get('leaf_category'),14),
        'Brand: '+short(product.get('brand'),12),
        'Material: '+short(product.get('material'),6),
        'Color: '+short(product.get('color'),6),
        'Size: '+short(product.get('size_raw') or product.get('product_dimensions_raw'),10)])
    prefix=identity+'; Title: '
    budget=max_tokens-2-len(tokenizer.encode(prefix,add_special_tokens=False))
    text=prefix+short(product.get('title'),max(1,budget))
    # Decode/re-encode can change whitespace tokenization; bound it explicitly.
    ids=tokenizer.encode(text,add_special_tokens=False)
    while len(ids)>max_tokens-2:
        budget-=1
        text=prefix+short(product.get('title'),max(0,budget))
        ids=tokenizer.encode(text,add_special_tokens=False)
    return text
