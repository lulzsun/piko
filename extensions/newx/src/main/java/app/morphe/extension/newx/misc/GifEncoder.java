package app.morphe.extension.newx.misc;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Streaming GIF89a writer for decoded video frames.
 *
 * <p>Frames are offered with their presentation time. Each one is held until the next arrives,
 * because a GIF frame stores how long it stays on screen rather than when it starts. Every frame
 * gets its own 255-colour palette, and pixels that did not change since they were last painted
 * are written as transparent so the file only carries what moved.
 *
 * <p>Plain Java on purpose: it has no Android dependency and is covered by JVM tests.
 */
final class GifEncoder {
    /** Maximum pixels per frame: keeps the per-bin colour sums below {@link Integer#MAX_VALUE}. */
    static final int MAX_PIXELS = 8_000_000;

    /** Players treat shorter delays as "unspecified" and fall back to 10 fps. */
    static final int MIN_DELAY_CS = 2;
    private static final int MAX_DELAY_CS = 0xFFFF;
    private static final int DEFAULT_DELAY_CS = 10;
    private static final int MAX_DIMENSION = 0xFFFF;

    /** Per-channel difference below which a pixel counts as unchanged (decoder noise). */
    private static final int TOLERANCE = 2;
    private static final int MAX_COLORS = 255;

    private final OutputStream out;
    private final int width;
    private final int height;
    /** The frame waiting for its delay. */
    private final int[] pending;
    /** The source colour each canvas pixel was last painted from; bounds drift to the tolerance. */
    private final int[] reference;
    private final byte[] indices;
    private final Quantizer quantizer = new Quantizer();
    private final Lzw lzw = new Lzw();

    private boolean hasPending;
    private long firstTimeUs;
    private int pendingCs;
    private int latestCs;
    private int lastDelayCs = DEFAULT_DELAY_CS;
    private int frames;
    private boolean finished;

