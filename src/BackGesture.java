package app.uchikado;

/**
 * Right-edge Back, while the finger stays in the picker's navigation row. Distances are pixels inward,
 * times are MotionEvent times. Matches Android 16 QPR2 SystemUI's BackPanelController and EdgePanelParams.
 * The threshold timer is checked on movement. A quick release can commit before the arrow has popped out.
 */
final class BackGesture {
    enum State { HIDDEN, ENTRY, ACTIVE, INACTIVE }
    State state = State.HIDDEN;
    final float threshold;
    final int edgeSlop, slop, minVelocity;
    long entered, crossed = -1;
    float delay, distance, direction, advance, activatedAt;

    BackGesture(float density, int edgeSlop, int slop, int minVelocity) {
        threshold = 16 * density;
        this.edgeSlop = edgeSlop;
        this.slop = slop;
        this.minVelocity = minVelocity;
    }

    void reset() {
        state = State.HIDDEN;
        crossed = -1;
        distance = direction = advance = 0;
    }

    void move(float inward, float vertical, long now, float velocity) {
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

    boolean commit(float velocity) {
        return state == State.ACTIVE || (state == State.ENTRY && distance > threshold)
                || (state != State.HIDDEN && direction > 3 * slop && velocity > minVelocity);
    }
}
