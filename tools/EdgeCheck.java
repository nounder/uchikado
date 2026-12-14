import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.imageio.ImageIO;

/** Check the rendered picker on the demo's 540 × 1046 cover screenshots. */
class EdgeCheck {
    // Sharp details produce a large change between adjacent pixels, even under a dark tint.
    static int contrast(BufferedImage image, int cx, int cy) {
        return contrast(image, cx, cy, 20);
    }

    static int contrast(BufferedImage image, int cx, int cy, int radius) {
        int peak = 0;
        for (int y = cy - radius; y <= cy + radius; y++)
            for (int x = cx - radius; x <= cx + radius; x++) {
                int a = image.getRGB(x, y) >> 8 & 255;
                int b = image.getRGB(x + 1, y + 1) >> 8 & 255;
                peak = Math.max(peak, Math.abs(a - b));
            }
        return peak;
    }

    static void checkLift(BufferedImage image, int slotX, int slotY, int thumbX) {
        // At half the emulator's 420 dpi, 48 dp is 63 px on each axis.
        // Check the lifted icon's outline and the exposed bottom edge of its original slot.
        int x = thumbX - 63, y = slotY - 63;
        if (contrast(image, x + 45, y, 4) < 35 || contrast(image, x, y + 45, 4) < 35
                || contrast(image, slotX, slotY + 27, 9) > 8)
            throw new AssertionError("Expected one lifted icon at slot " + slotX + ", " + slotY);
    }

    // Clock's left edge moves inward as the system reveals the destination.
    static int clockInset(BufferedImage image) {
        int x = 0;
        while (x < 100 && (image.getRGB(x, 500) >> 8 & 255) > 40) x++;
        return x;
    }

    // Leftmost bright pixel of Clock's Settings heading, skipping the underlying app.
    static int headingX(BufferedImage image) {
        for (int x = 28; x < 100; x++)
            for (int y = 190; y < 285; y++)
                if ((image.getRGB(x, y) >> 8 & 255) > 145) return x;
        throw new AssertionError("Missing Settings heading");
    }

    public static void main(String[] args) throws IOException {
        String path = args[0] + "/edge-";
        if (args[1].equals("native")) {
            int near = clockInset(ImageIO.read(new File(path + "near.png")));
            int far = clockInset(ImageIO.read(new File(path + "far.png")));
            if (near < 5 || far < near + 10 || far >= 100)
                throw new AssertionError("Clock inset " + near + " → " + far);
        } else if (args[1].equals("activity")) {
            int near = headingX(ImageIO.read(new File(path + "settings-near.png")));
            int far = headingX(ImageIO.read(new File(path + "settings-far.png")));
            int restored = headingX(ImageIO.read(new File(path + "settings-restored.png")));
            if (far < near + 5 || near < restored + 5 || Math.abs(restored - 32) > 3)
                throw new AssertionError("Settings heading " + near + " → " + far + " → " + restored);
        } else if (args[1].equals("change")) {
            int enabled = contrast(ImageIO.read(new File(path + "enabled.png")), 497, 96);
            int disabled = contrast(ImageIO.read(new File(path + "disabled.png")), 497, 96);
            if (enabled > 15 || disabled < enabled + 12)
                throw new AssertionError("System blur change " + enabled + " → " + disabled);
        } else if (args[1].equals("home")) {
            // The wallpaper remains sharp behind the first Home icon. Look for a large drop in contrast.
            int sharp = contrast(ImageIO.read(new File(path + "home-sharp.png")), 54, 119, 46);
            int blurred = contrast(ImageIO.read(new File(path + "home-blur.png")), 54, 119, 46);
            int clear = contrast(ImageIO.read(new File(path + "home-clear.png")), 54, 119, 46);
            if (sharp < 60 || blurred > sharp / 5 || Math.abs(clear - sharp) > 5)
                throw new AssertionError("Home icon contrast " + sharp + " → " + blurred + " → " + clear);
        } else if (args[1].equals("reopen")) {
            BufferedImage first = ImageIO.read(new File(path + "tint.png"));
            BufferedImage again = ImageIO.read(new File(path + "reopen.png"));
            int a = first.getRGB(495, 280) >> 8 & 255, b = again.getRGB(495, 280) >> 8 & 255;
            if (Math.abs(a - b) > 5 || Math.abs(contrast(again, 497, 96) - contrast(first, 497, 96)) > 5)
                throw new AssertionError("Tint changed on immediate reopen");
        } else if (args[1].equals("hover")) {
            // On Clock the background at each cell is plain. Even a faint copy has sharp edges.
            BufferedImage recent = ImageIO.read(new File(path + "recent.png"));
            BufferedImage lower = ImageIO.read(new File(path + "lower.png"));
            BufferedImage picker = ImageIO.read(new File(path + "picker.png"));
            checkLift(recent, 493, 429, 530);
            checkLift(lower, 346, 691, 346);
            checkLift(picker, 272, 618, 272);
            if (contrast(lower, 493, 429) < 40 || contrast(picker, 346, 691) < 40)
                throw new AssertionError("Previous icon did not return to its cell");
        } else if (args[1].equals("rim")) {
            // From the last column of pixels, verify the arrow and an app on the side with room.
            BufferedImage upper = ImageIO.read(new File(path + "top-rim.png"));
            BufferedImage lower = ImageIO.read(new File(path + "bottom-rim.png"));
            if (contrast(upper, 493, 157, 10) < 60 || contrast(upper, 493, 251) < 60
                    || contrast(lower, 493, 889, 10) < 60 || contrast(lower, 493, 795) < 60)
                throw new AssertionError("Missing picker at the upper or lower edge");
        } else if (args[1].equals("anchor")) {
            // All three gestures end at y=523, but the second starts 49 pixels higher.
            if (contrast(ImageIO.read(new File(path + "peek.png")), 493, 523, 10) < 60
                    || contrast(ImageIO.read(new File(path + "pull.png")), 493, 474, 10) < 60
                    || contrast(ImageIO.read(new File(path + "home.png")), 493, 523, 10) < 60)
                throw new AssertionError("Navigation indicator left the swipe origin");
        } else if (args[1].equals("pull")) {
            // Both Calendar's menu on the left and the account icon on the right lose detail.
            BufferedImage peek = ImageIO.read(new File(path + "peek.png"));
            BufferedImage pull = ImageIO.read(new File(path + "pull.png"));
            int left = contrast(pull, 42, 96), right = contrast(pull, 497, 96);
            if (left > 20 || right > 15 || contrast(peek, 42, 96) < 60 || contrast(peek, 497, 96) < 60)
                throw new AssertionError("Calendar contrast, left " + left + ", right " + right);
        } else {
            // The plus inside Clock's add button comes back into focus during predictive Back.
            int open = contrast(ImageIO.read(new File(path + "tap.png")), 270, 826);
            int partial = contrast(ImageIO.read(new File(path + "dismiss.png")), 270, 826);
            int restored = contrast(ImageIO.read(new File(path + "restored.png")), 270, 826);
            if (partial < open + 20 || Math.abs(restored - open) > 5)
                throw new AssertionError("Clock contrast " + open + " → " + partial + " → " + restored);
        }
    }
}
