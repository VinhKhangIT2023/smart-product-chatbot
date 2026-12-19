"""Pure validators for catalog-v1 raw wire bytes and exact shared VND policy.

No database, provider, filesystem or pointer mutation. The caller retains the
original bytes/hash; validation never canonicalizes the transmitted snapshot.
"""
from dataclasses import dataclass
from datetime import datetime, timezone
from decimal import Decimal, ROUND_HALF_UP, localcontext
import hashlib
import json
import re
from types import MappingProxyType
from urllib.parse import urlsplit
from uuid import UUID

ATTRIBUTES = tuple(('product_id title main_category price description image_url currency category_path leaf_category brand color material product_dimensions_raw size_raw style features details_json embedding_text has_valid_price has_image_url image_url_verified source_file source_row color_raw colors_json color_status color_rule color_needs_review size_dim1_cm size_dim2_cm size_source size_confidence size_status size_needs_review size_evidence size_rule size_basis size_label dq_flags').split())
MODES = frozenset({'USD_DERIVED', 'FIXED_VND'})
MAX_VND = 10**20 - 1
MAX_BODY = 2 * 1024 * 1024
MAX_PRODUCT = 256 * 1024
MAX_PRODUCTS = 40000
MAX_TAXONOMY = 10000


class CatalogInvalid(ValueError):
    """Safe code only, no payload or personal data in exceptions."""


def require(condition, code):
    if not condition: raise CatalogInvalid(code)


def text(value, *, nullable=False, limit=65535):
    if value is None and nullable: return None
    require(isinstance(value, str) and '\0' not in value, 'CATALOG_STRING_INVALID')
    try: size = len(value.encode('utf-8', errors='strict'))
    except UnicodeError: raise CatalogInvalid('CATALOG_UNICODE_INVALID') from None
    require(size <= limit, 'CATALOG_FIELD_TOO_LARGE')
    return value


def uuid(value, *, nullable=False, v4=False):
    if value is None and nullable: return None
    text(value, limit=36)
    try: parsed = UUID(value)
    except (ValueError, AttributeError): raise CatalogInvalid('CATALOG_UUID_INVALID') from None
    require(str(parsed) == value and (not v4 or parsed.version == 4), 'CATALOG_UUID_INVALID')
    return value


def integer(value, minimum, maximum):
    require(type(value) is int and minimum <= value <= maximum, 'CATALOG_INTEGER_INVALID')
    return value


def decimal(value, *, nullable=False):
    if value is None and nullable: return None
    text(value, limit=25)
    require(re.fullmatch(r'[0-9]{1,12}(?:\.[0-9]{1,12})?', value) is not None, 'CATALOG_DECIMAL_INVALID')
    result = Decimal(value)
    require(result > 0, 'CATALOG_DECIMAL_INVALID')
    return result


def _pairs(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'CATALOG_DUPLICATE_JSON_KEY')
        result[key] = value
    return result


def _constant(value):
    raise CatalogInvalid('CATALOG_NONFINITE_JSON')


def raw_json(body, expected_sha256=None, *, limit=MAX_BODY):
    require(type(body) is bytes and 0 < len(body) <= limit, 'CATALOG_BODY_SIZE_INVALID')
    if expected_sha256 is not None:
        require(isinstance(expected_sha256, str) and re.fullmatch(r'[a-f0-9]{64}', expected_sha256) is not None and
                hashlib.sha256(body).hexdigest() == expected_sha256, 'CATALOG_RAW_HASH_MISMATCH')
    try:
        value = json.loads(body.decode('utf-8', errors='strict'), object_pairs_hook=_pairs, parse_constant=_constant, parse_float=Decimal)
    except CatalogInvalid: raise
    except (ValueError, UnicodeError, RecursionError): raise CatalogInvalid('CATALOG_JSON_INVALID') from None
    require(isinstance(value, dict), 'CATALOG_JSON_OBJECT_REQUIRED')
    return value


def fields(value, required, optional=()):
    require(isinstance(value, dict) and set(required) <= set(value) <= set(required) | set(optional), 'CATALOG_FIELD_SET_INVALID')


def epoch(value):
    # Preserve nanoseconds at the strict72h boundary; datetime alone truncates
    # ISO fractions beyond microseconds and can incorrectly extend eligibility.
    text(value, limit=40)
    match = re.fullmatch(r'(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(?:Z|\+00:00)', value)
    require(match is not None, 'CATALOG_UTC_TIMESTAMP_INVALID')
    try: base = datetime.strptime(match[1], '%Y-%m-%dT%H:%M:%S').replace(tzinfo=timezone.utc)
    except ValueError: raise CatalogInvalid('CATALOG_UTC_TIMESTAMP_INVALID') from None
    seconds = int((base - datetime(1970, 1, 1, tzinfo=timezone.utc)).total_seconds())
    return Decimal(seconds) + Decimal('0.' + (match[2] or '0'))


