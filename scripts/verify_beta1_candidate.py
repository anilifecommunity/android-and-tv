"""One-off independent hosted verification of the exact protected Beta 1 artifact; no signing or publishing."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile

REPO = 'anilifecommunity/android-and-tv'
SOURCE = 'e71a9421d5c56d514ab5cafd35ca5d7f42a62593'
RUN = 50796453061
CERT = '0d5988b2138471b4aac59eddb8e72bcc57457e52ba11d390a59d90a2daf345da'
APKS = {'Anilife.apk','Anilife_arm64-v8a.apk','Anilife_armeabi-v7a.apk',
    'Anilife_tv.apk','Anilife_tv_arm64-v8a.apk','Anilife_tv_armeabi-v7a.apk'}

def command(*args):
    return subprocess.check_output(args,text=True,encoding='utf-8',stderr=subprocess.PIPE)

def gh(*args):
    return json.loads(command('gh',*args))

def digest(path):
    with path.open('rb') as content:
        return hashlib.file_digest(content,'sha256').hexdigest()

def main():
    run = gh('api',f'repos/{REPO}/actions/runs/{RUN}')
    assert run['head_sha'] == SOURCE and run['status'] == 'completed' and run['conclusion'] == 'success'
    artifacts = gh('api',f'repos/{REPO}/actions/runs/{RUN}/artifacts')['artifacts']
    assert len(artifacts) == 1
    artifact = artifacts[0]
    assert artifact['name'] == 'anilife-signed-candidate-'+SOURCE and not artifact['expired']
    assert 0 < artifact['size_in_bytes'] < 1024**3
    archive_path = Path('candidate.zip')
    with archive_path.open('xb') as output:
        subprocess.run(['gh','api',f'repos/{REPO}/actions/artifacts/{artifact["id"]}/zip'],stdout=output,check=True)
    assert archive_path.stat().st_size == artifact['size_in_bytes']
    assert artifact['digest'] == 'sha256:'+digest(archive_path)
    directory = Path('verified-candidate'); directory.mkdir()
    names = set()
    with zipfile.ZipFile(archive_path) as archive:
        assert len(archive.infolist()) <= 64
        assert sum(e.file_size for e in archive.infolist()) <= 2 * 1024**3
        for entry in archive.infolist():
            name = entry.orig_filename
            assert re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]*',name) and name not in names
            assert not entry.is_dir() and not entry.flag_bits & 1
            names.add(name)
            with archive.open(entry) as source, (directory/name).open('xb') as output:
                shutil.copyfileobj(source,output,1024**2)
            assert (directory/name).stat().st_size == entry.file_size
    assert {n for n in names if n.endswith('.apk')} == APKS
    checksums = {}
    for line in (directory/'SHA256SUMS').read_text().splitlines():
        match = re.fullmatch(r'([a-f0-9]{64})  ([A-Za-z0-9][A-Za-z0-9_.-]*)',line)
        assert match and match[2] not in checksums
        checksums[match[2]] = match[1]
    assert set(checksums) == names - {'SHA256SUMS'}
    for name, expected in checksums.items():
        assert digest(directory/name) == expected,name
    source = json.loads((directory/'SOURCE-PROVENANCE.json').read_text())
    assert source['commit'] == SOURCE and source['archive']['sha256'] == checksums['Anilife-source.tar.gz']
    bom = json.loads((directory/'Anilife.cdx.json').read_text())
    assert bom['metadata']['component']['version'] == '2.0.0-beta.1'
    assert all(component.get('licenses') for component in bom['components'])
    for flavor in ('mobile','tv'):
        assert f'mapping-{flavor}-v2.0.0-beta.1-8-{SOURCE[:12]}.txt' in names
    from native_sbom import verify_backport_source, require_resolved_backport
    from collect_dependency_sources import require_release_coverage
    require_resolved_backport(bom,verify_backport_source(Path.cwd()))
    manifest = json.loads(Path('scripts/dependency_source_candidates.json').read_text())
    require_release_coverage(manifest['sources'],bom)
    index = json.loads((directory/'DEPENDENCY-SOURCES.json').read_text())
    assert index['resolvedBomSha256'] == checksums['Anilife.cdx.json'] and len(index['sources']) == 4
    pinned_sources = {row['name']:row for row in manifest['sources']}
    assert {row['name'] for row in index['sources']} == set(pinned_sources)
    for row in index['sources']:
        assert checksums[row['name']] == row['sha256'] and (directory/row['name']).stat().st_size == row['bytes']
        assert pinned_sources[row['name']]['reviewedArchive'] == {'bytes':row['bytes'],'sha256':row['sha256']}
    build_tools = Path(os.environ['ANDROID_HOME'])/'build-tools/35.0.1'
    baseline = Path('published-baseline')
    subprocess.run(['gh','release','download','v0.1.3','--repo',REPO,'--pattern','Anilife.apk','--pattern','SHA256SUMS','--dir',str(baseline)],check=True)
    baseline_sums = dict((line.split('  ',1)[1],line.split('  ',1)[0]) for line in (baseline/'SHA256SUMS').read_text().splitlines())
    assert digest(baseline/'Anilife.apk') == baseline_sums['Anilife.apk']
    baseline_signature = command(str(build_tools/'apksigner'),'verify','--verbose','--print-certs',str(baseline/'Anilife.apk'))
    assert re.findall(r'Signer #1 certificate SHA-256 digest: ([a-f0-9]+)',baseline_signature) == [CERT]
    baseline_badging = command(str(build_tools/'aapt'),'dump','badging',str(baseline/'Anilife.apk'))
    baseline_package = dict(re.findall(r"(\w+)='([^']*)'",baseline_badging.splitlines()[0]))
    assert baseline_package['name'] == 'io.github.anilifecommunity.anilife'
    assert baseline_package['versionCode'] == '6' and baseline_package['versionName'] == '0.1.3'
    rows = []
    report = Path('dependency-source-review'); report.mkdir()
    for name in sorted(APKS):
        path = directory/name
        signature = command(str(build_tools/'apksigner'),'verify','--verbose','--print-certs',str(path))
        assert re.findall(r'Signer #1 certificate SHA-256 digest: ([a-f0-9]+)',signature) == [CERT]
        command(str(build_tools/'zipalign'),'-c','-P','16','4',str(path))
        badging = command(str(build_tools/'aapt'),'dump','badging',str(path))
        package = dict(re.findall(r"(\w+)='([^']*)'",badging.splitlines()[0]))
        assert package['name'] == baseline_package['name']
        assert package['versionCode'] == '8' and package['versionName'] == '2.0.0-beta.1'
        assert 'application-debuggable' not in badging
        assert re.search(r"(?m)^sdkVersion:'22'$",badging)
        xml = command(str(build_tools/'aapt'),'dump','xmltree',str(path),'AndroidManifest.xml')
        assert ('androidx.media3.cast.DefaultCastOptionsProvider' in xml) == ('_tv' not in name)
        with zipfile.ZipFile(path) as apk:
            abis = {n.split('/')[1] for n in apk.namelist() if n.startswith('lib/') and n.endswith('.so')}
        expected = {'arm64-v8a'} if '_arm64-v8a' in name else {'armeabi-v7a'} if '_armeabi-v7a' in name else {'arm64-v8a','armeabi-v7a','x86','x86_64'}
        assert abis == expected,(name,abis)
        (report/(name+'.badging.txt')).write_text(badging)
        rows.append(dict(name=name,sha256=checksums[name],bytes=path.stat().st_size,packageId=package['name'],versionName='2.0.0-beta.1',versionCode=8,minSdk=22,abis=sorted(abis),signer=CERT))
    subprocess.run(['python3','scripts/check_quickjs_apk.py',*[str(directory/n) for n in sorted(APKS)]],check=True)
    subprocess.run(['python3','scripts/check_elf_alignment.py',*[str(directory/n) for n in sorted(APKS)]],check=True)
    common = ['--repo',REPO,'--signer-workflow',REPO+'/.github/workflows/candidate.yml','--source-ref','refs/heads/main',
        '--source-digest',SOURCE,'--deny-self-hosted-runners','--format','json']
    for name in sorted(APKS | {n for n in names if n.endswith('-source.tar.gz')}):
        result = command('gh','attestation','verify',str(directory/name),'--bundle',str(directory/'BUILD-PROVENANCE.intoto.jsonl'),*common)
        (report/(name+'.provenance.json')).write_text(result)
    for name in sorted(APKS):
        result = command('gh','attestation','verify',str(directory/name),'--bundle',str(directory/'SBOM-ATTESTATION.intoto.jsonl'),
            '--predicate-type','https://cyclonedx.org/bom',*common)
        (report/(name+'.sbom-attestation.json')).write_text(result)
    for name in ('SOURCE-PROVENANCE.json','DEPENDENCY-SOURCES.json','SIGNING-CERTIFICATE.txt','SHA256SUMS','Anilife.cdx.json'):
        shutil.copyfile(directory/name,report/name)
    (report/'VERIFIED.json').write_text(json.dumps(dict(source=SOURCE,candidateRun=RUN,artifact=artifact,apks=rows,baselinePackage=baseline_package,baselineApkSha256=baseline_sums['Anilife.apk'],
        checksums=checksums,scope='Independent hosted checksum/package/version/form/ABI/minSdk/signature/alignment/runtime/notice/source/SBOM/Sigstore verification of exact candidate bytes. No device/provider or APK name-byte audit claim.'),indent=2)+'\n')
    print('Verified all six exact Beta 1 APKs on an independent hosted runner; no build, signing or publication.')

if __name__ == '__main__':
    main()
