package dev.aimassist;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class AimAssistMod implements ClientModInitializer {

	public static class Config {
		public boolean enabled = true;
		public double range = 30;          // 1 .. 30 blocks (hard cap 30)
		public double strength = 0.35;     // 0.05 .. 0.6  (share of YOUR movement that is added)
		public double fov = 60;            // 10 .. 120    (total cone, degrees)
		public double vertical = 0.7;      // 0 .. 1       (pitch assist weight)
		public boolean weaponsOnly = true; // sword / axe / mace / trident in main hand
		public double speed = 5;           // 1 .. 10      (how fast the assist reacts / eases in)
		public String aim = "center";      // head | center | feet
	}

	public static final double MAX_RANGE = 30.0;
	/** Vanilla mouse look: degrees = cursor delta * 0.15 */
	private static final double LOOK_SCALE = 0.15;
	/** How many ticks ahead the aim point is projected (covers interpolation + latency). */
	private static final double LEAD_TICKS = 2.0;
	/** speed 1..10 -> ease-in time after a target change (275 ms .. 50 ms) */
	private static double engageNanos() { return (300 - 25 * cfg.speed) * 1_000_000.0; }
	/** speed 1..10 -> share of the remaining gap closable per event (0.14 .. 0.5) */
	private static double gapShare() { return 0.10 + 0.04 * cfg.speed; }

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("aimassist.json");

	private static Config cfg = new Config();
	private static KeyBinding toggleKey;

	// target velocity tracking (blocks per tick, smoothed)
	private static final Map<UUID, Vec3d> lastPos = new HashMap<>();
	private static final Map<UUID, Vec3d> velocity = new HashMap<>();

	// target stickiness
	private static UUID currentTarget;
	private static long engageStart;
	private static boolean applying;

	// debug (/aimassist debug): shows on the action bar why the assist did or did not act
	private static boolean debug;
	private static long calls;
	private static String reason = "-";
	private static int dbgPlayers, dbgRange, dbgFov, dbgSight, dbgTick;
	private static final double[] pullOut = new double[2];
	private static final double[] errOut = new double[2];

	@Override
	public void onInitializeClient() {
		load();

		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
			"key.aimassist.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G,
			KeyBinding.Category.create(Identifier.of("aimassist", "main"))));

		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			while (toggleKey.wasPressed()) toggle(mc);
			trackVelocities(mc);
			if (debug && mc.player != null && ++dbgTick % 5 == 0) {
				mc.player.sendMessage(Text.literal("AA calls=" + calls + " | " + reason), true);
			}
		});

		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> dispatcher.register(
			ClientCommandManager.literal("aimassist")
				.then(ClientCommandManager.literal("toggle").executes(c -> { toggle(MinecraftClient.getInstance()); return 1; }))
				.then(ClientCommandManager.literal("debug").executes(c -> {
					debug = !debug; calls = 0; reason = "-";
					c.getSource().sendFeedback(Text.literal("AimAssist debug: " + (debug ? "ON" : "OFF")));
					return 1;
				}))
				.then(ClientCommandManager.literal("status").executes(c -> {
					c.getSource().sendFeedback(Text.literal(String.format(
						"AimAssist %s | range %.0f | strength %.2f | speed %.1f | fov %.0f | aim %s | weapons only %s",
						cfg.enabled ? "ON" : "OFF", cfg.range, cfg.strength, cfg.speed, cfg.fov, cfg.aim, cfg.weaponsOnly)));
					return 1;
				}))
				.then(ClientCommandManager.literal("range")
					.then(ClientCommandManager.argument("blocks", DoubleArgumentType.doubleArg(1, MAX_RANGE)).executes(c -> {
						cfg.range = DoubleArgumentType.getDouble(c, "blocks"); save();
						c.getSource().sendFeedback(Text.literal("Range: " + cfg.range));
						return 1;
					})))
				.then(ClientCommandManager.literal("strength")
					.then(ClientCommandManager.argument("value", DoubleArgumentType.doubleArg(0.05, 0.6)).executes(c -> {
						cfg.strength = DoubleArgumentType.getDouble(c, "value"); save();
						c.getSource().sendFeedback(Text.literal("Strength: " + cfg.strength));
						return 1;
					})))
				.then(ClientCommandManager.literal("fov")
					.then(ClientCommandManager.argument("degrees", DoubleArgumentType.doubleArg(10, 120)).executes(c -> {
						cfg.fov = DoubleArgumentType.getDouble(c, "degrees"); save();
						c.getSource().sendFeedback(Text.literal("FOV: " + cfg.fov));
						return 1;
					})))
				.then(ClientCommandManager.literal("speed")
					.then(ClientCommandManager.argument("value", DoubleArgumentType.doubleArg(1, 10)).executes(c -> {
						cfg.speed = DoubleArgumentType.getDouble(c, "value"); save();
						c.getSource().sendFeedback(Text.literal("Speed: " + cfg.speed));
						return 1;
					})))
				.then(ClientCommandManager.literal("aim")
					.then(ClientCommandManager.literal("head").executes(c -> setAim(c.getSource(), "head")))
					.then(ClientCommandManager.literal("center").executes(c -> setAim(c.getSource(), "center")))
					.then(ClientCommandManager.literal("feet").executes(c -> setAim(c.getSource(), "feet"))))
				.then(ClientCommandManager.literal("weapons")
					.then(ClientCommandManager.argument("on", BoolArgumentType.bool()).executes(c -> {
						cfg.weaponsOnly = BoolArgumentType.getBool(c, "on"); save();
						c.getSource().sendFeedback(Text.literal("Weapons only: " + cfg.weaponsOnly));
						return 1;
					})))
		));
	}

	private static int setAim(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource src, String where) {
		cfg.aim = where; save();
		src.sendFeedback(Text.literal("Aim point: " + where));
		return 1;
	}

	private static void toggle(MinecraftClient mc) {
		cfg.enabled = !cfg.enabled;
		save();
		if (mc.player != null) mc.player.sendMessage(Text.literal("Aim Assist: " + (cfg.enabled ? "ON" : "OFF")), true);
	}

	/** Smoothed per-tick velocity of every other player (client side positions are tick-stepped). */
	private static void trackVelocities(MinecraftClient mc) {
		if (mc.world == null || mc.player == null) { lastPos.clear(); velocity.clear(); currentTarget = null; return; }
		Set<UUID> seen = new HashSet<>();
		for (AbstractClientPlayerEntity p : mc.world.getPlayers()) {
			if (p == mc.player) continue;
			UUID id = p.getUuid();
			seen.add(id);
			Vec3d now = new Vec3d(p.getX(), p.getY(), p.getZ());
			Vec3d prev = lastPos.put(id, now);
			if (prev == null) { velocity.put(id, Vec3d.ZERO); continue; }
			Vec3d raw = now.subtract(prev);
			if (raw.length() > 3.0) raw = Vec3d.ZERO; // teleport
			Vec3d smooth = velocity.getOrDefault(id, Vec3d.ZERO).multiply(0.6).add(raw.multiply(0.4));
			if (smooth.length() > 1.0) smooth = smooth.normalize();
			velocity.put(id, smooth);
		}
		lastPos.keySet().retainAll(seen);
		velocity.keySet().retainAll(seen);
	}

	/** Called by EntityMixin after every vanilla mouse-look of the local player. */
	public static void onMouseLook(ClientPlayerEntity me, double cursorDx, double cursorDy) {
		if (applying) return;
		calls++;
		if (!cfg.enabled) { reason = "assist is OFF"; return; }
		MinecraftClient mc = MinecraftClient.getInstance();
		if (mc.world == null || mc.currentScreen != null || !me.isAlive() || me.isSpectator()) { reason = "screen open / dead / spectator"; return; }

		double uYaw = cursorDx * LOOK_SCALE, uPitch = cursorDy * LOOK_SCALE;
		if (Math.hypot(uYaw, uPitch) < AimMath.MIN_USER_STEP) { reason = "no mouse input"; return; }  // no mouse input => no assist
		if (cfg.weaponsOnly && !holdingWeapon(me.getMainHandStack())) { reason = "no weapon in hand"; return; }

		double fovHalf = cfg.fov / 2.0;
		if (!selectTarget(mc, me, fovHalf)) {
			reason = "no target: players " + dbgPlayers + ", in range " + dbgRange + ", in fov " + dbgFov + ", visible " + dbgSight;
			return;
		}

		double engage = AimMath.smoothstep(0, 1, (System.nanoTime() - engageStart) / engageNanos());
		AimMath.pull(uYaw, uPitch, errOut[0], errOut[1], cfg.strength, fovHalf, cfg.vertical, engage, gapShare(), pullOut);
		if (pullOut[0] == 0 && pullOut[1] == 0) { reason = "target found, pull 0 (moving away / near center)"; return; }
		reason = "ASSISTING";

		// Re-enter vanilla look code so lastYaw/lastPitch (render interpolation) stay consistent.
		applying = true;
		try { me.changeLookDirection(pullOut[0] / LOOK_SCALE, pullOut[1] / LOOK_SCALE); }
		finally { applying = false; }
	}

	/** Picks the target closest to the crosshair; keeps the current one unless another is clearly closer. */
	private static boolean selectTarget(MinecraftClient mc, ClientPlayerEntity me, double fovHalf) {
		dbgPlayers = dbgRange = dbgFov = dbgSight = 0;
		Vec3d eye = me.getEyePos();
		double maxRange = Math.min(cfg.range, MAX_RANGE);
		AbstractClientPlayerEntity best = null, current = null;
		double bestAngle = Double.MAX_VALUE, currentAngle = Double.MAX_VALUE;
		double bestEy = 0, bestEp = 0, curEy = 0, curEp = 0;

		for (AbstractClientPlayerEntity p : mc.world.getPlayers()) {
			if (p == me || !p.isAlive() || p.isSpectator()) continue;
			dbgPlayers++;
			if (me.distanceTo(p) > maxRange) continue;
			dbgRange++;

			Vec3d lead = velocity.getOrDefault(p.getUuid(), Vec3d.ZERO).multiply(LEAD_TICKS);
			Vec3d base = switch (cfg.aim) {                                    // aim point: head / center / feet
				case "head" -> p.getEyePos();
				case "feet" -> new Vec3d(p.getX(), p.getY() + 0.15, p.getZ());
				default -> p.getBoundingBox().getCenter();
			};
			Vec3d t = base.add(lead);
			double dx = t.x - eye.x, dy = t.y - eye.y, dz = t.z - eye.z;
			double yaw = Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
			double pitch = -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
			double eYaw = MathHelper.wrapDegrees(yaw - me.getYaw());
			double ePitch = pitch - me.getPitch();
			double angle = Math.hypot(eYaw, ePitch);
			if (angle > fovHalf) continue;
			dbgFov++;
			if (!me.canSee(p)) continue;                                       // line of sight required
			dbgSight++;

			if (p.getUuid().equals(currentTarget)) { current = p; currentAngle = angle; curEy = eYaw; curEp = ePitch; }
			if (angle < bestAngle) { best = p; bestAngle = angle; bestEy = eYaw; bestEp = ePitch; }
		}
		if (best == null) { currentTarget = null; return false; }

		// stickiness: only switch if the new candidate is clearly closer to the crosshair
		if (current != null && bestAngle > currentAngle * 0.6) {
			best = current; bestEy = curEy; bestEp = curEp;
		}
		if (!best.getUuid().equals(currentTarget)) {
			currentTarget = best.getUuid();
			engageStart = System.nanoTime();                                   // ease in on target change
		}
		errOut[0] = bestEy; errOut[1] = bestEp;
		return true;
	}

	private static boolean holdingWeapon(ItemStack s) {
		return s.isIn(ItemTags.SWORDS) || s.isIn(ItemTags.AXES) || s.isOf(Items.MACE) || s.isOf(Items.TRIDENT);
	}

	private static void load() {
		try {
			if (Files.exists(FILE)) {
				Config c = GSON.fromJson(Files.readString(FILE), Config.class);
				if (c != null) cfg = c;
			}
		} catch (Exception e) { e.printStackTrace(); }
		cfg.range = MathHelper.clamp(cfg.range, 1, MAX_RANGE);
		cfg.strength = MathHelper.clamp(cfg.strength, 0.05, 0.6);
		cfg.fov = MathHelper.clamp(cfg.fov, 10, 120);
		cfg.vertical = MathHelper.clamp(cfg.vertical, 0, 1);
		cfg.speed = MathHelper.clamp(cfg.speed, 1, 10);
		if (cfg.aim == null || !(cfg.aim.equals("head") || cfg.aim.equals("center") || cfg.aim.equals("feet"))) cfg.aim = "center";
		save();
	}

	private static void save() {
		try { Files.writeString(FILE, GSON.toJson(cfg)); } catch (Exception e) { e.printStackTrace(); }
	}
}
