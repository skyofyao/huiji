package com.skyofyao.huiji;

/** Regression for a live old camera blocking the new Surface after rotation. */
public final class CameraPreviewStateTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        CameraPreviewState state = new CameraPreviewState();
        Object portraitSurface = new Object(), replacement = new Object();
        check(state.request(1) == null, "session requested without a surface");
        state.observe(portraitSurface, 750, 1000, 0);
        CameraPreviewState.Ticket portrait = state.request(1);
        check(state.markReady(portrait, 1) && state.isReady(1), "portrait session not ready");
        state.observe(portraitSurface, 1400, 750, 1);
        check(!state.isReady(1), "portrait session accepted after landscape resize");
        check(!state.markReady(portrait, 1), "late portrait onConfigured accepted");
        CameraPreviewState.Ticket landscape = state.request(1);
        check(state.markReady(landscape, 1) && state.isReady(1), "landscape session not ready");
        state.observe(portraitSurface, 1400, 750, 3);
        check(!state.isReady(1), "180 degree rotation retained old metering geometry");
        check(!state.markReady(landscape, 1), "stale landscape callback accepted after 180 degree rotation");
        CameraPreviewState.Ticket reverse = state.request(1);
        state.destroyed(portraitSurface);
        check(!state.isReady(1) && state.request(1) == null, "destroyed Surface kept camera ready");
        state.observe(replacement, 1400, 750, 3);
        check(!state.markReady(reverse, 1), "same-size replacement accepted old Surface callback");
        CameraPreviewState.Ticket fresh = state.request(2);
        check(!state.markReady(fresh, 1), "wrong camera generation accepted");
        check(state.markReady(fresh, 2) && state.isReady(2), "replacement Surface did not become usable");
        state.detached();
        check(!state.isReady(2) && !state.markReady(fresh, 2), "closed camera callback resurrected old session");
        check(state.markReady(state.request(3), 3), "reopened camera did not become ready");
        state.destroyed(portraitSurface);
        check(state.isReady(3), "old Surface destruction invalidated new Surface");
        System.out.println("CameraPreviewState: rotation, resize, replaced Surface and stale generation checks passed");
    }
}
