package com.termux.x11.utils;

import static android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN;
import static android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
import static android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST;

import android.app.Activity;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsAnimationCompat;
import androidx.core.view.WindowInsetsCompat;

import com.termux.x11.MainActivity;
import com.termux.x11.Prefs;

import java.util.List;

/**
 * Keeps the X surface container clear of the soft keyboard, triggering the resize at the
 * <em>start</em> of the IME inset animation rather than waiting for the animation to settle.
 *
 * <p>Background (https://issuetracker.google.com/issues/36911528): a fullscreen immersive window
 * ({@code FLAG_FULLSCREEN}, {@code fitsSystemWindows=false}) is not reliably resized by the
 * platform even under {@code SOFT_INPUT_ADJUST_RESIZE}. Previously this class listened only to
 * {@code OnGlobalLayoutListener} + {@code getWindowVisibleDisplayFrame}, which did not report the
 * new height until Android's ~250-300 ms IME animation finished — leaving the guest monitor refit
 * and shell relayout to run serially after the keyboard had already stopped moving.
 *
 * <p>Now it registers a {@link WindowInsetsAnimationCompat.Callback} paired with
 * {@link ViewCompat#setOnApplyWindowInsetsListener} on the root content view (the parent of
 * {@code LorieView} and the extra-keys bar):
 *
 * <ul>
 *   <li>At animation start ({@code onPrepare} -> end-state {@code onApplyWindowInsets} ->
 *       {@code onStart}), the content view's bottom padding jumps immediately to the animation's
 *       final IME inset. {@code LorieView} re-measures to the resized height, its
 *       {@code SurfaceHolder} fires {@code surfaceChanged} -> {@code sendWindowChange} in frame 0
 *       (halving the <em>resized</em> height on the half-resolution path), and the extra-keys bar
 *       stays anchored directly above the keyboard.
 *   <li>Per-frame {@code onProgress} ticks are ignored so the X root is never spammed mid-slide.
 *   <li>At {@code onEnd}, any cancelled or retargeted animation reconciles against settled insets.
 *   <li>If an OEM does not animate (or never dispatches {@code Type.ime()} insets), settled
 *       {@code OnApplyWindowInsets} and the historical {@code OnGlobalLayoutListener} visible-frame
 *       check stay wired as fail-open fallbacks.
 * </ul>
 */
public class FullscreenWorkaround {
    private static final String LOG_TAG = "Phoshdroid";

    public static FullscreenWorkaround assistActivity(Activity activity) {
        return new FullscreenWorkaround(activity);
    }

    private final Activity mActivity;
    @Nullable
    private final FrameLayout mRootContent;
    private final ImeResizePolicy.Tracker mTracker = new ImeResizePolicy.Tracker();
    @Nullable
    private WindowInsetsCompat mLastInsets;

    private FullscreenWorkaround(Activity activity) {
        mActivity = activity;
        FrameLayout contentContainer = activity.findViewById(android.R.id.content);
        View child = contentContainer != null ? contentContainer.getChildAt(0) : null;
        mRootContent = (child instanceof FrameLayout) ? (FrameLayout) child : null;
        if (mRootContent == null) {
            return;
        }

        // Legacy settled-inset fallback for OEMs that neither animate nor deliver Type.ime() insets.
        contentContainer.getViewTreeObserver().addOnGlobalLayoutListener(this::possiblyResizeChildOfContent);

        ViewCompat.setOnApplyWindowInsetsListener(mRootContent, (view, insets) -> {
            mLastInsets = insets;
            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(view);
            boolean imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime());
            int dispatchedImeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            int rootImeBottom = rootInsets != null
                    ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    : dispatchedImeBottom;
            int target = mTracker.onApplyWindowInsets(
                    resizeAllowedForInsets(),
                    imeVisible,
                    dispatchedImeBottom,
                    rootImeBottom,
                    containerHeight());
            applyPadding(target, insets);
            return insets;
        });

