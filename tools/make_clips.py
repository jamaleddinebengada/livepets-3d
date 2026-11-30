import json,numpy as np,math,os
from PIL import Image
exec(open('/home/claude/v15/rig.py').read())
fr,m=frames('idle')
base=[0,1,2,3,4,3,2,1]           # calm breathing frames of the real idle (ping-pong), 70 ms each
def base_at(t): return fr[base[int(t/0.07)%len(base)]]
def ease(x): x=max(0,min(1,x)); return x*x*(3-2*x)
def build(name, dur, ms, fn):
    n=int(round(dur*1000/ms)); out=[]
    for i in range(n):
        t=i*ms/1000; td,hd=fn(t)
        out.append(warp(base_at(t),tail_deg=td,head_deg=hd))
    cols=min(8,n); rows=(n+cols-1)//cols
    sh=Image.new('RGBA',(360*cols,340*rows),(0,0,0,0))
    for i,o in enumerate(out): sh.paste(Image.fromarray(o.clip(0,255).astype(np.uint8),'RGBA'),((i%cols)*360,(i//cols)*340))
    os.makedirs('out',exist_ok=True)
    sh.save(f'out/{name}.webp','WEBP',quality=92,method=5,alpha_quality=100)
    json.dump({"frames":n,"cols":cols,"frameWidth":360,"frameHeight":340,"frameMs":ms,"facing":"right","footY":m['footY'],"_generated":"from idle frames 0-4 by animating tail/head (LivePets rig)"},open(f'out/{name}.json','w'))
    print(name,n,'frames',sh.size,os.path.getsize(f'out/{name}.webp')//1024,'KB')
    return out
# happy tail wag: 4 wags in 1.12 s (~3.6 Hz), small head bob in sync
tw=build('tail_wag',1.12,40,lambda t:(22*math.sin(2*math.pi*t/1.12*4), 2.5*math.sin(2*math.pi*t/1.12*2)))
# excited: bigger, faster wag + head bobbing
ex=build('excited',1.12,40,lambda t:(30*math.sin(2*math.pi*t/1.12*5), 5*math.sin(2*math.pi*t/1.12*4)))
# curious: tilts its head to one side, holds, back, a small tilt to the other side; tail slowly sways
def cur(t):
    if t<0.4: h=-13*ease(t/0.4)
    elif t<1.2: h=-13
    elif t<1.6: h=-13*(1-ease((t-1.2)/0.4))
    elif t<1.9: h=7*ease((t-1.6)/0.3)
    elif t<2.1: h=7
    else: h=7*(1-ease((t-2.1)/0.3))
    return 6*math.sin(2*math.pi*t/2.4), h
cu=build('curious',2.4,60,cur)
# preview strip
row=[tw[0],tw[3],tw[7],ex[2],ex[5],cu[0],cu[10],cu[25],cu[33]]
o=Image.new('RGBA',(360*len(row),340),(230,240,230,255))
for i,x in enumerate(row): o.alpha_composite(Image.fromarray(x.clip(0,255).astype(np.uint8),'RGBA'),(i*360,0))
o.resize((o.width//2,170)).save('preview_new.png')
