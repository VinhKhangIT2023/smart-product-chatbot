from unittest import TestCase
from unittest.mock import Mock

from fastapi.testclient import TestClient

from aiu04.http import create_app
from continuous_demo.http import create_continuous_app
from src.catalog_sync import create_catalog_app


class ContinuousHttpTest(TestCase):
    def test_apis_keep_their_guards_and_own_their_lifecycles(self):
        token = "a" * 43
        catalog_service = Mock()
        catalog_service.active_bytes.return_value = b'{"state":"ACTIVE"}'
        catalog = create_catalog_app(catalog_service, token)
        chat = create_app(token=token, store=Mock(), engine_factory=Mock(),
                          engine_epoch="test-engine", config_epoch="test-config")
        cleanup = chat.state.cleanup
        cleanup.start = Mock()
        cleanup.stop = Mock()

        auth = {"Authorization": "Bearer " + token}
        with TestClient(create_continuous_app(chat, catalog)) as client:
            catalog_service.start.assert_called_once_with()
            cleanup.start.assert_called_once_with()
            chat_path = "/chat/capabilities"
            catalog_path = "/internal/catalog/active"

            self.assertEqual(client.get(chat_path).json()["error_code"], "AUTHENTICATION_REQUIRED")
            self.assertEqual(client.get(catalog_path).json()["error"]["code"],
                             "CATALOG_AUTHENTICATION_REQUIRED")
            for path in (chat_path, catalog_path):
                self.assertEqual(client.get(path, headers=dict(auth, Origin="http://127.0.0.1")).status_code, 403)

            self.assertEqual(client.get(chat_path, headers=auth).json()["protocol_version"], 2)
            self.assertEqual(client.get(catalog_path, headers=auth).json(), {"state": "ACTIVE"})
            self.assertEqual(client.get("/internal/catalogue/active", headers=auth).status_code, 404)
            catalog_service.active_bytes.assert_called_once_with()

        cleanup.stop.assert_called_once_with()
        catalog_service.close.assert_called_once_with()
