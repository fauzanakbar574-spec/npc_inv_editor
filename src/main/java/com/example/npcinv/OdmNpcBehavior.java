package com.example.npcinv;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Smart NPCs that wear Danny's AoT ODM gear launch themselves toward titans.
 * This copies the effect of ODM gear; it does not use the real hook system.
 */
public class OdmNpcBehavior implements ModInitializer {

    private static final String NPC_TYPE = "smart_npc:player_npc";
    private static final String AOT_NAMESPACE = "dannys-aot";
    private static final String ODM_ITEM_PATH = "odm_gear";

    // Easy to tune:
    private static final double SEARCH_RANGE = 28.0;
    private static final double MIN_LAUNCH_DISTANCE = 4.0;
    private static final double MAX_LAUNCH_DISTANCE = 30.0;
    private static final double LAUNCH_SPEED = 1.15;
    private static final double LAUNCH_LIFT = 0.30;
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

            // Gas brakes: no fall damage while wearing ODM gear.
            npc.fallDistance = 0.0f;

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

        double dist = npc.distanceTo(titan);
        if (dist < MIN_LAUNCH_DISTANCE || dist > MAX_LAUNCH_DISTANCE) return;

        Integer next = NEXT_LAUNCH.get(npc);
        if (next != null && now < next) return;
        if (!npc.canSee(titan)) return;

        Vec3d from = npc.getPos().add(0.0, npc.getHeight() * 0.5, 0.0);
        Vec3d to = new Vec3d(titan.getX(), titan.getBodyY(0.6), titan.getZ());
        Vec3d dir = to.subtract(from).normalize();
        Vec3d velocity = dir.multiply(LAUNCH_SPEED).add(0.0, LAUNCH_LIFT, 0.0);

        npc.setVelocity(velocity);
        npc.velocityModified = true;
        npc.fallDistance = 0.0f;

        world.spawnParticles(ParticleTypes.CLOUD,
                npc.getX(), npc.getY() + 0.5, npc.getZ(),
                10, 0.25, 0.25, 0.25, 0.02);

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
        return Registries.ENTITY_TYPE.getId(e.getType()).toString().equals(NPC_TYPE);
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

    private static boolean wearsOdmGear(MobEntity npc) {
        ItemStack chest = npc.getEquippedStack(EquipmentSlot.CHEST);
        if (chest.isEmpty()) return false;
        Identifier id = Registries.ITEM.getId(chest.getItem());
        return id.getNamespace().equals(AOT_NAMESPACE) && id.getPath().equals(ODM_ITEM_PATH);
    }
}
