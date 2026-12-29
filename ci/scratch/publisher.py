"""Compare every newly recorded file with the SHA-1 its publisher repository serves."""
import hashlib, os, subprocess, sys, urllib.request, urllib.error
import xml.etree.ElementTree as ET
from pathlib import Path
N = "{https://schema.gradle.org/dependency-verification}"
REPOS = ["https://dl.google.com/dl/android/maven2", "https://repo.maven.apache.org/maven2", "https://plugins.gradle.org/m2"]
def entries(text):
    out = {}
    for c in ET.fromstring(text).iter(N + "component"):
        for a in c.iter(N + "artifact"):
            for s in a.iter(N + "sha256"):
                out[(c.get("group"), c.get("name"), c.get("version"), a.get("name"))] = s.get("value")
    return out
old = entries(subprocess.check_output(["git", "show", "HEAD:gradle/verification-metadata.xml"], text=True))
new = entries(Path("gradle/verification-metadata.xml").read_text())
gone = [k for k in old if new.get(k) != old[k]]
print("changed or removed existing entries:", gone or "none")
def published(g, n, v, f):
    names = [f, f"{n}-{v}{Path(f).suffix}"]
    for r in REPOS:
        for x in dict.fromkeys(names):
            try:
                with urllib.request.urlopen(f"{r}/{g.replace('.', '/')}/{n}/{v}/{x}.sha1", timeout=30) as q:
                    return r, q.read().decode().split()[0].lower()
            except (urllib.error.URLError, IndexError):
                pass
    return None, None
cache = Path(os.environ["GRADLE_USER_HOME"]) / "caches/modules-2/files-2.1"
bad = 0
for k in sorted(set(new) - set(old)):
    g, n, v, f = k
    files = list((cache / g / n / v).glob("*/" + f))
    repo, sha1 = published(*k)
    ok = any(hashlib.sha256(p.read_bytes()).hexdigest() == new[k] and hashlib.sha1(p.read_bytes()).hexdigest() == sha1 for p in files)
    bad += not ok
    print("OK " if ok else "UNVERIFIED", ":".join(k), repo, f"cached={len(files)}")
print(f"new={len(set(new)-set(old))} unverified={bad}")
sys.exit(bool(bad or gone))
