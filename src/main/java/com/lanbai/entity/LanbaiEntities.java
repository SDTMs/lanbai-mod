package com.lanbai.entity;

import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricEntityTypeBuilder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.monster.Monster;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通用脚本实体的注册中心。
 * 每注册一个 ID，就得到一个可被 DSL 配置的独立收容物实体。
 */
public final class LanbaiEntities {

    private static final Map<String, EntityType<ScriptedMobEntity>> TYPES = new LinkedHashMap<>();

    private LanbaiEntities() {
    }

    public static EntityType<ScriptedMobEntity> register(String id) {
        ResourceLocation key = new ResourceLocation("lanbai", id);
        EntityType<ScriptedMobEntity> type = FabricEntityTypeBuilder
                .<ScriptedMobEntity>create(MobCategory.MONSTER, ScriptedMobEntity::new)
                .dimensions(EntityDimensions.scalable(0.9F, 1.8F))
                .trackRangeBlocks(64)
                .build();
        net.minecraft.core.Registry.register(BuiltInRegistries.ENTITY_TYPE, key, type);
        FabricDefaultAttributeRegistry.register(type, ScriptedMobEntity.createAttributes());
        TYPES.put(id, type);
        return type;
    }

    public static void registerAll() {
        register("scripted_mob");
        register("white_ghost_large");
        register("white_ghost_small");
        register("blood_mosquito");
        register("destined_chicken");
        register("metal_dog_gold");
        register("metal_dog_diamond");
        register("metal_dog_iron");
        register("metal_dog_copper");
    }

    public static EntityType<ScriptedMobEntity> get(String id) {
        return TYPES.get(id);
    }

    public static Map<String, EntityType<ScriptedMobEntity>> all() {
        return TYPES;
    }
}
