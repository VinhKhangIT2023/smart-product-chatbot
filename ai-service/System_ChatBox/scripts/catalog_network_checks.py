"""Owned ephemeral loopback server; real HTTP, no external provider/tunnel."""
import socket
from threading import Thread
import time

import httpx
import uvicorn
from src.catalog_sync import create_catalog_app
from src.catalog_validation import MAX_BODY, require


def network_checks(service, token, version):
    app=create_catalog_app(service,token)
    listener=socket.socket()
    listener.bind(('127.0.0.1',0));listener.listen(128)
    port=listener.getsockname()[1]
    server=uvicorn.Server(uvicorn.Config(app,host='127.0.0.1',port=port,access_log=False,log_level='critical'))
    thread=Thread(target=lambda:server.run(sockets=[listener]),name='owned-sync-http',daemon=False)
    thread.start()
    try:
        deadline=time.monotonic()+90
        while not server.started and thread.is_alive() and time.monotonic()<deadline:time.sleep(.1)
        require(server.started,'CATALOG_NETWORK_STARTUP_FAILED')
        url=f'http://127.0.0.1:{port}'
        base='/internal/catalog/generations/'+version
        headers={'Authorization':'Bearer '+token,'Content-Type':'application/json'}
        checks={}
        with httpx.Client(base_url=url,trust_env=False,follow_redirects=False,timeout=90) as client:
            active=client.get('/internal/catalog/active',headers=headers)
            require(active.status_code==200,'CATALOG_NETWORK_ACTIVE_READ_FAILED')
            value=active.json()
            checks['fresh_process_active']=value['active_version']==version and value['state']=='ACTIVE'
            status=client.get(base,headers=headers)
            checks['status_proof_binding']=status.status_code==200 and status.json()['manifest_sha256']==value['manifest_sha256'] and status.json()['proof']['version']==version
            checks['proof_counts']=status.json()['proof']['product_count']==15714 and status.json()['proof']['taxonomy']['count']==1332
            checks['no_auth']=client.get('/internal/catalog/active').status_code==401
            checks['bad_auth']=client.get('/internal/catalog/active',headers={'Authorization':'Bearer wrong'}).status_code==401
            checks['browser_origin']=client.get('/internal/catalog/active',headers={**headers,'Origin':'http://127.0.0.1:8080'}).status_code==403
            checks['control_body_duplicate']=client.post(base+'/prepare',content=b'{"job_id":null,"job_id":null}',headers=headers).status_code==400
            checks['oversized_content_length']=client.put(base+'/manifest',content=b'x'*(MAX_BODY+1),headers=headers).status_code==400
            def oversized():
                yield b'x'*MAX_BODY
                yield b'x'
            checks['oversized_chunked_stream']=client.put(base+'/manifest',content=oversized(),headers=headers).status_code==400
            checks['activate_bad_hash']=client.post(base+'/activate',json=dict(job_id=status.json()['job_id'],manifest_sha256='b'*64,expected_active_version=version),headers=headers).status_code==409
            after=client.get('/internal/catalog/active',headers=headers).json()
            checks['pointer_unchanged']=after['active_version']==version and after['revision']==value['revision'] and after['manifest_sha256']==value['manifest_sha256']
            checks['proof_within_web_1mib']=len(active.content)<=1024**2 and len(status.content)<=1024**2
        require(all(checks.values()),'CATALOG_NETWORK_CHECKS_FAILED')
        return dict(checks=checks,active_version=version,revision=value['revision'],manifest_sha256=value['manifest_sha256'],
                    product_index_sha256=value['proof']['product_index']['sha256'],category_index_sha256=value['proof']['category_index']['sha256'],
                    layer='Fresh child process + owned ephemeral loopback Uvicorn/actual HTTP/TLS SQL/offline model/full artifact proof')
    finally:
        server.should_exit=True
        thread.join(timeout=30)
        require(not thread.is_alive(),'CATALOG_OWNED_SERVER_SHUTDOWN_INCOMPLETE')
        listener.close()
