"""Actual staging SQL/model lifecycle probes; all generated rows are retained."""
import copy
from datetime import timedelta
import json
from pathlib import Path
from uuid import uuid4

from src.catalog_control import CatalogControl
from src.catalog_store import CatalogConflict
from src.catalog_sync import CatalogService
from src.catalog_validation import CatalogInvalid, raw_json
from .fixtures import ADMIN, generation
from .query import GenerationQuery
from .retrieval import rank


def exercise(store,artifacts,run):
    control=CatalogControl(store);checks={};records=[]
    first=json.loads((run.parents[1]/'initial.json').read_text())
    v1=first['version'];record,a1=control.proof_record(v1);m1,p1=store.snapshot(v1)
    control.activate(v1,m1.job_id,m1.sha256,None,artifacts.verify)
    initial_revision=control.pointer()['revision']
    resolver=lambda text:[c.leaf_label for c in m1.taxonomy if c.name=='AIU-03 Synthetic Mugs']
    q1=GenerationQuery.from_store(store,v1,m1.sha256,resolver)
    modes=['USD_DERIVED','FIXED_VND']
    old_facts=q1.details([ADMIN],modes)
    old_rank=rank(q1,artifacts,a1,record['proof_body'],q1.filter({},set(),modes,allow_global=True),modes,'ceramic coffee mug')
    assert old_rank and all(p['catalog_version']==v1 for p in old_rank)
    checks['actual_generation_query_rank_details']=True

    with store.transaction() as cursor:
        cursor.execute('SELECT body FROM ai_catalog_chunks WHERE version=%s AND number=0',(v1,))
        source_rows=raw_json(cursor.fetchone()['body'])['products']
    def build(rows,parent,label,*,rate='25001.123456'):
        version,body,chunk,projected=generation(rows,parent=parent,rate=rate)
        directory=run/label;directory.mkdir()
        (directory/'manifest.json').write_bytes(body);(directory/'chunk-00000.json').write_bytes(chunk)
        store.receive_manifest(version,body);store.receive_chunk(version,0,chunk)
        manifest=store.snapshot(version)[0]
        control.prepare(version,manifest.job_id,manifest.sha256)
        assert control.pointer()['active_version']==parent
        service=CatalogService(store,artifacts.build,artifacts.verify)
        assert service.run_once()
        assert store.status(version)['state']=='READY',store.status(version)['state']
        row,attempt=control.proof_record(version)
        (directory/'proof.json').write_bytes(row['proof_body'])
        records.append(dict(label=label,version=version,attempt=attempt,manifest_sha256=manifest.sha256,
                            retrieval=raw_json(row['proof_body'])['retrieval']))
        return version,manifest,row,attempt

    # FX-only new identity. Both persisted dense vectors must be reused.
    v2,m2,r2,a2=build(source_rows,v1,'fx-only')
    proof2=raw_json(r2['proof_body'])
    assert proof2['retrieval']['reused_vectors']==len(source_rows) and proof2['retrieval']['encoded_vectors']==0
    assert proof2['pricing']['sha256']!=raw_json(record['proof_body'])['pricing']['sha256']
    assert q1.details([ADMIN],modes)==old_facts and control.pointer()['active_version']==v1
    checks['fx_only_full_reuse_new_pricing_proof_old_serves']=True
    control.activate(v2,m2.job_id,m2.sha256,v1,artifacts.verify)
    # Simulate loss of the returned ACK: reconcile by readback and replay same command.
    pointer=control.pointer();control.activate(v2,m2.job_id,m2.sha256,v1,artifacts.verify)
    assert control.pointer()==pointer
    checks['ack_lost_idempotent_readback_no_extra_revision']=True
    try:control.activate(v1,m1.job_id,m1.sha256,None,artifacts.verify)
    except CatalogConflict:checks['wrong_cas_rejected']=True
    else:raise AssertionError('CAS accepted stale expected pointer')

    # Prepare failure leaves active generation and durable lineage intact.
    vf,body,chunk,_=generation(source_rows,parent=v2)
    store.receive_manifest(vf,body);store.receive_chunk(vf,0,chunk)
    mf=store.snapshot(vf)[0];control.prepare(vf,mf.job_id,mf.sha256)
    def fail(*args):raise CatalogInvalid('CATALOG_TEST_PREPARE_FAILURE')
    service=CatalogService(store,fail,artifacts.verify)
    assert service.run_once() and store.status(vf)['state']=='FAILED' and control.pointer()['active_version']==v2
    assert control.prepare(vf,mf.job_id,mf.sha256)==('FAILED',False)
    control.retry_failed(vf,mf.job_id,mf.sha256)
    service=CatalogService(store,artifacts.build,artifacts.verify);assert service.run_once()
    assert store.status(vf)['state']=='READY'
    checks['failed_prepare_retained_explicit_retry_new_attempt']=True

    # New independent generation after active parent: changed title/price/image/category,
    # one source disabled, one ADMIN added. Old snapshots cannot mutate.
    changed=copy.deepcopy(source_rows)
    for row in changed:
        if row['product_id']==ADMIN:
            row['content_revision']+=1;row['effective_price_vnd']=27500
            row['attributes'].update(title='AIU-03 revised porcelain mug',material='porcelain',
                category_path='AIU-03 Revised Mugs',leaf_category='AIU-03 Revised Mugs')
            row['category_id']=str(uuid4())
            row['media']=[dict(position=0,url='https://example.org/aiu03-revised.png')]
        else:row['sellable']=False
    added=copy.deepcopy(changed[0] if changed[0]['product_id']==ADMIN else changed[1])
    added['product_id']=added['attributes']['product_id']=str(uuid4());added['content_revision']=1
    changed.append(added)
    v3,m3,r3,a3=build(changed,v2,'edited')
    assert raw_json(r3['proof_body'])['retrieval']['encoded_vectors']>=2
    q3=GenerationQuery.from_store(store,v3,m3.sha256,lambda c:['AIU-03 Revised Mugs'])
    actual=q3.details([ADMIN,added['product_id'],'OUTSIDE'],modes)
    assert len(actual)==2 and actual[0]['effective_price_vnd']==27500 and actual[0]['content_revision']==2
    assert actual[0]['media'][0]['url']=='https://example.org/aiu03-revised.png'
    source_id=next(p['product_id'] for p in source_rows if p['product_id']!=ADMIN)
    assert q3.details([source_id],modes)==[] and q1.details([ADMIN],modes)==old_facts
    checks['actual_add_edit_price_category_media_disable_unknown_id']=True
    control.activate(v3,m3.job_id,m3.sha256,v2,artifacts.verify)

    # A new service instance performs full readback after restart.
    restarted=CatalogService(store,artifacts.build,artifacts.verify)
    assert raw_json(restarted.active_bytes())['active_version']==v3
    checks['new_service_instance_full_restart_readback']=True
    # Roll back via CAS to the already verified immutable first generation.
    control.activate(v1,m1.job_id,m1.sha256,v3,artifacts.verify)
    assert control.pointer()['active_version']==v1 and control.pointer()['revision']>initial_revision
    checks['actual_cas_rollback_old_artifact_unchanged']=True

    # Fault-inject a private COPY of artifacts, never corrupt a published file.
    import shutil
    from .retrieval import CompactArtifacts
    from src.catalog_artifacts import artifact_path
    corrupted=run/'corrupt-artifacts'
    target=artifact_path(corrupted,v1,a1);target.parent.mkdir(parents=True)
    shutil.copytree(artifact_path(artifacts.root,v1,a1),target)
    with (target/'lexical.json').open('ab') as stream:stream.write(b' ')
    corrupted_runtime=CompactArtifacts(corrupted,store,artifacts.model,artifacts.model_files)
    try:corrupted_runtime.verify(v1,a1,record['proof_body'])
    except CatalogInvalid as exc:
        assert str(exc)=='CATALOG_COMPACT_FILE_HASH_MISMATCH';checks['hash_mismatch_private_copy_rejected']=True
    else:raise AssertionError('Corrupt lexical file accepted')
    artifacts.verify(v1,a1,record['proof_body'])
    checks['original_artifact_still_valid_after_fault']=True

    # All branches re-evaluate staleness on the same live clock object.
    future=store.clock()+timedelta(hours=73)
    class FutureStore:
        clock=lambda self:future
    stale=GenerationQuery(FutureStore(),v1,m1,p1,resolver)
    fixed=stale.details([ADMIN,source_id],modes)
    assert [p['product_id'] for p in fixed]==[ADMIN]
    assert [p['product_id'] for p in rank(stale,artifacts,a1,record['proof_body'],old_rank,modes,'coffee mug')]==[ADMIN]
    checks['actual_model_rank_rechecks_fx_stale']=True

    with store.transaction() as cursor:
        cursor.execute('SELECT version,parent_version,state FROM ai_catalog_generations ORDER BY created_at,version')
        lineage=cursor.fetchall()
    return dict(status='PASS',checks=checks,active_version=v1,revision=control.pointer()['revision'],
                generations=records,lineage=lineage,
                limits='Real staging SQL/model/full artifact lifecycle; ACK loss and corruption fault injected. Fresh service object is not a fresh OS process; separate verify process required. Not web E2E/paid/BGE/quality.')
