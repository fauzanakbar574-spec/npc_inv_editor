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
import net.minecraft.util.math.Vec3d;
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
 * They hook nearby objects (blocks) to swing closer, then hook the titan's nape.
 * Simulated hooks: a particle wire plus a pulling force. Does not use the real AoT hook system.
 */
public class OdmNpcBehavior implements ModInitializer {

    private static final String AOT_NAMESPACE = "dannys-aot";
    private static final String TAG_SHIFTED = "npc_shifted";

    // ---- Easy to tune ----
    private static final double SEARCH_RANGE = 40.0;
    private static final double MAX_RANGE = 45.0;
    private static final double STOP_DISTANCE = 3.0;          // stop when this close to the nape
    private static final double FAR_HORIZONTAL = 6.0;         // need to move if farther than this
    private static final double MIN_HEIGHT_GAP = 4.0;         // or if this far below the nape
    private static final double DIRECT_HOOK_RANGE = 22.0;     // hook the titan directly within this
    private static final double ANCHOR_RANGE = 26.0;          // how far to look for objects
    private static final int ANCHOR_SAMPLES = 16;
    private static final int MAX_CHAIN = 3;                   // anchors before hooking the titan
    private static final double RELEASE_DISTANCE = 3.0;
    private static final int HOOK_TICKS = 30;
    private static final int HOOK_COOLDOWN = 8;
    private static final int ESCAPE_COOLDOWN = 40;
    private static final double PULL_ACCEL = 0.17;
    private static final double MAX_SPEED = 1.7;
    private static final float LOW_HEALTH_FRACTION = 0.35f;
    private static final float MAX_GAS = 100.0f;
    private static final float HOOK_COST = 10.0f;
    private static final float GAS_REGEN_GROUND = 1.0f;
    private static final float GAS_REGEN_AIR = 0.05f;

    private enum Phase { IDLE, ANCHOR, TITAN, ESCAPE }

    private static final class State {
        float gas = MAX_GAS;
        Phase phase = Phase.IDLE;
        Vec3d anchor;
        LivingEntity titan;
        int ticksLeft;
        int cooldownUntil;
        int chain;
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

        // gas management
        s.gas = Math.min(MAX_GAS, s.gas + (npc.isOnGround() ? GAS_REGEN_GROUND : GAS_REGEN_AIR));

        if (s.phase != Phase.IDLE) {
            continueHook(npc, world, s, now);
            return;
        }

        LivingEntity titan = pickTitan(npc, world, now);
        if (titan == null) {
            s.chain = 0;
            return;
        }
        if (now < s.cooldownUntil) return;
        if (s.gas < HOOK_COST) return;

        Vec3d from = handOf(npc);
        Vec3d nape = napeOf(titan);
        double dist = from.distanceTo(nape);
        if (dist > MAX_RANGE) return;

        // survival: low health -> hook away from the titan
        if (npc.getHealth() < npc.getMaxHealth() * LOW_HEALTH_FRACTION) {
            Vec3d away = bestAnchor(world, npc, from, nape, true);
            if (away != null) {
                begin(world, s, Phase.ESCAPE, away, titan);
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
            begin(world, s, Phase.TITAN, nape, titan);
            return;
        }
        if (s.chain < MAX_CHAIN) {
            Vec3d anchor = bestAnchor(world, npc, from, nape, false);
            if (anchor != null) {
                s.chain++;
                begin(world, s, Phase.ANCHOR, anchor, titan);
                return;
            }
        }
        if (clear) {
            begin(world, s, Phase.TITAN, nape, titan);
        }
    }

    private static void begin(ServerWorld world, State s, Phase phase, Vec3d anchor, LivingEntity titan) {
        s.phase = phase;
        s.anchor = anchor;
        s.titan = titan;
        s.ticksLeft = HOOK_TICKS;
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
            endHook(s, now, s.phase == Phase.ESCAPE ? ESCAPE_COOLDOWN : HOOK_COOLDOWN);
            return;
        }

        Vec3d vel = npc.getVelocity().add(toTarget.normalize().multiply(PULL_ACCEL));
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

    // ------------------------------------------------------------------ choosing hooks

    /** Finds a block to hook: closer to the nape (or farther away when escaping), and preferably higher. */
    private static Vec3d bestAnchor(ServerWorld world, MobEntity npc, Vec3d from, Vec3d nape, boolean away) {
        double base = from.distanceTo(nape);
        Vec3d dir = (away ? from.subtract(nape) : nape.subtract(from)).normalize();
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
            if (p.distanceTo(from) < 5.0) continue;   // too close to be worth a hook
            double toNape = p.distanceTo(nape);

            double score;
            if (away) {
                if (toNape < base + 4.0) continue;
                score = toNape;
            } else {
                if (toNape > base - 4.0) continue;
                score = -toNape + Math.min(p.y - npc.getY(), 12.0) * 0.5;
            }
            if (score > bestScore) {
                bestScore = score;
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

    private static Vec3d napeOf(LivingEntity titan) {
        return new Vec3d(titan.getX(), titan.getY() + titan.getHeight() * 0.85, titan.getZ());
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

    private static boolean isTitan(Entity e) {
        if (e == null) return false;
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
                            + String.format("%.1f", npc.distanceTo(titan)) + " blocks";
            say(src, "- " + npc.getName().getString()
                    + " | wearsOdm=" + wearsOdmGear(npc)
                    + " | gas=" + (s == null ? "full" : String.valueOf(Math.round(s.gas)))
                    + " | phase=" + (s == null ? "IDLE" : s.phase.name())
                    + " | chain=" + (s == null ? 0 : s.chain)
                    + " | nearest titan: " + titanInfo);
        }
        return 1;
    }

    private static void say(ServerCommandSource src, String msg) {
        src.sendFeedback(() -> Text.literal(msg), false);
    }
}
