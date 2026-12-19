"""Pure checks for the accepted AIU07 finite-session design.

These checks do not open a session or authorize model/provider/ledger access.
The eventual concrete grant must call them inside its existing atomic ledger
and context boundaries, using durable usage and independently verified pins.
No environment, files, network, model imports or timers are started here.
"""
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
import hashlib
import hmac
import math
import re
from uuid import UUID

from aiu04.guard import GuardError


WINDOW_SECONDS = 1800
MAX_PAID_TURNS = 3
MAX_POSTS = 6
MAX_USD = Decimal('0.09')
# Two endpoint/key GETs at startup, two per paid-turn admission and two per
# phase preparation: 2 + 2 * 3 + 2 * 6. See GuardedTurn and provider.py.
# This bound must be checked against the actual caller graph before activation.
MAX_METADATA_GETS = 20
PHASE_BOUNDS = {'extraction': Decimal('0.014'), 'verifier': Decimal('0.016')}
PUBLICATION_MODE = 'SYNC_BEFORE_SESSION_PIN_DURING_SESSION'


@dataclass(frozen=True)
class SessionProfile:
    name: str
    scope: str
    policy_schema: str
    window_seconds: int
    paid_turns: int
    posts: int
    usd: Decimal
    metadata: int
    minilm_starts: int
    bge_starts: int


DEMO3 = SessionProfile('DEMO3', 'AIU07_SELECTED_CONVERSATION',
                       'aiu07-session-policy-v1', 1800, 3, 6, Decimal('0.09'), 20, 4, 3)
M9A5 = SessionProfile('M9A5', 'M9A_SELECTED_CONVERSATION',
                      'm9a-session-policy-v1', 3600, 5, 10, Decimal('0.15'), 32, 6, 5)


def session_profile(name='DEMO3'):
    require(type(name) is str and name in ('DEMO3', 'M9A5'), 'SESSION_PROFILE_INVALID')
    return DEMO3 if name == 'DEMO3' else M9A5


def manifest_profile(manifest):
    scope = manifest.get('scope')
    require(scope in (DEMO3.scope, M9A5.scope), 'SESSION_MANIFEST_SCOPE_INVALID')
    profile = DEMO3 if scope == DEMO3.scope else M9A5
    validate_policy(manifest.get('policy'), profile=profile)
    return profile


def checked_profile(profile):
    # Identity prevents a caller constructing a permissive lookalike profile.
    require(profile is DEMO3 or profile is M9A5, 'SESSION_PROFILE_INVALID')
    return profile


def require(condition, code):
    if not condition:
        raise GuardError(code)


def validate_policy(value, *, profile=DEMO3):
    """Reject stale AIU06 policies, unknown fields and implicit renewals."""
    profile = checked_profile(profile)
    expected = dict(schema=profile.policy_schema, window_seconds=profile.window_seconds,
                    max_paid_turns=profile.paid_turns, max_posts=profile.posts,
                    max_usd=str(profile.usd), max_metadata_gets=profile.metadata,
                    publication_mode=PUBLICATION_MODE, auto_renew=False)
    require(type(value) is dict and value.keys() == expected.keys(), 'SESSION_POLICY_SCHEMA')
    require(all(type(value[key]) is type(want) and value[key] == want
                for key, want in expected.items()), 'SESSION_POLICY_CHANGED')


def check_capacity(*, paid_turns, posts, liability_usd, phases, profile=DEMO3):
    """Check a prospective reservation against durable, grant-scoped usage.

    Liability includes settled actual cost, pending conservative bounds and
    UNKNOWN conservative charges. The caller must derive it under the shared
    ledger write lock; this function never resets or updates that ledger.
    paid_turns is the number including the currently claimed paid turn.
    """
    profile = checked_profile(profile)
    require(type(paid_turns) is int and 1 <= paid_turns <= profile.paid_turns,
            'SESSION_TURN_CAP')
    require(type(posts) is int and 0 <= posts <= profile.posts, 'SESSION_POST_CAP')
    require(type(liability_usd) is Decimal and liability_usd.is_finite()
            and liability_usd >= 0, 'SESSION_LIABILITY_INVALID')
    require(type(phases) is tuple and phases in (('extraction', 'verifier'), ('verifier',)),
            'SESSION_PAID_PHASES_INVALID')
    require(posts + len(phases) <= profile.posts, 'SESSION_POST_CAP')
    require(liability_usd + sum((PHASE_BOUNDS[p] for p in phases), Decimal(0)) <= profile.usd,
            'SESSION_USD_CAP')


