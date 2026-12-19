"""Restrict the existing lease worker and HTTP catalog API to one successor."""
import re
from src.catalog_sync import CatalogService,create_catalog_app
from src.catalog_validation import require


def require_pending_build(rows,manifest):
    reuse=manifest['schema']=='aiu07-reuse-maintenance-v1'
    expected=manifest['retry']['attempts'] if reuse else 0
    require(len(rows)==1 and rows[0]['version']==manifest['successor']
            and rows[0]['attempts']==expected and rows[0]['lease_until'] is None
            and rows[0]['lease_owner'] is None
            and (not reuse or rows[0]['attempt']==manifest['retry']['failed_attempt']),
            'CATALOG_MAINTENANCE_QUEUE_CHANGED')


class OneBuildService(CatalogService):
    def __init__(self,store,artifacts,window):
        super().__init__(store,artifacts.build,artifacts.verify)
        self.window=window
        self.attempted=False

    def _loop(self):
        while not self._stop.wait(.5):
            try:
                self.window.guard()
                with self.store.transaction() as c:
                    c.execute("SELECT g.version,p.attempt,p.attempts,p.lease_owner,p.lease_until FROM ai_catalog_generations g "
                              "JOIN ai_generation_preparations p USING(version) WHERE g.state='PREPARING'")
                    rows=c.fetchall()
                if not rows:continue
                require_pending_build(rows,self.window.manifest)
                self.attempted=True
                self.run_once()  # Existing lock, lease heartbeat, full verify and finish.
                return          # A failure never opens a second attempt.
            except Exception:
                self.attempted=True
                self._stop.set()
                return


def maintenance_app(service,token):
    app=create_catalog_app(service,token)
    successor=service.window.manifest['successor']

    @app.middleware('http')
    async def one_successor(request,call_next):
        from starlette.responses import JSONResponse
        path=request.url.path
        allowed=(request.method=='GET' and path=='/internal/catalog/active') or bool(re.fullmatch(
            '/internal/catalog/generations/'+re.escape(successor)+r'(?:/(?:manifest|prepare|activate|chunks/[0-9]+))?',path))
        try:service.window.guard()
        except Exception:allowed=False
        if not allowed:return JSONResponse({'error':{'code':'CATALOG_MAINTENANCE_SCOPE'}},status_code=403)
        return await call_next(request)
    return app
