# The virtual Bluetooth adapter of this machine, run by the emulator on the other one.
import os,socket,threading
s=socket.create_connection(("10.77.0.2",45560)); s.setsockopt(socket.IPPROTO_TCP,socket.TCP_NODELAY,1)
d=os.open("/dev/vhci",os.O_RDWR); os.write(d,bytes([0xff,0]))
import time
t=[0.0,0.0]
def pace(k,n):
    now=time.time(); t[k]=max(t[k],now)+n/250e3; time.sleep(max(0,t[k]-now))
def up():
    while True:
        p=os.read(d,4096)
        if p[0]!=0xff: (pace(0,len(p)) if p[0]==2 else None); s.sendall(p)
threading.Thread(target=up,daemon=True).start()
f=s.makefile("rb")
while True:
    k=f.read(1)[0]
    if k==4: h=f.read(2); n=h[1]
    elif k==2: h=f.read(4); n=h[2]|h[3]<<8
    elif k==3: h=f.read(3); n=h[2]
    else: raise SystemExit("type %d"%k)
    b=f.read(n)
    if k==2: pace(1,n)
    os.write(d,bytes([k])+h+b)
