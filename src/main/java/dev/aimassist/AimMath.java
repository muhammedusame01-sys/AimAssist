package dev.aimassist;

/**
 * Pure math for the assist (no Minecraft dependencies, so it can be unit-tested).
 *
 * Core rule: the assist is a fraction of the player's OWN mouse movement that points
 * toward the target. No mouse movement => no assist. Movement away => no assist.
 */
public final class AimMath {
	private AimMath() {}

	/** User steps larger than this (degrees per event) are clamped for the assist calc (spike protection). */
	public static final double MAX_USER_STEP = 15.0;
	/** Never close more than this share of the remaining gap in one event (no snapping, no overshoot). */
	public static final double MAX_GAP_SHARE = 0.5;
	/** Below this many degrees of mouse movement the assist stays off. */
	public static final double MIN_USER_STEP = 0.005;

	public static double clamp(double v, double lo, double hi) { return v < lo ? lo : Math.min(v, hi); }

	public static double smoothstep(double a, double b, double x) {
		if (b <= a) return x >= b ? 1 : 0;
		double t = clamp((x - a) / (b - a), 0, 1);
		return t * t * (3 - 2 * t);
	}

	/**
	 * @param uYaw,uPitch   player's own mouse rotation this event (degrees)
	 * @param eYaw,ePitch   remaining angular error to the aim point (degrees, target - current)
	 * @param strength      max share of the user's movement that can be added (0..0.6)
	 * @param fovHalf       half of the assist cone (degrees)
	 * @param vertical      weight for the pitch axis (0..1)
	 * @param engage        0..1 ramp used after a target change
	 * @param gapShare      max share of the remaining gap closed per event (capped at MAX_GAP_SHARE); derived from speed
	 * @param out           out[0] = extra yaw, out[1] = extra pitch (degrees)
	 */
	public static void pull(double uYaw, double uPitch, double eYaw, double ePitch,
							double strength, double fovHalf, double vertical, double engage, double gapShare, double[] out) {
		out[0] = 0; out[1] = 0;

		double uMag = Math.hypot(uYaw, uPitch);
		if (uMag < MIN_USER_STEP) return;                    // no mouse input => nothing happens
		double eMag = Math.hypot(eYaw, ePitch);
		if (eMag < 1e-4) return;

		double ex = eYaw / eMag, ey = ePitch / eMag;
		double along = uYaw * ex + uPitch * ey;              // user's motion toward the target
		if (along <= 0) return;                              // moving away / sideways-away => no assist

		double cos = along / uMag;
		double align = smoothstep(0.35, 0.85, cos);          // must be heading toward the target
		double prox = smoothstep(0.25, 2.0, eMag)            // fades out near the center (no jitter)
					* (1.0 - smoothstep(fovHalf * 0.6, fovHalf, eMag)); // fades out at the cone edge

		double alongCapped = Math.min(along, MAX_USER_STEP);
		double amount = alongCapped * strength * align * prox * engage;
		amount = Math.min(amount, eMag * clamp(gapShare, 0.05, MAX_GAP_SHARE));     // never overshoot / snap
		if (amount <= 0) return;

		out[0] = ex * amount;
		out[1] = ey * amount * vertical;
	}
}
