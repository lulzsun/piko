package app.morphe.extension.newx.misc;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import androidx.annotation.Nullable;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import app.morphe.extension.crimera.internal.media3.common.C;
import app.morphe.extension.crimera.internal.media3.common.Format;
import app.morphe.extension.crimera.internal.media3.common.util.MediaFormatUtil;
import app.morphe.extension.crimera.internal.media3.common.util.UnstableApi;

/**
 * Turns one of X's GIF-class MP4s back into an animated GIF.
 *
 * <p>X never serves the GIF a user uploaded; it keeps only an H.264 transcode. A real
 * {@code .gif} therefore has to be rebuilt on the device: the bundled MP4 parser feeds the
 * compressed samples to the platform decoder, and every decoded frame goes to {@link GifEncoder}
 * with its presentation time, so variable frame timing survives.
 */
@UnstableApi
final class Mp4GifTranscoder {
    private static final long DEQUEUE_TIMEOUT_US = 10_000;
    private static final long STALL_TIMEOUT_NS = 15_000_000_000L;
    private static final int OUTPUT_BUFFER_SIZE = 64 * 1024;

    private Mp4GifTranscoder() {
    }

    static void transcode(File source, File destination, @Nullable StringBuilder report,
                          BooleanSupplier cancelled) throws IOException {
        try (OutputStream output = new BufferedOutputStream(
                new FileOutputStream(destination), OUTPUT_BUFFER_SIZE)) {
            DecoderSink sink = new DecoderSink(output, cancelled);
            try {
                Media3GifRemuxer.extract(source, sink, report, cancelled);
                sink.finish();
                if (report != null) {
                    report.append("gif: decoded ").append(sink.decodedFrames).append(" frames (")
                            .append(sink.width).append('x').append(sink.height).append(", ")
                            .append(sink.conversion.label).append("), wrote ")
                            .append(sink.encoder.frames()).append(" GIF frames\n");
                }
            } catch (UncheckedIOException exception) {
                throw exception.getCause();
            } finally {
                sink.release();
            }
        }
    }

    /** Decodes the single video track; audio, which a GIF cannot carry, is ignored. */
    private static final class DecoderSink implements Media3GifRemuxer.SampleSink {
        private final OutputStream output;
        private final BooleanSupplier cancelled;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        private MediaCodec codec;
        private boolean codecStarted;
        private int videoTrack = -1;
        private boolean outputEnded;

        GifEncoder encoder;
        YuvConversion conversion = YuvConversion.BT601_LIMITED;
        private boolean conversionKnown;
        int width;
        int height;
        int decodedFrames;
        private int[] pixels;
        private byte[] lumaRow;
        private byte[] chromaURow;
        private byte[] chromaVRow;

        DecoderSink(OutputStream output, BooleanSupplier cancelled) {
            this.output = output;
            this.cancelled = cancelled;
        }

        @Override
        public void format(int trackId, Format format) {
            if (format.sampleMimeType == null || !format.sampleMimeType.startsWith("video/")) return;
            if (codec != null) throw new IllegalStateException("More than one GIF video track");
            try {
                MediaFormat mediaFormat = MediaFormatUtil.createMediaFormatFromFormat(format);
                mediaFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                codec = MediaCodec.createDecoderByType(format.sampleMimeType);
                codec.configure(mediaFormat, null, null, 0);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
            videoTrack = trackId;
        }

        @Override
        public void start() {
            if (codec == null) throw new IllegalStateException("No decodable GIF video track");
            codec.start();
            codecStarted = true;
        }

        @Override
        public void sample(int trackId, long timeUs, int flags, ByteBuffer data) {
            if (trackId != videoTrack) return;
            ByteBuffer sample = data.duplicate();
            int codecFlags = (flags & C.BUFFER_FLAG_KEY_FRAME) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            long deadline = System.nanoTime() + STALL_TIMEOUT_NS;
            while (true) {
                checkCancelled();
                // Decoders stop taking input while their output is full, so always drain first.
                drain(false);
                int index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US);
                if (index >= 0) {
                    ByteBuffer input = codec.getInputBuffer(index);
                    if (input == null || sample.remaining() > input.capacity()) {
                        throw new IllegalStateException("Sample does not fit the decoder input buffer");
                    }
                    int size = sample.remaining();
                    input.clear();
                    input.put(sample);
                    codec.queueInputBuffer(index, 0, size, timeUs, codecFlags);
                    return;
                }
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("The video decoder stopped accepting input");
                }
            }
        }

