"""Exact, one-cold-start free serial rehearsal grant. No paid authority."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path

from .serial_runtime import require

AI = Path(__file__).resolve().parents[2]


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def serial_sources():
    names = ('integration/aiu06/serial_runtime.py', 'integration/aiu06/serial_window.py',
             'scripts/aiu06_serial_phase.py', 'integration/aiu06/bge.py',
             'integration/aiu06/bge-model-files.json', 'integration/aiu06/bge-onnx-files.json',
             'integration/aiu06/retrieval.py', 'scripts/aiu06_serial_rehearsal.py',
             'scripts/aiu06_serial_rehearsal.ps1')
    return {name: sha(AI / name) for name in names}


class SerialWindow:
    """Grant comes from a reviewed file after a new explicit user decision."""
    def __init__(self, path):
        self.path = Path(path).resolve()
        self.activation = self.path.with_name('activation.json')

    def claim(self, case_sha):
        grant = json.loads(self.path.read_bytes())
        now = datetime.now(timezone.utc)
        until = datetime.fromisoformat(grant['expires_at_utc'])
        require(until.tzinfo is not None and 0 < (until-now).total_seconds() <= 600,
                'SERIAL_WINDOW_EXPIRED_OR_TOO_LONG')
        require(grant.get('approved') is True and grant.get('scope') == 'AIU06_SERIAL_FREE_REHEARSAL' and
                grant.get('paid') is False and grant.get('demo_restart') is False and
                type(grant.get('max_cold_starts')) is int and grant['max_cold_starts'] == 1 and
                type(grant.get('max_score_requests')) is int and grant['max_score_requests'] == 1 and
                grant.get('case_sha256') == case_sha and grant.get('source') == serial_sources(), 'SERIAL_WINDOW_SCOPE_INVALID')
        require(not self.activation.exists(), 'SERIAL_WINDOW_ALREADY_USED')
        with self.activation.open('x', encoding='utf-8') as stream:
            json.dump(dict(grant_sha256=sha(self.path), case_sha256=case_sha,
                           expires_at_utc=grant['expires_at_utc'], cold_starts=1, score_requests=1), stream)
        return dict(serial_grant_path=str(self.path), serial_case_sha256=case_sha)


def verify_child_activation(path, case_sha):
    path = Path(path).resolve()
    grant = json.loads(path.read_bytes())
    activation = json.loads(path.with_name('activation.json').read_bytes())
    until = datetime.fromisoformat(activation['expires_at_utc'])
    require(until.tzinfo is not None and datetime.now(timezone.utc) < until and
            grant.get('approved') is True and grant.get('scope') == 'AIU06_SERIAL_FREE_REHEARSAL' and
            grant.get('paid') is False and grant.get('demo_restart') is False and
            grant.get('source') == serial_sources() and activation['grant_sha256'] == sha(path) and
            activation['case_sha256'] == grant['case_sha256'] == case_sha and
            activation['cold_starts'] == activation['score_requests'] == 1, 'SERIAL_CHILD_GRANT_INVALID')
    with path.with_name('worker-claimed.json').open('x', encoding='utf-8') as stream:
        json.dump(dict(grant_sha256=sha(path), case_sha256=case_sha), stream)
    return until
