#!/usr/bin/env python3
"""Patch Carlinkit CPC200-Tbox /system/bin/sdsdk816 to raise A2DP SBC Max Bitpool.

Stock sdsdk816 hardcodes SBC Max Bitpool = 32 (0x20, ~212 kbps) in five places:
  1. 0x53dd6..0x53de7: Sink SEP registration (bse_a2dp) — merges two adjacent
     zero byte stores (strb r4,[r0,#8]; strb r4,[r0,#9]) into one strh r4,[r0,#8]
     to free 2 bytes for `movs r2, #<bitpool>` before `strb r2, [r0, #0xd]`.
  2. 0x53f4a, 0x53f7a, 0x53faa, 0x53fda: Four preferred SBC configs in
     app_a2dp_connect (48/44.1 kHz Stereo & Joint Stereo) — changes `movs r3, #0x20`
     to `movs r3, #<bitpool>`.

Usage:
  python3 scripts/patch_sdsdk816.py <input_sdsdk816> <output_sdsdk816> [--bitpool 53]
"""

import argparse
import hashlib
import sys
from pathlib import Path

# Expected stock Thumb-2 bytes at 0x53dd6..0x53de7 (18 bytes)
SEP_OFFSET = 0x53DD6
SEP_ORIG = bytes.fromhex(
    "0472"  # strb r4, [r0, #0x8]
    "4472"  # strb r4, [r0, #0x9]
    "3f21"  # movs r1, #0x3f
    "8172"  # strb r1, [r0, #0xa]
    "ff21"  # movs r1, #0xff
    "c172"  # strb r1, [r0, #0xb]
    "0224"  # movs r4, #0x2
    "0473"  # strb r4, [r0, #0xc]
    "4273"  # strb r2, [r0, #0xd] (r2 was 0x20)
)

# Expected stock Thumb-2 `movs r3, #0x20` (20 23) in app_a2dp_connect
CONNECT_OFFSETS = (0x53F4A, 0x53F7A, 0x53FAA, 0x53FDA)
MOVS_R3_20 = bytes.fromhex("2023")


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def patch_binary(data: bytearray, bitpool: int) -> None:
    if not (2 <= bitpool <= 250):
        raise ValueError(f"bitpool must be in 2..250, got {bitpool}")

    actual_sep = bytes(data[SEP_OFFSET : SEP_OFFSET + len(SEP_ORIG)])
    if actual_sep != SEP_ORIG:
        raise RuntimeError(
            f"Unexpected bytes at {hex(SEP_OFFSET)}: {actual_sep.hex()} "
            f"(expected {SEP_ORIG.hex()})"
        )

    for off in CONNECT_OFFSETS:
        actual = bytes(data[off : off + 2])
        if actual != MOVS_R3_20:
            raise RuntimeError(
                f"Unexpected bytes at {hex(off)}: {actual.hex()} "
                f"(expected {MOVS_R3_20.hex()})"
            )

    sep_patched = bytes.fromhex(
        "0481"  # strh r4, [r0, #0x8] (r4 == 0, stores 0x00 to [r0+8] and [r0+9])
        "3f21"  # movs r1, #0x3f
        "8172"  # strb r1, [r0, #0xa]
        "ff21"  # movs r1, #0xff
        "c172"  # strb r1, [r0, #0xb]
        "0224"  # movs r4, #0x2
        "0473"  # strb r4, [r0, #0xc]
    ) + bytes([bitpool, 0x22]) + bytes.fromhex(  # movs r2, #<bitpool>
        "4273"  # strb r2, [r0, #0xd]
    )
    assert len(sep_patched) == len(SEP_ORIG)
    data[SEP_OFFSET : SEP_OFFSET + len(SEP_ORIG)] = sep_patched

    movs_r3_bp = bytes([bitpool, 0x23])
    for off in CONNECT_OFFSETS:
        data[off : off + 2] = movs_r3_bp


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("input", type=Path, help="Original stock sdsdk816 binary")
    ap.add_argument("output", type=Path, help="Output patched sdsdk816 binary")
    ap.add_argument(
        "--bitpool",
        type=int,
        default=53,
        help="Target SBC Max Bitpool (default: 53 = 328 kbps A2DP High Quality)",
    )
    args = ap.parse_args()

    raw = args.input.read_bytes()
    orig_hash = sha256(raw)
    buf = bytearray(raw)
    patch_binary(buf, args.bitpool)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(buf)
    args.output.chmod(0o755)
    print(f"Patched SBC Max Bitpool: 32 -> {args.bitpool} (0x{args.bitpool:02x})")
    print(f"  input  sha256: {orig_hash}")
    print(f"  output sha256: {sha256(bytes(buf))}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
