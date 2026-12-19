"""Combine the internal chat and catalog APIs on the demo listener."""
from contextlib import AsyncExitStack, asynccontextmanager

from starlette.applications import Starlette


def create_continuous_app(chat_app, catalog_app):
    @asynccontextmanager
    async def lifespan(app):
        async with AsyncExitStack() as stack:
            await stack.enter_async_context(catalog_app.router.lifespan_context(catalog_app))
            await stack.enter_async_context(chat_app.router.lifespan_context(chat_app))
            yield

    lifecycle = Starlette(lifespan=lifespan)

    async def app(scope, receive, send):
        if scope["type"] != "http":
            await lifecycle(scope, receive, send)
            return

        path = scope["path"]
        if path == "/internal/catalog" or path.startswith("/internal/catalog/"):
            await catalog_app(scope, receive, send)
        else:
            await chat_app(scope, receive, send)

    return app
