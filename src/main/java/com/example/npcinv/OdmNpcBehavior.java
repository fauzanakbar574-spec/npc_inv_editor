package com.example.npcinv;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Smart NPCs wearing Danny's AoT ODM gear grapple toward titans.
 * - Evades when a titan tries to grab (eat) them, using a hook or a gas burst.
 * - Picks the best block to hook (close to the nape, high up, behind the titan, away from its hands).
 * - Hooks the nape from behind when it has a clear line.
 * Simulated hooks: a particle wire plus a pulling force. Does not use the real AoT hook system.
 */
public class OdmNpcBehavior implements ModInitializer {

    private static final String AOT_NAMESPACE = "dannys-aot";
    private static final String TAG_SHIFTED = "npc_shifted";
    private static final String TAG_TITAN_FORM = "npc_shift_titan";

    // ---- Easy to tune ----
    private static final double SEARCH_RANGE = 40.0;
    private static final double MAX_RANGE = 45.0;
    private static final double STOP_DISTANCE = 3.0;          // stop when this close to the nape
    private static final double HOVER_DISTANCE = 6.0;         // hover (slow fall) this close to the nape
    private static final double FAR_HORIZONTAL = 6.0;         // need to move if farther than this
    private static final double MIN_HEIGHT_GAP = 4.0;         // or if this far below the nape
    private static final double DIRECT_HOOK_RANGE = 22.0;     // hook the nape directly within this
    private static final double ANCHOR_RANGE = 26.0;          // how far to look for blocks
    private static final int ANCHOR_SAMPLES = 16;             // rays toward the titan
    private static final int HEIGHTMAP_SAMPLES = 10;          // highest blocks near the titan
    private static final int MAX_CHAIN = 4;                   // anchors before hooking the nape
    private static final double RELEASE_DISTANCE = 3.0;
    private static final int HOOK_TICKS = 30;
    private static final int EVADE_HOOK_TICKS = 22;
    private static final int HOOK_COOLDOWN = 8;
    private static final int ESCAPE_COOLDOWN = 40;
    private static final int EVADE_COOLDOWN = 30;             // ticks between evades
    private static final double DANGER_GAP = 4.5;             // titan this close and targeting us = danger
    private static final double PULL_ACCEL = 0.17;
    private static final double MAX_SPEED = 1.7;
    private static final float LOW_HEALTH_FRACTION = 0.35f;
    private static final float MAX_GAS = 100.0f;
    private static final float HOOK_COST = 10.0f;
    private static final float BURST_COST = 15.0f;
    private static final float HOVER_COST = 0.15f;
    private static final float GAS_REGEN_GROUND = 1.0f;
    private static final float GAS_REGEN_AIR = 0.05f;

    private enum Phase { IDLE, ANCHOR, TITAN, ESCAPE, EVADE }

    private static final class State {
        float gas = MAX_GAS;
        Phase phase = Phase.IDLE;
        Vec3d anchor;
        LivingEntity titan;
        int ticksLeft;
        int cooldownUntil;
        int evadeUntil;
        int chain;
        String lastEvade = "none";
    }

