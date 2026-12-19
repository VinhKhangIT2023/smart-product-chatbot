"""Request-local dependencies; the delivered baseline remains the default."""
from contextvars import ContextVar
from dataclasses import dataclass

CURRENT = ContextVar('thesis_catalog_chat', default=None)


class ChatUnavailable(RuntimeError):
    """Safe error code only; target callers must start a new context on failure."""


@dataclass(frozen=True)
class ChatBinding:
    generation: object
    manager: object
    modes: tuple[str, ...]
    client: object
    model: str


class SessionDispatch:
    def __init__(self, legacy):
        self.legacy = legacy

    def __getattr__(self, name):
        binding = CURRENT.get()
        return getattr(binding.manager if binding is not None else self.legacy, name)