def now_epoch(now):
    require(isinstance(now, datetime) and now.tzinfo is not None and now.utcoffset().total_seconds() == 0, 'CATALOG_CLOCK_MUST_BE_UTC')
    return epoch(now.isoformat())


@dataclass(frozen=True)
class FxSnapshot:
    id: str
    rate: Decimal
    source_seconds: Decimal
    fetched_seconds: Decimal
    next_seconds: Decimal | None

    def available(self, now):
        age = now_epoch(now) - self.source_seconds
        return Decimal(0) <= age <= Decimal(72 * 3600)


def validate_fx(value, now):
    if value is None: return None
    fields(value, ('id', 'provider', 'base', 'quote', 'rate', 'source_updated_at', 'fetched_at', 'next_update_at', 'rounding', 'max_age_hours'))
    require(value['base'] == 'USD' and value['quote'] == 'VND' and value['rounding'] == 'HALF_UP' and type(value['max_age_hours']) is int and value['max_age_hours'] == 72, 'CATALOG_FX_POLICY_INVALID')
    require(bool(text(value['provider'], limit=64).strip()), 'CATALOG_FX_PROVIDER_MISSING')
    fx_id = uuid(value['id'])
    source, fetched = epoch(value['source_updated_at']), epoch(value['fetched_at'])
    require(source <= fetched <= now_epoch(now), 'CATALOG_FX_TIMESTAMP_ORDER_INVALID')
    next_time = epoch(value['next_update_at']) if value['next_update_at'] is not None else None
    require(next_time is None or next_time > source, 'CATALOG_FX_NEXT_TIME_INVALID')
    return FxSnapshot(fx_id, decimal(value['rate']), source, fetched, next_time)


@dataclass(frozen=True)
class Category:
    id: str
    name: str
    parent: str | None
    path: str
    leaf_label: str


@dataclass(frozen=True)
class Manifest:
    job_id: str
    parent_version: str | None
    product_count: int
    chunks: tuple[str, ...]
    taxonomy: tuple[Category, ...]
    fx: FxSnapshot | None
    sha256: str

    @property
    def schema_version(self):
        return 'catalog-v1'


def validate_manifest(body, now):
    value = raw_json(body)
    fields(value, ('job_id', 'parent_version', 'schema_version', 'product_count', 'chunks', 'fx_snapshot', 'taxonomy_count', 'taxonomy'))
    require(value['schema_version'] == 'catalog-v1', 'CATALOG_SCHEMA_UNSUPPORTED')
    job, parent = uuid(value['job_id']), uuid(value['parent_version'], nullable=True)
    count = integer(value['product_count'], 0, MAX_PRODUCTS)
    require(isinstance(value['chunks'], list) and len(value['chunks']) <= MAX_PRODUCTS, 'CATALOG_CHUNKS_INVALID')
    hashes = []
    for number, chunk in enumerate(value['chunks']):
        fields(chunk, ('number', 'sha256'))
        require(type(chunk['number']) is int and chunk['number'] == number and isinstance(chunk['sha256'], str) and
                re.fullmatch(r'[a-f0-9]{64}', chunk['sha256']) is not None, 'CATALOG_CHUNK_NUMBER_OR_HASH_INVALID')
        hashes.append(chunk['sha256'])
    require((count == 0) == (len(hashes) == 0) and len(hashes) <= count, 'CATALOG_COUNT_CHUNKS_INCONSISTENT')
    taxonomy_count = integer(value['taxonomy_count'], 0, MAX_TAXONOMY)
    require(isinstance(value['taxonomy'], list) and len(value['taxonomy']) == taxonomy_count, 'CATALOG_TAXONOMY_COUNT_INVALID')
    categories, by_id, paths = [], {}, set()
    for item in value['taxonomy']:
        fields(item, ('category_id', 'name', 'parent_id', 'normalized_path', 'leaf_label'))
        category = Category(uuid(item['category_id']), text(item['name'], limit=1020), uuid(item['parent_id'], nullable=True),
                            text(item['normalized_path'], limit=32768), text(item['leaf_label'], limit=1020))
        require(category.name.strip() == category.name and bool(category.name) and category.leaf_label == category.name,
                'CATALOG_CATEGORY_NAME_INVALID')
        require(category.id not in by_id and category.path not in paths, 'CATALOG_TAXONOMY_DUPLICATE')
        by_id[category.id] = category
        paths.add(category.path)
        categories.append(category)
    for category in categories:
        require(category.parent is None or category.parent in by_id, 'CATALOG_TAXONOMY_PARENT_MISSING')
        parent_node = by_id[category.parent] if category.parent else None
        require(category.path == (parent_node.path + ' > ' + category.name if parent_node else category.name), 'CATALOG_TAXONOMY_PATH_INVALID')
        seen, node = set(), category
        while node:
            require(node.id not in seen and len(seen) < 32, 'CATALOG_TAXONOMY_CYCLE_OR_DEPTH')
            seen.add(node.id)
            node = by_id.get(node.parent)
    require(count == 0 or bool(categories), 'CATALOG_TAXONOMY_EMPTY')
    return Manifest(job, parent, count, tuple(hashes), tuple(categories), validate_fx(value['fx_snapshot'], now), hashlib.sha256(body).hexdigest())


