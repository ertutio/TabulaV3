"""Black-box signing/upgrade checks. Run only on a fresh, rooted emulator."""
import json
import os
import re
import sqlite3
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
    seed = Path('/tmp/tabula-overlay-seed.txt')
    seed.write_text(raw)
    adb('push', str(seed), '/data/local/tmp/tabula-overlay-seed.txt')
    sh(f'cp /data/local/tmp/tabula-overlay-seed.txt {target} && chown {uid}:{uid} {target} && chmod 600 {target} && restorecon {target}')


def bin_uris():
    return {x['uri'] for x in json.loads(sh(f'cat {data}/files/recycle_bin.json'))}


def verify_seed(bin_uri):
    prefs = ET.fromstring(sh(f'cat {data}/shared_prefs/tabula_prefs.xml'))
    assert prefs.find("string[@name='theme_mode']").text == os.environ['TABULA_THEME']
    albums = json.loads(sh(f'cat {data}/files/albums_metadata.json'))
    assert any(a['name'] == 'ReleaseAlbum' for a in albums)
    assert bin_uris() == {bin_uri}
    print('Settings, album metadata and exact recycle URI survived', bin_uri)


def launch():
    out = sh(f'am start -W -n {pkg}/.MainActivity')
    assert 'Status: ok' in out, out


def ocr_snapshot(label):
    remote = f'{data}/cache/intent-ocr-v1.db'
    local = evidence / f'ocr-{label}.db'
    adb('pull', remote, str(local))
    if sh(f'test -f {remote}-wal && echo yes || true') == 'yes':
        adb('pull', remote + '-wal', str(local) + '-wal')
    with sqlite3.connect(local) as db:
        rows = db.execute("SELECT fingerprint, engine, sequence FROM recognition ORDER BY fingerprint").fetchall()
    local.unlink(missing_ok=True)
    Path(str(local) + '-wal').unlink(missing_ok=True)
    Path(str(local) + '-shm').unlink(missing_ok=True)
    (evidence / f'ocr-{label}.json').write_text(json.dumps(rows))
    return rows