def aware(value):
    return isinstance(value, datetime) and value.tzinfo is not None and value.utcoffset() is not None


@dataclass(frozen=True)
class OwnerPin:
    """Operator-selected owner and conversation; never an account wildcard."""
    owner_sha256: str
    sid_sha256: str
    security_revision: int

    def __post_init__(self):
        require(all(type(v) is str and re.fullmatch('[0-9a-f]{64}', v)
                    for v in (self.owner_sha256, self.sid_sha256)), 'SESSION_OWNER_PIN_INVALID')
        require(type(self.security_revision) is int and self.security_revision >= 0,
                'SESSION_OWNER_PIN_INVALID')

    def check(self, owner_boundary, sid, security_revision):
        require(type(owner_boundary) is str and 1 <= len(owner_boundary) <= 128
                and owner_boundary.isascii() and type(sid) is str and 1 <= len(sid) <= 128,
                'SESSION_OWNER_NOT_SELECTED')
        require(type(security_revision) is int and security_revision == self.security_revision
                and hmac.compare_digest(hashlib.sha256(owner_boundary.encode()).hexdigest(),
                                        self.owner_sha256)
                and hmac.compare_digest(hashlib.sha256(sid.encode()).hexdigest(), self.sid_sha256),
                'SESSION_OWNER_NOT_SELECTED')


@dataclass(frozen=True)
class SessionWindow:
    """No activation side effects; durable one-use activation belongs to the grant."""
    started_at: datetime
    started_monotonic: float
    profile: SessionProfile = DEMO3

    def __post_init__(self):
        checked_profile(self.profile)
        require(aware(self.started_at), 'SESSION_CLOCK_INVALID')
        require(type(self.started_monotonic) in (int, float)
                and math.isfinite(self.started_monotonic) and self.started_monotonic >= 0,
                'SESSION_CLOCK_INVALID')

    def check(self, now, monotonic_now):
        require(aware(now) and type(monotonic_now) in (int, float)
                and math.isfinite(monotonic_now), 'SESSION_CLOCK_INVALID')
        elapsed = (now - self.started_at).total_seconds()
        monotonic_elapsed = monotonic_now - self.started_monotonic
        require(0 <= elapsed < self.profile.window_seconds and 0 <= monotonic_elapsed < self.profile.window_seconds,
                'SESSION_WINDOW_CLOSED')


@dataclass(frozen=True)
class PublicationPin:
    generation: str
    ai_revision: int
    web_revision: int
    manifest_sha256: str
    proof_sha256: str
    fx_snapshot_id: str
    fx_valid_until: datetime

    def __post_init__(self):
        for value in (self.generation, self.fx_snapshot_id):
            try:
                valid = type(value) is str and str(UUID(value)) == value
            except (ValueError, AttributeError, TypeError):
                valid = False
            require(valid, 'SESSION_PUBLICATION_ID_INVALID')
        require(all(type(v) is int and v >= 0 for v in (self.ai_revision, self.web_revision)),
                'SESSION_PUBLICATION_REVISION_INVALID')
        require(all(type(v) is str and re.fullmatch('[0-9a-f]{64}', v)
                    for v in (self.manifest_sha256, self.proof_sha256)),
                'SESSION_PUBLICATION_HASH_INVALID')
        require(aware(self.fx_valid_until), 'SESSION_FX_TIME_INVALID')

    def check(self, current, session_started_at, now, *, profile=DEMO3):
        # Equality also detects FX-only refreshes and web/AI revision changes.
        require(type(current) is PublicationPin and current == self, 'SESSION_PUBLICATION_CHANGED')
        require(aware(session_started_at) and aware(now), 'SESSION_CLOCK_INVALID')
        profile = checked_profile(profile)
        require((self.fx_valid_until - session_started_at).total_seconds() >= profile.window_seconds
                and now < self.fx_valid_until, 'SESSION_FX_EXPIRED_OR_TOO_SHORT')
