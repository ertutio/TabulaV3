"""Reproducible synthetic candidate-quality probe; requires Pillow 13.0.0.
This approximates Android's decoding/scaling, not a device test.
"""
from PIL import Image, ImageDraw
import hashlib, io

def png(im):
    b = io.BytesIO(); im.save(b, format='PNG'); return b.getvalue()

def screenshot(text):
    im = Image.new('RGB', (360, 640), 'white')
    d = ImageDraw.Draw(im)
    d.rectangle((0, 0, 359, 90), fill='#203850')
    d.rectangle((20, 125, 340, 230), fill='#eeeeee')
    d.text((35, 155), text, fill='black')
    return im

def dhash(im):
    p = im.resize((9, 8), Image.Resampling.BILINEAR).convert('RGB')
    def gray(x, y):
        r, g, b = p.getpixel((x, y)); return (r*299 + g*587 + b*114)//1000
    return sum((gray(x, y) > gray(x+1, y)) << (y*8+x) for y in range(8) for x in range(8))

def jpeg(im):
    b=io.BytesIO(); im.save(b, format='JPEG', quality=70); return b.getvalue()

def scene(offset):
    im=Image.new('RGB',(360,640),'#b8d7ee'); d=ImageDraw.Draw(im)
    d.rectangle((0,400,359,639),fill='#62834d')
    d.rectangle((90+offset,270,190+offset,420),fill='#9a4b3c')
    d.ellipse((240,80,300,140),fill='#f0c840')
    return im

a=screenshot('Balance: 100'); base=png(a)
# Metadata labels do not feed the ranker. The copy represents another album/date.
cases=[('exact cross-album/date',base,'exact'), ('JPEG recompression',jpeg(a),'variant'),
       ('slight crop',png(a.crop((5, 5, 355, 635))),'variant'),
       ('same template balance 900',png(screenshot('Balance: 900')),'distinct content'),
       ('same template balance 101',png(screenshot('Balance: 101')),'distinct content')]
basehash=dhash(a); rows=[]
for name, data, expected in cases:
    image=Image.open(io.BytesIO(data)).convert('RGB')
    dist=(basehash ^ dhash(image)).bit_count()
    identical=hashlib.sha256(base).digest()==hashlib.sha256(data).digest()
    rows.append((dist,name,expected,identical))
for dist,name,expected,identical in sorted(rows):
    print(f'{name}: distance={dist}, accepted={dist <= 10}, byte_identical={identical}, expectation={expected}')

scene_a=scene(0); scene_b=scene(12)
print('distinct captures of synthetic scene: distance=', (dhash(scene_a)^dhash(scene_b)).bit_count())
