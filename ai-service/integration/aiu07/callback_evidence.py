"""Read the reviewed callback lineage; never start, probe, or grant a caller.

The approval pins the policy before activation. Per-run receipts are observations
created later by the existing callback supervisor, bound to this exact web PID.
"""
from pathlib import Path
from uuid import UUID
from aiu06 import authorization as auth
from .session_policy import require

SCRIPTS = ('invoke-payment-callback-local.ps1', 'run-payment-callback-local.ps1',
           'start-callback-demo.ps1', 'stop-callback-demo.ps1', 'callback_bridge.py')


def callback_callers(approval, web, *, require_running):
    root = auth.PRODUCT/'web-platform'
    policy = approval.get('callback_policy')
    require(type(policy) is dict and set(policy) == {'schema', 'source_pins', 'maximum_recoveries'}
            and policy['schema'] == 'aiu07-demo-callback-v1'
            and type(policy['maximum_recoveries']) is int and policy['maximum_recoveries'] == 3
            and policy['source_pins'] == {name: auth.sha(root/'scripts'/name) for name in SCRIPTS},
            'SESSION_CALLBACK_POLICY_CHANGED')
    if not require_running:
        return set()
    base = root/'tmp/payment-callback'
    pointer = auth.read(base/'current.json')
    run_id = pointer.get('run_id')
    require(type(run_id) is str and __import__('re').fullmatch('[a-f0-9-]{36}',run_id)
            and str(UUID(run_id)) == run_id, 'SESSION_CALLBACK_RUN_INVALID')
    run = base/run_id
    supervisor = auth.read(run/'supervisor.json')
    require(pointer == supervisor and supervisor['web_pid'] == web['pid']
            and auth.process_time(supervisor['pid']) == auth.iso_process_time(supervisor['started_utc'])
            and supervisor['script_sha256'].lower() == policy['source_pins']['run-payment-callback-local.ps1']
            and not (run/'stop.requested').exists(), 'SESSION_CALLBACK_OWNER_CHANGED')
    bound_web = auth.read(run/'web.json')
    require(bound_web == web, 'SESSION_CALLBACK_WEB_CHANGED')
    state = auth.read(run/'status.json')
    require(state['state'] == 'RUNNING_OWNED_PAIR'
            and state['pair_receipt'] in {f'callback-process-managed{i}.json' for i in range(4)},
            'SESSION_CALLBACK_NOT_READY')
    pair = auth.read(run/state['pair_receipt'])
    bridge = pair['bridge_pid']
    require(pair['supervisor_pid'] == supervisor['pid'] and state['bridge_pid'] == bridge
            and state['agent_pid'] == pair['agent_pid']
            and auth.process_time(bridge) == auth.iso_process_time(pair['bridge_start_utc'])
            and auth.process_time(pair['agent_pid']) == auth.iso_process_time(pair['agent_start_utc'])
            and auth.python_processes().get(bridge) == supervisor['pid']
            and pair['bridge_script_sha256'].lower() == policy['source_pins']['callback_bridge.py']
            and pair['agent_exe_sha256'].lower() == 'd339bcbd0713233337e860163f5249eea679cf26750a5700510dbc241d201748'
            and auth.sha(root/'tmp/ngrok-portable/ngrok.exe') == pair['agent_exe_sha256'].lower()
            and pair['lifetime'] == 'OWNED_WEB_SESSION' and pair['web8080_public'] is False
            and pair['inspection_enabled'] is False and pair['raw_logging_enabled'] is False,
            'SESSION_CALLBACK_PAIR_CHANGED')
    for checks in ('local_checks', 'https_public_checks'):
        require(pair[checks] == {'/admin/users':404, '/auth/login':404, '/api/admin/media/test':404,
                                '/payments/vnpay/return':200, '/payments/vnpay/ipn':200},
                'SESSION_CALLBACK_ROUTE_CHANGED')
    return {bridge}
