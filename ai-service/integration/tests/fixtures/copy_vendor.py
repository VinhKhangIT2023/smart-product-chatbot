"""Stdlib-only pipe fixture. Never imports MySQL, model or provider code."""
import argparse
import sys
import time

p=argparse.ArgumentParser();p.add_argument('mode',choices=('output','echo','failure','hang'));a=p.parse_args()
if a.mode=='output':
    for _ in range(64):sys.stdout.buffer.write(b'fixture-output-'*4096)
elif a.mode=='echo':
    while True:
        raw=sys.stdin.buffer.read(65536)
        if not raw:break
        sys.stdout.buffer.write(raw);sys.stdout.buffer.flush()
elif a.mode=='failure':
    sys.stderr.write('ERROR 1234 FIXTURE_PRIVATE_TEXT_MUST_NOT_BE_LOGGED\n');sys.exit(7)
else:time.sleep(30)
