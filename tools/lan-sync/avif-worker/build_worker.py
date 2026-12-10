"""Cloud-only build of the pinned validation worker, never an installer or app launch."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import struct
import subprocess
import sys

SOURCES = {
    'libavif': ('https://github.com/AOMediaCodec/libavif.git', 'v1.4.2', 'c5240fc79fe5c2407e10afd35f5505ef6333ea49'),
    'aom': ('https://aomedia.googlesource.com/aom', 'v3.15.3', 'b141d9c45db236335351c8a4b2a14b3ade27c937'),
}


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


def call(command, **kwargs):
    print('BUILD', json.dumps(list(map(str, command))), flush=True)
    subprocess.run(list(map(str, command)), check=True, **kwargs)


def git(directory, *args):
    return subprocess.check_output(['git', '-C', str(directory), *args], text=True).strip()


def verify_dependency_edits(root):
    for name in SOURCES:
        directory=root/'deps'/name
        allowed={'cmake/Modules/LocalAom.cmake'} if name=='libavif' else set()
        changed=set(git(directory,'diff','--name-only','HEAD').splitlines())
        unknown=git(directory,'ls-files','--others','--exclude-standard')
        if not changed.issubset(allowed) or unknown:
            raise RuntimeError('Unknown dependency edits: '+name)


def pe_imports(path):
    raw = path.read_bytes()
    pe = struct.unpack_from('<I', raw, 0x3c)[0]
    if raw[pe:pe+4] != b'PE\0\0' or struct.unpack_from('<H', raw, pe+4)[0] != 0x8664:
        raise RuntimeError('Not AMD64 PE')
    sections = struct.unpack_from('<H', raw, pe+6)[0]
    optional = pe+24
    if struct.unpack_from('<H', raw, optional)[0] != 0x20b:
        raise RuntimeError('Not PE32+')
    table = optional+struct.unpack_from('<H', raw, pe+20)[0]
    def offset(rva):
        for i in range(sections):
            size, address, disk_size, disk_offset = struct.unpack_from('<IIII', raw, table+i*40+8)
            if address <= rva < address+max(size, disk_size):
                return disk_offset+rva-address
        raise RuntimeError('Bad PE address')
    result=[]
    for index, width, name_index in [(1, 20, 3), (13, 32, 1)]:
        rva = struct.unpack_from('<I', raw, optional+112+index*8)[0]
        if not rva:
            continue
        pos=offset(rva)
        while any(struct.unpack_from('<'+'I'*(width//4), raw, pos)):
            row=struct.unpack_from('<'+'I'*(width//4), raw, pos)
            if index == 13 and row[0] != 1:
                raise RuntimeError('Unsupported delay import representation')
            start=offset(row[name_index]); end=raw.index(b'\0', start)
            name=raw[start:end].decode('ascii').lower()
            if name not in {'kernel32.dll', 'advapi32.dll'} and not name.startswith('api-ms-win-core-'):
                raise RuntimeError('Unclosed Windows runtime dependency: '+name)
            result.append(name); pos+=width
    return sorted(set(result))


def main():
    if sys.platform != 'win32' or os.environ.get('GITHUB_ACTIONS') != 'true':
        raise SystemExit('Native compilation is restricted to the existing Windows cloud runner.')
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--build-root', type=Path, required=True)
    parser.add_argument('--resources', type=Path, required=True)
    parser.add_argument('--test-resources', type=Path, required=True)
    args=parser.parse_args()
    here=Path(__file__).resolve().parent
    repo=here.parents[2]
    source=git(repo, 'rev-parse', 'HEAD')
    if git(repo, 'status', '--porcelain'):
        raise SystemExit('Tracked candidate must be frozen and clean before building.')
    root=args.build_root.resolve(); root.mkdir(parents=True, exist_ok=True)
    dependencies={}
    for name, (url, tag, commit) in SOURCES.items():
        directory=root/'deps'/name
        if not directory.exists():
            directory.mkdir(parents=True)
            call(['git','init','--quiet',directory])
            call(['git','-C',directory,'config','core.autocrlf','false'])
            call(['git','-C',directory,'config','core.eol','lf'])
            call(['git','-C',directory,'remote','add','origin',url])
            call(['git','-C',directory,'fetch','--depth=1','origin','refs/tags/'+tag+':refs/tags/'+tag])
            call(['git','-C',directory,'checkout','--detach',commit])
        if git(directory,'rev-parse','HEAD') != commit or git(directory,'rev-parse',tag+'^{}') != commit or git(directory,'remote','get-url','origin') != url:
            raise RuntimeError('Dependency identity changed: '+name)
        dependencies[name]=dict(url=url,tag=tag,commit=commit)
    # The decoder-only AOM target needs no bundled color-conversion library.
    # Pin and record this one upstream build-recipe patch, never reset unknown source.
    recipe=root/'deps/libavif/cmake/Modules/LocalAom.cmake'
    original_raw=subprocess.check_output(['git','-C',str(root/'deps/libavif'),'show','HEAD:cmake/Modules/LocalAom.cmake'])
    original=original_raw.replace(b'\r\n',b'\n')
    if b'\r' in original:
        raise RuntimeError('Unexpected source line ending')
    old=b'set(CONFIG_LIBYUV 1 CACHE INTERNAL "")'
    if original.count(old) != 1:
        raise RuntimeError('Pinned AOM recipe patch no longer applies')
    pin=b'set(AVIF_AOM_GIT_TAG v3.14.1)'
    if original.count(pin)!=1:
        raise RuntimeError('Pinned AOM version recipe no longer applies')
    patched=original.replace(old,b'set(CONFIG_LIBYUV 0 CACHE INTERNAL "")').replace(pin,b'set(AVIF_AOM_GIT_TAG b141d9c45db236335351c8a4b2a14b3ade27c937)')
    checkout=recipe.read_bytes()
    canonical=checkout.replace(b'\r\n',b'\n')
    attributes=git(root/'deps/libavif','check-attr','--all','--','cmake/Modules/LocalAom.cmake')
    newline_check=dict(originalRawSha256=sha(original_raw),originalSha256=sha(original),checkoutSha256=sha(checkout),canonicalCheckoutSha256=sha(canonical),originalBytes=len(original),checkoutBytes=len(checkout),crlfPairs=checkout.count(b'\r\n'),attributes=attributes)
    (root/'recipe-original.cmake').write_bytes(original_raw)
    (root/'recipe-checkout.cmake').write_bytes(checkout)
    (root/'recipe-patched.cmake').write_bytes(patched)
    (root/'recipe-input.json').write_text(json.dumps(newline_check,indent=2)+'\n',encoding='utf-8')
    print('RECIPE_INPUT',json.dumps(newline_check),flush=True)
    if canonical not in (original,patched) or b'\r' in canonical:
        raise RuntimeError('Unknown dependency recipe modification; see recipe-input.json')
    recipe.write_bytes(patched)
    verify_dependency_edits(root)
    dependencies['libavif']['checkoutNewlines']=newline_check
    dependencies['libavif']['buildPatch']=dict(path='cmake/Modules/LocalAom.cmake',beforeSha256=sha(original),afterSha256=sha(patched),reason='pin AOM 3.15.3; decoder only, no internal libyuv')
    call(['cmake','-S',here,'-B',root/'cmake','-G','Visual Studio 17 2022','-A','x64',
          '-DCCB_AVIF_SOURCE='+str(root/'deps/libavif'),'-DCCB_AOM_SOURCE='+str(root/'deps/aom')])
    call(['cmake','--build',root/'cmake','--config','Release','--target','ccb-avif-worker','ccb-avif-budget-probe','--parallel','2'])
    verify_dependency_edits(root)
    worker=root/'cmake/Release/ccb-avif-worker.exe'
    probe=root/'cmake/Release/ccb-avif-budget-probe.exe'
    imports=pe_imports(worker)
    probe_imports=pe_imports(probe)
    observed=subprocess.run([str(probe)],capture_output=True,timeout=10,creationflags=subprocess.CREATE_NO_WINDOW)
    (root/'budget-probe.stdout.log').write_bytes(observed.stdout)
    (root/'budget-probe.stderr.log').write_bytes(observed.stderr)
    if observed.returncode != 0 or observed.stdout.strip() != b'CCB_AVIF_JOB_MEMORY_REFUSAL':
        raise RuntimeError('Native Job memory refusal probe did not pass')
    proof=re.fullmatch(r'CCB_AVIF_JOB_MEMORY requested=([0-9]+) applied=([0-9]+) page=([0-9]+)',observed.stderr.decode('ascii').strip())
    if proof is None:
        raise RuntimeError('Native Job page-limit proof missing')
    requested,applied,page=map(int,proof.groups())
    if requested!=64*1024*1024+24 or page<=0 or applied<=0 or applied>requested or requested-applied>=page or applied%page:
        raise RuntimeError('Native Job limit exceeds or does not match the requested page-granular budget')
    notices=[]
    for name in SOURCES:
        dependency=root/'deps'/name
        for path in sorted(dependency.rglob('*')):
            if '.git' in path.parts or not path.is_file():
                continue
            if path.name.upper().startswith(('LICENSE','COPYING','NOTICE','PATENTS')) or path.name == 'AUTHORS':
                raw=path.read_bytes()
                if len(raw) > 1024*1024:
                    raise RuntimeError('Unexpected notice size')
                notices.append(dict(dependency=name,path=path.relative_to(dependency).as_posix(),sha256=sha(raw),text=raw.decode('utf-8',errors='strict')))
    if not any(x['dependency']=='aom' and x['path']=='PATENTS' for x in notices):
        raise RuntimeError('Missing AOM patent license')
    notice_text='Pinned libavif 1.4.2 and decoder-only libaom 3.15.3. Windows x64 /MT.\nMicrosoft toolchain terms: https://learn.microsoft.com/en-us/visualstudio/releases/2022/redistribution\n\n'
    notice_text+='\n\n'.join(x['dependency']+'/'+x['path']+'\n'+x['text'] for x in notices)
    destination=args.resources/'native/avif/windows-x64';destination.mkdir(parents=True,exist_ok=True)
    test_destination=args.test_resources/'native/avif';test_destination.mkdir(parents=True,exist_ok=True)
    shutil.copyfile(worker,destination/'worker.exe')
    (destination/'worker.sha256').write_text(sha(worker.read_bytes())+'\n',encoding='ascii')
    (destination/'NOTICE.txt').write_text(notice_text,encoding='utf-8')
    shutil.copyfile(probe,test_destination/'budget-probe.exe')
    (test_destination/'budget-probe.sha256').write_text(sha(probe.read_bytes())+'\n',encoding='ascii')
    objects=[]
    for project in (root/'cmake').rglob('*.vcxproj'):
        text=project.read_text(encoding='utf-8-sig')
        objects.append(dict(project=str(project.relative_to(root)),sha256=sha(project.read_bytes()),staticRuntimePresent='MultiThreaded' in text))
    manifest=dict(source=source,dependencies=dependencies,workerSha256=sha(worker.read_bytes()),workerBytes=worker.stat().st_size,imports=imports,
                  nativeMemoryProbe=dict(sha256=sha(probe.read_bytes()),exit=observed.returncode,imports=probe_imports,stdout=observed.stdout.decode(),stderr=observed.stderr.decode(),memoryLimit=dict(requested=requested,applied=applied,page=page)),
                  notices=[{k:v for k,v in x.items() if k!='text'} for x in notices],projects=objects,
                  scope='validation worker only; no display/request/export or final package acceptance')
    (root/'NATIVE_BUILD.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
    (destination/'build.json').write_text(json.dumps(manifest,indent=2)+'\n',encoding='utf-8')
    print(json.dumps({k:v for k,v in manifest.items() if k not in {'notices','projects'}}))


if __name__=='__main__':
    main()
