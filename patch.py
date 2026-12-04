#!/usr/bin/env python3
"""
Patch YouTube TV base.apk:
  * manifest: appComponentFactory -> com.wisdom.tv.dns.WisdomDnsCompFactory (same-length string swap,
    so the binary manifest never needs to be re-encoded)
  * add our dex as classes<N+1>.dex
  * optional --merge-libs: copy lib/** from ABI split apks into base (stored, for extractNativeLibs=false)
    and neutralise requiredSplitTypes so the merged apk installs without splits.
Output is unsigned/unaligned: run zipalign + apksigner after.
"""
import argparse, re, sys, zipfile

OLD = "androidx.core.app.CoreComponentFactory"
NEW = "com.wisdom.tv.dns.WisdomDnsCompFactory"
assert len(OLD) == len(NEW), (len(OLD), len(NEW))

def swap(data: bytes, old: str, new: str, what: str, must_be_one=True) -> bytes:
    assert len(old) == len(new)
    n = 0
    for enc in ("utf-8", "utf-16-le"):
        o, w = old.encode(enc), new.encode(enc)
        c = data.count(o)
        if c:
            n += c
            data = data.replace(o, w)
    if must_be_one and n != 1:
        sys.exit("manifest: expected exactly 1 occurrence of %s, found %d" % (what, n))
    return data

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    ap.add_argument("--dex", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--merge-libs", nargs="*", default=[])
    a = ap.parse_args()

    zin = zipfile.ZipFile(a.base)
    names = zin.namelist()
    dex_nums = [1 if n == "classes.dex" else int(m.group(1))
                for n in names for m in [re.fullmatch(r"classes(\d+)\.dex", n)] if n == "classes.dex" or m]
    new_dex = "classes%d.dex" % (max(dex_nums) + 1)

    manifest = zin.read("AndroidManifest.xml")
    manifest = swap(manifest, OLD, NEW, "appComponentFactory")
    if a.merge_libs:
        # attribute is read by *name*; renaming (same length) makes the installer ignore it
        manifest = swap(manifest, "requiredSplitTypes", "requiredSplitTypez", "requiredSplitTypes", must_be_one=False)

    sig = re.compile(r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))$", re.I)
    with zipfile.ZipFile(a.out, "w") as zout:
        for it in zin.infolist():
            if sig.match(it.filename):
                continue
            data = manifest if it.filename == "AndroidManifest.xml" else zin.read(it.filename)
            zi = zipfile.ZipInfo(it.filename, it.date_time)
            zi.compress_type = it.compress_type
            zi.external_attr = it.external_attr
            zout.writestr(zi, data)
        zi = zipfile.ZipInfo(new_dex, (2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zout.writestr(zi, open(a.dex, "rb").read())
        have = set(names)
        added = 0
        for sp in a.merge_libs:
            with zipfile.ZipFile(sp) as zs:
                for it in zs.infolist():
                    if it.is_dir() or not it.filename.startswith("lib/") or it.filename in have:
                        continue
                    zi = zipfile.ZipInfo(it.filename, (2026, 1, 1, 0, 0, 0))
                    zi.compress_type = zipfile.ZIP_STORED     # must be stored: extractNativeLibs=false
                    zout.writestr(zi, zs.read(it.filename))
                    have.add(it.filename)
                    added += 1
        print("patched %s -> %s (+%s, %d native libs merged)" % (a.base, a.out, new_dex, added))

if __name__ == "__main__":
    main()
