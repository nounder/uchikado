import app.uchikado.demo.EdgePixels;
import app.uchikado.demo.EdgePixels.Pixels;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;

/**
 * Check the rendered picker on the demo's half-size screenshots. The checks themselves are EdgePixels'.
 *   java -cp build/tools EdgeCheck demo rim native hover
 *   java -cp build/tools EdgeCheck demo all
 */
public final class EdgeCheck {
    public static final List<String> CHECKS = EdgePixels.CHECKS;

    private EdgeCheck() { }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("usage: java -cp build/tools EdgeCheck DIR all|" + String.join("|", CHECKS) + "...");
            System.exit(2);
        }
        run(Path.of(args[0]), List.of(args).subList(1, args.length).toArray(String[]::new));
    }

    /** Runs the named checks ("all": every one) on dir/edge-*.png. Throws one AssertionError listing each failure. */
    public static void run(Path dir, String... checks) {
        EdgePixels.run(name -> {
            try {
                return load(dir.resolve("edge-" + name + ".png"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, checks);
    }

    private static Pixels load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException("Missing screenshot " + file);
        BufferedImage image = ImageIO.read(file.toFile());
        if (image == null) throw new IOException("Not an image: " + file);
        int w = image.getWidth(), h = image.getHeight();
        return new Pixels(w, h, image.getRGB(0, 0, w, h, null, 0, w));
    }
}
