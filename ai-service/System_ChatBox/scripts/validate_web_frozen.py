"""Read exported frozen raw bytes; no DB, inference, publication or model build."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'System_ChatBox'))
from src.catalog_validation import eligible, require, validate_chunk, validate_manifest

VERSION = '03122b48-d778-4b52-bb51-e8b724cd0dc7'
EXPECTED = 'f6740bd109f77b9890f9bbddf9cc47d2db8e2c517e22a31b485eaac37d9ff060'


def main():
    output = ROOT / 'docs/verification/evidence/2026-10-10-A04/web-wire01.json'
    stage = ROOT / 'System_ChatBox/runtime-artifacts/generation-inputs' / VERSION
    require(not output.exists() and not stage.exists(), 'EXISTING_ARTIFACT_NO_OVERWRITE')
    now = datetime.now(timezone.utc)
    lines = (ROOT / 'tmp/a04-web-frozen01.hex.tsv').read_text('utf-8').splitlines()
    require(len(lines) == 38, 'FROZEN_EXPORT_COUNT_MISMATCH')
    rows = [line.split('\t') for line in lines]
    require(all(len(row) == 4 for row in rows) and rows[0][:3] == ['M', '-1', EXPECTED], 'FROZEN_EXPORT_FORMAT_MISMATCH')
    body = bytes.fromhex(rows[0][3])
    require(hashlib.sha256(body).hexdigest() == EXPECTED, 'FROZEN_MANIFEST_HASH_CHANGED')
    manifest = validate_manifest(body, now)
    ids, products, chunks, total = set(), [], [], len(body)
    for number, row in enumerate(rows[1:]):
        require(row[:3] == ['C', str(number), manifest.chunks[number]], 'FROZEN_CHUNK_FORMAT_MISMATCH')
        raw = bytes.fromhex(row[3])
        checked = validate_chunk(raw, number, manifest)
        for p in checked:
            require(p.id not in ids, 'FROZEN_ID_DUPLICATE')
            ids.add(p.id); products.append(p)
        chunks.append(raw); total += len(raw)
    require(len(products) == manifest.product_count == 15714 and total <= 256*1024*1024, 'FROZEN_PRODUCT_OR_BYTE_COUNT_MISMATCH')
    stage.mkdir(parents=True)
    (stage / 'manifest.json').write_bytes(body)
    for number, raw in enumerate(chunks): (stage / f'chunk-{number:05}.json').write_bytes(raw)
    receipt = dict(recorded_utc=now.isoformat(), outcome='PASS', layer='Actual immutable web MySQL frozen bytes, strict AI validator; no index or activation',
                   version=VERSION, manifest_sha256=EXPECTED, job_id=manifest.job_id,
                   product_count=len(products), unique_id_count=len(ids), chunks=len(chunks),
                   taxonomy_count=len(manifest.taxonomy), raw_total_bytes=total,
                   fx_snapshot_id=manifest.fx.id if manifest.fx else None,
                   fx_available_at_validation=manifest.fx.available(now) if manifest.fx else False,
                   eligible_all_modes=sum(eligible(p, ['USD_DERIVED','FIXED_VND'], manifest.fx, now) for p in products),
                   eligible_fixed_only=sum(eligible(p, ['FIXED_VND'], manifest.fx, now) for p in products),
                   input_directory=str(stage.relative_to(ROOT)).replace('\\','/'),
                   limits='Raw bytes copied read-only. No AI target DB write, READY proof, model build, public catalog, Qwen or normalization/media gate bypass.')
    output.write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps(receipt, ensure_ascii=False))


if __name__ == '__main__':
    try: main()
    except Exception as exc:
        print(json.dumps(dict(outcome='FAIL', error_type=type(exc).__name__, safe_code=str(exc) if type(exc).__name__ == 'CatalogInvalid' else None)))
        sys.exit(1)
