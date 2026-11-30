import json,numpy as np,cv2,math
from PIL import Image
A='/home/claude/livepets-3d/app/src/main/assets/sprites/husky/'
def frames(n):
    m=json.load(open(A+n+'.json')); im=np.array(Image.open(A+n+'.webp').convert('RGBA')).astype(np.float32)
    W,H=m['frameWidth'],m['frameHeight']
    return [im[(i//m['cols'])*H:(i//m['cols'])*H+H,(i%m['cols'])*W:(i%m['cols'])*W+W] for i in range(m['frames'])],m
H,W=340,360
gy,gx=np.mgrid[0:H,0:W].astype(np.float32)
def smooth(e0,e1,x):
    t=np.clip((x-e0)/(e1-e0),0,1); return t*t*(3-2*t)
def rot_field(px,py,ang_field):
    # backward map: source = pivot + R(-ang)*(p - pivot)
    c=np.cos(-ang_field); s=np.sin(-ang_field)
    dx=gx-px; dy=gy-py
    return px+c*dx-s*dy, py+s*dx+c*dy
def remap(img,mx,my):
    pm=img.copy(); pm[...,:3]*=pm[...,3:4]/255
    o=cv2.remap(pm,mx.astype(np.float32),my.astype(np.float32),cv2.INTER_CUBIC,borderMode=cv2.BORDER_CONSTANT,borderValue=0)
    o=np.clip(o,0,255); a=o[...,3:4]; o[...,:3]=np.where(a>0.5,o[...,:3]*255/np.maximum(a,1),0); return o
# --- tail: pivot at its base, weight grows toward the tip, limited to the tail area (left/top of the body)
TAIL_P=(128,192)
r=np.hypot(gx-TAIL_P[0],gy-TAIL_P[1])
w_tail=smooth(12,70,r)*(1-smooth(118,150,gx))*(1-smooth(205,235,gy))*(1-smooth(105,125,r))
# --- head: pivot at the neck (collar), whole head above the collar, fading out over the neck
HEAD_P=(232,196)
w_head=(1-smooth(150,200,gy))*smooth(150,180,gx)
def warp(img,tail_deg=0.0,head_deg=0.0):
    mx,my=gx.copy(),gy.copy()
    if tail_deg:
        tx,ty=rot_field(TAIL_P[0],TAIL_P[1],np.radians(tail_deg)*w_tail)
        # the moving tail may only pick its pixels from the tail itself (never from the head/ears)
        bad=(w_tail>0.05)&((tx>150)|(np.hypot(tx-TAIL_P[0],ty-TAIL_P[1])>125))
        tx=np.where(bad,-50,tx); ty=np.where(bad,-50,ty)
        mx=mx+(tx-gx); my=my+(ty-gy)
    if head_deg:
        hx,hy=rot_field(HEAD_P[0],HEAD_P[1],np.radians(head_deg)*w_head); mx=mx+(hx-gx); my=my+(hy-gy)
    return remap(img,mx,my)
