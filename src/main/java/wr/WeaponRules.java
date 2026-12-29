package wr;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;

public class WeaponRules implements ModInitializer {
    static class Rule {
        int cooldownSeconds = 0;
        Map<String, Integer> maxLevels = new HashMap<>(); // enchantment id -> max, 0 = banned
    }
    static class Config { Map<String, Rule> items = new LinkedHashMap<>(); }

    private static final String[] ENCHANTS = {
        "density", "breach", "wind_burst", "sharpness", "smite", "bane_of_arthropods",
        "fire_aspect", "knockback", "looting", "sweeping_edge", "lunge", "impaling",
        "loyalty", "riptide", "channeling", "power", "punch", "flame", "infinity",
        "multishot", "piercing", "quick_charge", "unbreaking", "mending"
    };
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("weaponrules.json");
    private Config config = new Config();
    private int ticks;

    @Override
    public void onInitialize() {
        load();

        AttackEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (!(player instanceof ServerPlayer sp) || sp.isSpectator()) return InteractionResult.PASS;
            ItemStack stack = sp.getItemInHand(hand);
            Rule rule = ruleFor(stack);
            if (rule == null) return InteractionResult.PASS;
            enforce(stack, rule);
            if (rule.cooldownSeconds > 0) {
                if (sp.getCooldowns().isOnCooldown(stack)) return InteractionResult.FAIL;
                sp.getCooldowns().addCooldown(stack, rule.cooldownSeconds * 20);
            }
            return InteractionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 10 != 0) return;
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                var inv = p.getInventory();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    ItemStack stack = inv.getItem(i);
                    Rule rule = ruleFor(stack);
                    if (rule != null) enforce(stack, rule);
                }
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> {
            var cooldown = Commands.literal("cooldown");
            for (int s = 0; s <= 60; s++) {
                final int seconds = s;
                cooldown.then(Commands.literal(String.valueOf(s)).executes(c -> edit(c, rule -> rule.cooldownSeconds = seconds)));
            }
            var limit = Commands.literal("limit");
            for (String name : ENCHANTS) {
                LiteralArgumentBuilder<CommandSourceStack> node = Commands.literal(name);
                for (int l = 0; l <= 5; l++) {
                    final int max = l;
                    node.then(Commands.literal(String.valueOf(l)).executes(c -> edit(c, rule -> rule.maxLevels.put("minecraft:" + name, max))));
                }
                node.then(Commands.literal("off").executes(c -> edit(c, rule -> rule.maxLevels.remove("minecraft:" + name))));
                limit.then(node);
            }
            dispatcher.register(Commands.literal("wr")
                .then(cooldown)
                .then(limit)
                .then(Commands.literal("clear").executes(this::clear))
                .then(Commands.literal("list").executes(c -> {
                    if (!allowed(c.getSource())) return 0;
                    say(c.getSource(), GSON.toJson(config.items));
                    return 1;
                }))
                .then(Commands.literal("reload").executes(c -> {
                    if (!allowed(c.getSource())) return 0;
                    load();
                    say(c.getSource(), "Weapon rules reloaded.");
                    return 1;
                })));
        });
    }

    private boolean allowed(CommandSourceStack source) {
        ServerPlayer p = source.getPlayer();
        if (p == null || source.getServer().getPlayerList().isOp(p.nameAndId())) return true;
        source.sendFailure(Component.literal("Only ops can use this."));
        return false;
    }

    private static void say(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal(text), false);
    }

    private static String heldId(CommandSourceStack source) {
        ServerPlayer p = source.getPlayer();
        if (p == null || p.getMainHandItem().isEmpty()) {
            source.sendFailure(Component.literal("Hold the weapon in your main hand (in game)."));
            return null;
        }
        return BuiltInRegistries.ITEM.getKey(p.getMainHandItem().getItem()).toString();
    }

    private int edit(CommandContext<CommandSourceStack> c, java.util.function.Consumer<Rule> change) {
        if (!allowed(c.getSource())) return 0;
        String id = heldId(c.getSource());
        if (id == null) return 0;
        Rule rule = config.items.computeIfAbsent(id, k -> new Rule());
        change.accept(rule);
        save();
        say(c.getSource(), id + ": " + GSON.toJson(rule));
        return 1;
    }

    private int clear(CommandContext<CommandSourceStack> c) {
        if (!allowed(c.getSource())) return 0;
        String id = heldId(c.getSource());
        if (id == null) return 0;
        config.items.remove(id);
        save();
        say(c.getSource(), "Cleared rules for " + id);
        return 1;
    }

    private Rule ruleFor(ItemStack stack) {
        if (stack.isEmpty()) return null;
        return config.items.get(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
    }

    private static void enforce(ItemStack stack, Rule rule) {
        Map<Holder<Enchantment>, Integer> changes = new HashMap<>();
        for (var entry : stack.getEnchantments().entrySet()) {
            Holder<Enchantment> holder = entry.getKey();
            String id = holder.unwrapKey().map(k -> k.identifier().toString()).orElse("");
            Integer max = rule.maxLevels.get(id);
            if (max != null && entry.getIntValue() > max) changes.put(holder, max);
        }
        if (!changes.isEmpty()) {
            EnchantmentHelper.updateEnchantments(stack, m -> changes.forEach(m::set));
        }
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            Config read = GSON.fromJson(Files.readString(file), Config.class);
            if (read != null && read.items != null) config = read;
        } catch (IOException | com.google.gson.JsonParseException e) {
            System.err.println("[weaponrules] Could not read config: " + e.getMessage());
        }
    }

    private void save() {
        try {
            Files.writeString(file, GSON.toJson(config));
        } catch (IOException e) {
            System.err.println("[weaponrules] Could not save config: " + e.getMessage());
        }
    }
}
