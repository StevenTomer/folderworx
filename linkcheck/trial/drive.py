# drive.py <seconds> <private wifi: y/n> [stop-on-text]: answers the check's questions when they come
import subprocess,sys,time,threading,signal,os
p=subprocess.Popen(["/home/t/final/folderworx-connection-check/check.sh"],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
threading.Timer(float(sys.argv[1]),p.kill).start()
out="";seen=0
ans=[("when it is open.",""),("give up:","1"),("phone too. [y/n]","y"),("Go ahead? [y/n]",sys.argv[2])]
while True:
    b=os.read(p.stdout.fileno(),4096)
    if not b: break
    out+=b.decode()
    for q,a in ans:
        i=out.find(q,seen)
        if i>=0: seen=i+len(q); time.sleep(.5); p.stdin.write((a+"\n").encode()); p.stdin.flush(); break
    if len(sys.argv)>3 and sys.argv[3] in out: time.sleep(float(sys.argv[4])); p.send_signal(signal.SIGINT); sys.argv=sys.argv[:3]
print(out,flush=True); os._exit(0)
