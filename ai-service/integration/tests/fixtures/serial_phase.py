"""Stdlib-only child used to test process/pipe ownership without model weights."""
import argparse
import json
import os
from pathlib import Path
import sys
import time

parser = argparse.ArgumentParser()
parser.add_argument('--phase'); parser.add_argument('--run')
args = parser.parse_args()
run = Path(args.run)
(run / 'started.json').write_text(json.dumps(dict(pid=os.getpid())))
request = json.loads(sys.stdin.buffer.readline())
nonce = request['nonce']
settings = request['payload']
behavior = settings.get('behavior')
if settings.get('previous'):
    assert Path(settings['previous']).is_file()
if behavior == 'hang':
    time.sleep(20)
if behavior == 'crash':
    os._exit(42)
if behavior == 'bad_json':
    print('{', flush=True)
elif behavior == 'wrong_nonce':
    print(json.dumps(dict(nonce='wrong', sequence=1, phase=args.phase, ok=True, payload={})), flush=True)
else:
    print(json.dumps(dict(nonce=nonce, sequence=1, phase=args.phase, ok=True, payload={})), flush=True)
if behavior == 'no_read':
    time.sleep(20)
for raw in sys.stdin.buffer:
    request = json.loads(raw)
    operation = request['operation']
    result = ['mug'] if operation == 'resolve' else ['b', 'a', 'c'] if operation in ('probe', 'rrf') else [1., 4., 4.]
    if behavior == 'score_nan':
        result = [1., float('nan'), 4.]
    if behavior == 'wrong_count':
        result = [1.]
    print(json.dumps(dict(nonce=nonce, sequence=request['sequence'], phase=args.phase, ok=True, payload=result)), flush=True)
(run / 'exited.json').write_text(json.dumps(dict(pid=os.getpid())))
