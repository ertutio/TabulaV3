"""Only isolated, freshly booted CI emulators. Package content signed by the existing protected release workflow."""
from pathlib import Path
import re,subprocess,time,xml.etree.ElementTree as ET
e=Path("release-results")
pkg="com.tabula.v3"
component=pkg+'/com.tabula.v3.CleanupShortcutActivity'
def adb(*args,limit=22):
    return subprocess.check_output(['adb',*map(str,args)],timeout=limit,stderr=subprocess.STDOUT)
def shell(*args,limit=22):
    return adb('shell',*args,limit=limit).decode('utf-8','replace').strip()
def screenshot(name):
    data=adb('exec-out','screencap','-p')
    assert data.startswith(b'\x89PNG')
    (e/(name+'.png')).write_bytes(data)
def dump():
    file='/data/local/tmp/tabula42.xml'
    result=shell('uiautomator','dump',file,limit=14)
    if 'dumped' not in result.lower():return {}
    top=ET.fromstring(adb('exec-out','cat',file))
    return {node.get(k):(node.get('package'),node.get('bounds')) for node in top.iter('node')
        for k in ('text','content-desc') if node.get(k) and node.get('bounds')}
def getui(label,options,forbid=(),seconds=52):
    deadline=time.monotonic()+seconds
    last={}
    while time.monotonic()<deadline:
        try: last=dump()
        except (ET.ParseError,subprocess.SubprocessError):last={}
        hit=next((q for q in options if q in last),None)
        if not hit and label=='system':
            hit=next((q for q in last if q.casefold().strip() in ('allow all photos','allow all','allow full access','允许访问所有照片','允许访问全部照片')),None)
        if hit:
            assert not any(k in last for k in forbid)
            package,rect=last[hit]
            if label=='system':
                assert 'permissioncontroller' in package, package
            else: assert package==pkg,package
            print('visible',label,hit,rect,flush=True)
            screenshot(label)
            return rect
        time.sleep(.45)
    print('missing',label,'labels',list(last)[:20],flush=True)
    raise AssertionError(label)
