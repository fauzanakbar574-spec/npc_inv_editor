package com.example.npcinv;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.MovementType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * Smart NPCs can absorb spinal fluid (syringes) and turn into Danny's AoT titans.
 * The NPC hides while a titan of the chosen type fights for it. Shifter titans have no AI of
 * their own (they are built to be ridden), so this class walks and attacks for them.
 * The titan is friendly to players unless a player hits it.
 *
 * Commands (op only):
 *   /npcshift list [npc]
 *   /npcshift absorb <npc> [titan]
 *   /npcshift transform <npc> [titan]
 *   /npcshift revert <npc>
 */
public class NpcTitanShift implements ModInitializer {

    private static final String AOT = "dannys-aot";
    private static final String TAG_SHIFTED = "npc_shifted";
    private static final String TAG_TITAN_FORM = "npc_shift_titan";
    private static final String POWER_PREFIX = "npc_power:";

    // Easy to tune (20 ticks = 1 second):
    private static final long TITAN_DURATION_TICKS = 2400L;   // 2 minutes
    private static final long CALM_TICKS = 300L;              // revert after 15 s without enemies
    private static final long COOLDOWN_TICKS = 1200L;         // 1 minute between shifts
    private static final long PROVOKED_TICKS = 1200L;         // hostile to a player for 60 s after a hit
    private static final long ATTACK_INTERVAL = 30L;          // ticks between attacks
    private static final double ENEMY_RANGE = 28.0;
    private static final double TRIGGER_RANGE = 25.0;
    private static final double FOLLOW_DISTANCE = 14.0;       // follow the nearest player beyond this
    private static final float LOW_HEALTH_FRACTION = 0.4f;

    private static final Set<String> SHIFTERS = Set.of(
            "attack_titan", "armored_titan", "colossal_titan", "female_titan",
            "beast_titan", "cart_shifter_titan", "warhammer_titan", "ogre_shifter_titan",
            "porco_jaw_titan", "marcel_jaw_titan", "ancient_jaw_titan", "ymir_jaw_titan",
            "fritz_titan");
    private static final Set<String> EXTRA_PURE = Set.of("sawney", "lucky_dodo", "connie_father");

    private record Ability(String method, double minDist, double maxDist, long cooldown) {}

    private static final Map<String, List<Ability>> ABILITIES = Map.of(
            "attack_titan", List.of(new Ability("triggerRoar", 0, 25, 400)),
            "colossal_titan", List.of(
                    new Ability("triggerSteamAbility", 0, 22, 500),
                    new Ability("triggerKickAbility", 0, 14, 160)),
            "beast_titan", List.of(new Ability("triggerRockGrab", 9, 35, 300)));

    private static final class Form {
        final Entity titan;
        final long start;
        final String path;
        long lastEnemy;
        long lastAttack;
        long lastProgressCheck;
        double checkX;
        double checkZ;
        boolean stuck;
        final Map<String, Long> used = new HashMap<>();

        Form(Entity titan, long start, String path) {
            this.titan = titan;
            this.start = start;
            this.path = path;
            this.lastEnemy = start;
            this.lastProgressCheck = start;
            this.checkX = titan.getX();
            this.checkZ = titan.getZ();
        }
    }

