"""Scoped live specialization; default Engine remains fail-closed for live."""
from aiu04.engine import Engine
from aiu04.guard import GuardError
from .authorization import LiveGrant

class LiveEngine(Engine):
    def __init__(self,*,live_grant,**kwargs):
        from aiu07.authorization import SessionGrant
        from continuous_demo.authorization import ContinuousGrant
        if type(live_grant) not in (LiveGrant,SessionGrant,ContinuousGrant):raise GuardError('LIVE_CONCRETE_GRANT_REQUIRED')
        super().__init__(**kwargs)
        if self.client.authorize_live is not live_grant or self.budget.authorize_live is not live_grant:
            raise GuardError('LIVE_AUTHORIZATION_BINDING_MISMATCH')
        self.live_grant=live_grant

    def authorize_resources(self,sid,tid):
        from aiu07.authorization import SessionGrant
        from continuous_demo.authorization import ContinuousGrant
        if type(self.live_grant) in (SessionGrant,ContinuousGrant):
            self.live_grant.authorize_resources(self.binding,sid)

    def authorize_turn(self,sid,tid,message,modes,phases):
        self.live_grant.authorize_turn(self.binding,sid,tid,message,modes,phases)

    def execute(self,*args,**kwargs):
        try:return super().execute(*args,**kwargs)
        finally:self.live_grant.clear_turn()
