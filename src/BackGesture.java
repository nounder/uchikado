package app.uchikado;

/**
 * Right-edge Back, while the finger stays in the picker's navigation row. Distances are pixels inward,
 * times are MotionEvent times. Matches Android 16 QPR2 SystemUI's BackPanelController and EdgePanelParams.
 * The threshold timer is checked on movement, and by a timer for a finger held still (remainingActivationDelay,
 * checkTimer). A quick release can commit before the arrow has popped out.
 */
public final class BackGesture {
    public enum State { HIDDEN, ENTRY, ACTIVE, INACTIVE }
    public State state = State.HIDDEN;
    public final float threshold;
    public final int edgeSlop, slop, minVelocity;
    public long entered, crossed = -1;
    public float delay, distance, direction, advance, activatedAt;

    public BackGesture(float density, int edgeSlop, int slop, int minVelocity) {
        threshold = 16 * density;
        this.edgeSlop = edgeSlop;
        this.slop = slop;
        this.minVelocity = minVelocity;
    }

    public void reset() {
        state = State.HIDDEN;
        crossed = -1;
        distance = direction = advance = 0;
    }

    public void move(float inward, float vertical, long now, float velocity) {
        if (state == State.HIDDEN) {
            if (inward <= edgeSlop) return;
            state = State.ENTRY;
            entered = now;
        }
        float delta = inward - distance;
        distance = inward;
        if (delta != 0) {
            // Measure the reversal from the last turn, even far from the edge.
            direction = direction * delta < 0 ? delta : direction + delta;
            advance = Math.max(-slop, advance + delta);
        }
        boolean horizontal = 2 * inward >= vertical;
        if (state == State.ACTIVE) {
            if (now - entered > 300 && (!horizontal || direction <= -2 * threshold)) {
                state = State.INACTIVE;
                advance = -2 * threshold;
                crossed = -1;
            }
            return;
        }
        boolean retry = state == State.INACTIVE;
        if (inward <= threshold || (retry && (!horizontal || advance < 2 * threshold))) {
            crossed = -1;
        } else if (crossed < 0) {
            crossed = now;
            // SystemUI interpolates from 100 to 10 ms between 500 and 1000 px/s.
            float speed = Math.min(1, Math.max(0, (Math.abs(velocity) - 500) / 500));
            delay = retry ? 160 : 100 - 90 * speed;
        } else if (now - crossed > delay) {
            state = State.ACTIVE;
            activatedAt = inward;
        }
    }

    public boolean commit(float velocity) {
        return state == State.ACTIVE || (state == State.ENTRY && distance > threshold)
                || (state != State.HIDDEN && direction > 3 * slop && velocity > minVelocity);
    }

    /** A finger held still past the threshold sends no more events. How long until checkTimer would activate:
     *  the time to schedule it in, -1 if nothing is pending. */
    public long remainingActivationDelay(long now) {
        if (state == State.ACTIVE || state == State.HIDDEN || crossed < 0) return -1L;
        return Math.max(0L, (long) Math.ceil(delay - (now - crossed)) + 1);
    }

    /** Activates as the next movement would have. True if it just did. */
    public boolean checkTimer(long now) {
        if (state == State.ACTIVE || state == State.HIDDEN || crossed < 0 || now - crossed <= delay) return false;
        state = State.ACTIVE;
        activatedAt = distance;
        return true;
    }
}
