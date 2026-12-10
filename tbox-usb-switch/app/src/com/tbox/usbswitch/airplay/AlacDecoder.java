package com.tbox.usbswitch.airplay;

/**
 * Pure-Java Apple Lossless (ALAC) + L16 PCM decoder for AirPlay 1 (RAOP) streams.
 *
 * Implements the ALAC bitstream specification (Apple open-source ALAC, Apache 2.0):
 * - Single-channel (mono) and channel-pair (stereo) elements
 * - Uncompressed verbatim frames and compressed adaptive Rice/Golomb + FIR predictor frames
 * - Stereo mid/side decorrelation unmixing
 * - Big-endian L16 raw PCM fallback (cn=0)
 *
 * Output is interleaved signed 16-bit little-endian PCM (ready for Android AudioTrack).
 */
public final class AlacDecoder {

    public static final int CODEC_L16 = 0;
    public static final int CODEC_ALAC = 1;

    private final int codec;
    private final int frameLength;
    private final int bitDepth;
    private final int riceHistoryMult;
    private final int riceInitialHistory;
    private final int riceKModifier;
    private final int channels;
    private final int sampleRate;

    // Reusable decode buffers (single decoder thread)
    private final int[] predBufA;
    private final int[] predBufB;
    private final int[] outBufA;
    private final int[] outBufB;
    private final short[] coefA = new short[32];
    private final short[] coefB = new short[32];

    // Bit reader state
    private byte[] src;
    private int bitPos;
    private int bitEnd;

    public AlacDecoder(int codec, int frameLength, int bitDepth,
                       int riceHistoryMult, int riceInitialHistory, int riceKModifier,
                       int channels, int sampleRate) {
        this.codec = codec;
        this.frameLength = frameLength > 0 ? frameLength : 352;
        this.bitDepth = bitDepth > 0 ? bitDepth : 16;
        this.riceHistoryMult = riceHistoryMult > 0 ? riceHistoryMult : 40;
        this.riceInitialHistory = riceInitialHistory > 0 ? riceInitialHistory : 10;
        this.riceKModifier = riceKModifier > 0 ? riceKModifier : 14;
        this.channels = channels > 0 ? channels : 2;
        this.sampleRate = sampleRate > 0 ? sampleRate : 44100;

        int cap = Math.max(4096, this.frameLength);
        this.predBufA = new int[cap];
        this.predBufB = new int[cap];
        this.outBufA = new int[cap];
        this.outBufB = new int[cap];
    }

