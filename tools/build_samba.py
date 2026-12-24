"""Termux 의 arm64 Samba 를 받아 앱에 넣을 모양으로 바꾼다.

  python -I tools/build_samba.py

- 패키지는 packages.termux.dev 에서 받고 SHA256 을 확인한다 (tools/cache 에 보관).
- 바이너리 안의 경로 /data/data/com.termux/files/usr 를 같은 길이의
  /data/data/com.serverus/files/u 로 바꾼다. 그래서 applicationId 를 바꾸면 안 된다.
- 결과: app/src/main/jniLibs/arm64-v8a/libsv_NNN.so, app/src/main/assets/samba.txt
"""
import hashlib, io, os, shutil, struct, tarfile, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
CACHE = os.path.join(HERE, "cache")
JNI = os.path.join(HERE, "..", "app", "src", "main", "jniLibs", "arm64-v8a")
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")
REPO = "https://packages.termux.dev/apt/termux-main/"
OLD, NEW = b"/data/data/com.termux/files/usr", b"/data/data/com.serverus/files/u"
assert len(OLD) == len(NEW)
WANT = ["samba", "zstd"]
ROOTS = ["bin/smbd", "bin/smbpasswd", "bin/smbstatus", "bin/smbcontrol",
         "libexec/samba/samba-dcerpcd", "libexec/samba/rpcd_classic",
         "libexec/samba/rpcd_lsad", "libexec/samba/rpcd_winreg",
         "lib/samba/pdb/tdbsam.so", "lib/samba/vfs/fruit.so",
         "lib/samba/vfs/streams_xattr.so", "lib/samba/vfs/catia.so"]
SYSTEM = {"libc.so", "libm.so", "libdl.so", "liblog.so"}


def packages():
    path = os.path.join(CACHE, "Packages")
    if not os.path.exists(path):
        os.makedirs(CACHE, exist_ok=True)
        with urllib.request.urlopen(REPO + "dists/stable/main/binary-aarch64/Packages", timeout=60) as r:
            open(path, "wb").write(r.read())
    out = {}
    for stanza in open(path, encoding="utf-8").read().split("\n\n"):
        d = dict(l.split(": ", 1) for l in stanza.splitlines() if ": " in l and l[0] != " ")
        if "Package" in d:
            out[d["Package"]] = d
    return out


def fetch(pk):
    """{usr 기준 경로: 내용}"""
    files, seen, queue = {}, set(), list(WANT)
    while queue:
        name = queue.pop(0)
        if name in seen or name not in pk:
            continue
        seen.add(name)
        p = pk[name]
        queue += [x.split("|")[0].split("(")[0].strip() for x in p.get("Depends", "").split(",") if x.strip()]
        deb = os.path.join(CACHE, os.path.basename(p["Filename"]).replace(":", "_"))
        if not os.path.exists(deb):
            with urllib.request.urlopen(REPO + p["Filename"], timeout=120) as r:
                open(deb, "wb").write(r.read())
        data = open(deb, "rb").read()
        if hashlib.sha256(data).hexdigest() != p["SHA256"]:
            raise SystemExit("SHA256 불일치: " + name)
        off = 8
        while off < len(data):
            h = data[off:off + 60]
            size = int(h[48:58])
            if h[:16].startswith(b"data.tar"):
                t = tarfile.open(fileobj=io.BytesIO(data[off + 60:off + 60 + size]))
                pre = "data/data/com.termux/files/usr/"
                for m in t.getmembers():
                    rel = m.name.lstrip("./")
                    if m.isfile() and rel.startswith(pre):
                        files[rel[len(pre):]] = t.extractfile(m).read()
            off += 60 + size + (size & 1)
        print("%-20s %s" % (name, p["Version"]))
    return files


def dynamic(d):
    """(NEEDED 목록, SONAME)"""
    if d[:4] != b"\x7fELF":
        return None
    phoff, n = struct.unpack_from("<Q", d, 32)[0], struct.unpack_from("<H", d, 56)[0]
    loads, dyn = [], None
    for i in range(n):
        t, _, o, v, _, fs, _, _ = struct.unpack_from("<IIQQQQQQ", d, phoff + 56 * i)
        if t == 1:
            loads.append((v, o, fs))
        if t == 2:
            dyn = (o, fs)
    if not dyn:
        return None
    ents = []
    for i in range(dyn[1] // 16):
        a, b = struct.unpack_from("<QQ", d, dyn[0] + 16 * i)
        if a == 0:
            break
        ents.append((a, b))
    st = next(b for a, b in ents if a == 5)
    base = next(o + st - v for v, o, f in loads if v <= st < v + f)
    s = lambda x: d[base + x:d.index(b"\0", base + x)].decode()
    return [s(b) for a, b in ents if a == 1], next((s(b) for a, b in ents if a == 14), None)


def main():
    files = fetch(packages())
    index = {}
    for rel, d in files.items():
        folder, name = os.path.split(rel)
        if folder in ("lib", "lib/samba") and ".so" in name:
            info = dynamic(d)
            if info:
                index.setdefault(name, rel)
                index.setdefault(info[1] or name, rel)
    done, todo = {}, [(r, r) for r in ROOTS]
    while todo:
        dest, src = todo.pop()
        if dest in done:
            continue
        done[dest] = src
        for need in dynamic(files[src])[0]:
            if need in SYSTEM:
                continue
            if need not in index:
                raise SystemExit("없는 라이브러리: %s (%s)" % (need, src))
            todo.append((os.path.dirname(index[need]) + "/" + need, index[need]))
    shutil.rmtree(JNI, ignore_errors=True)
    os.makedirs(JNI)
    os.makedirs(ASSETS, exist_ok=True)
    total = 0
    with open(os.path.join(ASSETS, "samba.txt"), "w", encoding="utf-8", newline="\n") as m:
        for i, dest in enumerate(sorted(done)):
            d = files[done[dest]].replace(OLD, NEW)
            total += len(d)
            open(os.path.join(JNI, "libsv_%03d.so" % i), "wb").write(d)
            m.write("%s\tlibsv_%03d.so\n" % (dest, i))
    print("%d 개, %.1f MB" % (len(done), total / 1e6))


main()
