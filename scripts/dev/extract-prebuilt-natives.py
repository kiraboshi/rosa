#!/usr/bin/env python3
"""Extract the arm64 native libraries from an official MobiInfer APK.

The Android build normally compiles every native library from source, which
needs the Qualcomm Hexagon SDK, the NDK and a long native build. A change that
only touches Kotlin or resources needs none of that: package the libraries of
the matching official release instead.

    python scripts/dev/extract-prebuilt-natives.py \
        --apk MobiInfer-Android-v0.5.12.apk \
        --sha256sums SHA256SUMS \
        --out ../mobiinfer-prebuilt-natives

Then build against it from Android-App/MobiInfer-Android (a relative
-PprebuiltNatives path is taken from there; an absolute one always works):

    ./gradlew :app:assembleDebug -PprebuiltNatives=../../../mobiinfer-prebuilt-natives

Writes <out>/arm64-v8a/*.so and <out>/READY. app/build.gradle.kts re-verifies
READY (SHA-256 per library) before packaging, so a corrupted or half-written
extraction never reaches an APK.

A matching official release is the only supported source: the libraries must
agree with the vendored llama.cpp and the JNI signatures in src/main/cpp.
"""

import argparse
import hashlib
import os
import re
import shutil
import struct
import sys
import zipfile

ARM64 = "arm64-v8a"
ELF_MAGIC = b"\x7fELF"
ELFCLASS32 = 1
ELFCLASS64 = 2
ELFDATA2LSB = 1
EM_QDSP6 = 164  # Hexagon DSP: the HTP skels are loaded by the DSP, not the AP
EM_AARCH64 = 183

REQUIRED = {
    "libllama.so",
    "libmobiinfer.so",
    "libggml.so",
    "libggml-base.so",
    "libggml-cpu.so",
    "libggml-cpu-v86.so",
    "libggml-hexagon.so",
    "libomp.so",
    "libmtmd.so",
}
# The NPU is opened through an architecture-specific DSP skel; a build without
# any of them runs on the CPU only.
SKEL = re.compile(r"^libggml-htp-v\d+\.so$")
# A plain file name: no separators in either direction, so a crafted entry can
# never write outside the output directory (backslashes included, for Windows).
LIBRARY_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+-]*\.so$")


class ExtractError(Exception):
    pass


def sha256_stream(handle, prefix=b""):
    digest = hashlib.sha256(prefix)
    for chunk in iter(lambda: handle.read(1 << 20), b""):
        digest.update(chunk)
    return digest.hexdigest()


def sha256_file(path):
    with open(path, "rb") as handle:
        return sha256_stream(handle)


def expected_apk_sha256(path, apk_name):
    """Return the checksum recorded for apk_name in a release SHA256SUMS file."""
    with open(path, encoding="utf-8") as handle:
        for raw in handle:
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split()
            if len(parts) == 2 and parts[1].lstrip("*") == apk_name:
                return parts[0].lower()
    return None


def check_library(name, header):
    if len(header) < 20 or header[:4] != ELF_MAGIC or header[5] != ELFDATA2LSB:
        raise ExtractError(f"{name}: not a little-endian ELF file")
    # The DSP skels are Hexagon objects (32- or 64-bit); everything else is arm64.
    is_skel = name.startswith("libggml-htp-")
    expected_classes = (ELFCLASS32, ELFCLASS64) if is_skel else (ELFCLASS64,)
    expected_machine = EM_QDSP6 if is_skel else EM_AARCH64
    elf_class = header[4]
    machine = struct.unpack_from("<H", header, 18)[0]
    if elf_class not in expected_classes or machine != expected_machine:
        classes = "/".join(str(value) for value in expected_classes)
        raise ExtractError(
            f"{name}: ELF class {elf_class} machine {machine}, "
            f"expected class {classes} machine {expected_machine}"
        )


def is_our_output(path):
    ready = os.path.join(path, "READY")
    if not os.path.isfile(ready):
        return False
    with open(ready, encoding="utf-8") as handle:
        return any(line.startswith("source_sha256=") for line in handle)