    private static final Set<MobEntity> NPCS = new HashSet<>();
    private static final Map<MobEntity, State> STATES = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity instanceof MobEntity mob && isNpc(entity)) {
                NPCS.add(mob);
            }
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            if (entity instanceof MobEntity mob) {
                NPCS.remove(mob);
                STATES.remove(mob);
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> tick(server.getTicks()));

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) ->
                dispatcher.register(CommandManager.literal("odmdebug")
                        .requires(s -> s.hasPermissionLevel(2))
                        .executes(ctx -> debug(ctx.getSource()))));
    }

    private static void tick(int now) {
        Iterator<MobEntity> it = NPCS.iterator();
        while (it.hasNext()) {
            MobEntity npc = it.next();
            if (npc.isRemoved()) {
                it.remove();
                STATES.remove(npc);
                continue;
            }
            if (!npc.isAlive()) continue;
            if (npc.getCommandTags().contains(TAG_SHIFTED)) continue;   // currently a titan

            World w = npc.getWorld();
            if (!(w instanceof ServerWorld world)) continue;
            if (!wearsOdmGear(npc)) continue;

            npc.fallDistance = 0.0f;   // gas brakes: no fall damage
            handle(npc, world, now);
        }
    }

    // ------------------------------------------------------------------ brain

    private static void handle(MobEntity npc, ServerWorld world, int now) {
        State s = STATES.computeIfAbsent(npc, k -> new State());
        s.gas = Math.min(MAX_GAS, s.gas + (npc.isOnGround() ? GAS_REGEN_GROUND : GAS_REGEN_AIR));

        // 1) Danger first: a titan is grabbing us, or we were just hit.
        LivingEntity threat = findThreat(npc, world, now);
        if (threat != null && tryEvade(npc, world, s, threat, now)) {
            return;
        }

        // 2) Keep following the current hook.
        if (s.phase != Phase.IDLE) {
            continueHook(npc, world, s, now);
            return;
        }

        LivingEntity titan = pickTitan(npc, world, now);
        if (titan == null) {
            s.chain = 0;
            return;
        }

        Vec3d from = handOf(npc);
        Vec3d nape = napeOf(titan);
        double dist = from.distanceTo(nape);
        if (dist > MAX_RANGE) return;

        // Hover near the nape so the NPC can strike instead of falling away.
        if (dist < HOVER_DISTANCE && !npc.isOnGround() && s.gas > 5.0f) {
            Vec3d v = npc.getVelocity();
            if (v.y < -0.1) {
                npc.setVelocity(v.x, -0.1, v.z);
                npc.velocityModified = true;
            }
            s.gas -= HOVER_COST;
        }

        if (now < s.cooldownUntil) return;
        if (s.gas < HOOK_COST) return;

        // Survival: low health -> hook away from the titan.
        if (npc.getHealth() < npc.getMaxHealth() * LOW_HEALTH_FRACTION) {
            Vec3d away = fleeAnchor(world, npc, from, nape);
            if (away != null) {
                begin(world, s, Phase.ESCAPE, away, titan, HOOK_TICKS);
            }
            return;
        }

        if (dist < STOP_DISTANCE) return;
        double dx = nape.x - from.x;
        double dz = nape.z - from.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        double heightGap = nape.y - npc.getY();
        if (horizontal <= FAR_HORIZONTAL && heightGap <= MIN_HEIGHT_GAP) return;   // already in reach

        boolean clear = hasClearLine(world, npc, from, nape);
        if (clear && (dist <= DIRECT_HOOK_RANGE || s.chain >= MAX_CHAIN)) {
            begin(world, s, Phase.TITAN, nape, titan, HOOK_TICKS);
            return;
        }
        if (s.chain < MAX_CHAIN) {
            Vec3d anchor = approachAnchor(world, npc, from, nape, titan);
            if (anchor != null) {
                s.chain++;
                begin(world, s, Phase.ANCHOR, anchor, titan, HOOK_TICKS);
                return;
            }
        }
        if (clear) {
            begin(world, s, Phase.TITAN, nape, titan, HOOK_TICKS);
        }
    }

    private static void begin(ServerWorld world, State s, Phase phase, Vec3d anchor, LivingEntity titan, int ticks) {
        s.phase = phase;
        s.anchor = anchor;
        s.titan = titan;
        s.ticksLeft = ticks;
        s.gas -= HOOK_COST;
        world.spawnParticles(ParticleTypes.CRIT, anchor.x, anchor.y, anchor.z, 12, 0.2, 0.2, 0.2, 0.1);
    }

    private static void continueHook(MobEntity npc, ServerWorld world, State s, int now) {
        Vec3d from = handOf(npc);
        Vec3d target;
        if (s.phase == Phase.TITAN) {
            if (s.titan == null || !s.titan.isAlive()) {
                endHook(s, now, 5);
                return;
            }
            target = napeOf(s.titan);
        } else {
            target = s.anchor;
        }

        Vec3d toTarget = target.subtract(from);
        double d = toTarget.length();
        if (d < RELEASE_DISTANCE || s.ticksLeft-- <= 0) {
            if (s.phase == Phase.TITAN) s.chain = 0;
            int cd = s.phase == Phase.ESCAPE ? ESCAPE_COOLDOWN
                    : s.phase == Phase.EVADE ? 6 : HOOK_COOLDOWN;
            endHook(s, now, cd);
            return;
        }

        double accel = s.phase == Phase.EVADE ? PULL_ACCEL * 1.6 : PULL_ACCEL;
        Vec3d vel = npc.getVelocity().add(toTarget.normalize().multiply(accel));
        if (npc.isOnGround()) {
            vel = vel.add(0.0, 0.35, 0.0);   // pop off the ground
        }
        double speed = vel.length();
        if (speed > MAX_SPEED) {
            vel = vel.multiply(MAX_SPEED / speed);
        }
        npc.setVelocity(vel);
        npc.velocityModified = true;
        npc.fallDistance = 0.0f;

        if (now % 2 == 0) {
            drawWire(world, from, target);
        }
    }

    private static void endHook(State s, int now, int cooldown) {
        s.phase = Phase.IDLE;
        s.anchor = null;
        s.cooldownUntil = now + cooldown;
    }

    // ------------------------------------------------------------------ danger and evading

    /** Returns a titan that is about to hurt us, or null. */
    private static LivingEntity findThreat(MobEntity npc, ServerWorld world, int now) {
        boolean hurt = npc.hurtTime > 0;
        if (!hurt && (now + npc.getId()) % 2 != 0) return null;

        List<LivingEntity> titans = world.getEntitiesByClass(
                LivingEntity.class,
                npc.getBoundingBox().expand(30.0),
                e -> e.isAlive() && isTitan(e));

        LivingEntity nearest = null;
        double nearestGap = Double.MAX_VALUE;
        for (LivingEntity t : titans) {
            double gap = boxGap(npc, t);
            if (gap < nearestGap) {
                nearestGap = gap;
                nearest = t;
            }
            if (isGrabbingMe(t, npc)) return t;
            if (t instanceof MobEntity tm && tm.getTarget() == npc
                    && gap < DANGER_GAP && ThreadLocalRandom.current().nextInt(6) == 0) {
                return t;
            }
        }
        if (hurt && nearest != null && nearestGap < 12.0) return nearest;
        return null;
    }

    /** Titans expose isEating() and getEatingTargetId() while they grab someone to eat. */
    private static boolean isGrabbingMe(LivingEntity titan, MobEntity npc) {
        Object eating = call(titan, "isEating");
        if (!(eating instanceof Boolean b) || !b) return false;
        Object id = call(titan, "getEatingTargetId");
        if (id instanceof Integer i) {
            return i == npc.getId();
        }
        return boxGap(npc, titan) < 8.0;   // eating, but target unknown: be careful if close
    }

    private static Object call(Object o, String name) {
        try {
            return o.getClass().getMethod(name).invoke(o);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static boolean tryEvade(MobEntity npc, ServerWorld world, State s, LivingEntity titan, int now) {
        if (now < s.evadeUntil) return false;

        Vec3d from = handOf(npc);
        Vec3d tpos = titan.getPos();
        Vec3d away = new Vec3d(from.x - tpos.x, 0.0, from.z - tpos.z);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        if (away.lengthSquared() < 0.01) {
            away = new Vec3d(r.nextDouble(-1, 1), 0.0, r.nextDouble(-1, 1));
        }
        away = away.normalize();
        double sign = r.nextBoolean() ? 1.0 : -1.0;
        Vec3d side = new Vec3d(-away.z * sign, 0.0, away.x * sign);
        Vec3d dir = away.multiply(0.6).add(side.multiply(0.8)).add(0.0, 0.5, 0.0).normalize();

        Vec3d anchor = evadeAnchor(world, npc, from, titan, dir);
        if (anchor != null && s.gas >= HOOK_COST) {
            begin(world, s, Phase.EVADE, anchor, titan, EVADE_HOOK_TICKS);
            s.chain = 0;
            s.evadeUntil = now + EVADE_COOLDOWN;
            s.lastEvade = "hook";
            return true;
        }
        if (s.gas >= BURST_COST) {
            Vec3d v = dir.multiply(1.3).add(0.0, 0.45, 0.0);
            npc.setVelocity(v);
            npc.velocityModified = true;
            npc.fallDistance = 0.0f;
            s.gas -= BURST_COST;
            s.phase = Phase.IDLE;
            s.anchor = null;
            s.evadeUntil = now + EVADE_COOLDOWN;
            s.cooldownUntil = now + 6;
            s.lastEvade = "burst";
            world.spawnParticles(ParticleTypes.CLOUD, npc.getX(), npc.getY() + 0.5, npc.getZ(), 14, 0.3, 0.3, 0.3, 0.04);
            return true;
        }
        return false;
    }

    /** A block far from the titan's hands, to the side and up, to swing away to. */
    private static Vec3d evadeAnchor(ServerWorld world, MobEntity npc, Vec3d from, LivingEntity titan, Vec3d dir) {
        Box tb = titan.getBoundingBox();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Vec3d best = null;
        double bestScore = -Double.MAX_VALUE;
        for (int i = 0; i < 12; i++) {
            Vec3d d = dir.add(r.nextDouble(-0.5, 0.5), r.nextDouble(-0.1, 0.6), r.nextDouble(-0.5, 0.5)).normalize();
            Vec3d end = from.add(d.multiply(ANCHOR_RANGE));
            BlockHitResult hit = world.raycast(new RaycastContext(
                    from, end, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, npc));
            if (hit.getType() != HitResult.Type.BLOCK) continue;

            Vec3d p = hit.getPos();
            if (p.distanceTo(from) < 4.0) continue;
            double gap = pointGap(tb, p);
            if (gap < 8.0) continue;   // too close to the titan's reach
            double score = gap + Math.min(p.y - npc.getY(), 8.0) * 0.3;
            if (score > bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ choosing hooks

    /** Picks the best block to swing from toward the nape. */
    private static Vec3d approachAnchor(ServerWorld world, MobEntity npc, Vec3d from, Vec3d nape, LivingEntity titan) {
        double base = from.distanceTo(nape);
        Vec3d dir = nape.subtract(from).normalize();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Box tb = titan.getBoundingBox();
        Vec3d fwd = forwardOf(titan);
        Vec3d tpos = titan.getPos();

        List<Vec3d> candidates = new ArrayList<>();

        // 1) rays toward the nape with random spread
        for (int i = 0; i < ANCHOR_SAMPLES; i++) {
            Vec3d d = dir.add(r.nextDouble(-0.7, 0.7), r.nextDouble(-0.2, 0.9), r.nextDouble(-0.7, 0.7)).normalize();
            Vec3d end = from.add(d.multiply(ANCHOR_RANGE));
            BlockHitResult hit = world.raycast(new RaycastContext(
                    from, end, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, npc));
            if (hit.getType() == HitResult.Type.BLOCK) {
                candidates.add(hit.getPos());
            }
        }

        // 2) the highest blocks around the titan (rooftops, trees, walls next to it)
        for (int i = 0; i < HEIGHTMAP_SAMPLES; i++) {
            double ang = r.nextDouble(Math.PI * 2.0);
            double rad = 5.0 + r.nextDouble(12.0);
            int x = (int) Math.floor(nape.x + Math.cos(ang) * rad);
            int z = (int) Math.floor(nape.z + Math.sin(ang) * rad);
            int topY = world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z);
            candidates.add(new Vec3d(x + 0.5, topY - 0.5, z + 0.5));
        }

        Vec3d best = null;
        double bestScore = -Double.MAX_VALUE;
        for (Vec3d p : candidates) {
            double d = p.distanceTo(from);
            if (d < 5.0 || d > ANCHOR_RANGE + 8.0) continue;

            double toNape = p.distanceTo(nape);
            if (toNape > base - 3.0) continue;                       // must make progress
            if (!hasClearLine(world, npc, from, p)) continue;        // must be able to reach it

            double score = -toNape + Math.min(p.y - npc.getY(), 12.0) * 0.5;
            if (pointGap(tb, p) < 4.0) score -= 25.0;                // stay out of the titan's hands
            Vec3d rel = new Vec3d(p.x - tpos.x, 0.0, p.z - tpos.z);
            if (rel.lengthSquared() > 0.01 && fwd.dotProduct(rel.normalize()) < -0.2) {
                score += 6.0;                                        // behind the titan
            }
            if (score > bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    /** A block far from the titan, for fleeing when health is low. */
    private static Vec3d fleeAnchor(ServerWorld world, MobEntity npc, Vec3d from, Vec3d nape) {
        double base = from.distanceTo(nape);
        Vec3d dir = from.subtract(nape).normalize();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Vec3d best = null;
        double bestScore = -Double.MAX_VALUE;
        for (int i = 0; i < ANCHOR_SAMPLES; i++) {
            Vec3d d = dir.add(r.nextDouble(-0.7, 0.7), r.nextDouble(-0.2, 0.9), r.nextDouble(-0.7, 0.7)).normalize();
            Vec3d end = from.add(d.multiply(ANCHOR_RANGE));
            BlockHitResult hit = world.raycast(new RaycastContext(
                    from, end, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, npc));
            if (hit.getType() != HitResult.Type.BLOCK) continue;
            Vec3d p = hit.getPos();
            if (p.distanceTo(from) < 5.0) continue;
            double toNape = p.distanceTo(nape);
            if (toNape < base + 4.0) continue;
            if (toNape > bestScore) {
                bestScore = toNape;
                best = p;
            }
        }
        return best;
    }

    private static boolean hasClearLine(ServerWorld world, MobEntity npc, Vec3d from, Vec3d to) {
        BlockHitResult hit = world.raycast(new RaycastContext(
                from, to, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, npc));
        return hit.getType() == HitResult.Type.MISS || hit.getPos().distanceTo(to) < 2.5;
    }

    private static void drawWire(ServerWorld world, Vec3d from, Vec3d to) {
        Vec3d delta = to.subtract(from);
        double len = delta.length();
        int steps = (int) Math.min(30, Math.max(2, len / 1.5));
        for (int i = 0; i <= steps; i++) {
            Vec3d p = from.add(delta.multiply((double) i / steps));
            world.spawnParticles(ParticleTypes.END_ROD, p.x, p.y, p.z, 1, 0.0, 0.0, 0.0, 0.0);
        }
    }

    // ------------------------------------------------------------------ geometry

    private static double boxGap(Entity a, Entity b) {
        Box x = a.getBoundingBox();
        Box y = b.getBoundingBox();
        double gx = Math.max(0.0, Math.max(x.minX - y.maxX, y.minX - x.maxX));
        double gy = Math.max(0.0, Math.max(x.minY - y.maxY, y.minY - x.maxY));
        double gz = Math.max(0.0, Math.max(x.minZ - y.maxZ, y.minZ - x.maxZ));
        return Math.sqrt(gx * gx + gy * gy + gz * gz);
    }

    private static double pointGap(Box b, Vec3d p) {
        double gx = Math.max(0.0, Math.max(b.minX - p.x, p.x - b.maxX));
        double gy = Math.max(0.0, Math.max(b.minY - p.y, p.y - b.maxY));
        double gz = Math.max(0.0, Math.max(b.minZ - p.z, p.z - b.maxZ));
        return Math.sqrt(gx * gx + gy * gy + gz * gz);
    }

    /** The direction the titan is facing, flat. */
    private static Vec3d forwardOf(LivingEntity titan) {
        double rad = Math.toRadians(titan.getYaw());
        return new Vec3d(-Math.sin(rad), 0.0, Math.cos(rad));
    }

    // ------------------------------------------------------------------ titans

    private static LivingEntity pickTitan(MobEntity npc, ServerWorld world, int now) {
        LivingEntity current = npc.getTarget();
        if (current != null && current.isAlive() && isTitan(current)) {
            return current;
        }
        if (current == null && (now + npc.getId()) % 20 == 0) {
            LivingEntity found = findNearestTitan(world, npc);
            if (found != null) {
                npc.setTarget(found);
                return found;
            }
        }
        return null;
    }

    private static LivingEntity findNearestTitan(ServerWorld world, MobEntity npc) {
        List<LivingEntity> found = world.getEntitiesByClass(
                LivingEntity.class,
                npc.getBoundingBox().expand(SEARCH_RANGE),
                e -> e.isAlive() && isTitan(e));
        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (LivingEntity e : found) {
            double d = npc.squaredDistanceTo(e);
            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }

    /** The back of the titan's neck. */
    private static Vec3d napeOf(LivingEntity titan) {
        Vec3d f = forwardOf(titan);
        double back = titan.getWidth() * 0.3;
        return new Vec3d(titan.getX() - f.x * back,
                titan.getY() + titan.getHeight() * 0.85,
                titan.getZ() - f.z * back);
    }

    private static Vec3d handOf(MobEntity npc) {
        return new Vec3d(npc.getX(), npc.getY() + npc.getHeight() * 0.7, npc.getZ());
    }

    private static boolean isNpc(Entity e) {
        Identifier id = Registries.ENTITY_TYPE.getId(e.getType());
        return id.getNamespace().equals("smart_npc")
                && id.getPath().contains("npc")
                && !id.getPath().contains("bobber");
    }

    /** A wild titan. Titan forms of NPC shifters are allies and do not count. */
    private static boolean isTitan(Entity e) {
        if (e == null) return false;
        if (e.getCommandTags().contains(TAG_TITAN_FORM)) return false;
        Identifier id = Registries.ENTITY_TYPE.getId(e.getType());
        if (!id.getNamespace().equals(AOT_NAMESPACE)) return false;
        String p = id.getPath();
        return p.contains("titan")
                && !p.endsWith("_nape")
                && !p.endsWith("_eye")
                && !p.contains("dummy");
    }

    private static boolean isOdmStack(ItemStack stack) {
        if (stack.isEmpty()) return false;
        Identifier id = Registries.ITEM.getId(stack.getItem());
        if (!id.getNamespace().equals(AOT_NAMESPACE)) return false;
        String p = id.getPath();
        return p.equals("odm_gear") || p.equals("odm_apg")
                || p.equals("odm_harness") || p.equals("odm_boots");
    }

    private static boolean wearsOdmGear(MobEntity npc) {
        return isOdmStack(npc.getEquippedStack(EquipmentSlot.CHEST))
                || isOdmStack(npc.getEquippedStack(EquipmentSlot.LEGS))
                || isOdmStack(npc.getEquippedStack(EquipmentSlot.FEET));
    }

    // ------------------------------------------------------------------ /odmdebug

    private static int debug(ServerCommandSource src) {
        say(src, "ODM debug: tracking " + NPCS.size() + " Smart NPC(s).");
        for (MobEntity npc : new ArrayList<>(NPCS)) {
            if (!(npc.getWorld() instanceof ServerWorld world)) continue;
            State s = STATES.get(npc);
            LivingEntity titan = findNearestTitan(world, npc);
            String titanInfo = titan == null
                    ? "no titan within " + (int) SEARCH_RANGE + " blocks"
                    : Registries.ENTITY_TYPE.getId(titan.getType()) + " at "
                            + String.format("%.1f", npc.distanceTo(titan)) + " blocks"
                            + (isGrabbingMe(titan, npc) ? " (GRABBING!)" : "");
            say(src, "- " + npc.getName().getString()
                    + " | wearsOdm=" + wearsOdmGear(npc)
                    + " | gas=" + (s == null ? "full" : String.valueOf(Math.round(s.gas)))
                    + " | phase=" + (s == null ? "IDLE" : s.phase.name())
                    + " | chain=" + (s == null ? 0 : s.chain)
                    + " | lastEvade=" + (s == null ? "none" : s.lastEvade)
                    + " | nearest titan: " + titanInfo);
        }
        return 1;
    }

    private static void say(ServerCommandSource src, String msg) {
        src.sendFeedback(() -> Text.literal(msg), false);
    }
}
