package ru.wmusic.watch;

import android.graphics.Bitmap;
import android.graphics.Color;

import java.nio.charset.StandardCharsets;

/**
 * Pure-Java ISO 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1..10).
 * Zero external dependencies. Verified for URLs up to 271 UTF-8 bytes.
 */
public final class QrEncoder {

    // Total codewords for versions 1..10
    private static final int[] TOTAL_CODEWORDS = {
            0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346
    };
    // ECC Level L: [numBlocks, ecPerBlock] for versions 1..10
    private static final int[] ECC_BLOCKS_L = {
            0, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4
    };
    private static final int[] ECC_PER_BLOCK_L = {
            0, 7, 10, 15, 20, 26, 18, 20, 24, 30, 18
    };
    // Alignment pattern center coordinates for versions 1..10
    private static final int[][] ALIGN_POS = {
            {},
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50}
    };

    private QrEncoder() {}

    public static boolean[][] encodeMatrix(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        int version = chooseVersion(data.length);
        int size = version * 4 + 17;

        int totalCw = TOTAL_CODEWORDS[version];
        int numBlocks = ECC_BLOCKS_L[version];
        int ecPerBlock = ECC_PER_BLOCK_L[version];
        int dataCw = totalCw - numBlocks * ecPerBlock;

        // 1. Build data bit stream (Byte mode 0100)
        BitBuffer bb = new BitBuffer();
        bb.appendBits(0x4, 4); // Byte mode
        bb.appendBits(data.length, version <= 9 ? 8 : 16);
        for (byte b : data) {
            bb.appendBits(b & 0xFF, 8);
        }
        int capacityBits = dataCw * 8;
        int termLen = Math.min(4, capacityBits - bb.length());
        bb.appendBits(0, termLen);
        while (bb.length() % 8 != 0) bb.appendBits(0, 1);
        int padIdx = 0;
        while (bb.length() < capacityBits) {
            bb.appendBits((padIdx++ % 2 == 0) ? 0xEC : 0x11, 8);
        }
        byte[] rawData = bb.toBytes();

        // 2. Split into blocks + compute Reed-Solomon ECC + interleave
        int shortBlocks = numBlocks - (totalCw % numBlocks);
        int shortBlockLen = totalCw / numBlocks;
        int shortDataLen = shortBlockLen - ecPerBlock;

        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] eccBlocks = new byte[numBlocks][];
        byte[] rsDiv = rsComputeDivisor(ecPerBlock);

        int offset = 0;
        for (int b = 0; b < numBlocks; b++) {
            int dLen = shortDataLen + (b < shortBlocks ? 0 : 1);
            byte[] block = new byte[dLen];
            System.arraycopy(rawData, offset, block, 0, dLen);
            offset += dLen;
            dataBlocks[b] = block;
            eccBlocks[b] = rsComputeRemainder(block, rsDiv);
        }

        byte[] finalCw = new byte[totalCw];
        int pos = 0;
        int maxDataLen = shortDataLen + (shortBlocks < numBlocks ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < dataBlocks[b].length) {
                    finalCw[pos++] = dataBlocks[b][i];
                }
            }
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (int b = 0; b < numBlocks; b++) {
                finalCw[pos++] = eccBlocks[b][i];
            }
        }

        // 3. Draw function patterns
        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunction = new boolean[size][size];
        drawFunctionPatterns(modules, isFunction, version, size);

        // 4. Draw data codewords
        drawCodewords(modules, isFunction, size, finalCw);

        // 5. Pick best mask 0..7
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            applyMask(modules, isFunction, size, mask);
            drawFormatBits(modules, isFunction, size, mask);
            int p = penaltyScore(modules, size);
            if (p < bestPenalty) {
                bestPenalty = p;
                bestMask = mask;
            }
            applyMask(modules, isFunction, size, mask); // undo
        }
        applyMask(modules, isFunction, size, bestMask);
        drawFormatBits(modules, isFunction, size, bestMask);
        return modules;
    }

    public static Bitmap renderBitmap(String text, int targetPx) {
        boolean[][] m = encodeMatrix(text);
        int n = m.length;
        int border = 4; // ISO standard quiet zone
        int totalModules = n + border * 2;
        int scale = Math.max(1, targetPx / totalModules);
        int imgSize = totalModules * scale;
        int[] pixels = new int[imgSize * imgSize];
        java.util.Arrays.fill(pixels, Color.WHITE);
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (m[y][x]) {
                    int py0 = (y + border) * scale;
                    int px0 = (x + border) * scale;
                    for (int dy = 0; dy < scale; dy++) {
                        int row = (py0 + dy) * imgSize + px0;
                        for (int dx = 0; dx < scale; dx++) {
                            pixels[row + dx] = Color.BLACK;
                        }
                    }
                }
            }
        }
        Bitmap bmp = Bitmap.createBitmap(imgSize, imgSize, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, imgSize, 0, 0, imgSize, imgSize);
        return bmp;
    }

    private static int chooseVersion(int byteLen) {
        for (int v = 1; v <= 10; v++) {
            int dataCw = TOTAL_CODEWORDS[v] - ECC_BLOCKS_L[v] * ECC_PER_BLOCK_L[v];
            int headerBits = 4 + (v <= 9 ? 8 : 16);
            if (headerBits + byteLen * 8 <= dataCw * 8) return v;
        }
        throw new IllegalArgumentException("QR payload too long: " + byteLen);
    }

    private static void setFunc(boolean[][] m, boolean[][] isFunc, int x, int y, boolean dark) {
        m[y][x] = dark;
        isFunc[y][x] = true;
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] isFunc, int version, int size) {
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFunc(m, isFunc, 6, i, i % 2 == 0);
            setFunc(m, isFunc, i, 6, i % 2 == 0);
        }
        // Finder patterns
        drawFinder(m, isFunc, 3, 3, size);
        drawFinder(m, isFunc, size - 4, 3, size);
        drawFinder(m, isFunc, 3, size - 4, size);

        // Alignment patterns
        int[] align = ALIGN_POS[version];
        for (int i = 0; i < align.length; i++) {
            for (int j = 0; j < align.length; j++) {
                if ((i == 0 && j == 0) || (i == 0 && j == align.length - 1) || (i == align.length - 1 && j == 0)) {
                    continue;
                }
                int cx = align[i], cy = align[j];
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        int d = Math.max(Math.abs(dx), Math.abs(dy));
                        setFunc(m, isFunc, cx + dx, cy + dy, d != 1);
                    }
                }
            }
        }
        // Reserve format bits (dummy mask 0)
        drawFormatBits(m, isFunc, size, 0);
        // Version info (versions 7+)
        if (version >= 7) {
            drawVersionBits(m, isFunc, version, size);
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] isFunc, int cx, int cy, int size) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    setFunc(m, isFunc, x, y, dist != 2 && dist != 4);
                }
            }
        }
    }

    private static void drawFormatBits(boolean[][] m, boolean[][] isFunc, int size, int mask) {
        // ECC Level L format bits = 01
        int data = (1 << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ (((rem >>> 9) & 1) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        for (int i = 0; i <= 5; i++) setFunc(m, isFunc, 8, i, ((bits >>> i) & 1) != 0);
        setFunc(m, isFunc, 8, 7, ((bits >>> 6) & 1) != 0);
        setFunc(m, isFunc, 8, 8, ((bits >>> 7) & 1) != 0);
        setFunc(m, isFunc, 7, 8, ((bits >>> 8) & 1) != 0);
        for (int i = 9; i < 15; i++) setFunc(m, isFunc, 14 - i, 8, ((bits >>> i) & 1) != 0);

        for (int i = 0; i < 8; i++) setFunc(m, isFunc, size - 1 - i, 8, ((bits >>> i) & 1) != 0);
        for (int i = 8; i < 15; i++) setFunc(m, isFunc, 8, size - 15 + i, ((bits >>> i) & 1) != 0);
        setFunc(m, isFunc, 8, size - 8, true); // Dark module
    }

    private static void drawVersionBits(boolean[][] m, boolean[][] isFunc, int version, int size) {
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ (((rem >>> 11) & 1) * 0x1F25);
        }
        int bits = (version << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = ((bits >>> i) & 1) != 0;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            setFunc(m, isFunc, a, b, bit);
            setFunc(m, isFunc, b, a, bit);
        }
    }

    private static void drawCodewords(boolean[][] m, boolean[][] isFunc, int size, byte[] data) {
        int bitIdx = 0;
        int totalBits = data.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                boolean upward = ((right + 1) & 2) == 0;
                int y = upward ? (size - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!isFunc[y][x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((data[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        m[y][x] = dark;
                    }
                }
            }
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] isFunc, int size, int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunc[y][x]) continue;
                boolean invert;
                switch (mask) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = ((x / 3) + (y / 2)) % 2 == 0; break;
                    case 5: invert = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: invert = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    case 7: invert = ((x + y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: invert = false;
                }
                if (invert) m[y][x] = !m[y][x];
            }
        }
    }

    private static int penaltyScore(boolean[][] m, int size) {
        int penalty = 0;
        // Rule 1: runs of same color
        for (int y = 0; y < size; y++) {
            int runLen = 1;
            for (int x = 1; x < size; x++) {
                if (m[y][x] == m[y][x - 1]) {
                    runLen++;
                    if (runLen == 5) penalty += 3;
                    else if (runLen > 5) penalty += 1;
                } else runLen = 1;
            }
        }
        for (int x = 0; x < size; x++) {
            int runLen = 1;
            for (int y = 1; y < size; y++) {
                if (m[y][x] == m[y - 1][x]) {
                    runLen++;
                    if (runLen == 5) penalty += 3;
                    else if (runLen > 5) penalty += 1;
                } else runLen = 1;
            }
        }
        // Rule 2: 2x2 blocks
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) penalty += 3;
            }
        }
        return penalty;
    }

    private static byte[] rsComputeDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < result.length; j++) {
                result[j] = (byte) rsMultiply(result[j] & 0xFF, root);
                if (j + 1 < result.length) {
                    result[j] ^= result[j + 1];
                }
            }
            root = rsMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] rsComputeRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) {
                result[i] ^= (byte) rsMultiply(divisor[i] & 0xFF, factor);
            }
        }
        return result;
    }

    private static int rsMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static final class BitBuffer {
        private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        private int curByte = 0;
        private int numBits = 0;
        private int totalBits = 0;

        void appendBits(int val, int len) {
            for (int i = len - 1; i >= 0; i--) {
                curByte = (curByte << 1) | ((val >>> i) & 1);
                numBits++;
                totalBits++;
                if (numBits == 8) {
                    out.write(curByte);
                    curByte = 0;
                    numBits = 0;
                }
            }
        }

        int length() {
            return totalBits;
        }

        byte[] toBytes() {
            if (numBits > 0) {
                out.write(curByte << (8 - numBits));
                numBits = 0;
            }
            return out.toByteArray();
        }
    }
}
