"""Closed deployment identities. No connection, provisioning or DDL on import."""
from enum import Enum
from pathlib import Path

from aiu04.guard import GuardError

AI = Path(__file__).resolve().parents[2]


class Deployment(Enum):
    DEMO = ('thesis_ai', 'thesis_web', 'demo')
    REHEARSAL = ('thesis_ai_aiu07_rehearsal', 'thesis_web_aiu07_rehearsal', 'rehearsal')

    @property
    def work_root(self):
        return AI / 'tmp/aiu07/targets' / self.value[2]

    @property
    def artifact_root(self):
        return self.work_root / 'artifacts'

    @property
    def snapshot_root(self):
        # Chroma's native index paths add generation/attempt/collection IDs.
        # Keep writable verification copies short and deployment-separated.
        return AI/'tmp/aiu07/sv'/('d' if self is Deployment.DEMO else 'r')

    @property
    def context_path(self):
        # Authority expires per run; AI context retains its existing activity
        # TTL and rollback witness across windows on the same deployment.
        return self.work_root / 'context.sqlite'

    @property
    def ai_port(self):
        return 8000 if self is Deployment.DEMO else 8001

    @property
    def web_port(self):
        return 8080 if self is Deployment.DEMO else 8081

    def account(self, role):
        if role not in ('reader', 'writer', 'web'):
            raise GuardError('SESSION_DATABASE_ROLE_INVALID')
        return self.value[1] + '_app' if role == 'web' else self.value[0] + '_' + role

    def connect(self, role, password):
        # A separate connector keeps AIU03's staging allowlist unchanged.
        # New rehearsal identities are design only until separately provisioned.
        import pymysql
        from src.local_mysql import LocalPinnedContext, SERVER_UUID
        account = self.account(role)
        database = self.value[1] if role == 'web' else self.value[0]
        connection = pymysql.connect(host='localhost', port=3306, user=account, password=password,
                                     database=database, charset='utf8mb4', autocommit=False,
                                     connect_timeout=5, read_timeout=30, write_timeout=30,
                                     ssl=LocalPinnedContext())
        try:
            with connection.cursor() as cursor:
                cursor.execute('SELECT VERSION(),@@server_uuid,DATABASE(),CURRENT_USER()')
                if cursor.fetchone() != ('8.0.46', SERVER_UUID, database, account + '@localhost'):
                    raise GuardError('SESSION_DATABASE_IDENTITY_MISMATCH')
            return connection
        except Exception:
            connection.close()
            raise
