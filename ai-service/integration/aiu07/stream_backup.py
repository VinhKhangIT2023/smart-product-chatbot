"""Finite DPAPI chunk archive. No plaintext spill files, automatic resume or reset."""
import hashlib
import json
from pathlib import Path

from .private_backup import crypt
from .session_policy import require

CHUNK_BYTES=16*1024**2
MAX_BACKUP_BYTES=25*1024**3
MAX_CLONE_GROWTH_BYTES=20*1024**3


def archive(blocks,destination,*,protect=crypt,guard=lambda:None):
    destination=Path(destination)
    destination.mkdir(parents=True,exist_ok=False)
    pending=bytearray();rows=[];whole=hashlib.sha256();plain_bytes=stored_bytes=0

    def save(raw):
        nonlocal plain_bytes,stored_bytes
        guard()
        sealed=protect(raw)
        require(stored_bytes+len(sealed)<=MAX_BACKUP_BYTES,'STREAM_BACKUP_DISK_CAP')
        name=f'part-{len(rows):06d}.dpapi'
        with (destination/name).open('xb') as f:
            f.write(sealed);f.flush()
            import os
            os.fsync(f.fileno())
        rows.append(dict(file=name,plain_bytes=len(raw),plain_sha256=hashlib.sha256(raw).hexdigest(),
                         stored_bytes=len(sealed),stored_sha256=hashlib.sha256(sealed).hexdigest()))
        whole.update(raw);plain_bytes+=len(raw);stored_bytes+=len(sealed)

    for block in blocks:
        guard()
        require(type(block) is bytes and 0<len(block)<=CHUNK_BYTES,'STREAM_INPUT_BLOCK_BOUND')
        pending.extend(block)
        while len(pending)>=CHUNK_BYTES:
            save(bytes(pending[:CHUNK_BYTES]));del pending[:CHUNK_BYTES]
    if pending:save(bytes(pending))
    require(rows,'STREAM_BACKUP_EMPTY')
    result=dict(schema='aiu07-dpapi-stream-v1',chunk_bytes=CHUNK_BYTES,plain_bytes=plain_bytes,
                plain_sha256=whole.hexdigest(),stored_bytes=stored_bytes,parts=rows)
    encoded=json.dumps(result,sort_keys=True,separators=(',',':')).encode()
    require(stored_bytes+len(encoded)<=MAX_BACKUP_BYTES,'STREAM_BACKUP_DISK_CAP')
    with (destination/'manifest.json').open('xb') as f:
        f.write(encoded);f.flush()
        import os
        os.fsync(f.fileno())
    return hashlib.sha256(encoded).hexdigest()


def read_archive(destination,expected_sha,*,unprotect=None,guard=lambda:None):
    destination=Path(destination)
    require((destination/'manifest.json').stat().st_size<=2*1024**2,'STREAM_MANIFEST_SIZE')
    body=(destination/'manifest.json').read_bytes()
    require(hashlib.sha256(body).hexdigest()==expected_sha,'STREAM_MANIFEST_CHANGED')
    m=json.loads(body)
    require(m['schema']=='aiu07-dpapi-stream-v1' and m['chunk_bytes']==CHUNK_BYTES and
            0<m['stored_bytes']<=MAX_BACKUP_BYTES,'STREAM_MANIFEST_SCOPE')
    whole=hashlib.sha256();size=stored=0
    for i,row in enumerate(m['parts']):
        guard()
        require(row['file']==f'part-{i:06d}.dpapi' and 0<row['plain_bytes']<=CHUNK_BYTES and
                0<row['stored_bytes']<=CHUNK_BYTES+1024**2,'STREAM_PART_SCOPE')
        with (destination/row['file']).open('rb') as f:sealed=f.read(CHUNK_BYTES+1024**2+1)
        require(len(sealed)==row['stored_bytes'] and hashlib.sha256(sealed).hexdigest()==row['stored_sha256'],
                'STREAM_STORED_PART_CHANGED')
        raw=crypt(sealed,decrypt=True) if unprotect is None else unprotect(sealed)
        require(len(raw)==row['plain_bytes'] and hashlib.sha256(raw).hexdigest()==row['plain_sha256'],
                'STREAM_PLAIN_PART_CHANGED')
        whole.update(raw);size+=len(raw);stored+=len(sealed)
        yield raw
    require(size==m['plain_bytes'] and stored==m['stored_bytes'] and whole.hexdigest()==m['plain_sha256'],
            'STREAM_WHOLE_ARCHIVE_CHANGED')


def lines(blocks,*,maximum=16*1024**2):
    pending=b''
    for block in blocks:
        require(type(block) is bytes and len(block)<=CHUNK_BYTES,'STREAM_INPUT_BLOCK_BOUND')
        start=0
        while True:
            end=block.find(b'\n',start)
            if end<0:break
            require(len(pending)+end-start<=maximum,'STREAM_SQL_LINE_BOUND')
            yield pending+block[start:end+1]
            pending=b'';start=end+1
        pending+=block[start:]
        require(len(pending)<=maximum,'STREAM_SQL_LINE_BOUND')
    if pending:yield pending


def batches(statements,*,size=64*1024):
    """Amortize pipe/resource checks, retaining at most one bounded SQL line."""
    pending=[];count=0
    for raw in statements:
        require(type(raw) is bytes and len(raw)<=16*1024**2+4096,'STREAM_SQL_LINE_BOUND')
        if len(raw)>size:
            if pending:yield b''.join(pending);pending=[];count=0
            yield raw
        else:
            pending.append(raw);count+=len(raw)
            if count>=size:yield b''.join(pending);pending=[];count=0
    if pending:yield b''.join(pending)
