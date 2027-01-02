"""Takes what other systems need out of the jars, and the Windows parts to where no one has to unpack them.
jars.py <the Linux app's folder with the jars> <folder for the result> <folder with the original skiko-awt-runtime-all>"""
import glob, os, re, shutil, sys, zipfile

source, out, originals = sys.argv[1:]
os.makedirs(out)
order = [m.group(1) for m in re.finditer(r"^app\.classpath=\$APPDIR/(.+)$", open(source + "/folderworx.cfg").read(), re.M)]
# Only for the Linux desktop.
order = [j for j in order if not re.match(r"(dbus-java|junixsocket|mbassador|jbr-api)", j)]

def copy(jar, keep, take, original=None):
    found = set()
    with zipfile.ZipFile(original or f"{source}/{jar}") as z, zipfile.ZipFile(f"{out}/{jar}", "w", zipfile.ZIP_DEFLATED) as o:
        for i in z.infolist():
            if i.filename in take:
                found.add(i.filename)
                with open(f"{out}/{take[i.filename]}", "wb") as f: f.write(z.read(i))
            elif keep(i.filename): o.writestr(i, z.read(i))
    if found != set(take): sys.exit(f"not in {jar}: {set(take) - found}")

for jar in order:
    if jar.startswith("skiko-awt-runtime-all"):
        # The Linux app only has the Linux part.
        copy(jar, lambda n: not re.search(r"\.(so|dylib|dll|dat|sha256)$", n), {"skiko-windows-x64.dll": "skiko-windows-x64.dll", "icudtl.dat": "icudtl.dat", "skiko-windows-x64.dll.sha256": "skiko-windows-x64.dll.sha256"}, f"{originals}/" + re.match(r"(.+)-[0-9a-f]{20,}\.jar$", jar).group(1) + ".jar")
    elif re.match(r"jna-\d", jar):
        copy(jar, lambda n: not re.search(r"\.(so|a|jnilib|dll|dylib)$", n), {"com/sun/jna/win32-x86-64/jnidispatch.dll": "jnidispatch.dll"})
    else: shutil.copyfile(f"{source}/{jar}", f"{out}/{jar}")
with open(out + "/classpath", "w") as f: f.write(";".join("$HOME\\app\\" + j for j in order))
