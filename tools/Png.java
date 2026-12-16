import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.stream.Stream;
import javax.imageio.ImageIO;

/**
 * Turns raw screenshots ("adb exec-out screencap", without -p) into half-size PNGs, all at once, and deletes the raw
 * files. The emulator takes about 2 s to encode a PNG itself, in the middle of the demo; a raw screenshot, 0.25 s.
 *   java tools/Png.java demo/*.raw
 */
public class Png {
    public static void main(String[] files) {
        System.setProperty("java.awt.headless", "true");   // no Dock icon on macOS
        convertAll(Arrays.stream(files).map(Path::of).toList());
    }

    /** Converts every file, in parallel when java.awt.headless is set: AWT then never needs the main thread. */
    public static void convertAll(Collection<Path> rawFiles) {
        Stream<Path> files = Boolean.getBoolean("java.awt.headless") ? rawFiles.parallelStream() : rawFiles.stream();
        files.forEach(file -> {
            try {
                convert(file);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** Writes the half-size PNG next to rawFile, deletes rawFile and returns the PNG. */
    public static Path convert(Path rawFile) throws IOException {
        byte[] bytes = Files.readAllBytes(rawFile);
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int w = bytes.length >= 16 ? b.getInt(0) : 0, h = bytes.length >= 16 ? b.getInt(4) : 0;
        long pixelBytes = (long) w * h * 4;
        long headerBytes = bytes.length - pixelBytes;   // RGBA pixels after a header of 12 bytes, or 16 since Android 9
        if (w <= 0 || w > 16384 || h <= 0 || h > 16384 || headerBytes != 12 && headerBytes != 16)
            throw new IOException("Invalid raw screenshot " + rawFile + " (" + bytes.length + " bytes, header w=" + w
                    + " h=" + h + ")");
        int at = (int) headerBytes;
        BufferedImage half = new BufferedImage(Math.max(1, w / 2), Math.max(1, h / 2), BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h / 2; y++)
            for (int x = 0; x < w / 2; x++) {   // each pixel: the average of 2x2 pixels
                int o = at + 8 * (y * w + x), r = 2, g = 2, bl = 2;   // 2: rounds the average
                for (int d : new int[] {0, 4, 4 * w, 4 * w + 4}) {
                    r += b.get(o + d) & 0xff;
                    g += b.get(o + d + 1) & 0xff;
                    bl += b.get(o + d + 2) & 0xff;
                }
                half.setRGB(x, y, (r / 4) << 16 | (g / 4) << 8 | bl / 4);
            }
        Path png = rawFile.resolveSibling(rawFile.getFileName().toString().replaceAll("\\.raw$", "") + ".png");
        if (!ImageIO.write(half, "png", png.toFile())) throw new IOException("No PNG writer for " + png);
        Files.delete(rawFile);
        return png;
    }
}
