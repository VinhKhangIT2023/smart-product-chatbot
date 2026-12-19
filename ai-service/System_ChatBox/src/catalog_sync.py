"""Internal catalog HTTP and a durable, single-flight preparation worker.

The operator injects verified database/model/artifact dependencies. Importing
this module never opens a database, loads a model, starts a worker or calls LLM.
"""
from contextlib import asynccontextmanager
import hashlib
import hmac
import logging
import re
from threading import Event, Lock, Thread

from fastapi import FastAPI, Request
from fastapi.responses import Response
from starlette.concurrency import run_in_threadpool

from .catalog_control import MAX_RESPONSE, CatalogControl, command
from .catalog_store import CatalogConflict, CatalogMissing, encoded
from .catalog_validation import CatalogInvalid, MAX_BODY, integer, raw_json, require, uuid
from .chat_binding import ChatUnavailable


class CatalogUnavailable(RuntimeError):
    """Stored dependency/proof failure, distinct from a bad incoming payload."""


class CatalogService:
    def __init__(self, store, build, verify):
        self.store = store
        self.control = CatalogControl(store)
        self.build = build
        self.verify = verify
        self._verified = set()
        self._verification_lock = Lock()
        self._stop = Event()
        self._worker = None

    def ensure_verified(self, version, attempt, proof_body):
        key = (version, attempt, hashlib.sha256(proof_body).hexdigest())
        with self._verification_lock:
            if key not in self._verified:
                try: self.verify(version, attempt, proof_body)
                except Exception: raise CatalogUnavailable('CATALOG_ARTIFACT_UNAVAILABLE') from None
                self._verified.add(key)

    def status_bytes(self, version):
        try: row = self.store.status(version)
        except (CatalogMissing, CatalogConflict): raise
        except CatalogInvalid: raise CatalogUnavailable('CATALOG_STORED_STATE_UNAVAILABLE') from None
        proof_body = None
        if row['state'] in ('READY', 'ACTIVE'):
            record, attempt = self.control.proof_record(version)
            proof_body = record['proof_body']
            self.ensure_verified(version, attempt, proof_body)
        row.pop('proof')
        row['active_version'] = self.control.pointer()['active_version']
        # Insert the verified original proof JSON bytes, preserving fractional
        # vector diagnostics and exact integers without Decimal->float money.
        body = encoded(row)[:-1] + b',"proof":' + (proof_body or b'null') + b'}'
        require(len(body) <= MAX_RESPONSE, 'CATALOG_RESPONSE_SIZE_LIMIT')
        return body

    def active_bytes(self):
        pointer = self.control.pointer()
        version = pointer['active_version']
        if version is None:
            return encoded(dict(active_version=None, manifest_sha256=None, fx_snapshot_id=None,
                                state='BOOTSTRAP', revision=pointer['revision'], proof=None))
        row, attempt = self.control.proof_record(version)
        require(row['manifest_sha256'] == pointer['manifest_sha256'], 'CATALOG_ACTIVE_HASH_MISMATCH')
        self.ensure_verified(version, attempt, row['proof_body'])
        proof = raw_json(row['proof_body'], limit=MAX_RESPONSE)
        header = dict(active_version=version, manifest_sha256=pointer['manifest_sha256'],
                      fx_snapshot_id=proof['pricing']['fx_snapshot_id'], state='ACTIVE', revision=pointer['revision'])
        body = encoded(header)[:-1] + b',"proof":' + row['proof_body'] + b'}'
        require(len(body) <= MAX_RESPONSE, 'CATALOG_RESPONSE_SIZE_LIMIT')
        return body

    def start(self):
        self.control.verify_schema()
        self.active_bytes()  # Full artifact verification after process restart.
        require(self._worker is None, 'CATALOG_WORKER_ALREADY_STARTED')
        self._worker = Thread(target=self._loop, name='catalog-prepare', daemon=False)
        self._worker.start()

    def close(self):
        self._stop.set()
        if self._worker is not None:
            # Graceful shutdown waits for owned work; no thread/process kill.
            self._worker.join()

    def _loop(self):
        while not self._stop.is_set():
            try: self.run_once()
            except Exception:
                # A transient database failure leaves the durable lease/queue
                # untouched. Never log native SQL, credentials or payloads.
                logging.getLogger(__name__).warning('CATALOG_WORKER_DEPENDENCY_UNAVAILABLE')
            self._stop.wait(2)

    def run_once(self):
        with self.control.build_lock() as locked:
            if not locked: return False
            claim = self.control.claim_next()
            if claim is None: return False
            heartbeat_stop = Event()
            lease_lost = Event()

            def beat():
                while not heartbeat_stop.wait(20):
                    try: self.control.heartbeat(claim)
                    except Exception:
                        lease_lost.set()
                        return

            heartbeat = Thread(target=beat, name='catalog-lease', daemon=False)
            heartbeat.start()
            try:
                manifest, products = self.store.snapshot(claim.version)
                proof_body = self.build(claim.version, claim.attempt, manifest, products)
                require(not lease_lost.is_set(), 'CATALOG_PREPARE_LEASE_LOST')
                self.verify(claim.version, claim.attempt, proof_body)
                self.control.finish(claim, proof_body)
            except Exception as exc:
                safe_code = str(exc) if isinstance(exc, CatalogInvalid) and re.fullmatch('CATALOG_[A-Z0-9_]+', str(exc)) else 'CATALOG_PREPARATION_FAILED'
                logging.getLogger(__name__).warning('CATALOG_PREPARATION_FAILED type=%s code=%s', type(exc).__name__, safe_code)
                try: self.control.finish(claim, failed=True)
                except Exception:
                    # The old owner must not publish; report a safe code only.
                    logging.getLogger(__name__).warning('CATALOG_PREPARE_RESULT_NOT_COMMITTED')
            finally:
                heartbeat_stop.set()
                heartbeat.join()
            return True


