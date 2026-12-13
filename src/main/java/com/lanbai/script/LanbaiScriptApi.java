package com.lanbai.script;

import com.lanbai.script.LanbaiScriptVm.ApiFunction;
import com.lanbai.script.LanbaiScriptVm.ApiRegistry;
import com.lanbai.script.LanbaiScriptVm.ScriptContext;
import com.lanbai.script.LanbaiScriptVm.ScriptException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class LanbaiScriptApi {
    private static final System.Logger LOGGER =
            System.getLogger(LanbaiScriptApi.class.getName());

    private LanbaiScriptApi() {
    }

    public static void registerAll(ApiRegistry reg) {
        Objects.requireNonNull(reg, "reg");

        register(reg, "entity.uuid_string", 1,
                (ctx, args) -> asEntity(args, 0).getUUID().toString());
        register(reg, "entity.name", 1,
                (ctx, args) -> asEntity(args, 0).getName().getString());
        // ---- 事件上下文 ----
        register(reg, "event.num", 1,
                (ctx, args) -> ctx.event.getOrDefault(asString(args, 0), 0.0));
        register(reg, "event.str", 1,
                (ctx, args) -> String.valueOf(
                        ctx.event.getOrDefault(asString(args, 0), "")));
        register(reg, "event.entity", 1, (ctx, args) -> {
            Object v = ctx.event.get(asString(args, 0));
            return v instanceof Entity ? v : null;
        });

        // ---- 实体状态 ----
        register(reg, "entity.sneaking", 1,
                (ctx, args) -> asEntity(args, 0) instanceof net.minecraft.world.entity.player.Player p
                        && p.isShiftKeyDown());
        register(reg, "entity.on_ground", 1,
                (ctx, args) -> asEntity(args, 0).onGround());
        register(reg, "entity.set_fall_distance", 2, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            entity.fallDistance = asDouble(args, 1).floatValue();
            return null;
        });

        register(reg, "entity.fall_distance", 1,
                (ctx, args) -> (double) asEntity(args, 0).fallDistance);
        register(reg, "entity.set_sneaking", 2, (ctx, args) -> {
            Entity e = asEntity(args, 0);
            if (e instanceof net.minecraft.world.entity.player.Player p) p.setShiftKeyDown(asBoolean(args, 1));
            return null;
        });

        // ---- 底层能力：方块 / 传送 / 配方 ----
        register(reg, "world.ban_recipe", 2, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            String recipeId = asString(args, 1);
            var server = level.getServer();
            var path = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                    .resolve("datapacks/lanbai/data/minecraft/recipes/" + recipeId + ".json");
            try {
                java.nio.file.Files.createDirectories(path.getParent());
                java.nio.file.Files.writeString(path,
                        "{\"type\":\"minecraft:crafting_shaped\",\"pattern\":[\"###\",\"###\",\"###\"],"
                        + "\"key\":{\"#\":{\"item\":\"minecraft:bedrock\"}},"
                        + "\"result\":{\"item\":\"minecraft:stone\",\"count\":1}}",
                        java.nio.charset.StandardCharsets.UTF_8);
                server.getCommands().performPrefixedCommand(
                        server.createCommandSourceStack(), "reload");
                return true;
            } catch (Exception ex) {
                return false;
            }
        });

        register(reg, "world.teleport_dimension", 2, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            String dimId = asString(args, 1);
            var server = entity.getServer();
            if (server == null) return false;
            for (ServerLevel target : server.getAllLevels()) {
                if (target.dimension().location().toString().equals(dimId)) {
                    if (entity instanceof net.minecraft.server.level.ServerPlayer sp) {
                        sp.teleportTo(target, sp.getX(), sp.getY(), sp.getZ(), sp.getYRot(), sp.getXRot());
                        return true;
                    }
                    return false;
                }
            }
            return false;
        });

        register(reg, "world.place_structure", 5, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            String structureId = asString(args, 1);
            int x = asInt(args, 2);
            int y = asInt(args, 3);
            int z = asInt(args, 4);
            var server = level.getServer();
            if (server == null) return false;
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(),
                    "place structure " + structureId + " " + x + " " + y + " " + z);
            return true;
        });

        register(reg, "entity.rotate", 3, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            float yaw = asDouble(args, 1).floatValue();
            float pitch = asDouble(args, 2).floatValue();
            entity.setYRot(yaw);
            entity.setXRot(pitch);
            return null;
        });

        register(reg, "entity.set_max_health", 2, (ctx, args) -> {
            LivingEntity entity = asLiving(args, 0);
            double value = asDouble(args, 1).doubleValue();
            var attr = BuiltInRegistries.ATTRIBUTE.get(
                    net.minecraft.resources.ResourceLocation.tryParse("minecraft:generic.max_health"));
            if (attr == null) return null;
            var inst = entity.getAttribute(attr);
            if (inst != null) {
                inst.setBaseValue(value);
                if (entity.getHealth() > value) entity.setHealth((float) value);
            }
            return null;
        });

        register(reg, "entity.set_armor", 2, (ctx, args) -> {
            LivingEntity entity = asLiving(args, 0);
            double value = asDouble(args, 1).doubleValue();
            var attr = BuiltInRegistries.ATTRIBUTE.get(
                    net.minecraft.resources.ResourceLocation.tryParse("minecraft:generic.armor"));
            if (attr == null) return null;
            var inst = entity.getAttribute(attr);
            if (inst != null) inst.setBaseValue(value);
            return null;
        });

        register(reg, "entity.set_flying", 2, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            if (entity instanceof net.minecraft.server.level.ServerPlayer sp) {
                sp.getAbilities().mayfly = asBoolean(args, 1);
                if (!asBoolean(args, 1)) sp.getAbilities().flying = false;
                sp.onUpdateAbilities();
            }
            return null;
        });

        // ---- 物品 NBT / 背包操作（模因类收容物必需）----
        register(reg, "item.nbt", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            String key = asString(args, 1);
            if (!(entity instanceof net.minecraft.world.entity.LivingEntity le)) return "";
            var stack = le.getMainHandItem();
            if (stack.isEmpty() || stack.getTag() == null) return "";
            return stack.getTag().getString(key);
        });

        register(reg, "item.nbt_any", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            String key = asString(args, 1);
            if (!(entity instanceof net.minecraft.world.entity.player.Player p)) return "";
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                var stack = p.getInventory().getItem(i);
                if (stack.isEmpty() || stack.getTag() == null) continue;
                String val = stack.getTag().getString(key);
                if (!val.isEmpty()) return val;
            }
            return "";
        });

        register(reg, "item.display_name", 1, (ctx, args) -> {
            var entity = asEntity(args, 0);
            if (!(entity instanceof net.minecraft.world.entity.LivingEntity le)) return "";
            return le.getMainHandItem().getHoverName().getString();
        });

        register(reg, "player.has_item", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            String itemId = asString(args, 1);
            if (!(entity instanceof net.minecraft.world.entity.player.Player p)) return false;
            var target = BuiltInRegistries.ITEM.get(
                    net.minecraft.resources.ResourceLocation.tryParse(itemId));
            if (target == null) return false;
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                if (p.getInventory().getItem(i).getItem() == target) return true;
            }
            return false;
        });

        register(reg, "player.remove_item", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            String itemId = asString(args, 1);
            if (!(entity instanceof net.minecraft.world.entity.player.Player p)) return false;
            var target = BuiltInRegistries.ITEM.get(
                    net.minecraft.resources.ResourceLocation.tryParse(itemId));
            if (target == null) return false;
            boolean removed = false;
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                if (p.getInventory().getItem(i).getItem() == target) {
                    p.getInventory().setItem(i, net.minecraft.world.item.ItemStack.EMPTY);
                    removed = true;
                    break;
                }
            }
            return removed;
        });

        register(reg, "player.count_item", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            String itemId = asString(args, 1);
            if (!(entity instanceof net.minecraft.world.entity.player.Player p)) return 0.0;
            var target = BuiltInRegistries.ITEM.get(
                    net.minecraft.resources.ResourceLocation.tryParse(itemId));
            if (target == null) return 0.0;
            int n = 0;
            for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
                if (p.getInventory().getItem(i).getItem() == target) n++;
            }
            return (double) n;
        });

        register(reg, "item.make", 3, (ctx, args) -> {
            String itemId = asString(args, 0);
            String name = asString(args, 1);
            String tagText = asString(args, 2);
            var item = BuiltInRegistries.ITEM.get(
                    net.minecraft.resources.ResourceLocation.tryParse(itemId));
            if (item == null) return null;
            var stack = new net.minecraft.world.item.ItemStack(item, 1);
            if (!name.isEmpty()) stack.setHoverName(Component.literal(name));
            if (!tagText.isEmpty()) {
                int idx = tagText.indexOf('=');
                if (idx > 0) {
                    stack.getOrCreateTag().putString(tagText.substring(0, idx), tagText.substring(idx + 1));
                }
            }
            return stack;
        });

        register(reg, "item.give_stack", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            if (!(entity instanceof net.minecraft.world.entity.player.Player p)) return false;
            if (!(args.get(1) instanceof net.minecraft.world.item.ItemStack stack)) return false;
            if (!p.getInventory().add(stack)) p.drop(stack, false);
            return true;
        });

        register(reg, "entity.transform", 2, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            String typeId = asString(args, 1);
            var type = BuiltInRegistries.ENTITY_TYPE.getOptional(
                    net.minecraft.resources.ResourceLocation.tryParse(typeId)).orElse(null);
            if (type == null) return false;
            if (!(entity.level() instanceof ServerLevel serverLevel)) return false;
            var newEntity = type.create(serverLevel);
            if (newEntity == null) return false;
            newEntity.moveTo(entity.getX(), entity.getY(), entity.getZ(),
                    entity.getYRot(), entity.getXRot());
            serverLevel.addFreshEntity(newEntity);
            entity.discard();
            return newEntity.getUUID().toString();
        });

        register(reg, "entity.set_on_fire", 2, (ctx, args) -> {
            var entity = asEntity(args, 0);
            entity.setSecondsOnFire(asInt(args, 1));
            return null;
        });

        register(reg, "entity.level", 1, (ctx, args) -> asEntity(args, 0).level());

        register(reg, "entity.health", 1,
                (ctx, args) -> (double) asLiving(args, 0).getHealth());
        register(reg, "entity.set_health", 2, (ctx, args) -> {
            LivingEntity entity = asLiving(args, 0);
            entity.setHealth(asFloat(args, 1));
            return true;
        });
        register(reg, "entity.max_health", 1,
                (ctx, args) -> (double) asLiving(args, 0).getMaxHealth());
        register(reg, "entity.is_alive", 1,
                (ctx, args) -> asEntity(args, 0).isAlive());

        register(reg, "entity.damage", 3, (ctx, args) -> {
            Entity target = asEntity(args, 0);
            float amount = nonNegativeFloat(args, 1);
            Entity source = asEntity(args, 2);

            if (source instanceof Player player) {
                return target.hurt(target.damageSources().playerAttack(player), amount);
            }
            if (source instanceof LivingEntity living) {
                return target.hurt(target.damageSources().mobAttack(living), amount);
            }
            return target.hurt(
                    target.damageSources().indirectMagic(source, source), amount);
        });

        register(reg, "entity.kill", 1, (ctx, args) -> {
            asEntity(args, 0).kill();
            return true;
        });

        register(reg, "entity.teleport", 4, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            double x = asDouble(args, 1);
            double y = asDouble(args, 2);
            double z = asDouble(args, 3);
            if (entity instanceof ServerPlayer player) {
                player.connection.teleport(
                        x, y, z, player.getYRot(), player.getXRot());
            } else {
                entity.teleportTo(x, y, z);
            }
            return true;
        });

        register(reg, "entity.pos_x", 1,
                (ctx, args) -> asEntity(args, 0).getX());
        register(reg, "entity.pos_y", 1,
                (ctx, args) -> asEntity(args, 0).getY());
        register(reg, "entity.pos_z", 1,
                (ctx, args) -> asEntity(args, 0).getZ());
        register(reg, "entity.velocity_x", 1,
                (ctx, args) -> asEntity(args, 0).getDeltaMovement().x);
        register(reg, "entity.velocity_y", 1,
                (ctx, args) -> asEntity(args, 0).getDeltaMovement().y);
        register(reg, "entity.velocity_z", 1,
                (ctx, args) -> asEntity(args, 0).getDeltaMovement().z);

        register(reg, "entity.set_velocity", 4, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            entity.setDeltaMovement(new Vec3(
                    asDouble(args, 1),
                    asDouble(args, 2),
                    asDouble(args, 3)));
            entity.hasImpulse = true;
            entity.hurtMarked = true;
            return true;
        });

        register(reg, "entity.push", 4, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            entity.push(
                    asDouble(args, 1),
                    asDouble(args, 2),
                    asDouble(args, 3));
            entity.hasImpulse = true;
            entity.hurtMarked = true;
            return true;
        });

        register(reg, "entity.add_effect", 4, (ctx, args) -> {
            LivingEntity entity = asLiving(args, 0);
            ResourceLocation id = asId(args, 1);
            MobEffect effect = BuiltInRegistries.MOB_EFFECT.getOptional(id)
                    .orElseThrow(() -> error("Unknown effect: " + id));
            int level = asInt(args, 2);
            int ticks = asInt(args, 3);
            if (level < 1 || ticks < 0) {
                throw error("Effect level must be >= 1 and ticks must be >= 0");
            }
            return entity.addEffect(new MobEffectInstance(effect, ticks, level - 1));
        });

        register(reg, "entity.clear_effects", 1,
                (ctx, args) -> asLiving(args, 0).removeAllEffects());

        register(reg, "entity.set_attr", 4, (ctx, args) -> {
            LivingEntity entity = asLiving(args, 0);
            ResourceLocation id = asId(args, 1);
            double value = asDouble(args, 2);
            String mode = asString(args, 3);

            AttributeModifier.Operation operation = switch (mode) {
                case "add" -> AttributeModifier.Operation.ADDITION;
                case "mul_base" -> AttributeModifier.Operation.MULTIPLY_BASE;
                case "mul_total" -> AttributeModifier.Operation.MULTIPLY_TOTAL;
                default -> throw error("Unknown attribute mode: " + mode);
            };

            Attribute attribute = BuiltInRegistries.ATTRIBUTE.getOptional(id)
                    .orElseThrow(() -> error("Unknown attribute: " + id));
            AttributeInstance instance = entity.getAttribute(attribute);
            if (instance == null) {
                throw error("Entity does not have attribute: " + id);
            }

            String modifierName = "lanbai.script:" + id + ":" + mode;
            UUID modifierId = UUID.nameUUIDFromBytes(
                    modifierName.getBytes(StandardCharsets.UTF_8));
            instance.removeModifier(modifierId);
            instance.addTransientModifier(new AttributeModifier(
                    modifierId, modifierName, value, operation));
            return true;
        });

        register(reg, "entity.set_glowing", 2, (ctx, args) -> {
            asEntity(args, 0).setGlowingTag(asBoolean(args, 1));
            return true;
        });
        register(reg, "entity.set_invisible", 2, (ctx, args) -> {
            asEntity(args, 0).setInvisible(asBoolean(args, 1));
            return true;
        });
        register(reg, "entity.set_no_ai", 2, (ctx, args) -> {
            Entity entity = asEntity(args, 0);
            boolean value = asBoolean(args, 1);
            if (!(entity instanceof Mob mob)) {
                throw error("Entity must be a Mob");
            }
            mob.setNoAi(value);
            return true;
        });
        register(reg, "entity.invulnerable", 2, (ctx, args) -> {
            asEntity(args, 0).setInvulnerable(asBoolean(args, 1));
            return true;
        });

        register(reg, "entity.spawn", 5, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            ResourceLocation id = asId(args, 1);
            double x = asDouble(args, 2);
            double y = asDouble(args, 3);
            double z = asDouble(args, 4);
            EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(id)
                    .orElseThrow(() -> error("Unknown entity type: " + id));
            Entity entity = type.create(level);
            if (entity == null) {
                throw error("Cannot create entity type: " + id);
            }
            entity.moveTo(x, y, z, 0.0F, 0.0F);
            if (!level.addFreshEntity(entity)) {
                entity.discard();
                throw error("Cannot spawn entity type: " + id);
            }
            return entity;
        });

        register(reg, "entity.nearby", 6, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            double x = asDouble(args, 1);
            double y = asDouble(args, 2);
            double z = asDouble(args, 3);
            double radius = asDouble(args, 4);
            String filter = asString(args, 5);
            if (radius < 0.0) {
                throw error("Radius must be >= 0");
            }
            if (!Double.isFinite(x - radius)
                    || !Double.isFinite(x + radius)
                    || !Double.isFinite(y - radius)
                    || !Double.isFinite(y + radius)
                    || !Double.isFinite(z - radius)
                    || !Double.isFinite(z + radius)) {
                throw error("Entity search bounds are too large");
            }

            EntityType<?> type;
            if ("*".equals(filter)) {
                type = null;
            } else {
                ResourceLocation id = parseId(filter);
                type = BuiltInRegistries.ENTITY_TYPE.getOptional(id)
                        .orElseThrow(() -> error("Unknown entity type: " + id));
            }

            AABB bounds = new AABB(
                    x - radius, y - radius, z - radius,
                    x + radius, y + radius, z + radius);
            List<Entity> found = level.getEntities(
                    (Entity) null,
                    bounds,
                    entity -> (type == null || entity.getType() == type)
                            && Math.hypot(
                                    Math.hypot(entity.getX() - x, entity.getY() - y),
                                    entity.getZ() - z) <= radius);
            return new ArrayList<Object>(found);
        });

        register(reg, "entity.find_by_uuid", 2, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            UUID uuid = asUuid(asString(args, 1));
            Entity entity = level.getEntity(uuid);
            if (entity == null) {
                throw error("Entity not found in dimension "
                        + level.dimension().location() + ": " + uuid);
            }
            return entity;
        });

        register(reg, "entity.heal", 2, (ctx, args) -> {
            asLiving(args, 0).heal(nonNegativeFloat(args, 1));
            return true;
        });
        register(reg, "entity.set_custom_name", 2, (ctx, args) -> {
            asEntity(args, 0).setCustomName(Component.literal(asString(args, 1)));
            return true;
        });

        register(reg, "world.time", 1,
                (ctx, args) -> (double) asLevel(args, 0).getDayTime());
        register(reg, "world.set_time", 2, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            double value = asDouble(args, 1);
            if (value != Math.rint(value)
                    || value < -0x1.0p63
                    || value >= 0x1.0p63) {
                throw error("Time must be an integer within the long range");
            }
            level.setDayTime((long) value);
            return true;
        });

        register(reg, "world.weather", 2, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            String mode = asString(args, 1);
            switch (mode) {
                case "clear" -> level.setWeatherParameters(6000, 0, false, false);
                case "rain" -> level.setWeatherParameters(0, 6000, true, false);
                case "thunder" -> level.setWeatherParameters(0, 6000, true, true);
                default -> throw error("Unknown weather mode: " + mode);
            }
            return true;
        });

        register(reg, "world.block", 4, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            BlockPos pos = asBlockPos(level, args, 1);
            return BuiltInRegistries.BLOCK
                    .getKey(level.getBlockState(pos).getBlock()).toString();
        });

        register(reg, "world.set_block", 5, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            BlockPos pos = asBlockPos(level, args, 1);
            Block block = asBlock(args, 4);
            return level.setBlock(pos, block.defaultBlockState(), 3);
        });

        register(reg, "world.fill", 8, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            BlockPos first = asBlockPos(level, args, 1);
            BlockPos second = asBlockPos(level, args, 4);
            BlockState state = asBlock(args, 7).defaultBlockState();

            int minX = Math.min(first.getX(), second.getX());
            int minY = Math.min(first.getY(), second.getY());
            int minZ = Math.min(first.getZ(), second.getZ());
            int maxX = Math.max(first.getX(), second.getX());
            int maxY = Math.max(first.getY(), second.getY());
            int maxZ = Math.max(first.getZ(), second.getZ());

            double changed = 0.0;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (long x = minX; x <= maxX; x++) {
                for (long y = minY; y <= maxY; y++) {
                    for (long z = minZ; z <= maxZ; z++) {
                        pos.set((int) x, (int) y, (int) z);
                        if (level.setBlock(pos, state, 3)) {
                            changed++;
                        }
                    }
                }
            }
            return changed;
        });

        register(reg, "world.explode", 5, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            double x = asDouble(args, 1);
            double y = asDouble(args, 2);
            double z = asDouble(args, 3);
            float power = nonNegativeFloat(args, 4);
            level.explode((Entity) null, x, y, z, power,
                    Level.ExplosionInteraction.TNT);
            return true;
        });

        register(reg, "world.play_sound", 7, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            double x = asDouble(args, 1);
            double y = asDouble(args, 2);
            double z = asDouble(args, 3);
            ResourceLocation id = asId(args, 4);
            float volume = nonNegativeFloat(args, 5);
            float pitch = nonNegativeFloat(args, 6);
            SoundEvent sound = BuiltInRegistries.SOUND_EVENT.getOptional(id)
                    .orElseThrow(() -> error("Unknown sound: " + id));
            level.playSound(
                    null, x, y, z, sound, SoundSource.MASTER, volume, pitch);
            return true;
        });

        register(reg, "world.particle", 6, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            double x = asDouble(args, 1);
            double y = asDouble(args, 2);
            double z = asDouble(args, 3);
            ResourceLocation id = asId(args, 4);
            int count = asInt(args, 5);
            if (count < 0) {
                throw error("Particle count must be >= 0");
            }

            ParticleType<?> particle = BuiltInRegistries.PARTICLE_TYPE
                    .getOptional(id)
                    .orElseThrow(() -> error("Unknown particle: " + id));
            if (!(particle instanceof SimpleParticleType simple)) {
                throw error("Particle requires additional parameters: " + id);
            }

            return (double) level.sendParticles(
                    simple, x, y, z, count, 0.0, 0.0, 0.0, 0.0);
        });

        register(reg, "world.run_command", 2, (ctx, args) -> {
            ServerLevel level = asLevel(args, 0);
            String command = asString(args, 1).strip();
            if (command.isEmpty() || "/".equals(command)) {
                throw error("Command must not be empty");
            }
            return (double) level.getServer().getCommands().performPrefixedCommand(
                    level.getServer().createCommandSourceStack()
                            .withLevel(level)
                            .withPermission(4)
                            .withSuppressedOutput(),
                    command);
        });

        register(reg, "world.dimension_id", 1,
                (ctx, args) -> asLevel(args, 0).dimension().location().toString());

        register(reg, "player.message", 2, (ctx, args) -> {
            asPlayer(args, 0).sendSystemMessage(
                    Component.literal(asString(args, 1)));
            return true;
        });

        register(reg, "player.give", 3, (ctx, args) -> {
            ServerPlayer player = asPlayer(args, 0);
            ResourceLocation id = asId(args, 1);
            int count = asInt(args, 2);
            if (count <= 0) {
                throw error("Item count must be > 0");
            }

            Item item = BuiltInRegistries.ITEM.getOptional(id)
                    .orElseThrow(() -> error("Unknown item: " + id));
            ItemStack sample = new ItemStack(item);
            if (sample.isEmpty()) {
                throw error("Cannot give empty item: " + id);
            }

            int maxStackSize = sample.getMaxStackSize();
            if (maxStackSize <= 0) {
                throw error("Invalid maximum stack size for item: " + id);
            }

            int remaining = count;
            while (remaining > 0) {
                int amount = Math.min(remaining, maxStackSize);
                ItemStack stack = new ItemStack(item, amount);
                player.getInventory().add(stack);
                if (!stack.isEmpty() && player.drop(stack, false) == null) {
                    throw error("Cannot drop remaining items for player: "
                            + player.getUUID());
                }
                remaining -= amount;
            }
            player.getInventory().setChanged();
            player.containerMenu.broadcastChanges();
            return true;
        });

        register(reg, "player.clear_inventory", 1, (ctx, args) -> {
            ServerPlayer player = asPlayer(args, 0);
            player.getInventory().clearContent();
            player.getInventory().setChanged();
            player.containerMenu.broadcastChanges();
            return true;
        });

        register(reg, "player.gamemode", 2, (ctx, args) -> {
            ServerPlayer player = asPlayer(args, 0);
            String mode = asString(args, 1).toLowerCase(Locale.ROOT);
            GameType gameType = switch (mode) {
                case "survival", "0" -> GameType.SURVIVAL;
                case "creative", "1" -> GameType.CREATIVE;
                case "adventure", "2" -> GameType.ADVENTURE;
                case "spectator", "3" -> GameType.SPECTATOR;
                default -> throw error("Unknown game mode: " + mode);
            };
            return player.setGameMode(gameType);
        });

        register(reg, "player.xp", 2, (ctx, args) -> {
            asPlayer(args, 0).giveExperiencePoints(asInt(args, 1));
            return true;
        });

        register(reg, "player.food", 2, (ctx, args) -> {
            ServerPlayer player = asPlayer(args, 0);
            int value = asInt(args, 1);
            if (value < 0 || value > 20) {
                throw error("Food level must be between 0 and 20");
            }
            player.getFoodData().setFoodLevel(value);
            if (player.getFoodData().getSaturationLevel() > value) {
                player.getFoodData().setSaturation(value);
            }
            return true;
        });

        register(reg, "list.size", 1,
                (ctx, args) -> (double) asList(args, 0).size());
        register(reg, "list.get", 2, (ctx, args) -> {
            List<Object> list = asList(args, 0);
            int index = asIndex(args, 1, list.size());
            Object value = list.get(index);
            if (value == null) {
                throw error("List element is null at index " + index);
            }
            return value;
        });
        register(reg, "list.push", 2, (ctx, args) -> {
            List<Object> list = asList(args, 0);
            list.add(argument(args, 1));
            return (double) list.size();
        });
        register(reg, "list.contains", 2,
                (ctx, args) -> asList(args, 0).contains(argument(args, 1)));
        register(reg, "list.remove", 2, (ctx, args) -> {
            List<Object> list = asList(args, 0);
            int index = asIndex(args, 1, list.size());
            if (list.get(index) == null) {
                throw error("List element is null at index " + index);
            }
            return list.remove(index);
        });

        register(reg, "str.concat", 2,
                (ctx, args) -> asString(args, 0) + asString(args, 1));
        register(reg, "str.length", 1,
                (ctx, args) -> (double) asString(args, 0).length());

        register(reg, "math.random", 0,
                (ctx, args) -> ThreadLocalRandom.current().nextDouble());
        register(reg, "math.floor", 1,
                (ctx, args) -> Math.floor(asDouble(args, 0)));
        register(reg, "math.max", 2,
                (ctx, args) -> Math.max(asDouble(args, 0), asDouble(args, 1)));
        register(reg, "math.min", 2,
                (ctx, args) -> Math.min(asDouble(args, 0), asDouble(args, 1)));

        register(reg, "log", 1, (ctx, args) -> {
            LOGGER.log(System.Logger.Level.INFO, asString(args, 0));
            return true;
        });
    }

    private static void register(
            ApiRegistry registry, String name, int arity, ApiFunction function) {
        registry.register(name, arity, (ctx, args) -> {
            try {
                if (ctx == null) {
                    throw error(name + ": script context is null");
                }
                if (args == null || args.size() != arity) {
                    throw error(name + ": expected " + arity + " arguments");
                }
                for (int i = 0; i < args.size(); i++) {
                    if (args.get(i) == null) {
                        throw error(name + ": argument " + i + " is null");
                    }
                }
                return function.invoke(ctx, new Arguments(ctx, args));
            } catch (ScriptException exception) {
                throw exception;
            } catch (Exception exception) {
                String message = exception.getMessage();
                throw error(name + ": "
                        + (message == null || message.isBlank()
                        ? exception.getClass().getSimpleName()
                        : message));
            }
        });
    }

    private static Object argument(List<Object> args, int index)
            throws ScriptException {
        if (args == null || index < 0 || index >= args.size()) {
            throw error("Missing argument at index " + index);
        }
        Object value = args.get(index);
        if (value == null) {
            throw error("Argument " + index + " must not be null");
        }
        return value;
    }

    private static Double asDouble(List<Object> args, int index)
            throws ScriptException {
        Object value = argument(args, index);
        if (!(value instanceof Number number)) {
            throw error("Argument " + index + " must be a number");
        }
        Double result = Double.valueOf(number.doubleValue());
        if (!Double.isFinite(result)) {
            throw error("Argument " + index + " must be finite");
        }
        return result;
    }

    private static int asInt(List<Object> args, int index)
            throws ScriptException {
        double value = asDouble(args, index);
        if (value != Math.rint(value)
                || value < Integer.MIN_VALUE
                || value > Integer.MAX_VALUE) {
            throw error("Argument " + index + " must be a 32-bit integer");
        }
        return (int) value;
    }

    private static float asFloat(List<Object> args, int index)
            throws ScriptException {
        double value = asDouble(args, index);
        if (value < -Float.MAX_VALUE || value > Float.MAX_VALUE) {
            throw error("Argument " + index + " exceeds the float range");
        }
        return (float) value;
    }

    private static float nonNegativeFloat(List<Object> args, int index)
            throws ScriptException {
        double value = asDouble(args, index);
        if (value < 0.0 || value > Float.MAX_VALUE) {
            throw error("Argument " + index
                    + " must be nonnegative and within the float range");
        }
        return (float) value;
    }

    private static String asString(List<Object> args, int index)
            throws ScriptException {
        Object value = argument(args, index);
        if (!(value instanceof String text)) {
            throw error("Argument " + index + " must be a string");
        }
        return text;
    }

    private static boolean asBoolean(List<Object> args, int index)
            throws ScriptException {
        Object value = argument(args, index);
        if (!(value instanceof Boolean result)) {
            throw error("Argument " + index + " must be a boolean");
        }
        return result;
    }

    private static Entity asEntity(List<Object> args, int index)
            throws ScriptException {
        Object value = argument(args, index);
        if (value instanceof Entity entity) {
            return entity;
        }
        if (!(value instanceof String text)) {
            throw error("Argument " + index + " must be an Entity or UUID string");
        }

        UUID uuid = asUuid(text);
        if (!(args instanceof Arguments arguments)
                || arguments.context.level == null) {
            throw error("Resolving an entity UUID requires a server level");
        }

        ServerLevel current = arguments.context.level;
        Entity entity = current.getEntity(uuid);
        if (entity != null) {
            return entity;
        }
        for (ServerLevel level : current.getServer().getAllLevels()) {
            if (level != current) {
                entity = level.getEntity(uuid);
                if (entity != null) {
                    return entity;
                }
            }
        }
        throw error("Entity not found: " + uuid);
    }

    private static LivingEntity asLiving(List<Object> args, int index)
            throws ScriptException {
        Entity entity = asEntity(args, index);
        if (!(entity instanceof LivingEntity living)) {
            throw error("Argument " + index + " must be a LivingEntity");
        }
        return living;
    }

    private static ServerPlayer asPlayer(List<Object> args, int index)
            throws ScriptException {
        Entity entity = asEntity(args, index);
        if (!(entity instanceof ServerPlayer player)) {
            throw error("Argument " + index + " must be a ServerPlayer");
        }
        return player;
    }

    private static ServerLevel asLevel(List<Object> args, int index)
            throws ScriptException {
        Object value = argument(args, index);
        if (!(value instanceof ServerLevel level)) {
            throw error("Argument " + index + " must be a ServerLevel");
        }
        return level;
    }

    private static ResourceLocation asId(List<Object> args, int index)
            throws ScriptException {
        return parseId(asString(args, index));
    }

    private static ResourceLocation parseId(String text)
            throws ScriptException {
        if (text == null || text.isBlank()) {
            throw error("Resource ID must not be empty");
        }
        ResourceLocation id = ResourceLocation.tryParse(text);
        if (id == null) {
            throw error("Invalid resource ID: " + text);
        }
        return id;
    }

    private static UUID asUuid(String text) throws ScriptException {
        if (text == null) {
            throw error("UUID must not be null");
        }
        try {
            UUID uuid = UUID.fromString(text);
            if (!uuid.toString().equalsIgnoreCase(text)) {
                throw error("Invalid UUID: " + text);
            }
            return uuid;
        } catch (IllegalArgumentException exception) {
            throw error("Invalid UUID: " + text);
        }
    }

    private static Block asBlock(List<Object> args, int index)
            throws ScriptException {
        ResourceLocation id = asId(args, index);
        return BuiltInRegistries.BLOCK.getOptional(id)
                .orElseThrow(() -> error("Unknown block: " + id));
    }

    private static BlockPos asBlockPos(
            ServerLevel level, List<Object> args, int index)
            throws ScriptException {
        if (level == null) {
            throw error("Server level must not be null");
        }
        BlockPos pos = new BlockPos(
                asInt(args, index),
                asInt(args, index + 1),
                asInt(args, index + 2));
        if (!level.isInWorldBounds(pos)) {
            throw error("Block position is outside world bounds: " + pos);
        }
        return pos;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(List<Object> args, int index)
            throws ScriptException {
        Object value = argument(args, index);
        if (!(value instanceof List<?>)) {
            throw error("Argument " + index + " must be a list");
        }
        return (List<Object>) value;
    }

    private static int asIndex(List<Object> args, int index, int size)
            throws ScriptException {
        int value = asInt(args, index);
        if (value < 0 || value >= size) {
            throw error("List index " + value + " is outside [0, " + size + ")");
        }
        return value;
    }

    private static ScriptException error(String message) {
        return new ScriptException(message);
    }

    private static final class Arguments extends AbstractList<Object> {
        private final ScriptContext context;
        private final List<Object> values;

        private Arguments(ScriptContext context, List<Object> values) {
            this.context = context;
            this.values = values;
        }

        @Override
        public Object get(int index) {
            return values.get(index);
        }

        @Override
        public int size() {
            return values.size();
        }
    }
}

