"""Exact immutable catalog binding retained across the dialogue-only update.

This is not a wildcard for old code. The record is pinned with the runtime,
and both the artifact reference and the whole proof digest must also match.
"""
import json
from pathlib import Path


def is_dialogue_parent(artifact):
    parent = json.loads(Path(__file__).with_name('dialogue-parent.json').read_bytes())
    return (artifact['artifact_ref'] == parent['ref']
            and artifact['proof_sha256'] == parent['proof_sha256']
            and artifact['reranker'] == parent['identity'])
