"""Finite offline staging model permits, independent of paid-provider grants."""
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import threading
from uuid import uuid4
from .serial_identity import AI, sha, sources, ACTIVE_GENERATION
from .serial_runtime import require

ROOT = AI / 'tmp/aiu-staging/aiu06/serial/product'


def read_permit(path):
    path = Path(path).resolve()
    require(path.is_relative_to(ROOT.resolve()) and path.name == 'approval.json', 'SERIAL_PRODUCT_PERMIT_ROOT')
    value = json.loads(path.read_bytes())
    require(set(value) == {'approved', 'scope', 'source', 'generation', 'expires_at_utc', 'max_cold_starts',
        'paid', 'demo_restart', 'cutover', 'basis'} and value['approved'] is True and
        value['scope'] == 'AIU06_SERIAL_STAGING_MODEL_PHASES' and value['paid'] is False and
        value['demo_restart'] is False and value['cutover'] is False and value['source'] == sources() and
        value['generation'] == ACTIVE_GENERATION and
        type(value['max_cold_starts']) is int and 1 <= value['max_cold_starts'] <= 16, 'SERIAL_PRODUCT_PERMIT_SCOPE')
    until = datetime.fromisoformat(value['expires_at_utc'])
    require(until.tzinfo is not None and 0 < (until-datetime.now(timezone.utc)).total_seconds() <= 1800,
        'SERIAL_PRODUCT_WINDOW_EXPIRED')
    return path, value, until


class ProductWindow:
    def __init__(self, path):
        self.path, self.permit, self.until = read_permit(path)
        self.lock = threading.Lock()
        self.count = 0
        with self.path.with_name('activation.json').open('x', encoding='utf-8') as stream:
            json.dump(dict(permit_sha256=sha(self.path), controller_pid=os.getpid()), stream)

    def available(self):
        try:
            _, value, _ = read_permit(self.path)
            return value == self.permit and self.count < value['max_cold_starts']
        except (ValueError, OSError, RuntimeError):
            return False

    def claim(self, case_sha):
        with self.lock:
            require(self.available(), 'SERIAL_PRODUCT_WINDOW_UNAVAILABLE')
            self.count += 1
            path = self.path.with_name('case-' + uuid4().hex + '.json')
            with path.open('x', encoding='utf-8') as stream:
                json.dump(dict(permit_sha256=sha(self.path), case_sha256=case_sha,
                    ordinal=self.count, controller_pid=os.getpid()), stream)
            return dict(serial_grant_path=str(path), serial_case_sha256=case_sha)


def verify_product_case(path, case_sha):
    path = Path(path).resolve()
    require(path.name.startswith('case-') and path.suffix == '.json', 'SERIAL_PRODUCT_CASE_ROOT')
    permit_path, permit, until = read_permit(path.with_name('approval.json'))
    activation = json.loads(path.with_name('activation.json').read_bytes())
    case = json.loads(path.read_bytes())
    require(set(case) == {'permit_sha256', 'case_sha256', 'ordinal', 'controller_pid'} and
        case['permit_sha256'] == activation['permit_sha256'] == sha(permit_path) and
        case['case_sha256'] == case_sha and case['controller_pid'] == activation['controller_pid'] == os.getppid() and
        type(case['ordinal']) is int and 1 <= case['ordinal'] <= permit['max_cold_starts'], 'SERIAL_PRODUCT_CASE_BINDING')
    with path.with_suffix('.claimed').open('x', encoding='utf-8') as stream:
        json.dump(dict(case_sha256=case_sha), stream)
    return until
