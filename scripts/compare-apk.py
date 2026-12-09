#!/usr/bin/env python3
# SPDX-License-Identifier: BSD-3-Clause
"""Check that the signed release APK contains exactly the files of your own unsigned build.

Usage: compare-apk.py <opacra-wallet-1.0.0-arm64.apk> <your wallet-release-unsigned.apk>

Signing adds only signature data: the files META-INF/OPACRA.SF, META-INF/OPACRA.RSA and
META-INF/MANIFEST.MF, plus a signing block outside the file list. This script compares every
other file byte for byte (and how it is stored) and lists any difference.
Check the signature itself separately with: apksigner verify --print-certs <signed.apk>
"""
import hashlib, sys, zipfile

SIGNATURE_FILES = {'META-INF/OPACRA.SF', 'META-INF/OPACRA.RSA', 'META-INF/MANIFEST.MF'}

def entries(path):
    with zipfile.ZipFile(path) as z:
        return {i.filename: (i.compress_type, hashlib.sha256(z.read(i)).hexdigest()) for i in z.infolist()}

def main():
    if len(sys.argv) != 3: raise SystemExit(__doc__)
    signed, mine = entries(sys.argv[1]), entries(sys.argv[2])
    problems = []
    for name in sorted(set(signed) | set(mine)):
        if name in SIGNATURE_FILES and name not in mine: continue
        if name not in signed: problems.append('missing from the release: ' + name)
        elif name not in mine: problems.append('only in the release: ' + name)
        elif signed[name] != mine[name]: problems.append('different: ' + name)
    print(f'{len(mine)} files in your build, {len(signed)} in the release ({len(SIGNATURE_FILES & set(signed))} signature files)')
    for p in problems: print(p)
    print('MATCH: every file of the release is identical to your build' if not problems else 'DIFFERENT')
    sys.exit(1 if problems else 0)

if __name__ == '__main__': main()