    /**
     * Parses SDP a=fmtp line for RAOP ALAC:
     * e.g. "96 352 0 16 40 10 14 2 255 0 0 44100"
     */
    public static AlacDecoder fromFmtp(int codec, String fmtp) {
        if (codec == CODEC_L16 || fmtp == null || fmtp.trim().isEmpty()) {
            return new AlacDecoder(codec, 352, 16, 40, 10, 14, 2, 44100);
        }
        String[] p = fmtp.trim().split("\\s+");
        if (p.length >= 12) {
            try {
                int frameLen = Integer.parseInt(p[1]);
                int depth = Integer.parseInt(p[3]);
                int pb = Integer.parseInt(p[4]);
                int mb = Integer.parseInt(p[5]);
                int kb = Integer.parseInt(p[6]);
                int ch = Integer.parseInt(p[7]);
                int sr = Integer.parseInt(p[11]);
                return new AlacDecoder(CODEC_ALAC, frameLen, depth, pb, mb, kb, ch, sr);
            } catch (NumberFormatException ignored) {}
        }
        return new AlacDecoder(CODEC_ALAC, 352, 16, 40, 10, 14, 2, 44100);
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getChannels() {
        return channels;
    }

    public int getFrameLength() {
        return frameLength;
    }

    /**
     * Decodes one RTP audio payload into little-endian 16-bit stereo PCM in {@code outPcm}.
     * @return number of bytes written into {@code outPcm} (multiple of 4), or 0 on error.
     */
    public int decode(byte[] input, int offset, int length, byte[] outPcm) {
        if (input == null || length <= 0) return 0;
        if (codec == CODEC_L16) {
            return decodeL16(input, offset, length, outPcm);
        }
        return decodeAlac(input, offset, length, outPcm);
    }

    private int decodeL16(byte[] input, int offset, int length, byte[] outPcm) {
        // RAOP L16 is 16-bit signed big-endian interleaved stereo; convert to little-endian
        int n = Math.min(length & ~1, outPcm.length & ~1);
        for (int i = 0; i < n; i += 2) {
            outPcm[i] = input[offset + i + 1];
            outPcm[i + 1] = input[offset + i];
        }
        return n;
    }

    private int decodeAlac(byte[] input, int offset, int length, byte[] outPcm) {
        this.src = input;
        this.bitPos = offset * 8;
        this.bitEnd = (offset + length) * 8;

        int tag = readBits(3);
        if (tag == 0) {
            // ID_SCE: single-channel (mono)
            return decodeMono(outPcm);
        } else if (tag == 1) {
            // ID_CPE: channel-pair (stereo)
            return decodeStereo(outPcm);
        }
        return 0;
    }

    private int decodeMono(byte[] outPcm) {
        readBits(4); // element instance tag
        readBits(12); // unused header bits
        int hasSize = readBits(1);
        int extraBits = readBits(2) * 8;
        int isUncompressed = readBits(1);
        int numSamples = hasSize != 0 ? readBits(32) : frameLength;
        if (numSamples <= 0 || numSamples > predBufA.length) return 0;

        if (isUncompressed != 0) {
            int outPos = 0;
            for (int i = 0; i < numSamples && outPos + 4 <= outPcm.length; i++) {
                int s = signExtend(readBits(bitDepth), bitDepth);
                if (bitDepth > 16) s >>= (bitDepth - 16);
                outPcm[outPos++] = (byte) (s & 0xff);
                outPcm[outPos++] = (byte) ((s >>> 8) & 0xff);
                outPcm[outPos++] = (byte) (s & 0xff);
                outPcm[outPos++] = (byte) ((s >>> 8) & 0xff);
            }
            return outPos;
        }

        readBits(8); // interlacingShift (unused for mono)
        readBits(8); // interlacingLeftWeight (unused for mono)

        int predType = readBits(4);
        int predQuant = readBits(4);
        int ricemod = readBits(3);
        int predNum = readBits(5);
        for (int i = 0; i < predNum; i++) {
            coefA[i] = (short) readBits(16);
        }

        int chanBits = bitDepth - extraBits;
        if (extraBits > 0) {
            for (int i = 0; i < numSamples; i++) {
                outBufA[i] = readBits(extraBits);
            }
        }
        entropyDecode(predBufA, numSamples, chanBits, ricemod);
        if (predType == 0) {
            dynamicPredict(predBufA, outBufA, numSamples, coefA, predNum, chanBits, predQuant);
        } else {
            // Copy directly for predType != 0
            System.arraycopy(predBufA, 0, outBufA, 0, numSamples);
        }

        int outPos = 0;
        for (int i = 0; i < numSamples && outPos + 4 <= outPcm.length; i++) {
            int s = outBufA[i];
            if (extraBits > 0) s = (s << extraBits);
            if (bitDepth > 16) s >>= (bitDepth - 16);
            outPcm[outPos++] = (byte) (s & 0xff);
            outPcm[outPos++] = (byte) ((s >>> 8) & 0xff);
            outPcm[outPos++] = (byte) (s & 0xff);
            outPcm[outPos++] = (byte) ((s >>> 8) & 0xff);
        }
        return outPos;
    }

    private int decodeStereo(byte[] outPcm) {
        readBits(4); // element instance tag
        readBits(12); // unused header bits
        int hasSize = readBits(1);
        int extraBits = readBits(2) * 8;
        int isUncompressed = readBits(1);
        int numSamples = hasSize != 0 ? readBits(32) : frameLength;
        if (numSamples <= 0 || numSamples > predBufA.length) return 0;

        if (isUncompressed != 0) {
            int outPos = 0;
            for (int i = 0; i < numSamples && outPos + 4 <= outPcm.length; i++) {
                int l = signExtend(readBits(bitDepth), bitDepth);
                int r = signExtend(readBits(bitDepth), bitDepth);
                if (bitDepth > 16) {
                    l >>= (bitDepth - 16);
                    r >>= (bitDepth - 16);
                }
                outPcm[outPos++] = (byte) (l & 0xff);
                outPcm[outPos++] = (byte) ((l >>> 8) & 0xff);
                outPcm[outPos++] = (byte) (r & 0xff);
                outPcm[outPos++] = (byte) ((r >>> 8) & 0xff);
            }
            return outPos;
        }

        int mixBits = readBits(8);
        int mixRes = readBits(8);

        // Channel A predictor header
        int modeA = readBits(4);
        int denShiftA = readBits(4);
        int pbFactorA = readBits(3);
        int numA = readBits(5);
        for (int i = 0; i < numA; i++) {
            coefA[i] = (short) readBits(16);
        }

        // Channel B predictor header
        int modeB = readBits(4);
        int denShiftB = readBits(4);
        int pbFactorB = readBits(3);
        int numB = readBits(5);
        for (int i = 0; i < numB; i++) {
            coefB[i] = (short) readBits(16);
        }

        // Optional extra LSBs (for >16-bit streams; usually 0 for 16-bit AirPlay)
        int[] shiftA = null;
        int[] shiftB = null;
        if (extraBits > 0) {
            shiftA = new int[numSamples];
            shiftB = new int[numSamples];
            for (int i = 0; i < numSamples; i++) {
                shiftA[i] = readBits(extraBits);
                shiftB[i] = readBits(extraBits);
            }
        }

        int chanBits = bitDepth - extraBits + 1;
        entropyDecode(predBufA, numSamples, chanBits, pbFactorA);
        if (modeA == 0) {
            dynamicPredict(predBufA, outBufA, numSamples, coefA, numA, chanBits, denShiftA);
        } else {
            dynamicPredict(predBufA, predBufA, numSamples, null, 31, chanBits, 0);
            dynamicPredict(predBufA, outBufA, numSamples, coefA, numA, chanBits, denShiftA);
        }

        entropyDecode(predBufB, numSamples, chanBits, pbFactorB);
        if (modeB == 0) {
            dynamicPredict(predBufB, outBufB, numSamples, coefB, numB, chanBits, denShiftB);
        } else {
            dynamicPredict(predBufB, predBufB, numSamples, null, 31, chanBits, 0);
            dynamicPredict(predBufB, outBufB, numSamples, coefB, numB, chanBits, denShiftB);
        }

        // Unmix stereo channels and emit little-endian 16-bit PCM
        int outPos = 0;
        if (mixRes != 0) {
            for (int i = 0; i < numSamples && outPos + 4 <= outPcm.length; i++) {
                int u = outBufA[i];
                int v = outBufB[i];
                int r = u - ((v * mixRes) >> mixBits);
                int l = r + v;
                if (extraBits > 0) {
                    l = (l << extraBits) | shiftA[i];
                    r = (r << extraBits) | shiftB[i];
                }
                if (bitDepth > 16) {
                    l >>= (bitDepth - 16);
                    r >>= (bitDepth - 16);
                }
                outPcm[outPos++] = (byte) (l & 0xff);
                outPcm[outPos++] = (byte) ((l >>> 8) & 0xff);
                outPcm[outPos++] = (byte) (r & 0xff);
                outPcm[outPos++] = (byte) ((r >>> 8) & 0xff);
            }
        } else {
            for (int i = 0; i < numSamples && outPos + 4 <= outPcm.length; i++) {
                int l = outBufA[i];
                int r = outBufB[i];
                if (extraBits > 0) {
                    l = (l << extraBits) | shiftA[i];
                    r = (r << extraBits) | shiftB[i];
                }
                if (bitDepth > 16) {
                    l >>= (bitDepth - 16);
                    r >>= (bitDepth - 16);
                }
                outPcm[outPos++] = (byte) (l & 0xff);
                outPcm[outPos++] = (byte) ((l >>> 8) & 0xff);
                outPcm[outPos++] = (byte) (r & 0xff);
                outPcm[outPos++] = (byte) ((r >>> 8) & 0xff);
            }
        }
        return outPos;
    }

    /**
     * Adaptive Golomb-Rice entropy decoder (dyn_decomp in Apple ALAC).
     */
    private void entropyDecode(int[] out, int numSamples, int bitSize, int pbFactor) {
        int history = riceInitialHistory;
        int kb = riceKModifier;
        int kMask = (1 << kb) - 1;
        int pb = (pbFactor * riceHistoryMult) >> 2;
        int signModifier = 0;
        int i = 0;

        while (i < numSamples) {
            int kCalc = 31 - Integer.numberOfLeadingZeros((history >> 9) + 3);
            if (kCalc > kb) kCalc = kb;

            int val = dynGet(kCalc, bitSize, 0xFFFFFFFF);
            val += signModifier;
            signModifier = 0;

            int signed = ((val + 1) >>> 1);
            if ((val & 1) != 0) signed = -signed;
            out[i++] = signed;

            // Update adaptive history
            history += (val * pb) - ((history * pb) >> 9);
            if (val > 0xffff) {
                history = 0xffff;
            }

            // Run-length zero block mode when history drops very low
            if (history < 128 && i < numSamples) {
                int zK = Integer.numberOfLeadingZeros(history) + ((history + 16) >> 6) - 24;
                if (zK < 0) zK = 0;
                int zeroRun = dynGet(zK, 16, kMask);
                if (zeroRun > 0) {
                    int end = Math.min(numSamples, i + zeroRun);
                    while (i < end) {
                        out[i++] = 0;
                    }
                }
                if (zeroRun <= 0xffff) {
                    signModifier = 1;
                }
                history = 0;
            }
        }
    }

    private int dynGet(int k, int bitSize, int kMask) {
        int q = readUnaryOnes(9);
        if (q >= 9) {
            return readBits(bitSize);
        }
        if (k <= 1) return q;
        int m = ((1 << k) - 1) & kMask;
        int r = readBits(k);
        if (r > 1) {
            return q * m + r - 1;
        }
        bitPos -= 1;
        return q * m;
    }

    /**
     * Adaptive FIR linear predictor (unpc_block in Apple ALAC).
     */
    private static void dynamicPredict(int[] in, int[] out, int num,
                                       short[] coefs, int numActive,
                                       int chanBits, int denShift) {
        if (num <= 0) return;
        out[0] = in[0];
        if (numActive == 0) {
            if (in != out) System.arraycopy(in, 0, out, 0, num);
            return;
        }
        if (numActive == 31) {
            // Simple 1st-order difference predictor
            int prev = out[0];
            for (int i = 1; i < num; i++) {
                prev = signExtend(prev + in[i], chanBits);
                out[i] = prev;
            }
            return;
        }

        // Warm up first numActive samples with 1st-order prediction
        int warm = Math.min(numActive, num - 1);
        for (int i = 1; i <= warm; i++) {
            out[i] = signExtend(out[i - 1] + in[i], chanBits);
        }

        int denHalf = denShift > 0 ? (1 << (denShift - 1)) : 0;
        for (int i = numActive + 1; i < num; i++) {
            int top = out[i - numActive - 1];
            int sum = denHalf;
            for (int j = 0; j < numActive; j++) {
                sum += (out[i - 1 - j] - top) * coefs[j];
            }
            int del = in[i];
            int val = signExtend((sum >> denShift) + top + del, chanBits);
            out[i] = val;

            // Adapt FIR coefficients based on prediction residual sign
            if (del > 0) {
                int lim = numActive - 1;
                while (del > 0 && lim >= 0) {
                    int diff = top - out[i - 1 - lim];
                    int sgn = diff > 0 ? 1 : (diff < 0 ? -1 : 0);
                    coefs[lim] = (short) (coefs[lim] - sgn);
                    diff *= sgn; // non-negative
                    del -= (diff >> denShift) * (numActive - lim);
                    lim--;
                }
            } else if (del < 0) {
                int lim = numActive - 1;
                while (del < 0 && lim >= 0) {
                    int diff = top - out[i - 1 - lim];
                    int sgn = diff > 0 ? -1 : (diff < 0 ? 1 : 0);
                    coefs[lim] = (short) (coefs[lim] - sgn);
                    diff *= sgn; // non-positive
                    del -= (diff >> denShift) * (numActive - lim);
                    lim--;
                }
            }
        }
    }

    private int readUnaryOnes(int maxOnes) {
        int count = 0;
        while (count < maxOnes && bitPos < bitEnd) {
            int b = (src[bitPos >>> 3] >>> (7 - (bitPos & 7))) & 1;
            bitPos++;
            if (b == 0) break;
            count++;
        }
        return count;
    }

    private int readBits(int n) {
        if (n <= 0) return 0;
        int v = 0;
        for (int i = 0; i < n; i++) {
            v <<= 1;
            if (bitPos < bitEnd) {
                v |= (src[bitPos >>> 3] >>> (7 - (bitPos & 7))) & 1;
                bitPos++;
            }
        }
        return v;
    }

    private static int signExtend(int val, int bits) {
        int shift = 32 - bits;
        return (val << shift) >> shift;
    }
}
