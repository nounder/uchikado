import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * Check the rendered picker on the demo's half-size screenshots.
 *   java tools/EdgeCheck.java demo rim native hover
 *   java tools/EdgeCheck.java demo all
 */
public final class EdgeCheck {
    public static final List<String> CHECKS =
            List.of("native", "activity", "change", "home", "reopen", "hover", "rim", "unfold", "anchor", "pull");

    private final Path dir;
    private final Map<String, BufferedImage> images = new HashMap<>();   // each PNG is decoded once per run

    private EdgeCheck(Path dir) {
        this.dir = dir;
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("usage: java tools/EdgeCheck.java DIR all|" + String.join("|", CHECKS) + "...");
            System.exit(2);
        }
        run(Path.of(args[0]), List.of(args).subList(1, args.length).toArray(String[]::new));
    }

    /** Runs the named checks ("all": every one) on dir/edge-*.png. Throws one AssertionError listing each failure. */
    public static void run(Path dir, String... checks) {
        List<String> names = new ArrayList<>();
        for (String check : checks) {
            if (check.equals("all")) names.addAll(CHECKS);
            else if (CHECKS.contains(check)) names.add(check);
            else throw new IllegalArgumentException("Unknown check " + check + ": expected all or one of " + CHECKS);
        }
        EdgeCheck run = new EdgeCheck(dir);
        List<String> failures = new ArrayList<>();
        for (String name : names)
            try {
                run.check(name);
            } catch (AssertionError | IOException e) {   // a missing screenshot fails its own check only
                failures.add(name + ": " + e.getMessage());
            }
        if (!failures.isEmpty()) throw new AssertionError(String.join("\n", failures));
    }

    private BufferedImage image(String name) throws IOException {
        BufferedImage image = images.get(name);
        if (image == null) {
            Path file = dir.resolve("edge-" + name + ".png");
            if (!Files.isRegularFile(file)) throw new IOException("Missing screenshot " + file);
            image = ImageIO.read(file.toFile());
            if (image == null) throw new IOException("Not an image: " + file);
            images.put(name, image);
        }
        return image;
    }

    static int green(BufferedImage image, int x, int y) {
        if (x < 0 || y < 0 || x >= image.getWidth() || y >= image.getHeight())
            throw new AssertionError("Pixel " + x + ", " + y + " is outside the " + image.getWidth() + "x"
                    + image.getHeight() + " screenshot");
        return image.getRGB(x, y) >> 8 & 255;
    }

    // Sharp details produce a large change between adjacent pixels, even under a dark tint.
    static int contrast(BufferedImage image, int cx, int cy) {
        return contrast(image, cx, cy, 20);
    }

    // The part of the square that lies on the image is measured. None of it there is a failure, not a contrast of 0.
    static int contrast(BufferedImage image, int cx, int cy, int radius) {
        int left = Math.max(0, cx - radius), right = Math.min(image.getWidth() - 2, cx + radius);
        int top = Math.max(0, cy - radius), bottom = Math.min(image.getHeight() - 2, cy + radius);
        if (left > right || top > bottom)
            throw new AssertionError("Area " + cx + ", " + cy + " ±" + radius + " is outside the " + image.getWidth()
                    + "x" + image.getHeight() + " screenshot");
        int peak = 0;
        for (int y = top; y <= bottom; y++)
            for (int x = left; x <= right; x++) {
                int a = image.getRGB(x, y) >> 8 & 255;
                int b = image.getRGB(x + 1, y + 1) >> 8 & 255;
                peak = Math.max(peak, Math.abs(a - b));
            }
        return peak;
    }

    static void checkLift(String name, BufferedImage image, int slotX, int slotY, int thumbX) {
        // At half the emulator's 420 dpi, 48 dp is 63 px on each axis.
        // Check the lifted icon's outline and the exposed bottom edge of its original slot.
        int x = thumbX - 63, y = slotY - 63;
        int rightOutline = contrast(image, x + 45, y, 4), bottomOutline = contrast(image, x, y + 45, 4);
        int emptySlot = contrast(image, slotX, slotY + 27, 9);
        if (rightOutline < 35 || bottomOutline < 35 || emptySlot > 8)
            throw new AssertionError("Expected one lifted icon at slot " + slotX + ", " + slotY + " in edge-" + name
                    + ".png: contrast rightOutline " + rightOutline + " (expected ≥ 35), bottomOutline "
                    + bottomOutline + " (expected ≥ 35), emptySlot " + emptySlot + " (expected ≤ 8)");
    }

    // Clock's left edge moves inward as the system reveals the destination.
    static int clockInset(BufferedImage image) {
        int x = 0;
        while (x < 100 && green(image, x, 500) > 40) x++;
        return x;
    }

    // Rightmost bright pixel of the Settings heading, clear of Clock on the left.
    static int headingX(String name, BufferedImage image) {
        int brightest = 0;
        for (int x = 260; x > 160; x--)
            for (int y = 190; y < 285; y++) {
                int green = green(image, x, y);
                if (green > 145) return x;
                brightest = Math.max(brightest, green);
            }
        throw new AssertionError("Missing Settings heading in edge-" + name + ".png: brightest green " + brightest
                + " at x 161..260, y 190..284 (expected > 145)");
    }

    private void check(String name) throws IOException {
        switch (name) {
            case "native" -> {
                int near = clockInset(image("near")), far = clockInset(image("far"));
                if (near < 5 || far < near + 10 || far >= 100)
                    throw new AssertionError("Clock inset near " + near + " → far " + far
                            + " (expected near ≥ 5, far ≥ near + 10, far < 100)");
            }
            case "activity" -> {
                int near = headingX("settings-near", image("settings-near"));
                int far = headingX("settings-far", image("settings-far"));
                int restored = headingX("settings-restored", image("settings-restored"));
                if (far < near + 5 || near < restored + 5 || Math.abs(restored - 201) > 3)
                    throw new AssertionError("Settings heading x near " + near + " → far " + far + " → restored "
                            + restored + " (expected far ≥ near + 5, near ≥ restored + 5, restored 198..204)");
            }
            case "change" -> {
                int enabled = contrast(image("enabled"), 497, 96), disabled = contrast(image("disabled"), 497, 96);
                if (enabled > 15 || disabled < enabled + 12)
                    throw new AssertionError("System blur change, contrast enabled " + enabled + " → disabled "
                            + disabled + " (expected enabled ≤ 15, disabled ≥ enabled + 12)");
            }
            case "home" -> {
                // The wallpaper remains sharp behind the first Home icon. Look for a large drop in contrast.
                int sharp = contrast(image("home-sharp"), 54, 119, 46);
                int blurred = contrast(image("home-blur"), 54, 119, 46);
                int clear = contrast(image("home-clear"), 54, 119, 46);
                if (sharp < 60 || blurred > sharp / 5 || Math.abs(clear - sharp) > 5)
                    throw new AssertionError("Home icon contrast sharp " + sharp + " → blurred " + blurred
                            + " → clear " + clear + " (expected sharp ≥ 60, blurred ≤ sharp / 5 = " + sharp / 5
                            + ", clear within 5 of sharp)");
            }
            case "reopen" -> {
                BufferedImage first = image("tint"), again = image("reopen");
                int a = green(first, 495, 280), b = green(again, 495, 280);
                int firstContrast = contrast(first, 497, 96), againContrast = contrast(again, 497, 96);
                if (Math.abs(a - b) > 5 || Math.abs(againContrast - firstContrast) > 5)
                    throw new AssertionError("Tint changed on immediate reopen: green at 495, 280 first " + a
                            + " → again " + b + ", contrast at 497, 96 first " + firstContrast + " → again "
                            + againContrast + " (expected both within 5)");
            }
            case "hover" -> {
                // On Clock the background at each cell is plain. Even a faint copy has sharp edges.
                BufferedImage lower = image("lower"), picker = image("picker");
                checkLift("recent", image("recent"), 493, 429, 530);
                checkLift("lower", lower, 346, 691, 346);
                checkLift("picker", picker, 272, 618, 272);
                int recentSlot = contrast(lower, 493, 429), lowerSlot = contrast(picker, 346, 691);
                if (recentSlot < 40 || lowerSlot < 40)
                    throw new AssertionError("Previous icon did not return to its cell: contrast at 493, 429 in"
                            + " edge-lower.png " + recentSlot + ", at 346, 691 in edge-picker.png " + lowerSlot
                            + " (expected both ≥ 40)");
            }
            case "rim" -> {
                // From the last column of pixels, verify the arrow and an app on the side with room.
                BufferedImage upper = image("top-rim"), lower = image("bottom-rim");
                int upperArrow = contrast(upper, 493, 157, 10), upperApp = contrast(upper, 493, 251);
                int lowerArrow = contrast(lower, 493, 889, 10), lowerApp = contrast(lower, 493, 795);
                if (upperArrow < 60 || upperApp < 60 || lowerArrow < 60 || lowerApp < 60)
                    throw new AssertionError("Missing picker at the upper or lower edge: contrast upperArrow "
                            + upperArrow + ", upperApp " + upperApp + ", lowerArrow " + lowerArrow + ", lowerApp "
                            + lowerApp + " (expected all ≥ 60)");
            }
            case "unfold" -> {
                BufferedImage unfolded = image("unfolded");
                int rightEdge = contrast(unfolded, 983, 417), coverSpot = contrast(unfolded, 419, 461);
                if (rightEdge < 60 || coverSpot > 15)
                    throw new AssertionError("Clock did not move from the cover to the inner display's right edge:"
                            + " contrast at 983, 417 " + rightEdge + " (expected ≥ 60), at 419, 461 " + coverSpot
                            + " (expected ≤ 15)");
            }
            case "anchor" -> {
                // All three gestures end at y=523, but the second starts 49 pixels higher.
                int peek = contrast(image("peek"), 493, 523, 10), pull = contrast(image("pull"), 493, 474, 10);
                int home = contrast(image("home"), 493, 523, 10);
                if (peek < 60 || pull < 60 || home < 60)
                    throw new AssertionError("Navigation indicator left the swipe origin: contrast peek " + peek
                            + " at 493, 523, pull " + pull + " at 493, 474, home " + home
                            + " at 493, 523 (expected all ≥ 60)");
            }
            case "pull" -> {
                // Both Calendar's menu on the left and the account icon on the right lose detail.
                BufferedImage peek = image("peek"), pull = image("pull");
                int left = contrast(pull, 42, 96), right = contrast(pull, 497, 96);
                int peekLeft = contrast(peek, 42, 96), peekRight = contrast(peek, 497, 96);
                if (left > 20 || right > 15 || peekLeft < 60 || peekRight < 60)
                    throw new AssertionError("Calendar contrast pulled, left " + left + " (expected ≤ 20), right "
                            + right + " (expected ≤ 15); at the short pull, left " + peekLeft + ", right " + peekRight
                            + " (expected both ≥ 60)");
            }
            default -> throw new IllegalArgumentException(name);
        }
    }
}