    GifEncoder(OutputStream out, int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                || (long) width * height > MAX_PIXELS) {
            throw new IOException("Unsupported GIF size " + width + "x" + height);
        }
        this.out = out;
        this.width = width;
        this.height = height;
        int pixels = width * height;
        pending = new int[pixels];
        reference = new int[pixels];
        indices = new byte[pixels];
        writeHeader();
    }

    int frames() {
        return frames;
    }

    /** Offers a frame as packed RGB (alpha ignored), row by row, with its presentation time. */
    void addFrame(int[] rgb, long presentationTimeUs) throws IOException {
        if (finished) throw new IllegalStateException("GIF already finished");
        if (rgb.length < pending.length) throw new IllegalArgumentException("Frame is too small");

        if (!hasPending) {
            System.arraycopy(rgb, 0, pending, 0, pending.length);
            hasPending = true;
            firstTimeUs = presentationTimeUs;
            return;
        }
        int cs = centiseconds(presentationTimeUs);
        if (cs > latestCs) latestCs = cs;
        int delay = cs - pendingCs;
        // Faster than a GIF can show: keep the pending frame and wait for a later one.
        if (delay < MIN_DELAY_CS) return;
        // A held frame only extends how long the pending frame stays up.
        if (matchesPending(rgb)) return;

        writeFrame(Math.min(delay, MAX_DELAY_CS));
        System.arraycopy(rgb, 0, pending, 0, pending.length);
        pendingCs = cs;
    }

    /** Writes the last frame and the trailer. The stream is flushed but left open. */
    void finish() throws IOException {
        if (finished) return;
        if (!hasPending) throw new IOException("No frames to write");
        // The last frame has no successor to time it, so it keeps the previous rhythm, plus any
        // identical trailing frames that were folded into it.
        long delay = (long) (latestCs - pendingCs) + lastDelayCs;
        writeFrame((int) Math.max(MIN_DELAY_CS, Math.min(delay, MAX_DELAY_CS)));
        out.write(0x3B);
        out.flush();
        finished = true;
    }

    private int centiseconds(long presentationTimeUs) {
        long cs = Math.round((presentationTimeUs - firstTimeUs) / 10_000.0);
        return (int) Math.max(0, Math.min(cs, Integer.MAX_VALUE));
    }

    private boolean matchesPending(int[] rgb) {
        for (int index = 0; index < pending.length; index++) {
            if (differs(rgb[index], pending[index])) return false;
        }
        return true;
    }

    private static boolean differs(int left, int right) {
        if (((left ^ right) & 0xFFFFFF) == 0) return false;
        int red = ((left >> 16) & 0xFF) - ((right >> 16) & 0xFF);
        int green = ((left >> 8) & 0xFF) - ((right >> 8) & 0xFF);
        int blue = (left & 0xFF) - (right & 0xFF);
        return red > TOLERANCE || red < -TOLERANCE
                || green > TOLERANCE || green < -TOLERANCE
                || blue > TOLERANCE || blue < -TOLERANCE;
    }

    private void writeHeader() throws IOException {
        out.write(new byte[] {'G', 'I', 'F', '8', '9', 'a'});
        writeShort(width);
        writeShort(height);
        out.write(0x70); // No global colour table; every frame carries its own.
        out.write(0);
        out.write(0);
        // Loop forever.
        out.write(new byte[] {
                0x21, (byte) 0xFF, 0x0B,
                'N', 'E', 'T', 'S', 'C', 'A', 'P', 'E', '2', '.', '0',
                0x03, 0x01, 0x00, 0x00, 0x00
        });
    }

    private void writeFrame(int delayCs) throws IOException {
        boolean first = frames == 0;
        int left = width;
        int top = height;
        int right = -1;
        int bottom = -1;

        // Pass 1: mark what changed, grow the dirty rectangle, and count the changed colours.
        quantizer.reset();
        for (int y = 0, index = 0; y < height; y++) {
            for (int x = 0; x < width; x++, index++) {
                int color = pending[index];
                if (first || differs(color, reference[index])) {
                    indices[index] = 1;
                    quantizer.add(color);
                    if (x < left) left = x;
                    if (x > right) right = x;
                    if (y < top) top = y;
                    bottom = y;
                } else {
                    indices[index] = 0;
                }
            }
        }
        if (right < 0) {
            // Nothing visibly changed: a one-pixel transparent frame still carries the delay.
            left = 0;
            top = 0;
            right = 0;
            bottom = 0;
        }

        int colors = quantizer.build(MAX_COLORS);
        int transparent = colors;
        int tableBits = 1;
        while ((1 << tableBits) < colors + 1) tableBits++;

        // Pass 2: pack the rectangle's palette indices to the front of the buffer. The packed
        // position never overtakes the one being read, so this is safe in place.
        int frameWidth = right - left + 1;
        int frameHeight = bottom - top + 1;
        int packed = 0;
        boolean usesTransparency = false;
        for (int y = top; y <= bottom; y++) {
            int index = y * width + left;
            for (int x = 0; x < frameWidth; x++, index++) {
                if (indices[index] != 0) {
                    int color = pending[index];
                    reference[index] = color;
                    indices[packed++] = quantizer.indexOf(color);
                } else {
                    indices[packed++] = (byte) transparent;
                    usesTransparency = true;
                }
            }
        }

        // Graphic control extension: leave the canvas in place so transparency reuses it.
        out.write(0x21);
        out.write(0xF9);
        out.write(0x04);
        out.write((1 << 2) | (usesTransparency ? 1 : 0));
        writeShort(delayCs);
        out.write(usesTransparency ? transparent : 0);
        out.write(0);

        out.write(0x2C);
        writeShort(left);
        writeShort(top);
        writeShort(frameWidth);
        writeShort(frameHeight);
        out.write(0x80 | (tableBits - 1));
        out.write(quantizer.palette, 0, 3 * (1 << tableBits));

        lzw.encode(out, indices, packed, Math.max(2, tableBits));

        lastDelayCs = delayCs;
        frames++;
    }

    private void writeShort(int value) throws IOException {
        out.write(value & 0xFF);
        out.write((value >> 8) & 0xFF);
    }

    /**
     * Variance-driven median cut over a 15-bit colour histogram. Each palette entry is the true
     * average of the pixels in its box, so the 5-bit bins only limit how finely boxes are split.
     */
    private static final class Quantizer {
        private static final int BINS = 1 << 15;
        // Splitting green a little more eagerly than red, and red than blue, tracks how visible
        // an error in each channel is.
        private static final double[] AXIS_WEIGHT = {3.0, 4.0, 2.0};
        private static final int[] AXIS_SHIFT = {10, 5, 0};

        final byte[] palette = new byte[256 * 3];

        private final int[] count = new int[BINS];
        private final int[] sumRed = new int[BINS];
        private final int[] sumGreen = new int[BINS];
        private final int[] sumBlue = new int[BINS];
        private final int[] used = new int[BINS];
        private final byte[] lookup = new byte[BINS];
        private int usedCount;

        private final int[] boxStart = new int[256];
        private final int[] boxEnd = new int[256];
        private final double[] boxScore = new double[256];
        private final int[] boxAxis = new int[256];
        private final int[] boxCut = new int[256];

        void reset() {
            for (int index = 0; index < usedCount; index++) {
                int bin = used[index];
                count[bin] = 0;
                sumRed[bin] = 0;
                sumGreen[bin] = 0;
                sumBlue[bin] = 0;
            }
            usedCount = 0;
        }

        private static int bin(int rgb) {
            return ((rgb >> 9) & 0x7C00) | ((rgb >> 6) & 0x3E0) | ((rgb >> 3) & 0x1F);
        }

        void add(int rgb) {
            int bin = bin(rgb);
            if (count[bin]++ == 0) used[usedCount++] = bin;
            sumRed[bin] += (rgb >> 16) & 0xFF;
            sumGreen[bin] += (rgb >> 8) & 0xFF;
            sumBlue[bin] += rgb & 0xFF;
        }

        byte indexOf(int rgb) {
            return lookup[bin(rgb)];
        }

        /** Builds the palette and lookup for everything added since {@link #reset}. */
        int build(int maxColors) {
            Arrays.fill(palette, (byte) 0);
            if (usedCount == 0) return 0;

            int boxes = 1;
            boxStart[0] = 0;
            boxEnd[0] = usedCount;
            evaluate(0);
            while (boxes < maxColors) {
                int widest = 0;
                for (int box = 1; box < boxes; box++) {
                    if (boxScore[box] > boxScore[widest]) widest = box;
                }
                if (boxScore[widest] <= 0) break;

                // The cut is the weighted mean, so a spread box always leaves bins on both sides.
                int shift = AXIS_SHIFT[boxAxis[widest]];
                int cut = boxCut[widest];
                int low = boxStart[widest];
                int high = boxEnd[widest] - 1;
                while (low <= high) {
                    if (((used[low] >> shift) & 31) <= cut) {
                        low++;
                    } else {
                        int swap = used[low];
                        used[low] = used[high];
                        used[high] = swap;
                        high--;
                    }
                }
                boxStart[boxes] = low;
                boxEnd[boxes] = boxEnd[widest];
                boxEnd[widest] = low;
                evaluate(widest);
                evaluate(boxes);
                boxes++;
            }

            for (int box = 0; box < boxes; box++) {
                long total = 0;
                long red = 0;
                long green = 0;
                long blue = 0;
                for (int index = boxStart[box]; index < boxEnd[box]; index++) {
                    int bin = used[index];
                    total += count[bin];
                    red += sumRed[bin];
                    green += sumGreen[bin];
                    blue += sumBlue[bin];
                    lookup[bin] = (byte) box;
                }
                palette[box * 3] = (byte) ((red + total / 2) / total);
                palette[box * 3 + 1] = (byte) ((green + total / 2) / total);
                palette[box * 3 + 2] = (byte) ((blue + total / 2) / total);
            }
            return boxes;
        }

        /** Scores a box by its largest weighted channel variance and records where to cut it. */
        private void evaluate(int box) {
            boxScore[box] = 0;
            int start = boxStart[box];
            int end = boxEnd[box];
            if (end - start < 2) return;

            for (int axis = 0; axis < 3; axis++) {
                int shift = AXIS_SHIFT[axis];
                double weight = 0;
                double sum = 0;
                double squares = 0;
                for (int index = start; index < end; index++) {
                    int bin = used[index];
                    int value = (bin >> shift) & 31;
                    double pixels = count[bin];
                    weight += pixels;
                    sum += pixels * value;
                    squares += pixels * value * value;
                }
                double mean = sum / weight;
                double score = (squares - sum * mean) * AXIS_WEIGHT[axis];
                // The tiny floor keeps rounding noise on a flat axis from looking like spread.
                if (score > boxScore[box] && score > 1e-6) {
                    int cut = (int) Math.floor(mean);
                    // A cut must leave bins on both sides, or the box would never shrink.
                    if (cutSeparates(start, end, shift, cut)) {
                        boxScore[box] = score;
                        boxAxis[box] = axis;
                        boxCut[box] = cut;
                    }
                }
            }
        }

        private boolean cutSeparates(int start, int end, int shift, int cut) {
            boolean below = false;
            boolean above = false;
            for (int index = start; index < end && !(below && above); index++) {
                if (((used[index] >> shift) & 31) <= cut) {
                    below = true;
                } else {
                    above = true;
                }
            }
            return below && above;
        }
    }

    /** GIF-flavoured LZW: variable-width codes, least significant bit first, 255-byte blocks. */
    private static final class Lzw {
        private static final int MAX_CODES = 4096;
        private static final int TABLE_SIZE = 8192;
        private static final int TABLE_MASK = TABLE_SIZE - 1;

        private final int[] keys = new int[TABLE_SIZE];
        private final short[] codes = new short[TABLE_SIZE];
        private final byte[] block = new byte[255];
        private int blockLength;
        private int bitBuffer;
        private int bitCount;
        private OutputStream out;

        void encode(OutputStream out, byte[] pixels, int length, int minCodeSize) throws IOException {
            this.out = out;
            blockLength = 0;
            bitBuffer = 0;
            bitCount = 0;
            out.write(minCodeSize);

            int clear = 1 << minCodeSize;
            int end = clear + 1;
            int nextCode = clear + 2;
            int codeSize = minCodeSize + 1;
            Arrays.fill(keys, -1);
            emit(clear, codeSize);

            int prefix = pixels[0] & 0xFF;
            for (int index = 1; index < length; index++) {
                int pixel = pixels[index] & 0xFF;
                int key = (prefix << 8) | pixel;
                int slot = (key * 0x9E3779B1) >>> 19;
                boolean found = false;
                while (keys[slot] >= 0) {
                    if (keys[slot] == key) {
                        prefix = codes[slot];
                        found = true;
                        break;
                    }
                    slot = (slot + 1) & TABLE_MASK;
                }
                if (found) continue;

                emit(prefix, codeSize);
                if (nextCode < MAX_CODES) {
                    keys[slot] = key;
                    codes[slot] = (short) nextCode;
                    // The decoder learns each entry one code late, so widen as soon as the
                    // entry just assigned no longer fits.
                    if (nextCode == (1 << codeSize) && codeSize < 12) codeSize++;
                    nextCode++;
                } else {
                    emit(clear, codeSize);
                    Arrays.fill(keys, -1);
                    nextCode = clear + 2;
                    codeSize = minCodeSize + 1;
                }
                prefix = pixel;
            }

            emit(prefix, codeSize);
            // The decoder still adds an entry for this last code and widens with it.
            if (nextCode < MAX_CODES && nextCode == (1 << codeSize) && codeSize < 12) codeSize++;
            emit(end, codeSize);
            if (bitCount > 0) writeByte(bitBuffer & 0xFF);
            flushBlock();
            out.write(0);
        }

        private void emit(int code, int codeSize) throws IOException {
            bitBuffer |= code << bitCount;
            bitCount += codeSize;
            while (bitCount >= 8) {
                writeByte(bitBuffer & 0xFF);
                bitBuffer >>>= 8;
                bitCount -= 8;
            }
        }

        private void writeByte(int value) throws IOException {
            block[blockLength++] = (byte) value;
            if (blockLength == block.length) flushBlock();
        }

        private void flushBlock() throws IOException {
            if (blockLength == 0) return;
            out.write(blockLength);
            out.write(block, 0, blockLength);
            blockLength = 0;
        }
    }
}