def create_catalog_app(service, token, *, worker_enabled=True):
    require(isinstance(token, str) and re.fullmatch('[A-Za-z0-9_-]{43,128}', token) is not None,
            'CATALOG_SERVICE_CREDENTIAL_INVALID')
    expected = ('Bearer ' + token).encode('ascii')

    @asynccontextmanager
    async def lifespan(app):
        if worker_enabled: service.start()
        try: yield
        finally:
            if worker_enabled: service.close()

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    def error(code, status):
        return Response(encoded(dict(error=dict(code=code, message='Không thể xử lý yêu cầu danh mục nội bộ.'))),
                        status_code=status, media_type='application/json')

    @app.middleware('http')
    async def internal_guard(request, call_next):
        # Every route, including misses, is protected before reading its body.
        headers = request.scope['headers']
        authorization = [v for k,v in headers if k.lower() == b'authorization']
        if len(authorization) != 1 or not hmac.compare_digest(authorization[0], expected):
            return error('CATALOG_AUTHENTICATION_REQUIRED', 401)
        if any(k.lower() == b'origin' for k,v in headers):
            return error('CATALOG_BROWSER_CALL_FORBIDDEN', 403)
        try: return await call_next(request)
        except CatalogMissing as exc: return error(str(exc), 404)
        except CatalogConflict as exc: return error(str(exc), 409)
        except CatalogUnavailable as exc: return error(str(exc), 503)
        except ChatUnavailable as exc: return error(str(exc), 503)
        except CatalogInvalid as exc: return error(str(exc), 400)
        except Exception: return error('CATALOG_DEPENDENCY_UNAVAILABLE', 503)

    async def body(request, *, limit=MAX_BODY):
        content_type = request.headers.get('content-type', '').split(';', 1)[0].lower().strip()
        require(content_type == 'application/json', 'CATALOG_CONTENT_TYPE_INVALID')
        lengths = [v for k,v in request.scope['headers'] if k.lower() == b'content-length']
        require(len(lengths) <= 1 and (not lengths or lengths[0].isdigit() and int(lengths[0]) <= limit),
                'CATALOG_BODY_SIZE_INVALID')
        result = bytearray()
        async for piece in request.stream():
            require(len(result) + len(piece) <= limit, 'CATALOG_BODY_SIZE_INVALID')
            result.extend(piece)
        require(bool(result), 'CATALOG_BODY_SIZE_INVALID')
        return bytes(result)

    def response(data, status=200):
        return Response(data, status_code=status, media_type='application/json')

    @app.put('/internal/catalog/generations/{version}/manifest')
    async def manifest(version: str, request: Request):
        uuid(version)
        received = await body(request)
        def operation():
            state = service.store.receive_manifest(version, received)
            return response(service.status_bytes(version), 202 if state == 'ACCEPTED' else 200)
        return await run_in_threadpool(operation)

    @app.put('/internal/catalog/generations/{version}/chunks/{number}')
    async def chunk(version: str, number: str, request: Request):
        uuid(version)
        require(re.fullmatch('0|[1-9][0-9]{0,5}', number) is not None, 'CATALOG_CHUNK_NUMBER_INVALID')
        integer(int(number), 0, 40000)
        received = await body(request)
        def operation():
            added = service.store.receive_chunk(version, int(number), received)
            return response(encoded(dict(version=version, number=int(number), received=True, added=added)))
        return await run_in_threadpool(operation)

    @app.post('/internal/catalog/generations/{version}/prepare')
    async def prepare(version: str, request: Request):
        uuid(version)
        value = command(await body(request, limit=4096))
        def operation():
            state, added = service.control.prepare(version, value['job_id'], value['manifest_sha256'])
            return response(service.status_bytes(version), 202 if added else 200)
        return await run_in_threadpool(operation)

    @app.get('/internal/catalog/generations/{version}')
    def status(version: str):
        uuid(version)
        return response(service.status_bytes(version))

    @app.post('/internal/catalog/generations/{version}/activate')
    async def activate(version: str, request: Request):
        uuid(version)
        value = command(await body(request, limit=4096), activation=True)
        def operation():
            service.control.activate(version, value['job_id'], value['manifest_sha256'],
                                     value['expected_active_version'], service.ensure_verified)
            # Keep pointer revision/proof for existing callers and add the acknowledged generation identity.
            # Original proof bytes never pass through a float parser. GET /active still authorizes publication.
            active = service.active_bytes()
            return response(active[:-1] + b',"version":' + encoded(version) + b',"job_id":' + encoded(value['job_id']) + b'}')
        return await run_in_threadpool(operation)

    @app.get('/internal/catalog/active')
    def active():
        return response(service.active_bytes())

    return app