def publish(out, archive, staged, apk_name, apk_sha):
    """Replace <out> only once every library is written and verified on disk."""
    parent = os.path.dirname(os.path.abspath(out)) or "."
    if not os.path.isdir(parent):
        raise ExtractError(f"parent directory does not exist: {parent}")
    if os.path.exists(out) and not is_our_output(out):
        raise ExtractError(f"refusing to replace {out}: it was not written by this script")

    tmp_out = os.path.join(parent, f".prebuilt-natives-{os.getpid()}")
    if os.path.exists(tmp_out):
        shutil.rmtree(tmp_out)
    lib_dir = os.path.join(tmp_out, ARM64)
    os.makedirs(lib_dir)
    try:
        for name, expected_sha in sorted(staged.items()):
            target = os.path.join(lib_dir, name)
            with archive.open(f"lib/{ARM64}/{name}") as src, open(target, "wb") as dst:
                shutil.copyfileobj(src, dst)
            actual = sha256_file(target)
            if actual != expected_sha:
                raise ExtractError(f"{name}: SHA-256 changed while writing ({actual})")
        lines = [f"source={apk_name}", f"source_sha256={apk_sha}"]
        lines += [f"{name}={sha}" for name, sha in sorted(staged.items())]
        with open(os.path.join(tmp_out, "READY"), "w", encoding="utf-8", newline="\n") as handle:
            handle.write("\n".join(lines) + "\n")
    except BaseException:
        shutil.rmtree(tmp_out, ignore_errors=True)
        raise

    previous = os.path.join(parent, f".prebuilt-natives-old-{os.getpid()}")
    had_previous = os.path.exists(out)
    if had_previous:
        os.replace(out, previous)
    try:
        os.replace(tmp_out, out)
    except OSError:
        if had_previous and not os.path.exists(out):
            os.replace(previous, out)
        shutil.rmtree(tmp_out, ignore_errors=True)
        raise
    if had_previous:
        shutil.rmtree(previous)


def extract(apk, out, sha256sums):
    apk_name = os.path.basename(apk)
    with open(apk, "rb") as handle:
        apk_sha = sha256_stream(handle)
    if sha256sums:
        recorded = expected_apk_sha256(sha256sums, apk_name)
        if recorded is None:
            raise ExtractError(f"{sha256sums} has no entry for {apk_name}")
        if recorded != apk_sha:
            raise ExtractError(
                f"{apk_name}: SHA-256 {apk_sha} does not match the release checksum {recorded}"
            )

    prefix = f"lib/{ARM64}/"
    with zipfile.ZipFile(apk) as archive:
        staged = {}
        for info in archive.infolist():
            name = info.filename
            if info.is_dir() or not name.startswith(prefix):
                continue
            base = name[len(prefix):]
            if not LIBRARY_NAME.fullmatch(base) or base in staged:
                raise ExtractError(f"unexpected or duplicate entry: {name}")
            with archive.open(info) as handle:
                header = handle.read(20)
                check_library(base, header)
                staged[base] = sha256_stream(handle, prefix=header)

        missing = sorted(REQUIRED - staged.keys())
        if missing:
            raise ExtractError(f"{apk_name} is missing required libraries: {', '.join(missing)}")
        if not any(SKEL.match(name) for name in staged):
            raise ExtractError(f"{apk_name} has no libggml-htp-v*.so DSP skel")

        publish(out, archive, staged, apk_name, apk_sha)
    return staged


def main():
    parser = argparse.ArgumentParser(
        description="Extract prebuilt arm64 native libraries from an official MobiInfer APK."
    )
    parser.add_argument("--apk", required=True, help="official release APK")
    parser.add_argument("--out", required=True, help="output directory for -PprebuiltNatives")
    parser.add_argument(
        "--sha256sums",
        help="release SHA256SUMS file; the APK must match its entry when given",
    )
    args = parser.parse_args()

    if not os.path.isfile(args.apk):
        sys.exit(f"not a file: {args.apk}")
    if args.sha256sums and not os.path.isfile(args.sha256sums):
        sys.exit(f"not a file: {args.sha256sums}")

    try:
        staged = extract(args.apk, args.out, args.sha256sums)
    except (ExtractError, zipfile.BadZipFile, OSError) as error:
        sys.exit(f"error: {error}")

    lib_dir = os.path.join(args.out, ARM64)
    total = sum(os.path.getsize(os.path.join(lib_dir, name)) for name in staged)
    print(f"Extracted {len(staged)} libraries ({total:,} bytes) to {lib_dir}")
    for name in sorted(staged):
        print(f"  {name}")


if __name__ == "__main__":
    main()
