import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import javax.imageio.ImageIO;

/**
 * Turns raw screenshots ("adb exec-out screencap", without -p) into half-size PNGs, all at once, and deletes the raw
 * files. The emulator takes about 2 s to encode a PNG itself, in the middle of the demo; a raw screenshot, 0.25 s.
 *   java tools/Png.java demo/*.raw
 */
public class Png {
    public static void main(String[] files) {
        System.setProperty("java.awt.headless", "true");   // no Dock icon on macOS
        Arrays.stream(files).parallel().forEach(Png::convert);
    }

    static void convert(String file) {
        try {
            ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(Path.of(file))).order(ByteOrder.LITTLE_ENDIAN);
            int w = b.getInt(0), h = b.getInt(4), at = b.capacity() - w * h * 4;   // RGBA pixels after a short header
            BufferedImage half = new BufferedImage(w / 2, h / 2, BufferedImage.TYPE_INT_RGB);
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
            ImageIO.write(half, "png", new File(file.replaceAll("\\.raw$", ".png")));
            Files.delete(Path.of(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