    private static final Set<MobEntity> NPCS = new HashSet<>();
    private static final Map<MobEntity, Form> FORMS = new HashMap<>();
    private static final Map<UUID, MobEntity> TITAN_TO_NPC = new HashMap<>();
    private static final Map<MobEntity, Long> NEXT_SHIFT_OK = new HashMap<>();
    private static final Map<String, Long> PROVOKED = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (entity instanceof MobEntity mob && isSmartNpc(entity)) {
                NPCS.add(mob);
                // Leftover from a previous session: NPC was hidden inside a titan that no longer exists.
                if (mob.getCommandTags().contains(TAG_SHIFTED) && !FORMS.containsKey(mob)) {
                    unhide(mob);
                }
            } else if (entity.getCommandTags().contains(TAG_TITAN_FORM)
                    && !TITAN_TO_NPC.containsKey(entity.getUuid())) {
                entity.discard();
            }
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, world) -> {
            TITAN_TO_NPC.remove(entity.getUuid());
            if (entity instanceof MobEntity mob) {
                NPCS.remove(mob);
                FORMS.remove(mob);
                NEXT_SHIFT_OK.remove(mob);
            }
        });

        // Titan forms are friendly to players unless a player hit them.
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            Entity attacker = source.getAttacker();
            long now = entity.getWorld().getTime();

            MobEntity ownerOfVictim = TITAN_TO_NPC.get(entity.getUuid());
            if (ownerOfVictim != null && attacker instanceof PlayerEntity player) {
                PROVOKED.put(key(ownerOfVictim, player), now);
                return true;
            }
            if (entity instanceof PlayerEntity player && attacker != null) {
                MobEntity owner = TITAN_TO_NPC.get(attacker.getUuid());
                if (owner != null) {
                    return isProvoked(owner, player, now);
                }
            }
            return true;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            int ticks = server.getTicks();
            long now = server.getOverworld().getTime();

            for (MobEntity npc : new ArrayList<>(NPCS)) {
                if (npc.isRemoved()) {
                    NPCS.remove(npc);
                    FORMS.remove(npc);
                    continue;
                }
                if (!(npc.getWorld() instanceof ServerWorld world)) continue;

                Form form = FORMS.get(npc);
                if (form != null) {
                    tickForm(npc, world, form, now);
                } else if (npc.isAlive()) {
                    tickNormal(npc, world, ticks, now);
                }
            }

            if (ticks % 1200 == 0) {
                PROVOKED.values().removeIf(t -> now - t > PROVOKED_TICKS);
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) ->
                dispatcher.register(CommandManager.literal("npcshift")
                        .requires(s -> s.hasPermissionLevel(2))
                        .then(CommandManager.literal("list")
                                .executes(ctx -> listTitans(ctx.getSource()))
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .executes(ctx -> listNpc(ctx))))
                        .then(CommandManager.literal("absorb")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .executes(ctx -> absorbCmd(ctx, null))
                                        .then(CommandManager.argument("titan", StringArgumentType.word())
                                                .suggests((c, b) -> CommandSource.suggestMatching(registeredTitans(), b))
                                                .executes(ctx -> absorbCmd(ctx, StringArgumentType.getString(ctx, "titan"))))))
                        .then(CommandManager.literal("transform")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .executes(ctx -> transformCmd(ctx, null))
                                        .then(CommandManager.argument("titan", StringArgumentType.word())
                                                .suggests((c, b) -> CommandSource.suggestMatching(registeredTitans(), b))
                                                .executes(ctx -> transformCmd(ctx, StringArgumentType.getString(ctx, "titan"))))))
                        .then(CommandManager.literal("revert")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .executes(ctx -> revertCmd(ctx))))));
    }

    // ------------------------------------------------------------------ ticking

    private static void tickNormal(MobEntity npc, ServerWorld world, int ticks, long now) {
        if ((ticks + npc.getId()) % 40 == 0) {
            autoAbsorb(npc, world);
        }
        if ((ticks + npc.getId()) % 10 != 0) return;

        List<String> powers = powersOf(npc);
        if (powers.isEmpty()) return;
        Long ok = NEXT_SHIFT_OK.get(npc);
        if (ok != null && now < ok) return;

        LivingEntity target = npc.getTarget();
        boolean threat = (target != null && target.isAlive() && isWildTitan(target))
                || nearest(world, npc, TRIGGER_RANGE, e -> isWildTitan(e)) != null;
        boolean low = target != null && target.isAlive()
                && npc.getHealth() < npc.getMaxHealth() * LOW_HEALTH_FRACTION;

        if (threat || low) {
            startForm(npc, world, powers.get(ThreadLocalRandom.current().nextInt(powers.size())), now);
        }
    }

    private static void tickForm(MobEntity npc, ServerWorld world, Form f, long now) {
        Entity titan = f.titan;
        if (!titan.isAlive() || titan.isRemoved()
                || now - f.start > TITAN_DURATION_TICKS
                || now - f.lastEnemy > CALM_TICKS) {
            revert(npc, world, f, now);
            return;
        }
        if (now % 2 == 0) {
            npc.requestTeleport(titan.getX(), titan.getY(), titan.getZ());
        }
        if (!(titan instanceof MobEntity tm)) return;
        titan.fallDistance = 0.0f;

        // --- choose a target
        LivingEntity t = tm.getTarget();
        if (t instanceof PlayerEntity p && !isProvoked(npc, p, now)) {
            tm.setTarget(null);
            t = null;
        }
        if (t != null && (t == npc || isSmartNpc(t))) {
            tm.setTarget(null);
            t = null;
        }
        if (t != null && !t.isAlive()) {
            t = null;
        }
        if (t == null && now % 10 == 0) {
            LivingEntity enemy = findEnemy(world, titan);
            if (enemy != null) {
                tm.setTarget(enemy);
                t = enemy;
                if (enemy instanceof MobEntity em && em.getTarget() == null) {
                    em.setTarget(tm);
                }
            }
        }
        if (t != null) {
            f.lastEnemy = now;
        }

        // --- titans with their own AI (pure / abnormal) move by themselves, unless they get stuck
        boolean manual = SHIFTERS.contains(f.path) || f.stuck;
        if (!manual) {
            checkStuck(f, tm, t, now);
            return;
        }

        // --- shifter titans have no AI: walk and fight for them
        if (t != null) {
            chaseAndFight(tm, f, t, now);
        } else {
            followPlayer(world, tm);
        }
    }

    private static void checkStuck(Form f, MobEntity tm, LivingEntity t, long now) {
        if (now - f.lastProgressCheck < 60) return;
        double moved = Math.hypot(tm.getX() - f.checkX, tm.getZ() - f.checkZ);
        if (t != null && moved < 0.5 && tm.distanceTo(t) > tm.getWidth() + 4.0) {
            f.stuck = true;
        }
        f.lastProgressCheck = now;
        f.checkX = tm.getX();
        f.checkZ = tm.getZ();
    }

    private static void chaseAndFight(MobEntity tm, Form f, LivingEntity t, long now) {
        double dx = t.getX() - tm.getX();
        double dz = t.getZ() - tm.getZ();
        double flat = Math.sqrt(dx * dx + dz * dz);
        double reach = tm.getWidth() * 0.5 + t.getWidth() * 0.5 + 2.5;

        face(tm, dx, dz);
        if (flat > reach) {
            walk(tm, dx, dz, flat);
        } else if (now - f.lastAttack >= ATTACK_INTERVAL) {
            f.lastAttack = now;
            if (!invoke(tm, "triggerAttack")) {
                try {
                    tm.tryAttack(t);
                } catch (RuntimeException ignored) {
                    // titan has no attack damage attribute
                }
            }
        }
        useAbilities(tm, f, flat, now);
    }

    private static void followPlayer(ServerWorld world, MobEntity tm) {
        PlayerEntity player = world.getClosestPlayer(tm, 60.0);
        if (player == null) return;
        double dx = player.getX() - tm.getX();
        double dz = player.getZ() - tm.getZ();
        double flat = Math.sqrt(dx * dx + dz * dz);
        if (flat > FOLLOW_DISTANCE) {
            face(tm, dx, dz);
            walk(tm, dx, dz, flat);
        }
    }

    private static void face(MobEntity tm, double dx, double dz) {
        float yaw = (float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
        tm.setYaw(yaw);
        tm.setBodyYaw(yaw);
        tm.setHeadYaw(yaw);
    }

    private static void walk(MobEntity tm, double dx, double dz, double flat) {
        double speed = Math.min(0.9, 0.25 + tm.getHeight() * 0.015);   // blocks per tick
        Vec3d step = new Vec3d(dx / flat * speed, -0.5, dz / flat * speed);
        tm.move(MovementType.SELF, step);
        if (tm.horizontalCollision) {
            tm.move(MovementType.SELF, new Vec3d(0.0, 0.8, 0.0));   // climb over small obstacles
        }
    }

    private static void useAbilities(MobEntity tm, Form f, double flat, long now) {
        List<Ability> list = ABILITIES.get(f.path);
        if (list == null) return;
        for (Ability a : list) {
            if (flat < a.minDist() || flat > a.maxDist()) continue;
            Long last = f.used.get(a.method());
            if (last != null && now - last < a.cooldown()) continue;
            boolean ok = invoke(tm, a.method());
            f.used.put(a.method(), now);   // also on failure, so a missing method is not retried every tick
            if (ok) return;
        }
    }

    /** Calls a public no-argument method by name, so AoT is not needed at compile time. */
    private static boolean invoke(Entity e, String name) {
        try {
            Method m = e.getClass().getMethod(name);
            m.invoke(e);
            return true;
        } catch (ReflectiveOperationException | RuntimeException ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ shifting

    private static boolean startForm(MobEntity npc, ServerWorld world, String path, long now) {
        Identifier id = Identifier.of(AOT, path);
        if (!Registries.ENTITY_TYPE.containsId(id)) return false;
        EntityType<?> type = Registries.ENTITY_TYPE.get(id);

        Entity titan = type.spawn(world, BlockPos.ofFloored(npc.getX(), npc.getY(), npc.getZ()), SpawnReason.COMMAND);
        if (titan == null) return false;

        titan.refreshPositionAndAngles(npc.getX(), npc.getY(), npc.getZ(), npc.getYaw(), 0.0f);
        titan.addCommandTag(TAG_TITAN_FORM);
        titan.setCustomName(npc.getName());
        titan.setCustomNameVisible(true);
        if (titan instanceof MobEntity m) {
            m.setPersistent();
            m.setTarget(null);
        }

        npc.addCommandTag(TAG_SHIFTED);
        npc.setTarget(null);
        npc.setInvisible(true);
        npc.setInvulnerable(true);
        npc.setAiDisabled(true);
        npc.setSilent(true);

        FORMS.put(npc, new Form(titan, now, path));
        TITAN_TO_NPC.put(titan.getUuid(), npc);

        world.spawnParticles(ParticleTypes.EXPLOSION, npc.getX(), npc.getY() + 1.0, npc.getZ(), 3, 0.5, 0.5, 0.5, 0.0);
        world.spawnParticles(ParticleTypes.CLOUD, npc.getX(), npc.getY() + 1.0, npc.getZ(), 40, 1.0, 1.0, 1.0, 0.05);
        broadcast(world, npc.getName().getString() + " transformed into the " + pretty(path) + "!");
        return true;
    }

    private static void revert(MobEntity npc, ServerWorld world, Form f, long now) {
        Entity titan = f.titan;
        double x = titan.getX();
        double y = titan.getY();
        double z = titan.getZ();

        world.spawnParticles(ParticleTypes.CLOUD, x, y + 1.0, z, 40, 1.0, 1.0, 1.0, 0.05);
        TITAN_TO_NPC.remove(titan.getUuid());
        if (titan.isAlive()) {
            titan.discard();
        }

        npc.requestTeleport(x, y, z);
        unhide(npc);
        FORMS.remove(npc);
        NEXT_SHIFT_OK.put(npc, now + COOLDOWN_TICKS);
    }

    private static void unhide(MobEntity npc) {
        npc.setInvisible(false);
        npc.setInvulnerable(false);
        npc.setAiDisabled(false);
        npc.setSilent(false);
        npc.removeCommandTag(TAG_SHIFTED);
    }

    // ------------------------------------------------------------------ powers / syringes

    private static void autoAbsorb(MobEntity npc, ServerWorld world) {
        SimpleInventory inv = findInventory(npc);
        if (inv == null) return;
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (s.isEmpty()) continue;
            Identifier id = Registries.ITEM.getId(s.getItem());
            if (!id.getNamespace().equals(AOT)) continue;
            String p = id.getPath();
            if (!p.equals("syringe") && !p.equals("royal_syringe")) continue;

            s.decrement(1);
            if (s.isEmpty()) {
                inv.setStack(i, ItemStack.EMPTY);
            }
            inv.markDirty();
            grantPower(npc, world, randomNewPower(npc));
            return;
        }
    }

    private static void grantPower(MobEntity npc, ServerWorld world, String path) {
        if (path == null) return;
        npc.addCommandTag(POWER_PREFIX + path);
        world.spawnParticles(ParticleTypes.CLOUD, npc.getX(), npc.getY() + 1.0, npc.getZ(), 20, 0.4, 0.6, 0.4, 0.02);
        broadcast(world, npc.getName().getString() + " absorbed spinal fluid and gained the power of the "
                + pretty(path) + "!");
    }

    private static String randomNewPower(MobEntity npc) {
        List<String> owned = powersOf(npc);
        List<String> pool = new ArrayList<>();
        for (String s : registeredTitans()) {
            if (SHIFTERS.contains(s) && !owned.contains(s)) pool.add(s);
        }
        if (pool.isEmpty()) {
            pool.addAll(registeredTitans());
        }
        if (pool.isEmpty()) return null;
        return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
    }

    private static List<String> powersOf(Entity npc) {
        List<String> out = new ArrayList<>();
        for (String t : npc.getCommandTags()) {
            if (t.startsWith(POWER_PREFIX)) {
                out.add(t.substring(POWER_PREFIX.length()));
            }
        }
        Collections.sort(out);
        return out;
    }

    private static List<String> registeredTitans() {
        List<String> out = new ArrayList<>();
        for (Identifier id : Registries.ENTITY_TYPE.getIds()) {
            if (id.getNamespace().equals(AOT) && isTitanPath(id.getPath())) {
                out.add(id.getPath());
            }
        }
        Collections.sort(out);
        return out;
    }

    // ------------------------------------------------------------------ commands

    private static int listTitans(ServerCommandSource src) {
        List<String> all = registeredTitans();
        say(src, "Titan types (" + all.size() + "):");
        List<String> shifters = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (String s : all) {
            if (SHIFTERS.contains(s)) shifters.add(s); else others.add(s);
        }
        say(src, "Shifters: " + String.join(", ", shifters));
        say(src, "Other titans: " + String.join(", ", others));
        return all.size();
    }

    private static int listNpc(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        MobEntity npc = requireNpc(ctx);
        List<String> powers = powersOf(npc);
        say(ctx.getSource(), npc.getName().getString() + " powers: "
                + (powers.isEmpty() ? "none" : String.join(", ", powers))
                + " | currently a titan: " + FORMS.containsKey(npc));
        return powers.size();
    }

    private static int absorbCmd(CommandContext<ServerCommandSource> ctx, String titan) throws CommandSyntaxException {
        MobEntity npc = requireNpc(ctx);
        String path = (titan == null) ? randomNewPower(npc) : cleanPath(titan);
        if (path == null || !isRegisteredTitan(path)) {
            throw fail("Unknown titan '" + titan + "'. Use /npcshift list to see the names.");
        }
        grantPower(npc, (ServerWorld) npc.getWorld(), path);
        return 1;
    }

    private static int transformCmd(CommandContext<ServerCommandSource> ctx, String titan) throws CommandSyntaxException {
        MobEntity npc = requireNpc(ctx);
        if (FORMS.containsKey(npc)) {
            throw fail(npc.getName().getString() + " is already a titan.");
        }
        String path;
        if (titan != null) {
            path = cleanPath(titan);
        } else {
            List<String> powers = powersOf(npc);
            path = powers.isEmpty() ? randomNewPower(npc)
                    : powers.get(ThreadLocalRandom.current().nextInt(powers.size()));
        }
        if (path == null || !isRegisteredTitan(path)) {
            throw fail("Unknown titan '" + titan + "'. Use /npcshift list to see the names.");
        }
        long now = ((ServerWorld) npc.getWorld()).getServer().getOverworld().getTime();
        if (!startForm(npc, (ServerWorld) npc.getWorld(), path, now)) {
            throw fail("Could not spawn the titan.");
        }
        return 1;
    }

    private static int revertCmd(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        MobEntity npc = requireNpc(ctx);
        Form f = FORMS.get(npc);
        if (f == null) {
            throw fail(npc.getName().getString() + " is not a titan right now.");
        }
        ServerWorld world = (ServerWorld) npc.getWorld();
        revert(npc, world, f, world.getServer().getOverworld().getTime());
        say(ctx.getSource(), npc.getName().getString() + " returned to normal.");
        return 1;
    }

    // ------------------------------------------------------------------ helpers

    private static MobEntity requireNpc(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        Entity e = EntityArgumentType.getEntity(ctx, "npc");
        if (e instanceof MobEntity m && isSmartNpc(m)) return m;
        throw fail(e.getName().getString() + " is not a Smart NPC.");
    }

    private static LivingEntity findEnemy(ServerWorld world, Entity self) {
        LivingEntity titan = nearest(world, self, ENEMY_RANGE, e -> isWildTitan(e));
        if (titan != null) return titan;
        return nearest(world, self, ENEMY_RANGE,
                e -> e instanceof HostileEntity && !isAotTitan(e) && !isSmartNpc(e));
    }

    private static LivingEntity nearest(ServerWorld world, Entity self, double range, Predicate<LivingEntity> test) {
        List<LivingEntity> found = world.getEntitiesByClass(
                LivingEntity.class,
                self.getBoundingBox().expand(range),
                e -> e != self && e.isAlive() && test.test(e));
        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (LivingEntity e : found) {
            double d = self.squaredDistanceTo(e);
            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }

    private static boolean isSmartNpc(Entity e) {
        Identifier id = Registries.ENTITY_TYPE.getId(e.getType());
        return id.getNamespace().equals("smart_npc")
                && id.getPath().contains("npc")
                && !id.getPath().contains("bobber");
    }

    private static boolean isAotTitan(Entity e) {
        Identifier id = Registries.ENTITY_TYPE.getId(e.getType());
        return id.getNamespace().equals(AOT) && isTitanPath(id.getPath());
    }

    private static boolean isWildTitan(Entity e) {
        return isAotTitan(e) && !e.getCommandTags().contains(TAG_TITAN_FORM);
    }

    private static boolean isTitanPath(String p) {
        return (p.contains("titan") || EXTRA_PURE.contains(p))
                && !p.endsWith("_nape")
                && !p.endsWith("_eye")
                && !p.contains("dummy");
    }

    private static boolean isRegisteredTitan(String path) {
        return isTitanPath(path) && Registries.ENTITY_TYPE.containsId(Identifier.of(AOT, path));
    }

    private static String cleanPath(String s) {
        String p = s.toLowerCase();
        int colon = p.indexOf(':');
        return colon >= 0 ? p.substring(colon + 1) : p;
    }

    private static String pretty(String path) {
        return path.replace('_', ' ');
    }

    private static boolean isProvoked(MobEntity npc, PlayerEntity player, long now) {
        Long t = PROVOKED.get(key(npc, player));
        return t != null && now - t <= PROVOKED_TICKS;
    }

    private static String key(Entity npc, Entity player) {
        return npc.getUuidAsString() + "|" + player.getUuidAsString();
    }

    /** Finds the Smart NPC inventory by reflection, so Smart NPC is not needed at compile time. */
    private static SimpleInventory findInventory(Entity e) {
        try {
            Method m = e.getClass().getMethod("getInventory");
            Object r = m.invoke(e);
            if (r instanceof SimpleInventory inv) return inv;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        try {
            Class<?> utils = Class.forName("com.pla.smart_npc.util.InventoryUtils");
            Method m = utils.getMethod("getTrackedInventory", Entity.class);
            Object r = m.invoke(null, e);
            if (r instanceof SimpleInventory inv) return inv;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return null;
    }

    private static void broadcast(ServerWorld world, String msg) {
        world.getServer().getPlayerManager().broadcast(Text.literal(msg), false);
    }

    private static void say(ServerCommandSource src, String msg) {
        src.sendFeedback(() -> Text.literal(msg), false);
    }

    private static CommandSyntaxException fail(String msg) {
        return new SimpleCommandExceptionType(Text.literal(msg)).create();
    }
}