        void finish() throws IOException {
            if (!codecStarted) throw new IOException("The GIF source has no decodable video");
            long deadline = System.nanoTime() + STALL_TIMEOUT_NS;
            while (true) {
                checkCancelled();
                drain(false);
                int index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US);
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    break;
                }
                if (System.nanoTime() > deadline) {
                    throw new IOException("The video decoder stopped accepting input");
                }
            }
            drain(true);
            if (encoder == null) throw new IOException("The video decoder produced no frames");
            encoder.finish();
        }

        /** Renders every available frame; with {@code toEnd}, waits for the decoder to finish. */
        private void drain(boolean toEnd) {
            long deadline = System.nanoTime() + STALL_TIMEOUT_NS;
            while (!outputEnded) {
                int index = codec.dequeueOutputBuffer(info, toEnd ? DEQUEUE_TIMEOUT_US : 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!toEnd) return;
                    checkCancelled();
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException("The video decoder stopped producing frames");
                    }
                    continue;
                }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    readColorInfo(codec.getOutputFormat());
                    continue;
                }
                if (index < 0) continue;

                deadline = System.nanoTime() + STALL_TIMEOUT_NS;
                try {
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (info.size > 0 && !config) {
                        Image image = codec.getOutputImage(index);
                        if (image == null) {
                            throw new IllegalStateException("The video decoder did not expose YUV frames");
                        }
                        try {
                            render(image, info.presentationTimeUs);
                        } finally {
                            image.close();
                        }
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEnded = true;
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            }
        }

        private void readColorInfo(MediaFormat outputFormat) {
            if (!outputFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)
                    && !outputFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) return;
            boolean fullRange = outputFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)
                    && outputFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL;
            Boolean bt709 = null;
            if (outputFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                int standard = outputFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD);
                if (standard == MediaFormat.COLOR_STANDARD_BT709) {
                    bt709 = true;
                } else if (standard == MediaFormat.COLOR_STANDARD_BT601_NTSC
                        || standard == MediaFormat.COLOR_STANDARD_BT601_PAL) {
                    bt709 = false;
                }
            }
            if (bt709 == null) {
                // Only the range is known; the matrix still follows the frame size.
                conversion = conversion.withRange(fullRange);
                return;
            }
            conversion = YuvConversion.of(bt709, fullRange);
            conversionKnown = true;
        }

        private void render(Image image, long timeUs) {
            Rect crop = image.getCropRect();
            int frameWidth = crop.width();
            int frameHeight = crop.height();
            Image.Plane[] planes = image.getPlanes();
            if (planes.length < 3) throw new IllegalStateException("Unexpected decoder frame layout");

            if (encoder == null) {
                width = frameWidth;
                height = frameHeight;
                // Untagged streams follow the usual convention: HD is BT.709, the rest BT.601.
                if (!conversionKnown) {
                    conversion = YuvConversion.of(frameHeight >= 720, conversion.fullRange);
                }
                try {
                    encoder = new GifEncoder(output, frameWidth, frameHeight);
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
                pixels = new int[frameWidth * frameHeight];
            } else if (frameWidth != width || frameHeight != height) {
                throw new IllegalStateException("The video changed size mid-stream");
            }

            ByteBuffer luma = planes[0].getBuffer();
            ByteBuffer chromaU = planes[1].getBuffer();
            ByteBuffer chromaV = planes[2].getBuffer();
            int lumaStride = planes[0].getRowStride();
            int lumaStep = planes[0].getPixelStride();
            int uStride = planes[1].getRowStride();
            int uStep = planes[1].getPixelStride();
            int vStride = planes[2].getRowStride();
            int vStep = planes[2].getPixelStride();

            int chromaLeft = crop.left / 2;
            int chromaCount = (crop.right - 1) / 2 - chromaLeft + 1;
            lumaRow = sized(lumaRow, (frameWidth - 1) * lumaStep + 1);
            chromaURow = sized(chromaURow, (chromaCount - 1) * uStep + 1);
            chromaVRow = sized(chromaVRow, (chromaCount - 1) * vStep + 1);

            int loadedChromaRow = -1;
            for (int row = 0; row < frameHeight; row++) {
                int sourceRow = crop.top + row;
                read(luma, sourceRow * lumaStride + crop.left * lumaStep, lumaRow);
                int chromaRow = sourceRow / 2;
                if (chromaRow != loadedChromaRow) {
                    read(chromaU, chromaRow * uStride + chromaLeft * uStep, chromaURow);
                    read(chromaV, chromaRow * vStride + chromaLeft * vStep, chromaVRow);
                    loadedChromaRow = chromaRow;
                }
                conversion.convertRow(lumaRow, lumaStep, chromaURow, uStep, chromaVRow, vStep,
                        crop.left & 1, frameWidth, pixels, row * frameWidth);
            }

            decodedFrames++;
            try {
                encoder.addFrame(pixels, timeUs);
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        }

        private static byte[] sized(@Nullable byte[] buffer, int length) {
            return buffer != null && buffer.length == length ? buffer : new byte[length];
        }

        private static void read(ByteBuffer plane, int position, byte[] row) {
            ByteBuffer view = plane.duplicate();
            view.position(position);
            view.get(row, 0, row.length);
        }

        void release() {
            if (codec == null) return;
            try {
                if (codecStarted) codec.stop();
            } catch (RuntimeException ignored) {
                // A decoder that already failed cannot be stopped; releasing it is what matters.
            }
            codec.release();
            codec = null;
        }

        private void checkCancelled() {
            if (cancelled.getAsBoolean()) throw new CancellationException("GIF conversion cancelled");
        }
    }

    /** YUV 4:2:0 to RGB in 16.16 fixed point. */
    enum YuvConversion {
        BT601_LIMITED("BT.601 limited", false, false, 16, 76309, 104597, 25675, 53279, 132201),
        BT601_FULL("BT.601 full", false, true, 0, 65536, 91881, 22554, 46802, 116130),
        BT709_LIMITED("BT.709 limited", true, false, 16, 76309, 117489, 13975, 34925, 138438),
        BT709_FULL("BT.709 full", true, true, 0, 65536, 103206, 12276, 30679, 121609);

        final String label;
        final boolean bt709;
        final boolean fullRange;
        private final int lumaOffset;
        private final int lumaScale;
        private final int redFromV;
        private final int greenFromU;
        private final int greenFromV;
        private final int blueFromU;

        YuvConversion(String label, boolean bt709, boolean fullRange, int lumaOffset, int lumaScale,
                      int redFromV, int greenFromU, int greenFromV, int blueFromU) {
            this.label = label;
            this.bt709 = bt709;
            this.fullRange = fullRange;
            this.lumaOffset = lumaOffset;
            this.lumaScale = lumaScale;
            this.redFromV = redFromV;
            this.greenFromU = greenFromU;
            this.greenFromV = greenFromV;
            this.blueFromU = blueFromU;
        }

        static YuvConversion of(boolean bt709, boolean fullRange) {
            if (bt709) return fullRange ? BT709_FULL : BT709_LIMITED;
            return fullRange ? BT601_FULL : BT601_LIMITED;
        }

        YuvConversion withRange(boolean fullRange) {
            return of(bt709, fullRange);
        }

        /**
         * Converts one row. Each plane row starts at the first visible sample; {@code chromaPhase}
         * is 1 when the visible row starts on the second luma sample of a chroma pair.
         */
        void convertRow(byte[] luma, int lumaStep, byte[] chromaU, int uStep, byte[] chromaV, int vStep,
                        int chromaPhase, int width, int[] out, int offset) {
            for (int x = 0; x < width; x++) {
                int chroma = (x + chromaPhase) >> 1;
                int y = ((luma[x * lumaStep] & 0xFF) - lumaOffset) * lumaScale + 32768;
                int u = (chromaU[chroma * uStep] & 0xFF) - 128;
                int v = (chromaV[chroma * vStep] & 0xFF) - 128;
                int red = clamp((y + redFromV * v) >> 16);
                int green = clamp((y - greenFromU * u - greenFromV * v) >> 16);
                int blue = clamp((y + blueFromU * u) >> 16);
                out[offset + x] = 0xFF000000 | (red << 16) | (green << 8) | blue;
            }
        }

        private static int clamp(int value) {
            return value < 0 ? 0 : Math.min(value, 255);
        }
    }
}
