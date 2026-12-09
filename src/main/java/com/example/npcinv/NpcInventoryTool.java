package com.example.npcinv;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.command.CommandRegistryAccess;
import net.minecraft.command.CommandSource;
import net.minecraft.command.argument.EntityArgumentType;
import net.minecraft.command.argument.ItemStackArgument;
import net.minecraft.command.argument.ItemStackArgumentType;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;

import java.lang.reflect.Method;
import java.util.Arrays;

public class NpcInventoryTool implements ModInitializer {

    private static final String[] SLOT_NAMES = {"mainhand", "offhand", "head", "chest", "legs", "feet"};

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register(
                (dispatcher, registryAccess, environment) -> register(dispatcher, registryAccess));
    }

    private static void register(CommandDispatcher<ServerCommandSource> d, CommandRegistryAccess access) {
        d.register(CommandManager.literal("npcinv")
                .requires(s -> s.hasPermissionLevel(2))

                .then(CommandManager.literal("list")
                        .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                .executes(ctx -> list(ctx))))

                .then(CommandManager.literal("inv")
                        .then(CommandManager.literal("set")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .then(CommandManager.argument("slot", IntegerArgumentType.integer(0))
                                                .then(CommandManager.argument("item", ItemStackArgumentType.itemStack(access))
                                                        .executes(ctx -> invSet(ctx, 1))
                                                        .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 99))
                                                                .executes(ctx -> invSet(ctx, IntegerArgumentType.getInteger(ctx, "count"))))))))
                        .then(CommandManager.literal("give")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .then(CommandManager.argument("item", ItemStackArgumentType.itemStack(access))
                                                .executes(ctx -> invGive(ctx, 1))
                                                .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 99))
                                                        .executes(ctx -> invGive(ctx, IntegerArgumentType.getInteger(ctx, "count")))))))
                        .then(CommandManager.literal("clear")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .executes(ctx -> invClear(ctx, -1))
                                        .then(CommandManager.argument("slot", IntegerArgumentType.integer(0))
                                                .executes(ctx -> invClear(ctx, IntegerArgumentType.getInteger(ctx, "slot")))))))

                .then(CommandManager.literal("equip")
                        .then(CommandManager.literal("set")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .then(CommandManager.argument("slot", StringArgumentType.word())
                                                .suggests((c, b) -> CommandSource.suggestMatching(Arrays.asList(SLOT_NAMES), b))
                                                .then(CommandManager.argument("item", ItemStackArgumentType.itemStack(access))
                                                        .executes(ctx -> equipSet(ctx, 1))
                                                        .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 99))
                                                                .executes(ctx -> equipSet(ctx, IntegerArgumentType.getInteger(ctx, "count"))))))))
                        .then(CommandManager.literal("clear")
                                .then(CommandManager.argument("npc", EntityArgumentType.entity())
                                        .then(CommandManager.argument("slot", StringArgumentType.word())
                                                .suggests((c, b) -> CommandSource.suggestMatching(Arrays.asList(SLOT_NAMES), b))
                                                .executes(ctx -> equipClear(ctx)))))));
    }

    private static int list(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        ServerCommandSource src = ctx.getSource();
        Entity npc = EntityArgumentType.getEntity(ctx, "npc");
        say(src, "== " + npc.getName().getString() + " ==");

        if (npc instanceof LivingEntity living) {
            say(src, "Equipment:");
            for (String name : SLOT_NAMES) {
                say(src, "  " + name + ": " + describe(living.getEquippedStack(parseSlot(name))));
            }
        }

        SimpleInventory inv = findInventory(npc);
        if (inv == null) {
            say(src, "No NPC inventory found on this entity.");
            return 1;
        }
        say(src, "Inventory (" + inv.size() + " slots):");
        int used = 0;
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getStack(i);
            if (!s.isEmpty()) {
                used++;
                say(src, "  [" + i + "] " + describe(s));
            }
        }
        if (used == 0) say(src, "  (empty)");
        return used;
    }

    private static int invSet(CommandContext<ServerCommandSource> ctx, int count) throws CommandSyntaxException {
        Entity npc = EntityArgumentType.getEntity(ctx, "npc");
        SimpleInventory inv = requireInventory(npc);
        int slot = IntegerArgumentType.getInteger(ctx, "slot");
        if (slot >= inv.size()) {
            throw fail("Slot " + slot + " is out of range (0-" + (inv.size() - 1) + ").");
        }
        ItemStack stack = makeStack(ctx, count);
        inv.setStack(slot, stack);
        inv.markDirty();
        say(ctx.getSource(), "Set inventory slot " + slot + " of " + npc.getName().getString() + " to " + describe(stack));
        return 1;
    }

    private static int invGive(CommandContext<ServerCommandSource> ctx, int count) throws CommandSyntaxException {
        Entity npc = EntityArgumentType.getEntity(ctx, "npc");
        SimpleInventory inv = requireInventory(npc);
        ItemStack stack = makeStack(ctx, count);
        int before = stack.getCount();
        ItemStack remainder = inv.addStack(stack.copy());
        inv.markDirty();
        int added = before - remainder.getCount();
        if (added <= 0) {
            throw fail(npc.getName().getString() + "'s inventory is full.");
        }
        say(ctx.getSource(), "Gave " + added + "x " + Registries.ITEM.getId(stack.getItem())
                + " to " + npc.getName().getString()
                + (remainder.isEmpty() ? "" : " (" + remainder.getCount() + " did not fit)"));
        return added;
    }

    private static int invClear(CommandContext<ServerCommandSource> ctx, int slot) throws CommandSyntaxException {
        Entity npc = EntityArgumentType.getEntity(ctx, "npc");
        SimpleInventory inv = requireInventory(npc);
        if (slot < 0) {
            inv.clear();
            inv.markDirty();
            say(ctx.getSource(), "Cleared the whole inventory of " + npc.getName().getString());
        } else {
            if (slot >= inv.size()) {
                throw fail("Slot " + slot + " is out of range (0-" + (inv.size() - 1) + ").");
            }
            inv.setStack(slot, ItemStack.EMPTY);
            inv.markDirty();
            say(ctx.getSource(), "Cleared slot " + slot + " of " + npc.getName().getString());
        }
        return 1;
    }

    private static int equipSet(CommandContext<ServerCommandSource> ctx, int count) throws CommandSyntaxException {
        Entity npc = EntityArgumentType.getEntity(ctx, "npc");
        LivingEntity living = requireLiving(npc);
        EquipmentSlot slot = parseSlotOrFail(StringArgumentType.getString(ctx, "slot"));
        ItemStack stack = makeStack(ctx, count);
        living.equipStack(slot, stack);
        say(ctx.getSource(), "Equipped " + describe(stack) + " in " + slot.getName() + " of " + npc.getName().getString());
        return 1;
    }

    private static int equipClear(CommandContext<ServerCommandSource> ctx) throws CommandSyntaxException {
        Entity npc = EntityArgumentType.getEntity(ctx, "npc");
        LivingEntity living = requireLiving(npc);
        EquipmentSlot slot = parseSlotOrFail(StringArgumentType.getString(ctx, "slot"));
        living.equipStack(slot, ItemStack.EMPTY);
        say(ctx.getSource(), "Cleared " + slot.getName() + " of " + npc.getName().getString());
        return 1;
    }

    private static ItemStack makeStack(CommandContext<ServerCommandSource> ctx, int count) throws CommandSyntaxException {
        ItemStackArgument arg = ItemStackArgumentType.getItemStackArgument(ctx, "item");
        int max = Math.max(1, arg.getItem().getMaxCount());
        return arg.createStack(Math.min(count, max), false);
    }

    private static EquipmentSlot parseSlot(String name) {
        return switch (name) {
            case "mainhand" -> EquipmentSlot.MAINHAND;
            case "offhand" -> EquipmentSlot.OFFHAND;
            case "head" -> EquipmentSlot.HEAD;
            case "chest" -> EquipmentSlot.CHEST;
            case "legs" -> EquipmentSlot.LEGS;
            case "feet" -> EquipmentSlot.FEET;
            default -> null;
        };
    }

    private static EquipmentSlot parseSlotOrFail(String name) throws CommandSyntaxException {
        EquipmentSlot s = parseSlot(name.toLowerCase());
        if (s == null) {
            throw fail("Unknown equipment slot '" + name + "'. Use: " + String.join(", ", SLOT_NAMES));
        }
        return s;
    }

    private static LivingEntity requireLiving(Entity e) throws CommandSyntaxException {
        if (e instanceof LivingEntity l) return l;
        throw fail(e.getName().getString() + " is not a living entity.");
    }

    private static SimpleInventory requireInventory(Entity e) throws CommandSyntaxException {
        SimpleInventory inv = findInventory(e);
        if (inv == null) {
            throw fail(e.getName().getString() + " has no accessible NPC inventory (is it a Smart NPC?).");
        }
        return inv;
    }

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

    private static String describe(ItemStack s) {
        if (s.isEmpty()) return "empty";
        return s.getCount() + "x " + Registries.ITEM.getId(s.getItem());
    }

    private static void say(ServerCommandSource src, String msg) {
        src.sendFeedback(() -> Text.literal(msg), false);
    }

    private static CommandSyntaxException fail(String msg) {
        return new SimpleCommandExceptionType(Text.literal(msg)).create();
    }
}
