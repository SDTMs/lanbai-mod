package com.lanbai.script;

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;

import java.util.HashMap;
import java.util.Map;

/**
 * 把 MC 事件桥接到 DSL 引擎。
 * 脚本里写 `on living_hurt(e) { ... }` 就会在这里被触发。
 */
public final class ScriptEvents {

    private ScriptEvents() {
    }

    public static void register() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity.level() instanceof ServerLevel level) {
                Map<String, Object> ev = new HashMap<>();
                ev.put("damage", (double) amount);
                ev.put("damage_type", source.getMsgId());
                if (source.getEntity() != null) ev.put("attacker", source.getEntity());
                LanbaiScriptEngine.INSTANCE.fire("living_hurt", level, source.getEntity(), entity, ev);
            }
            return true;
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity.level() instanceof ServerLevel level) {
                LanbaiScriptEngine.INSTANCE.fire("entity_death", level, source.getEntity(), entity);
            }
        });

        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world instanceof ServerLevel level) {
                Map<String, Object> ev = new HashMap<>();
                ev.put("item_id", BuiltInRegistries.ITEM
                        .getKey(player.getItemInHand(hand).getItem()).toString());
                LanbaiScriptEngine.INSTANCE.fire("entity_attack", level, player, entity, ev);
            }
            return InteractionResult.PASS;
        });

        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, be) -> {
            if (world instanceof ServerLevel level) {
                Map<String, Object> ev = new HashMap<>();
                ev.put("block_x", (double) pos.getX());
                ev.put("block_y", (double) pos.getY());
                ev.put("block_z", (double) pos.getZ());
                ev.put("block_id", net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getKey(state.getBlock()).toString());
                LanbaiScriptEngine.INSTANCE.fire("block_break", level, player, player, ev);
            }
        });

        // 右键方块：带坐标
        net.fabricmc.fabric.api.event.player.UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world instanceof ServerLevel level) {
                Map<String, Object> ev = new HashMap<>();
                var pos = hit.getBlockPos();
                ev.put("block_x", (double) pos.getX());
                ev.put("block_y", (double) pos.getY());
                ev.put("block_z", (double) pos.getZ());
                ev.put("block_id", net.minecraft.core.registries.BuiltInRegistries.BLOCK
                        .getKey(level.getBlockState(pos).getBlock()).toString());
                ev.put("item_id", net.minecraft.core.registries.BuiltInRegistries.ITEM
                        .getKey(player.getItemInHand(hand).getItem()).toString());
                LanbaiScriptEngine.INSTANCE.fire("block_use", level, player, player, ev);
            }
            return net.minecraft.world.InteractionResult.PASS;
        });

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world instanceof ServerLevel level) {
                Map<String, Object> ev = new HashMap<>();
                ev.put("item_id", BuiltInRegistries.ITEM
                        .getKey(player.getItemInHand(hand).getItem()).toString());
                ev.put("sneaking", player.isShiftKeyDown());
                ev.put("on_ground", player.onGround());
                ev.put("fall_distance", player.fallDistance);
                LanbaiScriptEngine.INSTANCE.fire("item_use", level, player, player, ev);
            }
            return InteractionResultHolder.pass(player.getItemInHand(hand));
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (p.level() instanceof ServerLevel level) {
                    LanbaiScriptEngine.INSTANCE.fire("player_tick", level, p, p);
                }
            }
        });
    }

    /** 供命令手动触发调试 */
    public static void fireDebug(ServerLevel level, Entity source, Entity targetu) {
        LanbaiScriptEngine.INSTANCE.fire("debug", level, source, targetu);
    }
}
