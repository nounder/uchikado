package app.uchikado.demo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Halves the demo's screenshots and checks the rendered picker on them. Only java.*: the same class runs on the
 * device, on a Bitmap's pixels or a raw "screencap", and on the host, behind Png and EdgeCheck.
 */
public final class EdgePixels {
    public static final List<String> CHECKS =
            List.of("native", "activity", "change", "home", "reopen", "hover", "rim", "unfold", "anchor", "pull");

    /** Half-size image pixels in 0xFFRRGGBB (or 0xAARRGGBB) row-major order, length == width * height. */
    public record Pixels(int width, int height, int[] rgb) {
        public Pixels {
            if (width <= 0 || height <= 0 || rgb == null || rgb.length != (long) width * height)
                throw new IllegalArgumentException("Expected " + width + "x" + height + " pixels, got "
                        + (rgb == null ? "none" : String.valueOf(rgb.length)));
        }
    }

    private final Function<String, Pixels> loader;
    private final Map<String, Pixels> images = new HashMap<>();   // each screenshot is loaded once per run

    private EdgePixels(Function<String, Pixels> loader) {
        this.loader = loader;
    }

    /**
     * Halves a raw screenshot ("screencap" without -p: a little-endian header of 12 bytes, or 16 since Android 9,
     * then RGBA pixels) into opaque 0xFFRRGGBB pixels, each the rounded average of 2x2.
     */
    public static Pixels downsampleRaw(String label, byte[] rawBytes) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN);
        int w = rawBytes.length >= 16 ? b.getInt(0) : 0, h = rawBytes.length >= 16 ? b.getInt(4) : 0;
        long pixelBytes = (long) w * h * 4;
        long headerBytes = rawBytes.length - pixelBytes;
        if (w <= 0 || w > 16384 || h <= 0 || h > 16384 || headerBytes != 12 && headerBytes != 16)
            throw new IOException("Invalid raw screenshot " + label + " (" + rawBytes.length + " bytes, header w=" + w
                    + " h=" + h + ")");
        int at = (int) headerBytes, halfW = Math.max(1, w / 2), halfH = Math.max(1, h / 2);
        int[] rgb = new int[halfW * halfH];
        if (w < 2 || h < 2) Arrays.fill(rgb, 0xFF000000);   // too small to average: black, as an empty image
        int[] offsets = {0, 4, 4 * w, 4 * w + 4};
        for (int y = 0; y < h / 2; y++)
            for (int x = 0; x < w / 2; x++) {   // each pixel: the average of 2x2 pixels
                int o = at + 8 * (y * w + x), r = 2, g = 2, bl = 2;   // 2: rounds the average
                for (int d : offsets) {
                    r += rawBytes[o + d] & 0xff;
                    g += rawBytes[o + d + 1] & 0xff;
                    bl += rawBytes[o + d + 2] & 0xff;
                }
                rgb[y * halfW + x] = 0xFF000000 | (r / 4) << 16 | (g / 4) << 8 | bl / 4;
            }
        return new Pixels(halfW, halfH, rgb);
    }

    /** Halves full-size 0xAARRGGBB pixels the same way, to the same opaque 0xFFRRGGBB pixels. */
    public static Pixels downsampleArgb(int width, int height, int[] fullArgb) {
        if (width <= 0 || height <= 0 || fullArgb == null || fullArgb.length < (long) width * height)
            throw new IllegalArgumentException("Invalid screenshot pixels (" + (fullArgb == null ? "no"
                    : String.valueOf(fullArgb.length)) + " pixels, w=" + width + " h=" + height + ")");
        int halfW = Math.max(1, width / 2), halfH = Math.max(1, height / 2);
        int[] rgb = new int[halfW * halfH];
        if (width < 2 || height < 2) Arrays.fill(rgb, 0xFF000000);
        int[] offsets = {0, 1, width, width + 1};
        for (int y = 0; y < height / 2; y++)
            for (int x = 0; x < width / 2; x++) {
                int o = 2 * (y * width + x), r = 2, g = 2, bl = 2;
                for (int d : offsets) {
                    int p = fullArgb[o + d];
                    r += p >> 16 & 0xff;
                    g += p >> 8 & 0xff;
                    bl += p & 0xff;
                }
                rgb[y * halfW + x] = 0xFF000000 | (r / 4) << 16 | (g / 4) << 8 | bl / 4;
            }
        return new Pixels(halfW, halfH, rgb);
    }

    /**
     * Runs the named checks ("all": every one). loader.apply(name) returns the half-size pixels of edge-name.png,
     * or throws UncheckedIOException if there are none. Throws one AssertionError listing each failure.
     */
    public static void run(Function<String, Pixels> loader, String... checks) {
        List<String> names = new ArrayList<>();
        for (String check : checks) {
            if (check.equals("all")) names.addAll(CHECKS);
            else if (CHECKS.contains(check)) names.add(check);
            else throw new IllegalArgumentException("Unknown check " + check + ": expected all or one of " + CHECKS);
        }
        EdgePixels run = new EdgePixels(loader);
        List<String> failures = new ArrayList<>();
        for (String name : names)
            try {
                run.check(name);
            } catch (AssertionError | UncheckedIOException e) {   // a missing screenshot fails its own check only
                failures.add(name + ": " + (e instanceof UncheckedIOException u && u.getCause() != null
                        ? u.getCause().getMessage() : e.getMessage()));
            }
        if (!failures.isEmpty()) throw new AssertionError(String.join("\n", failures));
    }

    private Pixels image(String name) {
        Pixels image = images.get(name);
        if (image == null) {
            image = loader.apply(name);
            if (image == null) throw new UncheckedIOException(new IOException("Missing screenshot edge-" + name + ".png"));
            images.put(name, image);
        }
        return image;
    }

    static int green(Pixels image, int x, int y) {
        if (x < 0 || y < 0 || x >= image.width() || y >= image.height())
            throw new AssertionError("Pixel " + x + ", " + y + " is outside the " + image.width() + "x"
                    + image.height() + " screenshot");
        return image.rgb()[y * image.width() + x] >> 8 & 255;
    }

    // Sharp details produce a large change between adjacent pixels, even under a dark tint.
    static int contrast(Pixels image, int cx, int cy) {
        return contrast(image, cx, cy, 20);
    }

    // The part of the square that lies on the image is measured. None of it there is a failure, not a contrast of 0.
    static int contrast(Pixels image, int cx, int cy, int radius) {
        int w = image.width();
        int left = Math.max(0, cx - radius), right = Math.min(w - 2, cx + radius);
        int top = Math.max(0, cy - radius), bottom = Math.min(image.height() - 2, cy + radius);
        if (left > right || top > bottom)
            throw new AssertionError("Area " + cx + ", " + cy + " ±" + radius + " is outside the " + w + "x"
                    + image.height() + " screenshot");
        int[] rgb = image.rgb();
        int peak = 0;
        for (int y = top; y <= bottom; y++)
            for (int x = left; x <= right; x++) {
                int a = rgb[y * w + x] >> 8 & 255;
                int b = rgb[(y + 1) * w + x + 1] >> 8 & 255;
                peak = Math.max(peak, Math.abs(a - b));
            }
        return peak;
    }

    static void checkLift(String name, Pixels image, int slotX, int slotY, int thumbX) {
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
    static int clockInset(Pixels image) {
        int x = 0;
        while (x < 100 && green(image, x, 500) > 40) x++;
        return x;
    }

    // Rightmost bright pixel of the Settings heading, clear of Clock on the left.
    static int headingX(String name, Pixels image) {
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

    private void check(String name) {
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
                Pixels first = image("tint"), again = image("reopen");
                int a = green(first, 495, 280), b = green(again, 495, 280);
                int firstContrast = contrast(first, 497, 96), againContrast = contrast(again, 497, 96);
                if (Math.abs(a - b) > 5 || Math.abs(againContrast - firstContrast) > 5)
                    throw new AssertionError("Tint changed on immediate reopen: green at 495, 280 first " + a
                            + " → again " + b + ", contrast at 497, 96 first " + firstContrast + " → again "
                            + againContrast + " (expected both within 5)");
            }
            case "hover" -> {
                // On Clock the background at each cell is plain. Even a faint copy has sharp edges.
                Pixels lower = image("lower"), picker = image("picker");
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
                Pixels upper = image("top-rim"), lower = image("bottom-rim");
                int upperArrow = contrast(upper, 493, 157, 10), upperApp = contrast(upper, 493, 251);
                int lowerArrow = contrast(lower, 493, 889, 10), lowerApp = contrast(lower, 493, 795);
                if (upperArrow < 60 || upperApp < 60 || lowerArrow < 60 || lowerApp < 60)
                    throw new AssertionError("Missing picker at the upper or lower edge: contrast upperArrow "
                            + upperArrow + ", upperApp " + upperApp + ", lowerArrow " + lowerArrow + ", lowerApp "
                            + lowerApp + " (expected all ≥ 60)");
            }
            case "unfold" -> {
                Pixels unfolded = image("unfolded");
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
                Pixels peek = image("peek"), pull = image("pull");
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
