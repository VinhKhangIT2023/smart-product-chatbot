"""Require the independent aggregate monitor; individual model caps still apply."""
from datetime import datetime,timezone
from pathlib import Path
from aiu06 import authorization as auth
from .session_policy import require, DEMO3, checked_profile


def check(approval, root=None, *, profile=DEMO3):
    profile = checked_profile(profile)
    path=Path(approval['memory_policy_path']).resolve()
    require(path.is_relative_to((auth.AI/'tmp/aiu07/private').resolve())
            and auth.sha(path)==approval['memory_policy_sha256'],'P4_MEMORY_POLICY_CHANGED')
    policy=auth.read(path)
    require(policy['approved'] is True and policy['schema']=='aiu07-task-memory-v1'
            and policy['total_limit_bytes']==6000000000 and policy['stop_at_bytes']==5200000000
            and policy['host_floor_bytes']==1073741824 and policy['stop_available_bytes']==1342177280
            and policy['sample_ms']==250 and policy['window_seconds']==profile.window_seconds,'P4_MEMORY_PROFILE_CHANGED')
    if root is not None:
        require(str(Path(root).resolve()) in policy['signal_roots'],'P4_MEMORY_STOP_ROOT_MISSING')
    value=auth.read(path.with_name('memory-current.json'));now=datetime.now(timezone.utc)
    sampled=datetime.fromisoformat(value['utc']);expires=datetime.fromisoformat(value['expires_at'])
    require(value['policy_sha256']==approval['memory_policy_sha256'] and value['state']=='MONITORING'
            and 0<=(now-sampled).total_seconds()<=2 and now<expires
            and auth.process_time(value['pid'])==auth.iso_process_time(value['started_at_utc'])
            and value['private_commit_bytes']<5200000000 and value['available_bytes']>1342177280,
            'P4_MEMORY_WITNESS_NOT_FRESH')