        // Fail open if a stripped/quirky runtime refuses the animation callback registration:
        // OnApplyWindowInsetsListener and OnGlobalLayoutListener above remain live.
        try {
            ViewCompat.setWindowInsetsAnimationCallback(
                    mRootContent,
                    new WindowInsetsAnimationCompat.Callback(
                            WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                        @Override
                        public void onPrepare(@NonNull WindowInsetsAnimationCompat animation) {
                            if (!ImeResizePolicy.isImeAnimation(
                                    animation.getTypeMask(), WindowInsetsCompat.Type.ime())) {
                                return;
                            }
                            mTracker.onAnimationPrepare();
                        }

                        @NonNull
                        @Override
                        public WindowInsetsAnimationCompat.BoundsCompat onStart(
                                @NonNull WindowInsetsAnimationCompat animation,
                                @NonNull WindowInsetsAnimationCompat.BoundsCompat bounds) {
                            if (!ImeResizePolicy.isImeAnimation(
                                    animation.getTypeMask(), WindowInsetsCompat.Type.ime())) {
                                return bounds;
                            }
                            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(mRootContent);
                            boolean hasRoot = rootInsets != null;
                            boolean rootImeVisible = hasRoot && rootInsets.isVisible(WindowInsetsCompat.Type.ime());
                            int rootImeBottom = hasRoot
                                    ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                                    : 0;
                            int target = mTracker.onAnimationStart(
                                    resizeAllowedForInsets(),
                                    bounds.getLowerBound().bottom,
                                    bounds.getUpperBound().bottom,
                                    hasRoot,
                                    rootImeVisible,
                                    rootImeBottom,
                                    computeAncestorBottomInset(),
                                    containerHeight());
                            applyPadding(target, mLastInsets);
                            return bounds;
                        }

                        @NonNull
                        @Override
                        public WindowInsetsCompat onProgress(
                                @NonNull WindowInsetsCompat insets,
                                @NonNull List<WindowInsetsAnimationCompat> runningAnimations) {
                            // Keep the animation-start target locked; never spam X root resizes per frame.
                            mTracker.onAnimationProgress();
                            return insets;
                        }

                        @Override
                        public void onEnd(@NonNull WindowInsetsAnimationCompat animation) {
                            if (!ImeResizePolicy.isImeAnimation(
                                    animation.getTypeMask(), WindowInsetsCompat.Type.ime())) {
                                return;
                            }
                            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(mRootContent);
                            boolean hasRoot = rootInsets != null;
                            boolean rootImeVisible = hasRoot && rootInsets.isVisible(WindowInsetsCompat.Type.ime());
                            int rootImeBottom = hasRoot
                                    ? rootInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                                    : 0;
                            int target = mTracker.onAnimationEnd(
                                    resizeAllowedForInsets(),
                                    hasRoot,
                                    rootImeVisible,
                                    rootImeBottom,
                                    computeAncestorBottomInset(),
                                    containerHeight());
                            applyPadding(target, mLastInsets);
                        }
                    });
        } catch (Throwable t) {
            Log.w(LOG_TAG, "ime-resize: animation callback unavailable, using settled-inset fallback", t);
        }