def click(rect):
    x,y,w,h=map(int,re.findall(r'-?\d+',rect))
    assert x<w and y<h and w>0 and h>0
    shell('input','tap',(x+w)//2,(y+h)//2)
    time.sleep(.75)
def access(action):
    result=shell('am','start','-W','-f','0x10008000','-a','com.tabula.v3.action.'+action,'-n',component,limit=40)
    print('launch',action,result,flush=True)
    assert 'Error:' not in result and 'Status: ok' in result
    time.sleep(.5)
def swipe(*bounds):
    shell('input','swipe',*bounds,390)
    time.sleep(.8)
def app_version(code,version):
    app=shell('dumpsys','package',pkg,limit=45)
    assert f"versionCode={code} " in app and f"versionName={version}" in [line.strip() for line in app.splitlines()]
    assert 'DEBUGGABLE' not in ''.join(l for l in app.splitlines() if 'flags=[' in l)
    print('installed',pkg,version,code,flush=True)
    result=shell("pm","list","packages","-U",pkg)
    return re.search(r'package:com\.tabula\.v3 uid:(\d+)',result).group(1)
def do_install(path,code,version,overlay=False):
    args=['install','--no-streaming']
    if overlay:args.append('-r')
    result=adb(*args,path,limit=155).decode()
    assert 'Success' in result,result
    print('upgrade' if overlay else 'clean install',version,result,flush=True)
    return app_version(code,version)
def read_sources(label):
    cols='_id:_display_name:relative_path:volume_name:width:height:_size:is_pending:is_trashed:mime_type:date_added:owner_package_name'
    rows=shell('content','query','--uri','content://media/external/images/media','--projection',cols)
    if label:
        print(label,rows,flush=True)
        (e/(label+'.txt')).write_text(rows)
    return [line for line in rows.splitlines() if line.startswith('Row:') and 'Tabula420-' in line]
def grants(label):
    app=shell('dumpsys','package',pkg,limit=42)
    current=[l.strip() for l in app.splitlines() if 'READ_MEDIA_' in l or 'READ_EXTERNAL_STORAGE' in l]
    print('PERMISSIONS',label,current,flush=True)
    if api=='36':
        ops=shell('cmd','appops','get',pkg,'READ_MEDIA_IMAGES')
        print('appops',label,ops,flush=True)
        assert any('READ_MEDIA_IMAGES: granted=true' in x for x in current),current
def confirm_index(labels,base):
    rows=read_sources('index-before-request')
    for name in labels:
        result=shell('content','call','--uri','content://media/','--method','scan_file','--arg',base+'/'+name)
        print('scanner',name,result,flush=True)
    for i in range(26):
        rows=read_sources('index-after-scan' if i==0 else '')
        if len(rows)==2 and all(any(name in r for r in rows) for name in labels) and all(
            all(k in r for k in ['relative_path=Pictures/Screenshots/','is_pending=0','is_trashed=0',
                                 'width=480','height=800','volume_name=external_primary','mime_type=image/png'])
            and re.search(r'_size=[1-9]\d+',r) for r in rows):
            read_sources('index-final')
            print('2/2 synthetic screenshots indexed and visible in published MediaStore rows',flush=True)
            return
        time.sleep(.5)
    read_sources('index-error')
    raise AssertionError("MediaStore fixtures never published")
def fixtures():
    # Two original, temporary screenshots. No private app files or preference injection.
    import struct,zlib
    def chunk(k,b):return struct.pack('>I',len(b))+k+b+struct.pack('>I',zlib.crc32(k+b))
    base='/sdcard/Pictures/Screenshots'
    shell('mkdir','-p',base)
    labels=[]
    for i in (0,1):
        data=b''.join(b'\0'+bytes((50+i*127,75+y//7,227-i*91))*480 for y in range(800))
        name=f'Tabula420-{i}.png'
        labels.append(name)
        src=Path(name)
        src.write_bytes(b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',480,800,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(data))+chunk(b'IEND',b''))
        adb("push",name,base+'/'+name)
        print('broadcast',shell('am','broadcast','-a','android.intent.action.MEDIA_SCANNER_SCAN_FILE','-d','file://'+base+'/'+name),flush=True)
    confirm_index(labels,base)
    grants('before shortcut')
try:
    assert shell('getprop','ro.kernel.qemu')=='1'
    api=shell('getprop','ro.build.version.sdk')
    assert api in ('31','36')
    assert shell('pm','list','packages',pkg)==''
    assert 'package:android' in shell('pm','list','packages','android').splitlines()
    print('api',api,shell('getprop','ro.build.fingerprint'),flush=True)
    before=api=='36'
    if before:
        old_uid=do_install('old/app.apk',24,'4.1.0')
        print(shell('am','start','-W','-n',pkg+'/com.tabula.v3.MainActivity',limit=42),flush=True)
    else:
        do_install('candidate/app.apk',25,'4.2.0')
        access('SHARE_PENDING')
    size=shell('wm','size')
    w,h=map(int,re.findall(r'([0-9]+)x([0-9]+)',size)[-1])
    click(getui('access',['授权访问照片'],['分享待清']))
    click(getui('system',['Allow all','Allow full access','全部允许','允许全部','允许完全访问','Allow','允许','ALLOW']))
    getui('first',['欢迎使用 Tabula'],['分享待清'])
    for i,t in enumerate(['简单手势，高效整理','不了，直接使用']):
        swipe(w*8//10,h//2,w//5,h//2)
        box=getui('guide'+str(i),[t],['分享待清'])
    click(box)
    getui('terms',['使用前须知'],['分享待清'])
    ack=None
    for i in range(6):
        try:ui=dump()
        except (ET.ParseError,subprocess.SubprocessError):ui={}
        ack=ui.get('我已知晓，开始使用')
        if ack and ack[0]==pkg:break
        swipe(w//2,h*7//10,w//2,h//4)
    assert ack and ack[0]==pkg
    click(ack[1])
    if before:
        getui('home410',['没有找到照片'])
        grants('old')
        shell('am','force-stop',pkg)
        new_uid=do_install('candidate/app.apk',25,'4.2.0',overlay=True)
        grants('upgraded')
        assert new_uid==old_uid
        print('SAME_UID',old_uid,new_uid,flush=True)
        access('SHARE_PENDING')
    getui('pending',['还没有通过分享产生的待清记录'],['使用前须知','授权访问照片','我已知晓，开始使用'])
    shell('input','keyevent','4')
    getui('home',['没有找到照片'],['还没有通过分享产生的待清记录'])
    shell('input','keyevent','3')
    time.sleep(.8)
    if before:
        shell('am','force-stop',pkg)
        fixtures()
    access('STAGED_CLEANUP')
    getui('source-picker',['首页优先显示建议','选择要清理的来源'],['分享待清'])
    if before:
        grants('source list')
        read_sources('while-running')
        click(getui('source-ready',['查看 1 个来源的旧图']))
        click(getui('grid',['划卡']))
        getui('card',['待清单 · 0 张'])
        swipe(w//2,h*6//10,w//2,h//5)
        getui('marked',['待清单 · 1 张'])
        click(getui('undo',['撤销']))
        getui('unmarked',['待清单 · 0 张'])
        click(getui('mark',['加入待清']))
        click(getui('open-list',['待清单 · 1 张']))
        getui('review',['移入回收站（1 张）'])
        print('REAL_CARD_UNDO_REVIEW_OK',flush=True)
    shell('am','force-stop',pkg)
    time.sleep(.7)
    access('SHARE_PENDING')
    getui('reopen',['还没有通过分享产生的待清记录'],['授权访问照片','使用前须知'])
    out=adb('logcat','-d','-b','crash')
    assert b'Process: com.tabula.v3,' not in out
    print('SIGNED_RELEASE_SMOKE_PASSED',api,flush=True)
except BaseException:
    try:
        logs=adb('logcat','-d','-t','1800').decode('utf-8','replace').splitlines()
        (e/'context.txt').write_text('\n'.join(l for l in logs if any(s in l for s in ('MediaProvider','ExternalStorage','Tabula','com.tabula.v3','MediaStore','Permission Denial'))))
        read_sources('failure')
    except Exception:pass
    try:screenshot('last')
    except Exception:pass
    raise
finally:
    try:
        out=adb('logcat','-d','-b','crash')
        (e/'crash.txt').write_bytes(out)
    except Exception:pass
