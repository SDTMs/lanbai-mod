package com.lanbai.script;

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;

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
                LanbaiScriptEngine.INSTANCE.fire("living_hurt", level, source.getEntity(), entity);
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
                LanbaiScriptEngine.INSTANCE.fire("entity_attack", level, player, entity);
            }
            return InteractionResult.PASS;
        });

        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, be) -> {
            if (world instanceof ServerLevel level) {
                LanbaiScriptEngine.INSTANCE.fire("block_break", level, player, player);
            }
        });

        UseItemCallback.EVENT.register((player, world, hand) -> {
            if (world instanceof ServerLevel level) {
                LanbaiScriptEngine.INSTANCE.fire("item_use", level, player, player);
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
