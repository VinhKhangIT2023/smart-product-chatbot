"""Controller-local drain observation; no recovery, refill or turn mutation."""
from contextlib import closing
from datetime import datetime,timezone
import json
import sqlite3
from aiu06.authorization import amount


def observe_drain(root,context,budget,manifest_sha,pid):
    if not (root/'drain.request').exists() or (root/'drained.json').exists():return
    with closing(sqlite3.connect(context.as_uri()+'?mode=ro',uri=True)) as db:
        active=db.execute("SELECT COUNT(*) FROM turns WHERE state IN ('CLAIMED','DISPATCHED')").fetchone()[0]
    summary=budget.summary()
    if active==0 and amount(summary['branch_reserved_usd'])==0 and amount(summary['unresolved_reserved_usd'])==0:
        with (root/'drained.json').open('x',encoding='utf-8') as f:
            json.dump(dict(manifest_sha256=manifest_sha,pid=pid,utc=datetime.now(timezone.utc).isoformat(),
                           active_turns=0,branch_reserved_usd='0',unresolved_reserved_usd='0'),f)