def run():
    assert sh('getprop ro.kernel.qemu') == '1'
    adb('root')
    adb('wait-for-device')
    assert sh('id -u') == '0'
    assert 'Success' in adb('install', '-g', str(old))
    old_id, old_uri = put_media('release-bin.png', 'Pictures/Tabula/ReleaseAlbum/')
    _, coupon = put_media('release-coupon.png', 'DCIM/Screenshots/')
    _, second_coupon = put_media('release-other.png', 'DCIM/Screenshots/')
    style = os.environ['CARD_STYLE']
    sh(f'am force-stop {pkg}')
    uid = sh(f'stat -c %u {data}')
    sh(f'mkdir -p {data}/files {data}/shared_prefs && chown {uid}:{uid} {data}/files {data}/shared_prefs && restorecon -R {data}/files {data}/shared_prefs')
    prefs = """<map><boolean name="has_completed_onboarding" value="true"/><boolean name="has_acknowledged_disclaimer" value="true"/><string name="theme_mode">DARK</string><boolean name="staged_cleanup_source_chosen" value="true"/><set name="staged_cleanup_sources"><string>external_primary|dcim/screenshots</string></set></map>"""
    prefs = prefs.replace('>DARK<', f'>{os.environ["TABULA_THEME"]}<')
    prefs = prefs.replace('</map>', f'<string name="swipe_style">{style}</string></map>')
    put_file('shared_prefs/tabula_prefs.xml', prefs, uid)
    put_file('files/albums_metadata.json', json.dumps([dict(name='ReleaseAlbum', order=0, createdAt=1)]), uid)
    record = dict(id=old_id, uri=old_uri, displayName='release-bin.png', dateModified=int(time.time())*1000, size=sample.stat().st_size, width=720, height=1280, deletedAt=int(time.time())*1000, volumeName='external_primary', relativePath='Pictures/Tabula/ReleaseAlbum/')
    put_file('files/recycle_bin.json', json.dumps([record]), uid)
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
            if d(textContains="Pixel Launcher isn't responding").exists:
                d(text='Close app').click()
                time.sleep(1)
                launch()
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
    assert d(text='全部检查完成').wait(timeout=90)
    sh(f'am force-stop {pkg}')
    before = ocr_snapshot('before')
    assert len(before) == 2, before

    # Force the upgraded app to reuse raw recognition independently of the verdict cache.
    sh(f'rm -f {data}/shared_prefs/tabula_intent_verdicts.xml')
    subprocess.run(['bash', 'tools/fetch-stable-candidate.sh'], check=True)
    new = next(Path('new').glob('*.apk'))
    assert 'Success' in adb('install', '-r', str(new))
    assert sh(f'stat -c %u {data}') == uid
    assert 'versionCode=14 ' in sh(f'dumpsys package {pkg}')
    launch()
    verify_seed(old_uri)
    tap('设置')
    tap('暂存清理')
    tap('按整理目的凑一批')
    card = d(descriptionStartsWith='当前候选 ')
    assert card.wait(timeout=90), 'OCR candidate card missing'
    assert d(text='全部检查完成').wait(timeout=30)
    assert ocr_snapshot('after') == before, 'OCR sequence changed after upgrade'
    print('4.0.6 OCR rows reused without rewriting either recognition')
    first = card.info['contentDescription']
    width, height = d.window_size()
    left, right, mid = int(width * .29), int(width * .71), width // 2
    center = int(height * .52)
    start, end = (right, left) if style == 'SHUFFLE' else (left, right)
    assert d(textContains='/ 2 ·').wait(timeout=18)
    assert not d(text='上一张').exists and not d(text='下一张').exists
    assert not d(textContains='文字辅助 · 实验性').exists
    d.screenshot(str(evidence/'cards-collapsed.png'))
    tap('整理选项')
    tap('文字辅助 · 实验性')
    assert d(description='本批次文字辅助').wait(timeout=8)
    d.screenshot(str(evidence/'assist-expanded.png'))
    tap('文字辅助 · 实验性')
    assert d(description='本批次文字辅助').wait_gone(timeout=8)
    d.press('back')
    assert card.wait(timeout=8)
    time.sleep(.5)
    d.swipe(start, center, end, center, duration=.42)
    deadline = time.monotonic() + 10
    while card.info['contentDescription'] == first:
        assert time.monotonic() < deadline, 'Horizontal swipe did not advance'
        time.sleep(.15)
    d.swipe(end, center, start, center, duration=.42)
    assert d(description=first).wait(timeout=10), 'Reverse swipe did not restore the same card'
    time.sleep(1)
    expected = first.removeprefix('当前候选 ')
    deadline = time.monotonic() + 12
    while not d(descriptionStartsWith='viewer_overlay:').exists:
        assert time.monotonic() < deadline, f'Card tap did not open the viewer: {expected}'
        root = ET.fromstring(d.dump_hierarchy())
        matches = [n for n in root.iter('node') if n.get('content-desc') == expected]
        if matches:
            x0, y0, x1, y1 = map(int, re.findall(r'\d+', matches[-1].get('bounds')))
            print(style, 'preview candidate', repr(expected), x0, y0, x1, y1)
            d.click((x0 + x1) // 2, (y0 + y1) // 2)
            if d(descriptionStartsWith='viewer_overlay:').wait(timeout=2):
                break
        else:
            print(style, 'waiting on candidate', repr(expected),
                  [n.get('content-desc') for n in root.iter('node') if n.get('content-desc')][-20:])
        time.sleep(.3)
    tap('关闭')
    assert d(description=first).wait(timeout=8), 'Preview did not return to the same card'
    assert bin_uris() == {old_uri}, 'Preview changed recycle bin'
    time.sleep(.8)
    d.swipe(mid, int(height * .61), mid, int(height * .35), duration=.42)
    assert d(text='待清单 · 1 张').wait(timeout=8)
    tap('返回')
    tap('按整理目的凑一批')
    assert d(text='待清单 · 1 张').wait(timeout=8), 'Re-entry lost selection or the resumed deck'
    tap('待清单 · 1 张')
    assert d(text='已选 1 张').wait(timeout=8)
    print('Same-source re-entry retained two checks and one selection')
    assert bin_uris() == {old_uri}, 'Marking a card wrote to recycle bin before confirmation'
    coupon = coupon if first.endswith('release-coupon.png') else second_coupon
    print(style, 'horizontal next/back, preview return and up-swipe pending mark passed', first, coupon)
    tap('移入回收站（1 张）')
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
