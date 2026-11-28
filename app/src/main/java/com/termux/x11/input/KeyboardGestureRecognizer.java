package com.termux.x11.input;

/**
 * Recognises the keyboard gesture: a brief tap with {@link #REQUIRED_POINTERS} fingers that neither
 * travels nor turns into a press.
 *
 * Pure and free of Android classes on purpose. {@link TouchInputHandler} adapts a stream of
 * {@code MotionEvent}s to the calls below, and the JVM tests drive the same calls with fabricated
 * times and coordinates — the timing rule (how many fingers, how long, how far) lives here and not
 * inline in {@code onTouchEvent}, so it can be tested without a device.
 *
 * The result depends on the caller's reading of the soft keyboard at the moment the gesture ends:
 * a recognised tap asks for the keyboard to be summoned when it is down, and dismissed when it is
 * up. The class never decides "toggle", so a stale reading can only repeat the current state.
 */
public final class KeyboardGestureRecognizer {
    /**
     * Fingers that make the gesture. Four is the only count this fork's touch handling does not
     * claim: {@code mouseButtonFromPointerCount} maps one, two and three fingers to left, right and
     * middle click and returns {@code BUTTON_UNDEFINED} from four upwards, and {@code onScroll}
     * stops moving the cursor at three or more.
     */
    public static final int REQUIRED_POINTERS = 4;

    /** What a finished gesture asks for. */
    public enum Result { NONE, SUMMON, DISMISS }

    /** How far, in pixels, the first finger may wander before the gesture is no longer a tap. */
    private final float travelSlopPx;

    /** How long, in milliseconds, the tap may take from the first finger down to the last one up. */
    private final long maxDurationMs;

    private boolean tracking;
    private boolean rejected;
    private int pointerCount;
    private long downTimeMs;
    private float downX;
    private float downY;
    private float travelPx;

    /**
     * @param travelSlopPx  the movement allowance; the handler passes twice Android's scaled touch
     *                      slop, because four fingers wobble more than one
     * @param maxDurationMs the press cutoff; the handler passes Android's long-press timeout, so a
     *                      gesture that Android would call a long press is never this tap
     */
    public KeyboardGestureRecognizer(float travelSlopPx, long maxDurationMs) {
        this.travelSlopPx = travelSlopPx;
        this.maxDurationMs = maxDurationMs;
    }

    /** Forgets any gesture in progress. */
    public void reset() {
        tracking = false;
        rejected = false;
        pointerCount = 0;
        travelPx = 0;
    }

    /** The first finger landed. */
    public void onDown(long eventTimeMs, float x, float y) {
        reset();
        tracking = true;
        pointerCount = 1;
        downTimeMs = eventTimeMs;
        downX = x;
        downY = y;
    }

    /** Another finger landed while the first is still down. */
    public void onPointerDown() {
        if (!tracking)
            return;

        pointerCount++;
        if (pointerCount > REQUIRED_POINTERS)
            rejected = true;
    }

    /**
     * A finger moved: the gesture survives only while the first finger stays inside the travel
     * allowance. The caller reports the first finger by pointer id, so a finger lifting and the
     * indices shifting underneath cannot read as travel.
     */
    public void onMove(float x, float y) {
        if (!tracking)
            return;

        float dx = x - downX;
        float dy = y - downY;
        travelPx = Math.max(travelPx, (float) Math.hypot(dx, dy));
        if (travelPx > travelSlopPx)
            rejected = true;
    }

    /**
     * A finger left the screen. Only the last one resolves the gesture.
     *
     * @param eventTimeMs       the event's timestamp
     * @param remainingPointers fingers still down after this one lifted
     * @param imeVisible        whether the soft keyboard is up now
     * @return {@link Result#SUMMON} or {@link Result#DISMISS} when the tap was recognised,
     *         {@link Result#NONE} otherwise
     */
    public Result onPointerUp(long eventTimeMs, int remainingPointers, boolean imeVisible) {
        if (!tracking)
            return Result.NONE;

        if (remainingPointers > 0)
            return Result.NONE;

        boolean tapped = !rejected
                && pointerCount == REQUIRED_POINTERS
                && eventTimeMs - downTimeMs <= maxDurationMs;
        reset();

        if (!tapped)
            return Result.NONE;

        return imeVisible ? Result.DISMISS : Result.SUMMON;
    }

    /** The gesture was interrupted (a cancel, or the screen losing the touch stream). */
    public void onCancel() {
        reset();
    }
}
