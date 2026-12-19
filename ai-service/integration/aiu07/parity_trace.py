"""Opt-in bounded synthetic-case sidecar. No network, model or DB imports."""
import hashlib
import json
from pathlib import Path
import re
import threading


class ParityTrace:
    """One exact approved five-turn case, independent of the v2 wire schema.

    Output events are append-only and explicitly pre/post commit. A collector
    must require COMMITTED, not infer persistence from a result event alone.
    """
    def __init__(self, root, case, *, run_id, engine_sha256, config_epoch):
        fields = {'schema', 'synthetic', 'case_id', 'input_sha256'}
        if (type(case) is not dict or set(case) not in (fields, fields | {'resume'})
                or case['schema'] != 'm9a-trace-case-v1' or case['synthetic'] is not True
                or not re.fullmatch('[A-Za-z0-9_-]{1,64}', case['case_id'])
                or type(case['input_sha256']) is not list or len(case['input_sha256']) != 5
                or any(type(x) is not str or not re.fullmatch('[a-f0-9]{64}', x) for x in case['input_sha256'])):
            raise ValueError('M9A_TRACE_CASE_INVALID')
        if (not re.fullmatch('[a-z0-9-]{1,32}', run_id) or not re.fullmatch('[a-f0-9]{64}', engine_sha256)
                or not isinstance(config_epoch, str) or not 1 <= len(config_epoch) <= 128):
            raise ValueError('M9A_TRACE_IDENTITY_INVALID')
        resume = case.get('resume')
        if 'resume' in case and (
                type(resume) is not dict or set(resume) != {'context_alias', 'revision'}
                or type(resume['revision']) is not int or resume['revision'] != 3
                or type(resume['context_alias']) is not str
                or not re.fullmatch('[a-f0-9]{64}', resume['context_alias'])):
            raise ValueError('M9A_TRACE_RESUME_INVALID')
        self.resume_alias = resume['context_alias'] if resume else None
        self.root = Path(root).resolve() / 'parity-trace'
        self.case = dict(case, input_sha256=list(case['input_sha256']))
        self.identity = dict(run=run_id, case=case['case_id'], side='integrated',
                             engine_sha256=engine_sha256, config_epoch=config_epoch)
        self.local = threading.local()
        self.context = None
        self.turns = resume['revision'] if resume else 0
        self.previous_committed = True
        self.lock = threading.RLock()

    def __call__(self, event, **data):
        with self.lock:
            if event == 'begin':
                if set(data) != {'sid', 'tid', 'message_sha256', 'context_revision'}:
                    raise ValueError('M9A_TRACE_FIELDS_INVALID')
                alias = hashlib.sha256(data['sid'].encode()).hexdigest()
                if (self.turns >= 5 or data['message_sha256'] != self.case['input_sha256'][self.turns]
                        or self.resume_alias is not None and alias != self.resume_alias
                        or self.context is not None and data['sid'] != self.context
                        or not re.fullmatch('[A-Za-z0-9-]{1,64}', data['tid'])):
                    raise ValueError('M9A_TRACE_INPUT_OR_CONTEXT_CHANGED')
                if not self.previous_committed:
                    raise ValueError('M9A_TRACE_PREVIOUS_TURN_UNRESOLVED')
                if type(data['context_revision']) is not int or data['context_revision'] != self.turns:
                    raise ValueError('M9A_TRACE_CONTEXT_REVISION_CHANGED')
                self.context = data['sid']
                self.turns += 1
                self.previous_committed = False
                self.local.tid = data['tid']
                self.local.sequence = 0
                self.local.bytes = 0
                self.local.state = 'begun'
                data = dict(input_sha256=data['message_sha256'], context_revision=data['context_revision'],
                            context_alias=alias)
            elif not hasattr(self.local, 'tid'):
                raise ValueError('M9A_TRACE_TURN_REQUIRED')
            if event in ('rrf', 'ranked', 'search_rank'):
                if set(data) != {'ids'} or type(data['ids']) is not list or len(data['ids']) > (16 if event == 'rrf' else 12):
                    raise ValueError('M9A_TRACE_RANK_INVALID')
                if any(type(x) is not str or not re.fullmatch('[A-Za-z0-9_-]{1,64}', x) for x in data['ids']) or len(set(data['ids'])) != len(data['ids']):
                    raise ValueError('M9A_TRACE_RANK_INVALID')
            elif event == 'needs':
                if set(data) != {'slots', 'hard'} or type(data['slots']) is not dict or type(data['hard']) is not list:
                    raise ValueError('M9A_TRACE_NEEDS_INVALID')
            elif event == 'result':
                if set(data) != {'outcome', 'action', 'ids', 'warnings', 'context_revision', 'catalog_version', 'fx_snapshot_id',
                                 'slots', 'hard', 'ranking_mode', 'verifier_status', 'matches'}:
                    raise ValueError('M9A_TRACE_FIELDS_INVALID')
            elif event == 'committed':
                if data != {'context_revision': self.turns}:
                    raise ValueError('M9A_TRACE_COMMIT_INVALID')
            elif event == 'error':
                if set(data) != {'outcome', 'error_code'}:
                    raise ValueError('M9A_TRACE_FIELDS_INVALID')
            elif event != 'begin':
                raise ValueError('M9A_TRACE_EVENT_INVALID')
            record = dict(schema='m9a-sidecar-v1', **self.identity, turn=self.turns,
                          event=event, stage='POST_COMMIT' if event == 'committed' else 'OBSERVATION', data=data)
            encoded = json.dumps(record, ensure_ascii=False, sort_keys=True, allow_nan=False).encode('utf-8')
            if self.local.bytes + len(encoded) > 65536:
                raise ValueError('M9A_TRACE_BOUND')
            self.root.mkdir(exist_ok=True)
            target = self.root / (self.local.tid + '-' + str(self.local.sequence).zfill(2) + '.json')
            with target.open('xb') as stream:
                stream.write(encoded)
            self.local.sequence += 1
            self.local.bytes += len(encoded)
            if event in ('committed', 'error'):
                self.local.state = event
                self.previous_committed = event == 'committed'