        ViewCompat.requestApplyInsets(mRootContent);
    }

    /**
     * Clears transient animation bookkeeping across rotation, fold/unfold or display moves so a
     * cancelled animation whose {@code onEnd} was dropped can never wedge later inset updates.
     */
    public void onConfigurationChanged() {
        mTracker.onConfigurationChanged();
        if (mRootContent != null) {
            ViewCompat.requestApplyInsets(mRootContent);
        }
    }

    private void possiblyResizeChildOfContent() {
        if (mRootContent == null) {
            return;
        }
        boolean resizeAllowed = resizeAllowedForInsets();
        if (!resizeAllowed) {
            int target = mTracker.onLegacyGlobalLayout(false, false, 0, 0, containerHeight());
            applyPadding(target, mLastInsets);
            return;
        }
        if (mTracker.isAnimating() || mTracker.hasObservedImeInsets()) {
            return;
        }
        Prefs p = MainActivity.getPrefs();
        boolean flagFullscreen =
                (mActivity.getWindow().getAttributes().flags & FLAG_FULLSCREEN) == FLAG_FULLSCREEN;
        boolean legacyAllowed = ImeResizePolicy.shouldUseLegacyFallback(
                resizesForKeyboard(),
                p == null || p.Reseed.get(),
                SamsungDexUtils.checkDeXEnabled(mActivity),
                p != null && p.fullscreen.get(),
                flagFullscreen,
                mActivity.hasWindowFocus());
        int rootHeight = mRootContent.getRootView().getHeight();
        int usableHeightNow = computeUsableHeight(mRootContent);
        int target = mTracker.onLegacyGlobalLayout(
                true,
                legacyAllowed,
                rootHeight,
                usableHeightNow,
                containerHeight());
        applyPadding(target, mLastInsets);
    }

    /**
     * Applies the resolved bottom inset as bottom padding on {@link #mRootContent}.
     *
     * <p>Using bottom padding instead of shrinking {@code LayoutParams.height} keeps
     * {@code mRootContent} {@code MATCH_PARENT} across rotations/display moves and keeps its solid
     * black background covering the area behind the rising IME (preventing a light-theme flash),
     * while shrinking {@code R.id.frame} / {@code LorieView} and keeping the bottom-anchored
     * extra-keys bar and summon button seated directly above the keyboard.
     */
    private void applyPadding(int bottomInset, @Nullable WindowInsetsCompat insets) {
        if (mRootContent == null) {
            return;
        }
        Prefs p = MainActivity.getPrefs();
        boolean fullscreen = p == null || p.fullscreen.get();
        int left = 0;
        int top = 0;
        int right = 0;
        int bottom = Math.max(0, bottomInset);
        if (!fullscreen && insets != null) {
            Insets sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            left = sysBars.left;
            top = sysBars.top;
            right = sysBars.right;
            bottom = Math.max(sysBars.bottom, bottom);
        }
        if (mRootContent.getPaddingLeft() == left
                && mRootContent.getPaddingTop() == top
                && mRootContent.getPaddingRight() == right
                && mRootContent.getPaddingBottom() == bottom) {
            return;
        }
        int containerH = containerHeight();
        int surfaceH = ImeResizePolicy.targetSurfaceHeight(containerH, bottom);
        Log.i(LOG_TAG, "ime-resize: bottom=" + bottom
                + " surface=" + surfaceH
                + " container=" + containerH
                + " src=" + mTracker.lastSource().label);
        mRootContent.setPadding(left, top, right, bottom);
    }

    private boolean resizeAllowedForInsets() {
        Prefs p = MainActivity.getPrefs();
        return ImeResizePolicy.shouldResizeForInsets(
                resizesForKeyboard(),
                p == null || p.Reseed.get(),
                SamsungDexUtils.checkDeXEnabled(mActivity));
    }

    private int containerHeight() {
        if (mRootContent == null) {
            return 0;
        }
        int h = mRootContent.getHeight();
        if (h > 0) {
            return h;
        }
        if (mRootContent.getParent() instanceof View) {
            return Math.max(0, ((View) mRootContent.getParent()).getHeight());
        }
        return 0;
    }

    /** Bottom pixels already consumed between {@code DecorView} and {@code android.R.id.content}. */
    private int computeAncestorBottomInset() {
        if (mRootContent == null) {
            return 0;
        }
        View rootView = mRootContent.getRootView();
        View parent = (mRootContent.getParent() instanceof View) ? (View) mRootContent.getParent() : null;
        if (rootView == null || parent == null) {
            return 0;
        }
        int rootHeight = rootView.getHeight();
        int parentHeight = parent.getHeight();
        if (rootHeight <= 0 || parentHeight <= 0) {
            return 0;
        }
        int[] loc = new int[2];
        parent.getLocationInWindow(loc);
        int parentBottom = loc[1] + parentHeight;
        return Math.max(0, rootHeight - parentBottom);
    }

    /**
     * phoshdroid: only a window that asks to be resized for the keyboard may be resized here.
     * MainActivity sets ADJUST_RESIZE, so the surface — and with it the X root, which
     * LorieView derives from its measured size — shrinks for the keyboard and the desktop
     * dodges it instead of hiding behind it. Under any other adjust mode this stays inert.
     */
    private boolean resizesForKeyboard() {
        int adjust = mActivity.getWindow().getAttributes().softInputMode & SOFT_INPUT_MASK_ADJUST;
        return adjust == SOFT_INPUT_ADJUST_RESIZE;
    }

    private int computeUsableHeight(View v) {
        Rect r = new Rect();
        v.getWindowVisibleDisplayFrame(r);
        return (r.bottom - r.top);
    }
}
