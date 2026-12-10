#!/usr/bin/env python3
"""Patch Carlinkit CPC200-Tbox /system/bin/sdsdk816 for higher A2DP quality and jitter resilience.

Stock sdsdk816 has two A2DP issues:
  1. Hardcodes SBC Max Bitpool = 32 (0x20, ~212 kbps) in five places:
     - 0x53dd6..0x53de7: Sink SEP registration (bse_a2dp) — merges two adjacent
       zero byte stores (strb r4,[r0,#8]; strb r4,[r0,#9]) into one strh r4,[r0,#8]
       to free 2 bytes for `movs r2, #<bitpool>` before `strb r2, [r0, #0xd]`.
     - 0x53f4a, 0x53f7a, 0x53faa, 0x53fda: Four preferred SBC configs in
       app_a2dp_connect (48/44.1 kHz Stereo & Joint Stereo) — changes `movs r3, #0x20`
       to `movs r3, #<bitpool>`.
  2. Logs `frame_count*6` in a2dp_player_start() (0xead96..0xead9b) without saving it
     back to the stack slot `[sp, #0x40]`, so `new AudioTrack(...)` at 0xeaddc only
     receives 1x minFrameCount (3536 frames = 80 ms @ 44.1 kHz). Any Bluetooth airlink
     jitter > 80 ms causes an immediate AudioFlinger underrun stutter.
     Patching 0xead96..0xead9b to `lsls r3, r3, #<shift>; str r3, [sp, #0x40]; nop`
     multiplies the AudioTrack buffer by 2^shift (default 2x = 7072 frames ~= 160 ms).
  3. Passes `notificationFrames = 0` to `new AudioTrack(...)` at 0xeade8. When the
     buffer is enlarged, AudioFlinger defaults notificationFrames to frameCount/3
     (e.g. 4714 frames = 107 ms at 4x), which blocks sdsdk816's single-threaded BT
     stack in AudioTrack::write(blocking=true) long enough to overflow H5/ACL RX
     buffers and cause severe BT_A2DP_DIP / BT_A2DP_STALL.
     Patching 0xeaddc..0xeadf3 (same 24 bytes, trading `mov.w r2, #-1` for `mvns r2, r3`)
     sets explicit `notificationFrames = frameCount >> (shift + 2)` (~884 frames = 20 ms),
     giving full jitter headroom while keeping BT stack wakeups at ~20 ms.

Usage:
  python3 scripts/patch_sdsdk816.py <input_sdsdk816> <output_sdsdk816> [--bitpool 53] [--buf-mult 2]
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

# Expected stock Thumb-2 bytes in a2dp_player_start() at 0xead96..0xead9b (6 bytes):
# computes frame_count * 6 for logging only, leaving [sp, #0x40] at 1x frame_count (80 ms).
AT_BUF_OFFSET = 0xEAD96
AT_BUF_ORIG = bytes.fromhex(
    "03eb4303"  # add.w r3, r3, r3, lsl #1  (r3 = frame_count * 3)
    "5b00"      # lsls  r3, r3, #1          (r3 = frame_count * 6)
)
BUF_MULT_SHIFTS = {1: 0, 2: 1, 4: 2, 8: 3}

# Expected stock Thumb-2 bytes in a2dp_player_start() at 0xeaddc..0xeadf3 (24 bytes):
# sets up stack args for `new AudioTrack(...)` with notificationFrames ([sp, #0x14]) = 0.
AT_NOTIF_OFFSET = 0xEADDC
AT_NOTIF_ORIG = bytes.fromhex(
    "109b"      # ldr   r3, [sp, #0x40]  (frameCount)
    "0193"      # str   r3, [sp, #0x4]
    "0023"      # movs  r3, #0x0
    "0293"      # str   r3, [sp, #0x8]   (flags = 0)
    "0393"      # str   r3, [sp, #0xc]   (cbf = NULL)
    "0493"      # str   r3, [sp, #0x10]  (user = NULL)
    "0593"      # str   r3, [sp, #0x14]  (notificationFrames = 0)
    "0693"      # str   r3, [sp, #0x18]  (sessionId = 0)
    "0793"      # str   r3, [sp, #0x1c]  (transferType = 0)
    "0893"      # str   r3, [sp, #0x20]  (offloadInfo = NULL)
    "4ff0ff32"  # mov.w r2, #0xffffffff  (uid/pid = -1)
)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def patch_binary(data: bytearray, bitpool: int, buf_mult: int) -> None:
    if not (2 <= bitpool <= 250):
        raise ValueError(f"bitpool must be in 2..250, got {bitpool}")
    if buf_mult not in BUF_MULT_SHIFTS:
        raise ValueError(f"buf_mult must be one of {sorted(BUF_MULT_SHIFTS)}, got {buf_mult}")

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

    actual_at = bytes(data[AT_BUF_OFFSET : AT_BUF_OFFSET + len(AT_BUF_ORIG)])
    if actual_at != AT_BUF_ORIG:
        raise RuntimeError(
            f"Unexpected bytes at {hex(AT_BUF_OFFSET)}: {actual_at.hex()} "
            f"(expected {AT_BUF_ORIG.hex()})"
        )

    actual_notif = bytes(data[AT_NOTIF_OFFSET : AT_NOTIF_OFFSET + len(AT_NOTIF_ORIG)])
    if actual_notif != AT_NOTIF_ORIG:
        raise RuntimeError(
            f"Unexpected bytes at {hex(AT_NOTIF_OFFSET)}: {actual_notif.hex()} "
            f"(expected {AT_NOTIF_ORIG.hex()})"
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

    if buf_mult > 1:
        shift = BUF_MULT_SHIFTS[buf_mult]
        # Thumb-16: lsls r3, r3, #shift -> 0x001b | (shift << 6)
        lsls_r3 = (0x001B | (shift << 6)).to_bytes(2, "little")
        at_patched = lsls_r3 + bytes.fromhex(
            "1093"  # str r3, [sp, #0x40]  (persists multiplied frame_count for new AudioTrack)
            "00bf"  # nop
        )
        assert len(at_patched) == len(AT_BUF_ORIG)
        data[AT_BUF_OFFSET : AT_BUF_OFFSET + len(AT_BUF_ORIG)] = at_patched

        # Keep AudioTrack notificationFrames at ~minFrameCount/4 (~884 frames = 20 ms @ 44.1 kHz)
        # regardless of buf_mult so AudioTrack::write(blocking=true) never stalls sdsdk816's BT thread.
        # Thumb-16: lsrs r2, r3, #(shift + 2) -> 0x081a | ((shift + 2) << 6)
        notif_shift = shift + 2
        lsrs_r2 = (0x081A | (notif_shift << 6)).to_bytes(2, "little")
        notif_patched = (
            bytes.fromhex(
                "109b"  # ldr  r3, [sp, #0x40]
                "0193"  # str  r3, [sp, #0x4]
            )
            + lsrs_r2
            + bytes.fromhex(
                "0023"  # movs r3, #0x0
                "0293"  # str  r3, [sp, #0x8]
                "0393"  # str  r3, [sp, #0xc]
                "0493"  # str  r3, [sp, #0x10]
                "0592"  # str  r2, [sp, #0x14]  (notificationFrames = frameCount >> (shift + 2))
                "0693"  # str  r3, [sp, #0x18]
                "0793"  # str  r3, [sp, #0x1c]
                "0893"  # str  r3, [sp, #0x20]
                "da43"  # mvns r2, r3           (r2 = ~0 = 0xffffffff)
            )
        )
        assert len(notif_patched) == len(AT_NOTIF_ORIG)
        data[AT_NOTIF_OFFSET : AT_NOTIF_OFFSET + len(AT_NOTIF_ORIG)] = notif_patched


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
    ap.add_argument(
        "--buf-mult",
        type=int,
        default=2,
        choices=sorted(BUF_MULT_SHIFTS),
        help="AudioTrack minFrameCount multiplier (default: 2 -> ~160 ms @ 44.1 kHz, 20 ms wakeup)",
    )
    args = ap.parse_args()

    raw = args.input.read_bytes()
    orig_hash = sha256(raw)
    buf = bytearray(raw)
    patch_binary(buf, args.bitpool, args.buf_mult)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(buf)
    args.output.chmod(0o755)
    print(f"Patched SBC Max Bitpool: 32 -> {args.bitpool} (0x{args.bitpool:02x})")
    if args.buf_mult > 1:
        print(f"Patched AudioTrack buffer: 1x (80 ms) -> {args.buf_mult}x (~{args.buf_mult * 80} ms), notificationFrames=~884 (~20 ms)")
    else:
        print("AudioTrack buffer: 1x (stock 80 ms)")
    print(f"  input  sha256: {orig_hash}")
    print(f"  output sha256: {sha256(bytes(buf))}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
