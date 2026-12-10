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
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Smart NPCs wearing Danny's AoT ODM gear launch toward titans (aiming at the nape).
 * This copies the effect of ODM gear; it does not use the real hook system.
 */
public class OdmNpcBehavior implements ModInitializer {

    private static final String AOT_NAMESPACE = "dannys-aot";

    // Easy to tune:
    private static final double SEARCH_RANGE = 40.0;
    private static final double MAX_LAUNCH_DISTANCE = 45.0;
    private static final double FAR_HORIZONTAL_DISTANCE = 6.0;   // launch if farther than this
    private static final double MIN_HEIGHT_GAP = 4.0;            // launch if this far below the nape
    private static final double STOP_DISTANCE_TO_NAPE = 3.0;     // stop launching when this close
    private static final double LAUNCH_LIFT = 0.25;
    private static final int LAUNCH_COOLDOWN_TICKS = 30;
    private static final int SEARCH_INTERVAL_TICKS = 20;

    private static final Set<MobEntity> NPCS = new HashSet<>();
    private static final Map<MobEntity, Integer> NEXT_LAUNCH = new HashMap<>();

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
                NEXT_LAUNCH.remove(mob);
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
                NEXT_LAUNCH.remove(npc);
                continue;
            }
            if (!npc.isAlive()) continue;

            World w = npc.getWorld();
            if (!(w instanceof ServerWorld world)) continue;
            if (!wearsOdmGear(npc)) continue;

            npc.fallDistance = 0.0f; // gas brakes: no fall damage

            handle(npc, world, now);
        }
    }

    private static void handle(MobEntity npc, ServerWorld world, int now) {
        LivingEntity current = npc.getTarget();
        LivingEntity titan = null;

        if (current != null && current.isAlive() && isTitan(current)) {
            titan = current;
        } else if (current == null && (now + npc.getId()) % SEARCH_INTERVAL_TICKS == 0) {
            titan = findNearestTitan(world, npc);
            if (titan != null) {
                npc.setTarget(titan);
            }
        }
        if (titan == null) return;

        Integer next = NEXT_LAUNCH.get(npc);
        if (next != null && now < next) return;

        Vec3d to = new Vec3d(titan.getX(), titan.getY() + titan.getHeight() * 0.85, titan.getZ());
        Vec3d from = new Vec3d(npc.getX(), npc.getY() + npc.getHeight() * 0.5, npc.getZ());

        double dx = to.x - from.x;
        double dz = to.z - from.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        double heightGap = to.y - npc.getY();
        double dist3d = from.distanceTo(to);

        if (dist3d > MAX_LAUNCH_DISTANCE) return;
        if (dist3d < STOP_DISTANCE_TO_NAPE) return;
        if (horizontal <= FAR_HORIZONTAL_DISTANCE && heightGap <= MIN_HEIGHT_GAP) return;

        Vec3d dir = to.subtract(from).normalize();
        double speed = Math.max(0.9, Math.min(1.8, 0.8 + dist3d * 0.05));
        Vec3d velocity = dir.multiply(speed).add(0.0, LAUNCH_LIFT, 0.0);

        npc.setVelocity(velocity);
        npc.velocityModified = true;
        npc.fallDistance = 0.0f;

        world.spawnParticles(ParticleTypes.CLOUD,
                npc.getX(), npc.getY() + 0.5, npc.getZ(),
                12, 0.25, 0.25, 0.25, 0.02);

        NEXT_LAUNCH.put(npc, now + LAUNCH_COOLDOWN_TICKS);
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

    // ------------------------------------------------------------- /odmdebug

    private static int debug(ServerCommandSource src) {
        say(src, "ODM debug: tracking " + NPCS.size() + " Smart NPC(s).");
        List<MobEntity> copy = new ArrayList<>(NPCS);
        for (MobEntity npc : copy) {
            if (!(npc.getWorld() instanceof ServerWorld world)) continue;
            ItemStack chest = npc.getEquippedStack(EquipmentSlot.CHEST);
            LivingEntity titan = findNearestTitan(world, npc);
            String titanInfo = titan == null
                    ? "no titan within " + (int) SEARCH_RANGE + " blocks"
                    : Registries.ENTITY_TYPE.getId(titan.getType()) + " at "
                            + String.format("%.1f", npc.distanceTo(titan)) + " blocks";
            LivingEntity target = npc.getTarget();
            say(src, "- " + npc.getName().getString()
                    + " | chest=" + (chest.isEmpty() ? "empty" : Registries.ITEM.getId(chest.getItem()).toString())
                    + " | wearsOdm=" + wearsOdmGear(npc)
                    + " | target=" + (target == null ? "none" : Registries.ENTITY_TYPE.getId(target.getType()).toString())
                    + " | nearest titan: " + titanInfo);
        }
        if (NPCS.isEmpty()) {
            Set<String> ids = new TreeSet<>();
            for (LivingEntity e : src.getWorld().getEntitiesByClass(
                    LivingEntity.class, Box.of(src.getPosition(), 60, 60, 60), x -> true)) {
                ids.add(Registries.ENTITY_TYPE.getId(e.getType()).toString());
            }
            say(src, "No NPC tracked. Entity types near you: " + String.join(", ", ids));
        }
        return 1;
    }

    private static void say(ServerCommandSource src, String msg) {
        src.sendFeedback(() -> Text.literal(msg), false);
    }
}
