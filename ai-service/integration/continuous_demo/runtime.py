"""Continuous chat and catalog composition with a publication fence per request."""
from contextlib import asynccontextmanager
import hmac
from types import SimpleNamespace

from fastapi import FastAPI
from starlette.concurrency import run_in_threadpool
from starlette.responses import JSONResponse

from aiu04.context import CleanupWorker
from aiu04.engine import engine_sha
from aiu04.http import create_app
from aiu06.live_engine import LiveEngine
from aiu07.context_profile import epochs
from .publication import ActivePublication


def rotating_chat_app(token, store, control, catalog_store, artifacts, budget, client, grant):
    publication = ActivePublication(control, catalog_store, artifacts)
    epoch, config = epochs()
    cleanup = CleanupWorker(store)
    cached = None

    @asynccontextmanager
    async def lifespan(app):
        cleanup.start()
        try:
            yield
        finally:
            cleanup.stop()

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    expected = ("Bearer "+token).encode("ascii")

    def current_app():
        nonlocal cached
        pointer, ranker = publication.current()
        if cached is not None and cached[0] == pointer:
            return cached[1]
        manifest = ranker.query.manifest

        def fence(binding):
            return publication.matches(binding, pointer)

        def factory(binding):
            return LiveEngine(live_grant=grant, store=store, query=ranker.query, ranker=ranker,
                              budget=budget, client=client, binding=binding, catalog_fence=fence,
                              turn_seconds=420, turn_resources=ranker.turn_resources)

        def status():
            if control.pointer() != pointer:
                raise RuntimeError("CATALOG_PUBLICATION_CHANGED")
            return dict(engine_version=ranker.engine_version, engine_sha256=engine_sha(),
                        catalog_version=pointer["active_version"], ai_revision=pointer["revision"],
                        fx_snapshot_id=manifest.fx.id if manifest.fx else None,
                        artifact_identity=ranker.identity, allowed_pricing_modes=["FIXED_VND", "USD_DERIVED"])

        target = create_app(token=token, store=store, engine_factory=factory, engine_epoch=epoch,
                            config_epoch=config, catalog_status=status, local_admission=budget.local_admission,
                            composition="BGE_SERIAL_LIVE", serial_ready=ranker.ready, live_grant=grant)
        cached = (pointer, target)
        return target

    async def dispatch(scope, receive, send):
        if scope["type"] != "http":
            await app(scope, receive, send)
            return
        headers = scope["headers"]
        auth = [value for name, value in headers if name.lower() == b"authorization"]
        if len(auth) != 1 or not hmac.compare_digest(auth[0], expected):
            await JSONResponse(dict(error_code="AUTHENTICATION_REQUIRED"), status_code=401)(scope, receive, send)
            return
        if any(name.lower() == b"origin" for name, _ in headers):
            await JSONResponse(dict(error_code="BROWSER_CALL_FORBIDDEN"), status_code=403)(scope, receive, send)
            return
        try:
            target = await run_in_threadpool(current_app)
        except Exception:
            await JSONResponse(dict(error_code="CATALOG_DEPENDENCY_UNAVAILABLE"), status_code=503)(scope, receive, send)
            return
        await target(scope, receive, send)

    dispatch.router = app.router
    return dispatch, SimpleNamespace(engine_epoch=epoch, config_epoch=config, publication=publication)
