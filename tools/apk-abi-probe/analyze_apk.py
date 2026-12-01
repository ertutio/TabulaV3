#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""APK ZIP-entry accounting for TabulaV3 V4.0.1-preview (reproducible).

Usage: python analyze_apk.py <apk> [out.json]
Reads only the local APK; no network.

"""
import sys, os, json, struct, zipfile, hashlib, collections

APK = sys.argv[1]
OUT = sys.argv[2] if len(sys.argv) > 2 else "apk-accounting.json"

size = os.path.getsize(APK)
h = hashlib.sha256()
with open(APK, "rb") as f:
    for chunk in iter(lambda: f.read(1 << 20), b""):
        h.update(chunk)
sha = h.hexdigest()

zf = zipfile.ZipFile(APK)
infos = sorted(zf.infolist(), key=lambda z: z.header_offset)
with open(APK, "rb") as f:
    data = f.read()

eocd_off = data.rfind(b"PK\x05\x06")
eocd = data[eocd_off:eocd_off + 22]
cd_size, cd_off = struct.unpack("<II", eocd[12:20])
comment_len = struct.unpack("<H", eocd[20:22])[0]
eocd_total = 22 + comment_len


# ---- APK Signing Block 精确定位（尾部 size(8)+pairs+size(8)+magic(16)）----
magic_off = cd_off - 16
has_magic = data[magic_off:magic_off + 16] == b"APK Sig Block 42"
if not has_magic:
    raise ValueError("Expected a signed APK with an APK Signing Block")
block_size = struct.unpack("<Q", data[cd_off - 24:cd_off - 16])[0]
block_start = cd_off - block_size - 8
signing_block = cd_off - block_start
if not (0 <= block_start < cd_off - 24) or struct.unpack_from("<Q", data, block_start)[0] != block_size:
    raise ValueError("Invalid APK Signing Block size")

sig_pairs = []
if has_magic:
    p = block_start + 8
    while p < cd_off - 24:
        ln = struct.unpack("<Q", data[p:p + 8])[0]
        eid = struct.unpack("<I", data[p + 8:p + 12])[0]
        sig_pairs.append({"id": f"0x{eid:08x}", "len": ln, "payload": ln - 4})
        p += 8 + ln

# Local headers can carry alignment bytes absent from the central directory.
local_headers = 0
local_extra = 0
gaps = []
for i, z in enumerate(infos):
    offset = z.header_offset
    if data[offset:offset + 4] != b"PK\x03\x04" or z.flag_bits & 8:
        raise ValueError(f"Unexpected local header or data descriptor: {z.filename}")
    name_size, extra_size = struct.unpack_from("<HH", data, offset + 26)
    local_headers += 30 + name_size
    local_extra += extra_size
    end = offset + 30 + name_size + extra_size + z.compress_size
    following = infos[i + 1].header_offset if i + 1 < len(infos) else block_start
    if end > following:
        raise ValueError(f"Overlapping entry: {z.filename}")
    if i + 1 == len(infos):
        pre_sign_pad = following - end
    elif following > end:
        gaps.append((z.filename, following - end))

sum_compressed = sum(z.compress_size for z in infos)
sum_uncompressed = sum(z.file_size for z in infos)
overhead_total = size - sum_compressed
parts = {
    "local_headers_excluding_extra": local_headers,
    "local_header_extra": local_extra,
    "inter_entry_gaps": sum(g for _, g in gaps),
    "pre_signing_block_padding": pre_sign_pad,
    "apk_signing_block_v2_v3": signing_block,
    "central_directory": cd_size,
    "eocd_plus_comment": eocd_total,
}
residual = overhead_total - sum(parts.values())
if residual != 0:
    raise ValueError(f"APK accounting residual: {residual} bytes")

# ---------------- 分类 ----------------
OCR_MODEL_EXT = (".traineddata", ".onnx", ".tflite", ".pdmodel", ".pdiparams", ".mnn", ".nb")
OCR_CORE_LIBS = ("libtesseract", "libpaddle", "libonnxruntime")
OCR_DEP_LIBS = ("libleptonica",)
IMG_LIBS = ("libjpeg", "libpngx", "libpng", "libwebp")
ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64", "armeabi", "riscv64")


def abi_of(name):
    p = name.split("/")
    return p[1] if len(p) >= 3 and p[0] == "lib" and p[1] in ABIS else None


def stem(name):
    b = os.path.basename(name).lower()
    return b[:-3] if b.endswith(".so") else b


def classify(name):
    low = name.lower()
    if abi_of(name):
        return "native_lib"
    if low.startswith("classes") and low.endswith(".dex"):
        return "dex"
    if low in ("resources.arsc", "androidmanifest.xml") or low.startswith("res/"):
        return "res"
    if low.startswith("meta-inf/"):
        return "meta_inf"
    if low.startswith("assets/") and low.endswith(OCR_MODEL_EXT):
        return "ocr_model"
    if low.startswith("assets/"):
        return "assets_other"
    return "other"


buckets = collections.defaultdict(lambda: {"count": 0, "csize": 0, "usize": 0, "files": []})
for z in infos:
    b = buckets[classify(z.filename)]
    b["count"] += 1
    b["csize"] += z.compress_size
    b["usize"] += z.file_size
    b["files"].append((z.filename, z.compress_size, z.file_size))

per_abi = collections.defaultdict(lambda: {"count": 0, "csize": 0, "usize": 0, "files": []})
for z in infos:
    a = abi_of(z.filename)
    if a:
        d = per_abi[a]
        d["count"] += 1
        d["csize"] += z.compress_size
        d["usize"] += z.file_size
        d["files"].append((z.filename, z.compress_size, z.file_size))

# 每条原生库在 4 个 ABI 下的字节，便于看"拆分能省多少"
lib_matrix = collections.defaultdict(dict)
for a, d in per_abi.items():
    for fn, c, u in d["files"]:
        lib_matrix[os.path.basename(fn)][a] = c

ocr_core = [(fn, c, u) for fn, c, u in buckets["native_lib"]["files"]
            if stem(fn) in OCR_CORE_LIBS]
ocr_dep = [(fn, c, u) for fn, c, u in buckets["native_lib"]["files"]
           if stem(fn) in OCR_DEP_LIBS]
img_libs = [(fn, c, u) for fn, c, u in buckets["native_lib"]["files"]
            if stem(fn) in IMG_LIBS]
other_libs = [(fn, c, u) for fn, c, u in buckets["native_lib"]["files"]
              if stem(fn) not in OCR_CORE_LIBS + OCR_DEP_LIBS + IMG_LIBS]

result = {
    "apk_path": os.path.basename(APK),
    "bytes": size,
    "sha256": sha,
    "entry_count": len(infos),
    "sum_compressed": sum_compressed,
    "sum_uncompressed": sum_uncompressed,
    "overhead_total": overhead_total,
    "overhead_parts": parts,
    "overhead_residual": residual,
    "signing_block_pairs": sig_pairs,
    "gaps": gaps,
    "buckets": {k: {"count": v["count"], "csize": v["csize"], "usize": v["usize"],
                    "files": v["files"]} for k, v in sorted(buckets.items())},
    "per_abi": {k: {"count": v["count"], "csize": v["csize"], "usize": v["usize"],
                    "files": v["files"]} for k, v in sorted(per_abi.items())},
    "lib_matrix": {k: v for k, v in sorted(lib_matrix.items())},
    "ocr_core_libs": ocr_core,
    "ocr_dep_libs": ocr_dep,
    "img_libs": img_libs,
    "other_libs": other_libs,
    "ocr_models": buckets["ocr_model"]["files"],
}
with open(OUT, "w", encoding="utf-8") as f:
    json.dump(result, f, ensure_ascii=False, indent=2)

print("bytes       :", f"{size:,}")
print("sha256      :", sha)
print("entries     :", len(infos))
print("compressed  :", f"{sum_compressed:,}")
print("uncompressed:", f"{sum_uncompressed:,}")
print("overhead    :", f"{overhead_total:,}")
for k, v in parts.items():
    print(f"   {k:<28}{v:>10,}")
print(f"   {'RESIDUAL':<28}{residual:>10,}")
print("\nsig pairs:", sig_pairs)
print("\n== buckets ==")
for k, v in result["buckets"].items():
    print(f"  {k:<16} n={v['count']:<5} c={v['csize']:>12,}  u={v['usize']:>12,}")
print("\n== per-ABI ==")
for k, v in result["per_abi"].items():
    print(f"  {k:<14} n={v['count']:<4} c={v['csize']:>12,}")
print("\n== lib matrix ==")
for b, m in result["lib_matrix"].items():
    print(f"  {b:<28}" + " ".join(f"{a}={c:>10,}" for a, c in m.items()))
print("\n== OCR core libs ==", sum(c for _, c, _ in ocr_core))
print("\n== OCR dep libs ==", sum(c for _, c, _ in ocr_dep))
print("\n== img libs ==", sum(c for _, c, _ in img_libs))
print("\n== other libs ==", sum(c for _, c, _ in other_libs))
