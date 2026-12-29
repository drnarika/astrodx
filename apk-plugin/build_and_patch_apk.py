#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Zero-apktool Cross-Platform (Linux + Windows) Non-Root APK Plugin Builder & Signer for AstroDX.

Builds & injects:
  1. classes2.dex             (Java 11 + d8 --min-api 25)
  2. lib/arm64-v8a/libmain.so (NDK C++17 native proxy + IL2CPP inline hooker; original saved as libmain_orig.so)
  3. Binary AXML package rename in AndroidManifest.xml (e.g. com.Reflektone.AstroDX.narika.custom)
  4. zipalign -p -f 4 + apksigner (v1+v2+v3) + signature verification
"""

import argparse
import os
import platform
import shutil
import struct
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
IS_WIN = platform.system().lower().startswith("win")
ORIG_PKG = "com.Reflektone.AstroDX"
DEFAULT_TARGET_PKG = "com.Reflektone.AstroDX.narika.custom"


def run(cmd, cwd=None):
    # Redact password flags in logs
    safe_cmd = []
    redact_next = False
    for tok in cmd:
        if redact_next:
            safe_cmd.append("***")
            redact_next = False
        elif tok in ("--ks-pass", "--key-pass", "-storepass", "-keypass"):
            safe_cmd.append(tok)
            redact_next = True
        else:
            safe_cmd.append(tok)
    print("[CMD]", " ".join(safe_cmd), flush=True)
    res = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if res.stdout:
        print(res.stdout.rstrip())
    if res.stderr:
        print(res.stderr.rstrip(), file=sys.stderr)
    if res.returncode != 0:
        raise RuntimeError(f"Command failed with exit code {res.returncode}")
    return res


def wrap_tool_cmd(tool_path: str) -> list:
    if IS_WIN and tool_path.lower().endswith((".bat", ".cmd")):
        return ["cmd.exe", "/c", tool_path]
    return [tool_path]


def _pick_latest_dir(parent: str, prefix: str = "") -> str:
    if not os.path.isdir(parent):
        return ""
    cands = [d for d in os.listdir(parent) if os.path.isdir(os.path.join(parent, d)) and d.startswith(prefix)]
    if not cands:
        return ""

    def ver_key(s: str):
        s_clean = s[len(prefix):] if prefix else s
        parts = []
        for p in s_clean.replace("-", ".").split("."):
            parts.append((0, int(p)) if p.isdigit() else (1, p))
        return parts

    cands.sort(key=ver_key, reverse=True)
    return os.path.join(parent, cands[0])


def resolve_toolchain() -> dict:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or ""
    if not sdk or not os.path.isdir(sdk):
        raise RuntimeError("Android SDK not found! Set ANDROID_HOME or ANDROID_SDK_ROOT.")

    plat_dir = _pick_latest_dir(os.path.join(sdk, "platforms"), "android-")
    android_jar = os.path.join(plat_dir, "android.jar") if plat_dir else ""
    if not os.path.isfile(android_jar):
        raise RuntimeError(f"android.jar not found under {sdk}/platforms")

    bt_dir = _pick_latest_dir(os.path.join(sdk, "build-tools"))
    if not bt_dir:
        raise RuntimeError(f"build-tools not found under {sdk}/build-tools")

    d8 = os.path.join(bt_dir, "d8.bat" if IS_WIN else "d8")
    zipalign = os.path.join(bt_dir, "zipalign.exe" if IS_WIN else "zipalign")
    apksigner = os.path.join(bt_dir, "apksigner.bat" if IS_WIN else "apksigner")

    ndk_dir = (
        os.environ.get("ANDROID_NDK_HOME")
        or os.environ.get("ANDROID_NDK_ROOT")
        or os.environ.get("ANDROID_NDK_LATEST_HOME")
        or _pick_latest_dir(os.path.join(sdk, "ndk"))
    )
    if not ndk_dir or not os.path.isdir(ndk_dir):
        raise RuntimeError("Android NDK not found! Set ANDROID_NDK_HOME or install NDK under ANDROID_HOME/ndk.")

    host_tag = "windows-x86_64" if IS_WIN else ("darwin-x86_64" if platform.system() == "Darwin" else "linux-x86_64")
    clang_bin = "aarch64-linux-android25-clang++.cmd" if IS_WIN else "aarch64-linux-android25-clang++"
    ndk_clangpp = os.path.join(ndk_dir, "toolchains", "llvm", "prebuilt", host_tag, "bin", clang_bin)
    if not os.path.isfile(ndk_clangpp):
        raise RuntimeError(f"NDK clang++ not found at {ndk_clangpp}")

    java_home = os.environ.get("JAVA_HOME") or ""
    javac = os.path.join(java_home, "bin", "javac.exe" if IS_WIN else "javac") if java_home else (shutil.which("javac") or "javac")
    keytool = os.path.join(java_home, "bin", "keytool.exe" if IS_WIN else "keytool") if java_home else (shutil.which("keytool") or "keytool")

    return {
        "sdk": sdk,
        "android_jar": android_jar,
        "d8": d8,
        "zipalign": zipalign,
        "apksigner": apksigner,
        "ndk_clangpp": ndk_clangpp,
        "javac": javac,
        "keytool": keytool,
    }


# =============================================================================
# Lossless Binary AndroidManifest.xml (AXML) String Pool Patcher
# =============================================================================
def _encode_utf8_len(n: int) -> bytes:
    if n < 0x80:
        return bytes([n])
    return bytes([((n >> 8) & 0x7F) | 0x80, n & 0xFF])


def _encode_utf16_len(n: int) -> bytes:
    if n < 0x8000:
        return struct.pack("<H", n)
    return struct.pack("<HH", ((n >> 16) & 0x7FFF) | 0x8000, n & 0xFFFF)


def _decode_utf8_len(buf: bytes, pos: int):
    b0 = buf[pos]
    if b0 & 0x80:
        return (((b0 & 0x7F) << 8) | buf[pos + 1]), pos + 2
    return b0, pos + 1


def _decode_utf16_len(buf: bytes, pos: int):
    u0 = struct.unpack_from("<H", buf, pos)[0]
    if u0 & 0x8000:
        u1 = struct.unpack_from("<H", buf, pos + 2)[0]
        return (((u0 & 0x7FFF) << 16) | u1), pos + 4
    return u0, pos + 2


def _find_manifest_version_indices(tail: bytes):
    """
    Scans the AXML chunks after the string pool to locate:
      - the string pool index of android:versionName's current value (if any)
      - the byte offset inside `tail` of android:versionCode's typedValue.data (uint32)
    """
    res_ids = []
    ver_code_attr_name_idx = -1
    ver_name_attr_name_idx = -1
    ver_name_val_str_idx = -1
    ver_code_data_off = -1

    pos = 0
    while pos + 8 <= len(tail):
        ctype, chdr, csz = struct.unpack_from("<HHI", tail, pos)
        if csz < 8 or pos + csz > len(tail):
            break
        if ctype == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            cnt = (csz - chdr) // 4
            res_ids = list(struct.unpack_from(f"<{cnt}I", tail, pos + chdr))
            for idx, rid in enumerate(res_ids):
                if rid == 0x0101021B:  # android:versionCode
                    ver_code_attr_name_idx = idx
                elif rid == 0x0101021C:  # android:versionName
                    ver_name_attr_name_idx = idx
        elif ctype == 0x0102 and csz >= 36:  # RES_XML_START_ELEMENT_TYPE
            # Header is 16 bytes, attrExt starts at pos + 16
            attr_start, attr_size, attr_cnt = struct.unpack_from("<HHH", tail, pos + 16 + 8)
            base_attrs = pos + 16 + attr_start
            for i in range(attr_cnt):
                aoff = base_attrs + i * attr_size
                if aoff + 20 > pos + csz:
                    break
                _, name_idx, raw_val, _, _, data_type, data_val = struct.unpack_from("<iiiHBBi", tail, aoff)
                if name_idx == ver_code_attr_name_idx and data_type in (0x10, 0x11):  # TYPE_INT_DEC / HEX
                    ver_code_data_off = aoff + 16
                elif name_idx == ver_name_attr_name_idx and data_type == 0x03:  # TYPE_STRING
                    ver_name_val_str_idx = data_val
            break  # Only inspect the root <manifest> start element
        pos += csz
    return ver_name_val_str_idx, ver_code_data_off


def patch_axml_manifest(
    axml: bytes,
    orig_pkg: str,
    target_pkg: str,
    target_version_name: str = "",
    target_version_code: int = 0,
) -> bytes:
    need_pkg = bool(target_pkg and target_pkg != orig_pkg)
    need_vname = bool(target_version_name)
    need_vcode = bool(target_version_code and target_version_code > 0)
    if not (need_pkg or need_vname or need_vcode):
        return axml

    root_type, root_hdr_sz, root_size = struct.unpack_from("<HHI", axml, 0)
    if root_type != 0x0003:
        raise RuntimeError(f"Unexpected AXML root chunk type: 0x{root_type:04x}")

    sp_off = root_hdr_sz
    sp_type, sp_hdr_sz, sp_size = struct.unpack_from("<HHI", axml, sp_off)
    if sp_type != 0x0001:
        raise RuntimeError(f"Expected RES_STRING_POOL_TYPE (0x0001), got 0x{sp_type:04x}")

    str_cnt, style_cnt, flags, strings_start, styles_start = struct.unpack_from("<5I", axml, sp_off + 8)
    is_utf8 = bool(flags & 0x100)

    offsets = list(struct.unpack_from(f"<{str_cnt}I", axml, sp_off + sp_hdr_sz))
    style_offsets_raw = axml[sp_off + sp_hdr_sz + 4 * str_cnt : sp_off + strings_start]

    str_data_base = sp_off + strings_start
    strings = []
    for off in offsets:
        p = str_data_base + off
        if is_utf8:
            _, p = _decode_utf8_len(axml, p)
            byte_len, p = _decode_utf8_len(axml, p)
            s = axml[p : p + byte_len].decode("utf-8")
        else:
            char_len, p = _decode_utf16_len(axml, p)
            s = axml[p : p + char_len * 2].decode("utf-16-le")
        strings.append(s)

    tail = bytearray(axml[sp_off + sp_size :])
    ver_name_val_idx, ver_code_data_off = _find_manifest_version_indices(bytes(tail))

    replaced = 0
    if need_pkg:
        orig_fp = f"com.keiwando.nativefileso.{orig_pkg}.fileprovider"
        new_fp = f"com.keiwando.nativefileso.{target_pkg}.fileprovider"
        for i, s in enumerate(strings):
            if s == orig_pkg:
                strings[i] = target_pkg
                replaced += 1
            elif s == orig_fp:
                strings[i] = new_fp
                replaced += 1
            elif orig_pkg in s:
                strings[i] = s.replace(orig_pkg, target_pkg)
                replaced += 1
        if replaced == 0:
            raise RuntimeError(f"Package string '{orig_pkg}' not found in AndroidManifest.xml string pool!")

    if need_vname:
        if 0 <= ver_name_val_idx < len(strings):
            old_vn = strings[ver_name_val_idx]
            strings[ver_name_val_idx] = target_version_name
            print(f"[OK] Patched AndroidManifest.xml versionName: {old_vn!r} -> {target_version_name!r}")
        else:
            raise RuntimeError("Could not locate android:versionName string index in AndroidManifest.xml!")

    if need_vcode:
        if ver_code_data_off >= 0:
            old_vc = struct.unpack_from("<I", tail, ver_code_data_off)[0]
            struct.pack_into("<I", tail, ver_code_data_off, target_version_code)
            print(f"[OK] Patched AndroidManifest.xml versionCode: {old_vc} -> {target_version_code}")
        else:
            raise RuntimeError("Could not locate android:versionCode attribute in AndroidManifest.xml!")

    # Rebuild string data blob
    new_offsets = []
    str_blob = bytearray()
    for s in strings:
        new_offsets.append(len(str_blob))
        if is_utf8:
            b = s.encode("utf-8")
            str_blob.extend(_encode_utf8_len(len(s)))
            str_blob.extend(_encode_utf8_len(len(b)))
            str_blob.extend(b)
            str_blob.append(0)
        else:
            b = s.encode("utf-16-le")
            str_blob.extend(_encode_utf16_len(len(s)))
            str_blob.extend(b)
            str_blob.extend(b"\x00\x00")

    while len(str_blob) % 4 != 0:
        str_blob.append(0)

    style_data = axml[sp_off + styles_start : sp_off + sp_size] if style_cnt > 0 and styles_start > 0 else b""
    new_strings_start = sp_hdr_sz + 4 * str_cnt + len(style_offsets_raw)
    new_styles_start = (new_strings_start + len(str_blob)) if style_cnt > 0 else 0
    new_sp_size = new_strings_start + len(str_blob) + len(style_data)
    while new_sp_size % 4 != 0:
        style_data += b"\x00"
        new_sp_size += 1

    new_sp = bytearray()
    new_sp.extend(struct.pack("<HHI5I", sp_type, sp_hdr_sz, new_sp_size, str_cnt, style_cnt, flags, new_strings_start, new_styles_start))
    new_sp.extend(struct.pack(f"<{str_cnt}I", *new_offsets))
    new_sp.extend(style_offsets_raw)
    new_sp.extend(str_blob)
    new_sp.extend(style_data)

    new_root_size = root_hdr_sz + len(new_sp) + len(tail)
    out = bytearray()
    out.extend(struct.pack("<HHI", root_type, root_hdr_sz, new_root_size))
    out.extend(new_sp)
    out.extend(tail)
    if need_pkg:
        print(f"[OK] Patched AndroidManifest.xml package -> {target_pkg} ({replaced} string pool entries updated)")
    return bytes(out)


def patch_resources_arsc_package_name(arsc: bytes, orig_pkg: str, target_pkg: str) -> bytes:
    """
    Patches the fixed-length 128-char UTF-16LE ResTable_package.name field inside resources.arsc
    in-place (zero offset shifts) so Unity's Resources.getIdentifier(..., getPackageName()) works
    cleanly after package rename.
    """
    if not target_pkg or target_pkg == orig_pkg:
        return arsc
    if len(target_pkg) >= 128:
        raise RuntimeError(f"Target package name too long for ResTable_package: {target_pkg}")

    buf = bytearray(arsc)
    pos = 12  # Skip ResTable_header (type=0x0002, headerSize=12, size, packageCount)
    patched = 0
    while pos + 8 <= len(buf):
        ctype, chdr, csz = struct.unpack_from("<HHI", buf, pos)
        if csz == 0:
            break
        if ctype == 0x0200 and pos + 12 + 256 <= len(buf):  # RES_TABLE_PACKAGE_TYPE
            raw_name = bytes(buf[pos + 12 : pos + 12 + 256])
            cur_name = raw_name.decode("utf-16-le", errors="ignore").split("\x00")[0]
            if cur_name == orig_pkg:
                enc = target_pkg.encode("utf-16-le")
                padded = enc + b"\x00" * (256 - len(enc))
                buf[pos + 12 : pos + 12 + 256] = padded
                patched += 1
        pos += csz
    if patched == 0:
        raise RuntimeError(f"Package '{orig_pkg}' not found in resources.arsc ResTable_package!")
    print(f"[OK] Patched resources.arsc ResTable_package.name -> {target_pkg} ({patched} entry)")
    return bytes(buf)


def build_dex(tc: dict, java_dir: str, build_dir: str) -> str:
    cls_dir = os.path.join(build_dir, "classes")
    dex_dir = os.path.join(build_dir, "dex")
    shutil.rmtree(cls_dir, ignore_errors=True)
    shutil.rmtree(dex_dir, ignore_errors=True)
    os.makedirs(cls_dir, exist_ok=True)
    os.makedirs(dex_dir, exist_ok=True)

    java_files = [os.path.join(java_dir, fn) for fn in sorted(os.listdir(java_dir)) if fn.endswith(".java")]
    run([
        tc["javac"],
        "--release", "11",
        "-encoding", "UTF-8",
        "-cp", tc["android_jar"],
        "-d", cls_dir,
        *java_files,
    ])

    class_files = []
    for dp, _, fns in os.walk(cls_dir):
        for fn in sorted(fns):
            if fn.endswith(".class"):
                class_files.append(os.path.join(dp, fn))
    if not class_files:
        raise RuntimeError("No .class files produced by javac!")

    # Pack .class files into a single jar so Windows cmd.exe never hits the 8191-char CLI limit on d8.bat
    classes_jar = os.path.join(build_dir, "plugin_classes.jar")
    with zipfile.ZipFile(classes_jar, "w", compression=zipfile.ZIP_STORED) as zf:
        for cf in class_files:
            arcname = os.path.relpath(cf, cls_dir).replace("\\", "/")
            zf.write(cf, arcname)

    run([
        *wrap_tool_cmd(tc["d8"]),
        "--min-api", "25",
        "--lib", tc["android_jar"],
        "--output", dex_dir,
        classes_jar,
    ])

    dex_path = os.path.join(dex_dir, "classes.dex")
    if not os.path.isfile(dex_path):
        raise RuntimeError("d8 did not produce classes.dex!")
    print(f"[OK] Built classes2.dex ({os.path.getsize(dex_path)} bytes)")
    return dex_path


def build_native_so(tc: dict, jni_dir: str, build_dir: str) -> str:
    so_dir = os.path.join(build_dir, "jni_arm64")
    os.makedirs(so_dir, exist_ok=True)
    out_so = os.path.join(so_dir, "libmain.so")

    run([
        *wrap_tool_cmd(tc["ndk_clangpp"]),
        "-std=c++17",
        "-O2",
        "-fPIC",
        "-fvisibility=hidden",
        "-static-libstdc++",
        "-shared",
        "-Wl,-soname,libmain.so",
        "-Wl,--strip-all",
        "-I", jni_dir,
        os.path.join(jni_dir, "arm64_hook.cpp"),
        os.path.join(jni_dir, "main_plugin.cpp"),
        "-llog",
        "-ldl",
        "-o", out_so,
    ])
    print(f"[OK] Built arm64-v8a libmain.so ({os.path.getsize(out_so)} bytes)")
    return out_so


def ensure_keystore(tc: dict, ks_path: str, alias: str, store_pass: str, key_pass: str) -> None:
    if os.path.isfile(ks_path):
        return
    os.makedirs(os.path.dirname(os.path.abspath(ks_path)), exist_ok=True)
    run([
        tc["keytool"],
        "-genkeypair",
        "-v",
        "-keystore", ks_path,
        "-storepass", store_pass,
        "-keypass", key_pass,
        "-alias", alias,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "10000",
        "-dname", "CN=AstroDX Custom, OU=Community, O=AstroDX Custom, L=Internet, S=Internet, C=US",
    ])


def patch_align_sign(
    tc: dict,
    base_apk: str,
    dex_path: str,
    so_path: str,
    build_dir: str,
    out_apk: str,
    target_pkg: str,
    target_version_name: str,
    target_version_code: int,
    ks_path: str,
    alias: str,
    store_pass: str,
    key_pass: str,
) -> str:
    os.makedirs(os.path.dirname(os.path.abspath(out_apk)), exist_ok=True)
    unsigned_apk = os.path.join(build_dir, "patched_unsigned.apk")
    aligned_apk = os.path.join(build_dir, "patched_aligned.apk")

    with zipfile.ZipFile(base_apk, "r") as zin, zipfile.ZipFile(unsigned_apk, "w") as zout:
        for item in zin.infolist():
            name = item.filename
            if name.startswith("META-INF/") and (
                name.endswith(".SF") or name.endswith(".RSA") or name.endswith(".DSA")
                or name.endswith(".EC") or name == "META-INF/MANIFEST.MF"
            ):
                continue

            data = zin.read(name)

            if name == "AndroidManifest.xml":
                data = patch_axml_manifest(
                    data,
                    orig_pkg=ORIG_PKG,
                    target_pkg=target_pkg,
                    target_version_name=target_version_name,
                    target_version_code=target_version_code,
                )
            elif name == "resources.arsc" and target_pkg and target_pkg != ORIG_PKG:
                data = patch_resources_arsc_package_name(data, ORIG_PKG, target_pkg)

            if name == "lib/arm64-v8a/libmain.so":
                orig_info = zipfile.ZipInfo("lib/arm64-v8a/libmain_orig.so", item.date_time)
                orig_info.compress_type = item.compress_type
                orig_info.external_attr = item.external_attr
                zout.writestr(orig_info, data)

                new_info = zipfile.ZipInfo("lib/arm64-v8a/libmain.so", item.date_time)
                new_info.compress_type = item.compress_type
                new_info.external_attr = item.external_attr
                with open(so_path, "rb") as sf:
                    zout.writestr(new_info, sf.read())
                continue

            out_info = zipfile.ZipInfo(name, item.date_time)
            out_info.compress_type = item.compress_type
            out_info.external_attr = item.external_attr
            zout.writestr(out_info, data)

        dex_info = zipfile.ZipInfo("classes2.dex")
        dex_info.compress_type = zipfile.ZIP_DEFLATED
        with open(dex_path, "rb") as df:
            zout.writestr(dex_info, df.read())

    print(f"[OK] Packed unsigned APK ({os.path.getsize(unsigned_apk)} bytes)")

    run([tc["zipalign"], "-p", "-f", "4", unsigned_apk, aligned_apk])
    ensure_keystore(tc, ks_path, alias, store_pass, key_pass)
    run([
        *wrap_tool_cmd(tc["apksigner"]), "sign",
        "--ks", ks_path,
        "--ks-key-alias", alias,
        "--ks-pass", f"pass:{store_pass}",
        "--key-pass", f"pass:{key_pass}",
        "--v1-signing-enabled", "true",
        "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true",
        "--out", out_apk,
        aligned_apk,
    ])
    run([*wrap_tool_cmd(tc["apksigner"]), "verify", "--verbose", out_apk])
    print(f"[SUCCESS] Final signed APK ready: {out_apk}")
    return out_apk


def main():
    parser = argparse.ArgumentParser(description="Build & patch AstroDX Custom non-root APK")
    default_base = os.path.join(os.path.dirname(ROOT), "samples", "2.2.0.0023.apk")
    parser.add_argument("--base-apk", default=os.environ.get("BASE_APK", default_base))
    parser.add_argument("--out-apk", default=os.environ.get("OUT_APK", os.path.join(ROOT, "out", "AstroDX-2.2.0.0023-narika-custom-signed.apk")))
    parser.add_argument("--package-name", default=os.environ.get("TARGET_PACKAGE", DEFAULT_TARGET_PKG))
    parser.add_argument("--version-name", default=os.environ.get("TARGET_VERSION_NAME", ""))
    parser.add_argument("--version-code", type=int, default=int(os.environ.get("TARGET_VERSION_CODE", "0") or "0"))
    parser.add_argument("--build-dir", default=os.path.join(ROOT, "build"))
    parser.add_argument("--keystore", default=os.environ.get("KEYSTORE_PATH", os.path.join(ROOT, "build", "debug.jks")))
    parser.add_argument("--key-alias", default=os.environ.get("KEY_ALIAS", "astrodxcustom"))
    parser.add_argument("--store-pass", default=os.environ.get("KEYSTORE_PASSWORD", "astrodx-local-dev-pass"))
    parser.add_argument("--key-pass", default=os.environ.get("KEY_PASSWORD", ""))
    args = parser.parse_args()

    if not os.path.isfile(args.base_apk):
        raise FileNotFoundError(f"Base APK not found: {args.base_apk}")

    key_pass = args.key_pass or args.store_pass
    tc = resolve_toolchain()
    os.makedirs(args.build_dir, exist_ok=True)
    java_dir = os.path.join(ROOT, "java", "com", "astrodx", "plugin")
    jni_dir = os.path.join(ROOT, "jni")

    dex_path = build_dex(tc, java_dir, args.build_dir)
    so_path = build_native_so(tc, jni_dir, args.build_dir)
    patch_align_sign(
        tc,
        base_apk=args.base_apk,
        dex_path=dex_path,
        so_path=so_path,
        build_dir=args.build_dir,
        out_apk=args.out_apk,
        target_pkg=args.package_name,
        target_version_name=args.version_name,
        target_version_code=args.version_code,
        ks_path=args.keystore,
        alias=args.key_alias,
        store_pass=args.store_pass,
        key_pass=key_pass,
    )


if __name__ == "__main__":
    main()
