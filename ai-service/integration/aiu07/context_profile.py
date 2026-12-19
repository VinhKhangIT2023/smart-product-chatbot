"""Stable context epochs: source/config identity, never grant ID or start time."""
import hashlib
from aiu04.context import ContextStore
from aiu04.engine import engine_sha
from aiu04.provider import MODEL, ENDPOINT, CEILINGS, INPUT_BYTES
from aiu06.serial_identity import identity, canonical


def epochs():
    engine = dict(engine_sha256=engine_sha(), reranker=identity())
    config = dict(protocol_version=2, model=MODEL, endpoint=ENDPOINT,
                  output_tokens=CEILINGS, input_bytes=INPUT_BYTES,
                  context_ttl_seconds=ContextStore.TTL, turn_lease_seconds=480)
    return ('aiu07-' + hashlib.sha256(canonical(engine)).hexdigest()[:40],
            'aiu07-' + hashlib.sha256(canonical(config)).hexdigest()[:40])
