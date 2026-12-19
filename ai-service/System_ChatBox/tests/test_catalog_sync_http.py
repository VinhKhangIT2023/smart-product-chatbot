"""HTTP boundary tests with explicit dependency doubles; no SQL/model/LLM."""
import hashlib
from types import SimpleNamespace
import unittest
from unittest.mock import Mock
from uuid import uuid4

from fastapi.testclient import TestClient
from src.catalog_control import command
from src.catalog_store import CatalogConflict, CatalogMissing, encoded
from src.catalog_sync import CatalogService, CatalogUnavailable, create_catalog_app
from src.catalog_validation import CatalogInvalid, MAX_BODY

TOKEN = 's' * 43  # Synthetic only; never a deployable local credential.


class CatalogHttpTests(unittest.TestCase):
    def setUp(self):
        self.version = str(uuid4()); self.job = str(uuid4())
        self.service = Mock()
        self.service.store.receive_manifest.return_value = 'ACCEPTED'
        self.service.store.receive_chunk.return_value = True
        self.service.control.prepare.return_value = ('PREPARING', True)
        self.service.status_bytes.return_value = encoded(dict(version=self.version, state='ACCEPTED'))
        self.service.active_bytes.return_value = b'{"active_version":null}'
        self.client = TestClient(create_catalog_app(self.service, TOKEN, worker_enabled=False))
        self.headers = {'Authorization': 'Bearer ' + TOKEN, 'Content-Type': 'application/json'}
        self.base = '/internal/catalog/generations/' + self.version
        self.command = dict(job_id=self.job, manifest_sha256='a'*64)

    def test_auth_before_body_and_no_browser_origin(self):
        for headers in ({}, {'Authorization':'Bearer wrong'}, [('Authorization','Bearer '+TOKEN),('Authorization','Bearer '+TOKEN)]):
            r = self.client.put(self.base+'/manifest', content=b'bad', headers=headers)
            self.assertEqual(r.status_code,401)
        r = self.client.put(self.base+'/manifest', content=b'bad', headers={**self.headers,'Origin':'http://localhost:8080'})
        self.assertEqual(r.status_code,403)
        self.service.store.receive_manifest.assert_not_called()
        self.assertNotIn('access-control-allow-origin',r.headers)

    def test_manifest_raw_bytes_not_canonicalized_and_status202(self):
        raw = b'{ "raw" : "unmodified bytes" }'
        r=self.client.put(self.base+'/manifest',content=raw,headers=self.headers)
        self.assertEqual(r.status_code,202)
        self.service.store.receive_manifest.assert_called_once_with(self.version,raw)
        self.service.store.receive_manifest.return_value='UPLOADING'
        self.assertEqual(self.client.put(self.base+'/manifest',content=raw,headers=self.headers).status_code,200)

    def test_bounded_body_content_type_and_stream_without_length(self):
        cases = [(b'{}',{'Authorization':'Bearer '+TOKEN,'Content-Type':'text/plain'}),
                 (b'x'*(MAX_BODY+1),self.headers), (b'',self.headers)]
        for raw,headers in cases:
            self.assertEqual(self.client.put(self.base+'/manifest',content=raw,headers=headers).status_code,400)
        def oversized():
            yield b'x'*MAX_BODY
            yield b'x'
        self.assertEqual(self.client.put(self.base+'/manifest',content=oversized(),headers=self.headers).status_code,400)
        self.service.store.receive_manifest.assert_not_called()

    def test_chunk_and_path_validation(self):
        r=self.client.put(self.base+'/chunks/0',content=b'{}',headers=self.headers)
        self.assertEqual(r.status_code,200);self.assertTrue(r.json()['received'])
        for number in ('-1','01','40001','999999999999','no'):
            self.assertEqual(self.client.put(self.base+'/chunks/'+number,content=b'{}',headers=self.headers).status_code,400)
        self.assertEqual(self.client.get('/internal/catalog/generations/not-uuid',headers=self.headers).status_code,400)

    def test_prepare_idempotent_and_activate_expected_null(self):
        self.assertEqual(self.client.post(self.base+'/prepare',json=self.command,headers=self.headers).status_code,202)
        self.service.control.prepare.return_value=('READY',False)
        self.assertEqual(self.client.post(self.base+'/prepare',json=self.command,headers=self.headers).status_code,200)
        r=self.client.post(self.base+'/activate',json={**self.command,'expected_active_version':None},headers=self.headers)
        self.assertEqual(r.json()['version'], self.version)
        self.assertEqual(r.json()['job_id'], self.job)
        self.assertIn('active_version', r.json())
        self.assertEqual(r.status_code,200)
        self.service.control.activate.assert_called_once_with(self.version,self.job,'a'*64,None,self.service.ensure_verified)

    def test_strict_commands_duplicate_trailing_extra_wrong_types(self):
        good=encoded(self.command)
        values=[good+b'{}',good[:-1]+b',"job_id":"'+self.job.encode()+b'"}',
                encoded({**self.command,'extra':True}),encoded({**self.command,'job_id':True}),
                encoded({**self.command,'manifest_sha256':'A'*64}),b'{}',b'{"x":NaN}']
        for body in values:
            self.assertEqual(self.client.post(self.base+'/prepare',content=body,headers=self.headers).status_code,400)
        self.service.control.prepare.assert_not_called()
        with self.assertRaises(CatalogInvalid):command(encoded(self.command),activation=True)

    def test_errors_safe_no_dependency_leak_and_status_codes(self):
        for exc,status,code in [(CatalogMissing('CATALOG_GENERATION_NOT_FOUND'),404,'CATALOG_GENERATION_NOT_FOUND'),
                                (CatalogConflict('CATALOG_ACTIVE_POINTER_CONFLICT'),409,'CATALOG_ACTIVE_POINTER_CONFLICT'),
                                (CatalogInvalid('CATALOG_RAW_HASH_MISMATCH'),400,'CATALOG_RAW_HASH_MISMATCH'),
                                (CatalogUnavailable('CATALOG_ARTIFACT_UNAVAILABLE'),503,'CATALOG_ARTIFACT_UNAVAILABLE'),
                                (RuntimeError('secret connection text'),503,'CATALOG_DEPENDENCY_UNAVAILABLE')]:
            self.service.status_bytes.side_effect=exc
            r=self.client.get(self.base,headers=self.headers)
            self.assertEqual(r.status_code,status);self.assertEqual(r.json()['error']['code'],code)
            self.assertNotIn('secret',r.text)

    def test_active_and_docs_protected_no_openapi(self):
        self.assertEqual(self.client.get('/internal/catalog/active',headers=self.headers).status_code,200)
        for path in ('/docs','/openapi.json','/redoc','/unknown'):
            self.assertEqual(self.client.get(path).status_code,401)
            self.assertEqual(self.client.get(path,headers=self.headers).status_code,404)

    def test_invalid_runtime_token_rejected_at_factory(self):
        for token in ('','password','x'*129,'x'*42,'x'*43+' '):
            with self.assertRaises(CatalogInvalid):create_catalog_app(self.service,token)


