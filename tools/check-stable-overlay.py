"""Black-box signing/upgrade checks. Run only on a fresh, rooted emulator."""
import json
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import uiautomator2 as u2

pkg = 'com.tabula.v3'
data = f'/data/user/0/{pkg}'
images = 'content://media/external_primary/images/media'
sample = Path('app/src/test/resources/intent_samples/coupon-expired-01.png')
evidence = Path('evidence')
old = next(Path('old').glob('*.apk'))



def adb(*args, input_data=None):
    return subprocess.run(['adb', *args], input=input_data, stdout=subprocess.PIPE,
                          check=True, timeout=90).stdout.decode().strip()


def sh(cmd):
    return adb('shell', cmd)


def put_media(name, folder):
    path = f'/sdcard/{folder}{name}'
    sh(f'mkdir -p /sdcard/{folder}')
    adb('push', str(sample), path)
    sh(f'am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://{path}')
    deadline = time.monotonic() + 35
    while True:
        rows = sh(f'content query --uri {images} --projection _id:_display_name:date_added:_size')
        match = next((re.search(r'_id=(\d+)', row) for row in rows.splitlines() if f'_display_name={name},' in row), None)
        if match:
            break
        if time.monotonic() >= deadline:
            raise RuntimeError(f'Unindexed {path}: {rows}')
        time.sleep(.3)
    media_id = int(match.group(1))
    uri = f'{images}/{media_id}'
    timestamp = int(sh('date +%s')) - 86400 * 14
    print(sh(f'content update --uri {uri} --bind date_added:l:{timestamp} --bind date_modified:l:{timestamp}'))
    print(name, sh(f'content query --uri {uri} --projection _id:date_added:_size'))
    return media_id, uri


def put_file(relative, raw, uid):
    target = f'{data}/{relative}'
    adb('exec-in', f'cat > {target}', input_data=raw.encode())
    sh(f'chown {uid}:{uid} {target} && chmod 600 {target} && restorecon {target}')


def bin_uris():
    return {x['uri'] for x in json.loads(sh(f'cat {data}/files/recycle_bin.json'))}


def verify_seed(bin_uri):
    prefs = ET.fromstring(sh(f'cat {data}/shared_prefs/tabula_prefs.xml'))
    assert prefs.find("string[@name='theme_mode']").text == 'DARK'
    albums = json.loads(sh(f'cat {data}/files/albums_metadata.json'))
    assert any(a['name'] == 'ReleaseAlbum' for a in albums)
    assert bin_uris() == {bin_uri}
    print('Settings, album metadata and exact recycle URI survived', bin_uri)


def launch():
    out = sh(f'am start -W -n {pkg}/.MainActivity')
    assert 'Status: ok' in out, out


def run():
    assert sh('getprop ro.kernel.qemu') == '1'
    adb('root')
    adb('wait-for-device')
    assert sh('id -u') == '0'
    assert 'Success' in adb('install', '-g', str(old))
    old_id, old_uri = put_media('release-bin.png', 'Pictures/Tabula/ReleaseAlbum/')
    _, coupon = put_media('release-coupon.png', 'DCIM/Screenshots/')
    launch()
    sh(f'am force-stop {pkg}')
    uid = sh(f'stat -c %u {data}')
    sh(f'mkdir -p {data}/files {data}/shared_prefs && chown {uid}:{uid} {data}/files {data}/shared_prefs && restorecon -R {data}/files {data}/shared_prefs')
    prefs = """<map><boolean name="has_completed_onboarding" value="true"/><boolean name="has_acknowledged_disclaimer" value="true"/><string name="theme_mode">DARK</string><boolean name="staged_cleanup_source_chosen" value="true"/><set name="staged_cleanup_sources"><string>external_primary|dcim/screenshots</string></set></map>"""
    put_file('shared_prefs/tabula_prefs.xml', prefs, uid)
    put_file('files/albums_metadata.json', json.dumps([dict(name='ReleaseAlbum', order=0, createdAt=1)]), uid)
    record = dict(id=old_id, uri=old_uri, displayName='release-bin.png', dateModified=int(time.time())*1000, size=sample.stat().st_size, width=720, height=1280, deletedAt=int(time.time())*1000, volumeName='external_primary', relativePath='Pictures/Tabula/ReleaseAlbum/')
    put_file('files/recycle_bin.json', json.dumps([record]), uid)
    launch()
    time.sleep(4)
    verify_seed(old_uri)
    sh(f'am force-stop {pkg}')
    subprocess.run(['bash', 'tools/fetch-stable-candidate.sh'], check=True)
    new = next(Path('new').glob('*.apk'))
    assert 'Success' in adb('install', '-r', str(new))
    assert sh(f'stat -c %u {data}') == uid
    assert 'versionCode=10 ' in sh(f'dumpsys package {pkg}')
    age_row = sh(f'content query --uri {coupon} --projection date_added')
    added = int(re.search(r'date_added=(\d+)', age_row).group(1))
    if int(sh('date +%s')) - added < 8 * 86400:
        # MediaProvider can ignore shell DATE_ADDED writes. Age the isolated emulator instead.
        sh('settings put global auto_time 0')
        sh(f'date @{added + 14 * 86400}')
        assert int(sh('date +%s')) - added >= 8 * 86400
    launch()
    time.sleep(3)
    verify_seed(old_uri)
    d = u2.connect()
    d.settings['wait_timeout'] = 30
    d.settings['operation_delay'] = (0, 0)
    def tap(label):
        print('tap', label)
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            for attr in ('text', 'description'):
                item = d(**{attr:label})
                if item.exists:
                    item.click()
                    return
            time.sleep(.2)
        raise RuntimeError(f'Missing {label}')
    tap('设置')
    tap('暂存清理')
    tap('按整理目的凑一批')
    thumb = d(description='预览 release-coupon.png')
    assert thumb.wait(timeout=90), 'OCR coupon thumbnail missing'
    assert d(text='未选择照片').exists
    thumb.click()
    assert d(descriptionStartsWith='viewer_overlay:').wait(timeout=8), 'Full-size viewer did not open'
    tap('关闭')
    assert d(text='未选择照片').wait(timeout=8), 'Opening preview changed selection'
    tap('release-coupon.png')
    assert d(text='已选 1 张').wait(timeout=6)
    thumb.click()
    assert d(descriptionStartsWith='viewer_overlay:').wait(timeout=8)
    tap('关闭')
    assert d(text='已选 1 张').wait(timeout=8), 'Preview lost the selected photo'
    tap('移入回收站')
    deadline = time.monotonic() + 8
    while bin_uris() != {old_uri, coupon}:
        assert time.monotonic() < deadline, 'Selected coupon was not persisted'
        time.sleep(.05)
    tap('撤销')
    deadline = time.monotonic() + 10
    while bin_uris() != {old_uri}:
        assert time.monotonic() < deadline, 'Exact undo failed'
        time.sleep(.1)
    print('Real OCR selection, persisted submit and exact undo passed', coupon)
    d.screenshot(str(evidence/'after-undo.png'))


if __name__ == '__main__':
    try:
        run()
    finally:
        try:
            d = u2.connect()
            (evidence/'last-ui.xml').write_text(d.dump_hierarchy())
            d.screenshot(str(evidence/'last-screen.png'))
        finally:
            (evidence/'crashes.txt').write_text(sh('logcat -b crash -d')[-20000:])
