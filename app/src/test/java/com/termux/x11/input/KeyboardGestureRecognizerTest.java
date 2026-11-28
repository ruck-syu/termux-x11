package com.termux.x11.input;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

import com.termux.x11.input.KeyboardGestureRecognizer.Result;

/**
 * The timing rule the four-finger keyboard tap obeys, driven with fabricated timestamps and
 * coordinates: no device, no {@code MotionEvent}, no {@code Looper}.
 */
public class KeyboardGestureRecognizerTest {
    private static final float SLOP_PX = 16f;
    private static final long MAX_DURATION_MS = 500;

    private KeyboardGestureRecognizer recognizer;

    @Before
    public void setUp() {
        recognizer = new KeyboardGestureRecognizer(SLOP_PX, MAX_DURATION_MS);
    }

    /** Puts {@code fingers} fingers on the screen, the first one at 100,100. */
    private void putFingersDown(int fingers) {
        recognizer.onDown(1000, 100, 100);
        for (int i = 1; i < fingers; i++)
            recognizer.onPointerDown();
    }

    /**
     * Drives one complete tap: every finger lifting in reverse order.
     *
     * @return the result of the last finger's lift, which is the only one that can resolve anything
     */
    private Result tap(int fingers, long durationMs, boolean imeVisible) {
        putFingersDown(fingers);

        Result result = Result.NONE;
        for (int remaining = fingers - 1; remaining >= 0; remaining--)
            result = recognizer.onPointerUp(1000 + durationMs, remaining, imeVisible);
        return result;
    }

    @Test
    public void fourFingerTapWithTheKeyboardDownAsksToSummon() {
        assertEquals(Result.SUMMON, tap(4, 200, false));
    }

    @Test
    public void fourFingerTapWithTheKeyboardUpAsksToDismiss() {
        assertEquals(Result.DISMISS, tap(4, 200, true));
    }

    @Test
    public void oneTwoAndThreeFingersBelongToTheClickGestures() {
        assertEquals(Result.NONE, tap(1, 200, false));
        assertEquals(Result.NONE, tap(2, 200, false));
        assertEquals(Result.NONE, tap(3, 200, false));
    }

    @Test
    public void fiveFingersAreNotTheGesture() {
        assertEquals(Result.NONE, tap(5, 200, false));
    }

    @Test
    public void aPressLongerThanTheLimitIsNotTheGesture() {
        assertEquals(Result.NONE, tap(4, MAX_DURATION_MS + 1, false));
    }

    @Test
    public void aTapAtExactlyTheLimitStillCounts() {
        assertEquals(Result.SUMMON, tap(4, MAX_DURATION_MS, false));
    }

    @Test
    public void travelBeyondTheSlopCancelsTheGestureEvenWhenItReturns() {
        putFingersDown(4);

        recognizer.onMove(100 + SLOP_PX + 1, 100);
        recognizer.onMove(100, 100);

        assertEquals(Result.NONE, recognizer.onPointerUp(1100, 0, false));
    }

    @Test
    public void aSwipeStaysCancelledWhenAFingerLiftsBeforeTheRest() {
        putFingersDown(4);

        recognizer.onMove(100, 100 + SLOP_PX + 1);
        assertEquals(Result.NONE, recognizer.onPointerUp(1050, 3, false));
        assertEquals(Result.NONE, recognizer.onPointerUp(1060, 2, false));
        assertEquals(Result.NONE, recognizer.onPointerUp(1070, 1, false));

        assertEquals(Result.NONE, recognizer.onPointerUp(1100, 0, false));
    }

    @Test
    public void wobbleInsideTheSlopStillCounts() {
        putFingersDown(4);

        recognizer.onMove(100 + SLOP_PX - 1, 100);

        assertEquals(Result.SUMMON, recognizer.onPointerUp(1100, 0, false));
    }

    @Test
    public void onlyTheLastFingerLiftingResolvesTheGesture() {
        putFingersDown(4);

        assertEquals(Result.NONE, recognizer.onPointerUp(1050, 3, false));
        assertEquals(Result.NONE, recognizer.onPointerUp(1075, 2, false));
        assertEquals(Result.NONE, recognizer.onPointerUp(1090, 1, false));
        assertEquals(Result.SUMMON, recognizer.onPointerUp(1100, 0, false));
    }

    @Test
    public void aCancelForgetsTheGesture() {
        putFingersDown(4);

        recognizer.onCancel();

        assertEquals(Result.NONE, recognizer.onPointerUp(1100, 0, false));
    }

    @Test
    public void aLiftWithoutADownResolvesNothing() {
        assertEquals(Result.NONE, recognizer.onPointerUp(1100, 0, false));
    }

    @Test
    public void theNextGestureStartsClean() {
        assertEquals(Result.SUMMON, tap(4, 200, false));

        // The tap's own timestamps and travel must not leak into the next one: this one starts
        // later, stays still, and is still inside the limit measured from its own down event.
        assertEquals(Result.DISMISS, tap(4, 200, true));
    }
}
