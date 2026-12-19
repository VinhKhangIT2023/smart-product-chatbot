"""Daily provider accounting for the 100-message mode, on the shared ledger."""
from decimal import Decimal
from contextlib import closing

from aiu04.shared_accounting import SharedBudget


class DailyBudget(SharedBudget):
    def local_admission(self):
        gate=super().local_admission()
        if not gate['available']:return gate
        # Match the mandatory pre-HTTP drain gate before accepting another
        # customer turn; unknown calls must not create more dispatch records.
        if Decimal(self.summary()['unresolved_reserved_usd'])>0:
            return dict(available=False,code='LIVE_LEDGER_DRAIN_REQUIRED')
        return gate

    def _augment(self, db, summary):
        value = super()._augment(db, summary)
        day = value["local_day"]
        count = db.execute(
            "SELECT COUNT(*) FROM continuous_reservations x "
            "JOIN aiu04_reservations r ON r.id=x.id "
            "LEFT JOIN standing_calls s ON s.request_id=r.call_id "
            "WHERE (r.state='RESERVED' AND r.local_day=?) OR s.local_day=?",
            (day, day)).fetchone()[0]
        # Each accepted message can issue at most extraction + verifier.
        # The old policy rows remain evidence for the older operating mode.
        value.update(claims=count, max_requests=200,
                     available_usd=str(max(Decimal(0), Decimal(200-count) * Decimal("0.016"))),
                     operating_mode="CONTINUOUS_100_VN")
        return value


def prepare_schema(path):
    import sqlite3
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("CREATE TABLE IF NOT EXISTS continuous_reservations("
                   "id TEXT PRIMARY KEY REFERENCES aiu04_reservations(id))")
