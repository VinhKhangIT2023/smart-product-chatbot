"""Exclusive physical copies of pinned active-parent artifacts and media objects."""
import hashlib
import json
from pathlib import Path
import re
import shutil
import stat
from uuid import UUID

from aiu06 import authorization as auth
from aiu06.serial_product import files
from .deployment import Deployment
from .session_policy import require

MEDIA=auth.PRODUCT/'thesis-media'
DESTINATION=MEDIA/'tmp/aiu07/rehearsal'


def regular(path,root):
    path=Path(path).absolute();root=Path(root).absolute()
    require(path.is_relative_to(root),'COPY_FILE_PATH_SCOPE')
    current=path
    while True:
        attributes=current.lstat()
        require(not current.is_symlink() and not getattr(attributes,'st_file_attributes',0)&stat.FILE_ATTRIBUTE_REPARSE_POINT,
                'COPY_FILE_LINK_FORBIDDEN')
        if current==root:break
        current=current.parent
    require(path.is_file(),'COPY_FILE_REGULAR_REQUIRED')
    return path


def copy_files(packet):
    from .clone import ROOT
    from .native import require_quiet
    path=Path(packet).resolve();m=auth.read(path)
    require(path.name=='files-manifest.json' and path.parent.parent==ROOT.resolve(), 'COPY_FILES_PACKET_ROOT')
    a=auth.read(path.with_name('files-approval.json'))
    require(a.get('approved') is True and a.get('scope')=='AIU07_REHEARSAL_ARTIFACTS_MEDIA_COPY'
            and a.get('manifest_sha256')==auth.sha(path),'COPY_FILES_EXACT_APPROVAL_REQUIRED')
    require_quiet()
    require(set(m)=={'schema','version','attempt','artifact_files','media'} and m['schema']=='aiu07-pinned-files-copy-v1',
            'COPY_FILES_PACKET_SCOPE')
    version,attempt=m['version'],m['attempt']
    require(str(UUID(version))==version and str(UUID(attempt))==attempt,'COPY_FILES_CATALOG_IDS')
    source=auth.AI/'System_ChatBox/runtime-artifacts/generations'/version/attempt
    target=Deployment.REHEARSAL.artifact_root/version/attempt
    require(not target.exists() and not DESTINATION.exists(),'COPY_FILES_TARGET_EXISTS_NO_OVERWRITE')
    require(files(source)==m['artifact_files'],'COPY_FILES_SOURCE_CHANGED')
    checked={}
    for row in m['media']:
        require(set(row)=={'key','size','sha256'} and re.fullmatch('[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}[.](?:jpg|png)',row['key']) and
                row['key'] not in checked and type(row['size']) is int and 0<row['size']<=5242880 and
                re.fullmatch('[a-f0-9]{64}',row['sha256']),'COPY_MEDIA_INPUT')
        p=regular(MEDIA/'objects'/row['key'],MEDIA)
        require(p.stat().st_size==row['size'] and auth.sha(p)==row['sha256'],'COPY_MEDIA_SOURCE_CHANGED')
        checked[row['key']]=row
    with path.with_name('files-activation.json').open('x',encoding='utf-8') as f:
        json.dump(dict(manifest_sha256=auth.sha(path)),f)
    target.parent.mkdir(parents=True,exist_ok=True);shutil.copytree(source,target)
    DESTINATION.mkdir(parents=True,exist_ok=False)
    (DESTINATION/'objects').mkdir();(DESTINATION/'staging').mkdir()
    for key,row in checked.items():
        shutil.copyfile(MEDIA/'objects'/key,DESTINATION/'objects'/key)
        require(auth.sha(DESTINATION/'objects'/key)==row['sha256'] and auth.sha(MEDIA/'objects'/key)==row['sha256'],
                'COPY_MEDIA_CHANGED_DURING_COPY')
    require(files(source)==files(target)==m['artifact_files'],'COPY_ARTIFACTS_CHANGED_DURING_COPY')
    result=dict(status='PHYSICAL_COPY_PASS_NOT_MODEL_PROOF',artifact_files=len(m['artifact_files']),media_files=len(checked),
                original_unchanged=True,no_model=True,no_provider=True)
    with path.with_name('files-result.json').open('x',encoding='utf-8') as f:json.dump(result,f)
    return result
