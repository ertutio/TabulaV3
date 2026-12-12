"""Isolated AVD smoke for a minified, locally debug-signed preview replica. No app data injection."""
from pathlib import Path
import re,subprocess,sys,time,xml.etree.ElementTree as ET
e=Path("release-results")
pkg="com.tabula.v3.preview"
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
    if 'dumped' not in result:return {}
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
try:
    assert shell('getprop','ro.kernel.qemu')=='1'
    assert shell('getprop','ro.build.version.sdk')=='36'
    assert not shell('pm','path',pkg)
    assert not shell('pm','path','com.tabula.v3')
    install=adb('install','--no-streaming','app/build/outputs/apk/release/app-release.apk',limit=140)
    assert 'Success' in install.decode()
    print('clean install',install,flush=True)
    size=shell('wm','size')
    w,h=map(int,re.findall(r'([0-9]+)x([0-9]+)',size)[-1])
    access('SHARE_PENDING')
    click(getui('access',['授权访问照片'],['分享待清']))
    click(getui('system',['Allow all','Allow full access','全部允许','允许全部','允许完全访问']))
    getui('first',['欢迎使用 Tabula'],['分享待清'])
    for i,t in enumerate(['简单手势，高效整理','不了，直接使用']):
        swipe(w*8//10,h//2,w//5,h//2)
        box=getui('guide'+str(i),[t],['分享待清'])
    click(box)
    getui('terms',['使用前须知'],['分享待清'])
    for i in range(6):
        ui=dump()
        ack=ui.get('我已知晓，开始使用')
        if ack and ack[0]==pkg:break
        swipe(w//2,h*7//10,w//2,h//4)
    assert ack
    click(ack[1])
    getui('pending',['还没有通过分享产生的待清记录'])
    shell('input','keyevent','4')
    getui('home',['没有找到照片'],['还没有通过分享产生的待清记录'])
    shell('input','keyevent','3')
    time.sleep(.8)
    access('STAGED_CLEANUP')
    getui('source-picker',['首页优先显示建议','选择要清理的来源'],['分享待清'])
    shell('am','force-stop',pkg)
    time.sleep(.7)
    access('SHARE_PENDING')
    getui('reopen',['还没有通过分享产生的待清记录'],['授权访问照片','使用前须知'])
    print('MINIFIED_PREVIEW_SMOKE_PASSED',flush=True)
except BaseException:
    try:screenshot('last')
    except Exception:pass
    raise
finally:
    try:
        out=adb('logcat','-d','-b','crash')
        (e/'crash.txt').write_bytes(out)
    except Exception:pass