class CatalogServiceTests(unittest.TestCase):
    def test_restart_verifier_fail_closed_and_verified_cache_binding(self):
        store=Mock(); verify=Mock();service=CatalogService(store,Mock(),verify)
        service.ensure_verified('version','attempt',b'{"proof":1}')
        service.ensure_verified('version','attempt',b'{"proof":1}')
        self.assertEqual(verify.call_count,1)
        verify.side_effect=CatalogInvalid('CATALOG_INDEX_HASH_MISMATCH')
        with self.assertRaises(CatalogUnavailable):service.ensure_verified('version','attempt',b'{"proof":2}')
        self.assertEqual(len(service._verified),1)

    def test_status_preserves_original_fraction_and_20digit_integer(self):
        store=Mock();service=CatalogService(store,Mock(),Mock())
        version=str(uuid4());attempt=str(uuid4())
        proof=b'{"pricing":{"fx_snapshot_id":null},"diagnostic":0.999999999999,"money":99999999999999999999}'
        store.status.return_value=dict(version=version,state='READY',proof=None)
        service.control=Mock()
        service.control.proof_record.return_value=({'proof_body':proof},attempt)
        service.control.pointer.return_value={'active_version':None}
        body=service.status_bytes(version)
        self.assertIn(proof,body)
        import json
        self.assertEqual(json.loads(body)['proof']['money'],99999999999999999999)

    def test_failed_build_only_safe_failed_state_and_no_publish(self):
        from contextlib import nullcontext
        store=Mock();service=CatalogService(store,Mock(side_effect=RuntimeError('unsafe')),Mock())
        service.control=Mock();service.control.build_lock.return_value=nullcontext(True)
        claim=SimpleNamespace(version=str(uuid4()),attempt=str(uuid4()))
        service.control.claim_next.return_value=claim;store.snapshot.return_value=('manifest',('products',))
        self.assertTrue(service.run_once())
        service.control.finish.assert_called_once_with(claim,failed=True)
        service.verify.assert_not_called();service.control.activate.assert_not_called()


if __name__=='__main__':unittest.main()