def vnd_from_usd(usd, rate):
    require(isinstance(usd, Decimal) and isinstance(rate, Decimal) and usd.is_finite() and rate.is_finite() and usd > 0 and rate > 0, 'CATALOG_MONEY_INVALID')
    with localcontext() as context:
        context.prec = 64
        price = (usd * rate).quantize(Decimal(1), rounding=ROUND_HALF_UP)
    require(0 < price <= MAX_VND, 'CATALOG_VND_OUT_OF_RANGE')
    return int(price)


@dataclass(frozen=True)
class Product:
    id: str
    revision: int
    category_id: str
    sellable: bool
    source: str
    attributes: MappingProxyType
    source_usd: Decimal | None
    pricing_mode: str
    price_vnd: int | None
    fx_snapshot_id: str | None
    media: tuple[tuple[int, str], ...]


def validate_product(value, manifest):
    fields(value, ('product_id', 'content_revision', 'category_id', 'sellable', 'source', 'attributes', 'source_price_usd', 'pricing_mode', 'effective_price_vnd', 'fx_snapshot_id'), ('media',))
    product_id = text(value['product_id'], limit=64)
    require(re.fullmatch(r'[A-Za-z0-9_-]{1,64}', product_id) is not None and isinstance(value['source'], str) and value['source'] in {'DATASET1', 'ADMIN'}, 'CATALOG_ID_OR_SOURCE_INVALID')
    if value['source'] == 'ADMIN': uuid(product_id, v4=True)
    revision = integer(value['content_revision'], 1, 2**63 - 1)
    require(type(value['sellable']) is bool and isinstance(value['pricing_mode'], str) and value['pricing_mode'] in MODES, 'CATALOG_SELLABLE_OR_MODE_INVALID')
    uuid(value['category_id'])
    category = next((c for c in manifest.taxonomy if c.id == value['category_id']), None)
    require(category is not None, 'CATALOG_PRODUCT_CATEGORY_MISSING')
    attrs = value['attributes']
    fields(attrs, ATTRIBUTES)
    for name in ATTRIBUTES: text(attrs[name], nullable=True)
    require(attrs['product_id'] == product_id, 'CATALOG_ATTRIBUTE_ID_MISMATCH')
    require(attrs['category_path'] is not None and ' > '.join(p.strip() for p in attrs['category_path'].split('>')) == category.path and
            attrs['leaf_category'] is not None and attrs['leaf_category'].strip() == category.leaf_label, 'CATALOG_PRODUCT_TAXONOMY_MISMATCH')
    for field in ('details_json', 'colors_json'):
        if attrs[field] is not None:
            try: parsed = json.loads(attrs[field], object_pairs_hook=_pairs, parse_constant=_constant)
            except CatalogInvalid: raise
            except (ValueError, RecursionError): raise CatalogInvalid('CATALOG_JSON_CELL_INVALID') from None
            require(isinstance(parsed, dict if field == 'details_json' else list), 'CATALOG_JSON_CELL_TYPE_INVALID')
    for flag in ('has_valid_price', 'has_image_url', 'image_url_verified', 'color_needs_review', 'size_needs_review'):
        require(attrs[flag] in (None, '0', '1'), 'CATALOG_ATTRIBUTE_FLAG_INVALID')
    for dimension in ('size_dim1_cm', 'size_dim2_cm'):
        decimal(attrs[dimension], nullable=True)
    if attrs['source_row'] is not None:
        require(re.fullmatch(r'[0-9]{1,19}', attrs['source_row']) is not None and int(attrs['source_row']) <= 2**63 - 1, 'CATALOG_SOURCE_ROW_INVALID')
    usd = decimal(value['source_price_usd'], nullable=True)
    require(decimal(attrs['price'], nullable=True) == usd and (usd is None or attrs['currency'] == 'USD'), 'CATALOG_SOURCE_PRICE_MISMATCH')
    if value['source'] == 'ADMIN':
        require(attrs['source_file'] is None and attrs['source_row'] is None, 'CATALOG_ADMIN_FAKE_AMAZON_PROVENANCE')
    price = integer(value['effective_price_vnd'], 1, MAX_VND) if value['effective_price_vnd'] is not None else None
    fx_id = uuid(value['fx_snapshot_id'], nullable=True)
    if value['pricing_mode'] == 'FIXED_VND':
        require(fx_id is None and price is not None, 'CATALOG_FIXED_PRICE_INVALID')
    elif price is not None:
        require(usd is not None and manifest.fx is not None and fx_id == manifest.fx.id and price == vnd_from_usd(usd, manifest.fx.rate), 'CATALOG_DERIVED_PRICE_OR_FX_MISMATCH')
    else:
        require(fx_id is None, 'CATALOG_NULL_PRICE_HAS_FX')
    if value['sellable']:
        require(price is not None and attrs['title'] is not None and bool(attrs['title'].strip()), 'CATALOG_SELLABLE_PRICE_OR_TITLE_MISSING')
    media = value.get('media', [])
    require(isinstance(media, list) and len(media) <= 10, 'CATALOG_MEDIA_COUNT_INVALID')
    images, positions = [], set()
    for image in media:
        fields(image, ('position', 'url'), ('content_type', 'source', 'verification'))
        position = integer(image['position'], 0, 9)
        url = text(image['url'], limit=4096)
        try: parts = urlsplit(url)
        except ValueError: raise CatalogInvalid('CATALOG_MEDIA_URL_INVALID') from None
        # Same-origin public web assets are metadata only; AI never fetches media.
        local_asset = re.fullmatch(r'/media/[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}', url) is not None
        require(local_asset or (parts.scheme.lower() == 'https' and bool(parts.hostname) and parts.username is None and parts.password is None and not parts.fragment and
                not any(ord(c) < 33 or ord(c) == 127 for c in url)), 'CATALOG_MEDIA_URL_INVALID')
        require(position not in positions, 'CATALOG_MEDIA_POSITION_DUPLICATE')
        positions.add(position)
        images.append((position, url))
    # A size bound only; never use these bytes for storage or manifest hashes.
    # Compact encoding matches the web freezer's product encoding without
    # adding whitespace that could reject a valid near-limit product.
    try:
        size = len(json.dumps(value, ensure_ascii=False, separators=(',', ':'), allow_nan=False).encode('utf-8'))
    except (TypeError, ValueError, UnicodeError, RecursionError):
        raise CatalogInvalid('CATALOG_PRODUCT_JSON_INVALID') from None
    require(size <= MAX_PRODUCT, 'CATALOG_PRODUCT_TOO_LARGE')
    return Product(product_id, revision, category.id, value['sellable'], value['source'], MappingProxyType(dict(attrs)), usd,
                   value['pricing_mode'], price, fx_id, tuple(sorted(images)))


def validate_chunk(body, number, manifest):
    integer(number, 0, len(manifest.chunks) - 1)
    value = raw_json(body, manifest.chunks[number])
    fields(value, ('products',))
    require(isinstance(value['products'], list) and 0 < len(value['products']) <= manifest.product_count, 'CATALOG_CHUNK_PRODUCT_COUNT_INVALID')
    products = tuple(validate_product(p, manifest) for p in value['products'])
    require(len({p.id for p in products}) == len(products), 'CATALOG_CHUNK_DUPLICATE_PRODUCT')
    return products


def eligible(product, allowed_pricing_modes, fx, now):
    require(isinstance(allowed_pricing_modes, (list, tuple, set, frozenset)) and bool(allowed_pricing_modes) and
            all(isinstance(mode, str) and mode in MODES for mode in allowed_pricing_modes), 'CATALOG_ALLOWED_MODES_INVALID')
    if not product.sellable or product.price_vnd is None or product.pricing_mode not in allowed_pricing_modes: return False
    return product.pricing_mode == 'FIXED_VND' or (fx is not None and product.fx_snapshot_id == fx.id and fx.available(now))
