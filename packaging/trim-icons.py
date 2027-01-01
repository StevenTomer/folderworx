"""Leaves out the thousands of icons that nothing in the program refers to. trim-icons.py <folder with the jars>"""
import glob, re, sys, zipfile, os

folder = sys.argv[1]
icons, = glob.glob(folder + "/material-icons-extended-desktop-*.jar")
name = re.compile(rb"androidx/compose/material/icons/(?:automirrored/)?\w+/\w+Kt")
used = set()
for jar in glob.glob(folder + "/*.jar"):
    if jar == icons: continue
    with zipfile.ZipFile(jar) as z:
        for n in z.namelist():
            if n.endswith(".class"): used.update(m.decode() for m in name.findall(z.read(n)))
kept = set()
with zipfile.ZipFile(icons) as z, zipfile.ZipFile(icons + ".new", "w", zipfile.ZIP_DEFLATED) as out:
    for i in z.infolist():
        base = i.filename.removesuffix(".class")
        if name.fullmatch(base.encode()) and base not in used: continue
        if base in used: kept.add(base)
        out.writestr(i, z.read(i))
os.replace(icons + ".new", icons)
with zipfile.ZipFile(glob.glob(folder + "/material-icons-core-desktop-*.jar")[0]) as z: core = {n.removesuffix(".class") for n in z.namelist()}
missing = used - kept - core
if missing or not kept: sys.exit(f"icons that are used but not there: {missing}")
print(f"{len(kept)} icons kept, {os.path.getsize(icons) // 1000} KB")
