package ch.plum.re7recomp;

/**
 * Night-sprint A2: pure thermal adaptive-cap policy (no Android imports, so
 * it is host-testable with plain javac). Re7Activity feeds it
 * PowerManager thermal-status values (API 29+, which is also minSdk):
 *   0 NONE, 1 LIGHT, 2 MODERATE, 3 SEVERE, 4 CRITICAL, 5 EMERGENCY,
 *   6 SHUTDOWN.
 *
 * Opt-in only (Launcher "Thermal Adaptive Cap", default OFF). When off,
 * the effective cap is always the user's cap and this class only tracks
 * state for telemetry. When on:
 *   status >= SEVERE   -> ceiling 30 fps
 *   status == MODERATE -> ceiling min(userCap, 48) fps
 *   status <= LIGHT    -> ceiling = userCap (no thermal limit)
 * Downgrades apply immediately (heat is already here). Upgrades apply
 * only after the higher ceiling has held continuously for
 * UPGRADE_HOLD_MS, so a status flapping around a threshold cannot make
 * the pacer oscillate every few seconds; Re7Activity re-ticks via a
 * delayed Handler callback while an upgrade is pending, because the
 * system listener only fires on status *changes*.
 *
 * This only ever lowers the live frame-pacer cap (the same
 * nativeSetFpsCap path the quick menu uses). It never raises the cap
 * above what the user picked, and it touches neither resolution nor
 * swapchain nor the seeded game config.
 *
 * Cap 0 is the pacer's "uncapped" sentinel (HP_FPS_LIMIT/W64_FPS_CAP
 * semantics in hp_d3d11.cpp), not a 0 fps cap: clampCap preserves it
 * instead of raising it to the 10 fps floor, and ceilingFor treats an
 * uncapped user as bounded only by the thermal ceiling itself. Any
 * positive cap is clamped to [10, 240], matching hp_set_fps_cap.
 */
final class ThermalPolicy {
    static final int STATUS_NONE = 0;
    static final int STATUS_LIGHT = 1;
    static final int STATUS_MODERATE = 2;
    static final int STATUS_SEVERE = 3;
    static final long UPGRADE_HOLD_MS = 60_000L;

    private final boolean adaptive;
    private int userCap;
    private int status = STATUS_NONE;
    private int effectiveCap;
    private int pendingCeiling = -1;   // higher ceiling waiting out the hold
    private long pendingSinceMs = 0L;

    ThermalPolicy(boolean adaptive, int userCap) {
        this.adaptive = adaptive;
        this.userCap = clampCap(userCap);
        this.effectiveCap = this.userCap;
    }

    static int clampCap(int cap) {
        if (cap <= 0) return 0;          // uncapped sentinel, preserved
        if (cap < 10) return 10;
        if (cap > 240) return 240;
        return cap;
    }

    /** Thermal ceiling for a status; never above the user's own cap
     *  (an uncapped user is bounded by the thermal ceiling alone). */
    static int ceilingFor(int status, int userCap) {
        int user = clampCap(userCap);
        if (status >= STATUS_SEVERE) return user == 0 ? 30 : Math.min(user, 30);
        if (status == STATUS_MODERATE) return user == 0 ? 48 : Math.min(user, 48);
        return user;
    }

    synchronized boolean adaptive() { return adaptive; }
    synchronized int userCap() { return userCap; }
    synchronized int status() { return status; }
    synchronized int effectiveCap() { return effectiveCap; }
    /* 0 = uncapped ranks above every finite cap, so upgrade/downgrade
     * comparisons must not use the raw ints. */
    private static int rank(int cap) { return cap == 0 ? Integer.MAX_VALUE : cap; }

    synchronized boolean upgradePending() {
        return pendingCeiling >= 0 && rank(pendingCeiling) > rank(effectiveCap);
    }

    /**
     * Feed a new thermal status (or re-tick with the same status).
     * Returns the effective cap; compare with the previously applied cap
     * to decide whether to call nativeSetFpsCap.
     */
    synchronized int onStatus(int newStatus, long nowMs) {
        status = newStatus;
        if (!adaptive) {
            effectiveCap = userCap;
            pendingCeiling = -1;
            return effectiveCap;
        }
        int ceiling = ceilingFor(status, userCap);
        if (rank(ceiling) < rank(effectiveCap)) {
            effectiveCap = ceiling;          // downgrade: immediate
            pendingCeiling = -1;
        } else if (rank(ceiling) > rank(effectiveCap)) {
            if (pendingCeiling != ceiling) {
                pendingCeiling = ceiling;    // start the hold clock
                pendingSinceMs = nowMs;
            } else if (nowMs - pendingSinceMs >= UPGRADE_HOLD_MS) {
                effectiveCap = ceiling;      // sustained cool: restore
                pendingCeiling = -1;
            }
        } else {
            pendingCeiling = -1;
        }
        return effectiveCap;
    }

    /**
     * The user changed the cap live (quick menu). An explicit change is
     * honoured immediately, but still bounded by the current thermal
     * ceiling when adaptive mode is on: raising the cap while SEVERE
     * records the new preference without defeating the thermal limit,
     * and the higher cap takes effect once the device cools.
     */
    synchronized int onUserCap(int newUserCap, long nowMs) {
        int oldUser = userCap;
        userCap = clampCap(newUserCap);
        if (!adaptive) {
            effectiveCap = userCap;
            pendingCeiling = -1;
            return effectiveCap;
        }
        int ceiling = ceilingFor(status, userCap);
        if (userCap == 0 && ceiling != 0) {
            /* Explicitly uncapped, but still hot: the thermal ceiling
             * is the effective cap until the device cools (onStatus
             * then restores 0 through the normal upgrade hold). */
            effectiveCap = ceiling;
            pendingCeiling = -1;
        } else if (oldUser == 0 && userCap != 0) {
            effectiveCap = Math.min(userCap, ceiling == 0 ? userCap : ceiling);
            pendingCeiling = -1;
        } else if (userCap > oldUser) {
            effectiveCap = Math.min(userCap, ceiling);
            pendingCeiling = -1;
        } else if (effectiveCap > ceiling) {
            effectiveCap = ceiling;
            pendingCeiling = -1;
        } else if (effectiveCap > userCap) {
            effectiveCap = userCap;
            pendingCeiling = -1;
        }
        /* Re-evaluate a pending upgrade against the new ceiling. */
        return onStatus(status, nowMs);
    }

}
