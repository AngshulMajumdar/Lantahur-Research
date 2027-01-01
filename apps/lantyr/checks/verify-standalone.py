"""Validate the final signed, single APK against the clean release build."""
import hashlib, os, subprocess, sys, zipfile, re
from pathlib import Path
apk=Path(sys.argv[1]).resolve()
def tool(*args):
    return subprocess.run(args,check=True,text=True,stdout=subprocess.PIPE).stdout
badging=tool("aapt","dump","badging",str(apk))
assert "name='dev.lantahur.cloud.pilot'" in badging and "versionName='Release'" in badging
assert "application-label:'Lantyr'" in badging
assert "launchable-activity: name='dev.lantahur.lab.ChatsActivity'" in badging
assert "sdkVersion:'31'" in badging and "native-code: 'arm64-v8a'" in badging
assert "application-debuggable" not in badging and " split=" not in badging
manifest=tool('aapt','dump','xmltree',str(apk),'AndroidManifest.xml')
assert 'uses-split' not in manifest and 'isSplitRequired' not in manifest
assert 'sharedUserId' not in manifest and 'dev.lantahur.janus.test.' not in manifest
assert 'dev.lantahur.lab.DeliveryJob' in manifest and 'dev.lantahur.lab.ModelJob' not in manifest
print('PASS stable test application ID, own launcher, no required APK splits or previous installation')
print('PASS Android 12+ ARM64 release, non-debuggable, delivery service present, no model downloader')
with zipfile.ZipFile(apk) as a,zipfile.ZipFile('app/build/outputs/apk/release/app-release-unsigned.apk') as b:
    assert a.testzip() is None
    for n in b.namelist():assert a.read(n)==b.read(n),n
    assert 'lib/arm64-v8a/liblitertlm_jni.so' not in a.namelist()
    assert 'lib/arm64-v8a/libsignal_jni.so' in a.namelist()
    assert 'resources.arsc' in a.namelist()
    assert not any(n.endswith('.litertlm') for n in a.namelist())
    dex=[a.read(n) for n in a.namelist() if n.endswith('.dex')]
    for cls in ('ChatsActivity','ChatActivity','CoverDialogue','Delivery','GroupBox','RoomClient','PilotApp','CloudPreview','Pairing','PairingView','PreviewGuard','ThreadStore','PeerSession'):
        assert any(('Ldev/lantahur/lab/'+cls+';').encode() in blob for blob in dex), cls
    for name in ('DirectoryClient','ModelJob','PhoneBook','GemmaTransfer'):
        assert all(('Ldev/lantahur/lab/'+name+';').encode() not in blob for blob in dex)
    perms=tool('aapt','dump','permissions',str(apk))
    for name in ('SEND_SMS','RECEIVE_SMS','READ_SMS','READ_CONTACTS','WRITE_CONTACTS','READ_PHONE_STATE','READ_PHONE_NUMBERS','READ_CALL_LOG','CAMERA'):
        assert 'android.permission.'+name not in perms
    assert not any(x in blob for blob in dex for x in (b'gsk'+b'_',b'api.groq.com',b'/directory/outgoing'))
    print('PASS no SMS, phone, contact list or camera permissions, no number registration client')
    print('PASS original payloads identical after alignment, compression and signing (%s entries)'%len(b.namelist()))
    print('PASS DEX classes, Signal, shared-code flow and cloud preview guard included.')
tool('zipalign','-P','16','-c','4',str(apk))
verify=tool('apksigner','verify','--verbose',str(apk))
assert 'Verified using v3 scheme (APK Signature Scheme v3): true' in verify
print('PASS zip alignment and v3 signature')
print('SHA-256',hashlib.sha256(apk.read_bytes()).hexdigest(),apk.name)
