package com.lanbai.client;

import com.lanbai.entity.LanbaiEntities;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import net.minecraft.client.renderer.entity.PhantomRenderer;
import net.minecraft.client.renderer.entity.ZombieRenderer;

/**
 * 客户端渲染：先用原版模型占位，后续可替换为自定义模型/贴图。
 */
public class LanbaiClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        EntityRendererRegistry.register(LanbaiEntities.get("white_ghost_large"), PhantomRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("white_ghost_small"), PhantomRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("blood_mosquito"), PhantomRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("destined_chicken"), ZombieRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("metal_dog_gold"), ZombieRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("metal_dog_diamond"), ZombieRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("metal_dog_iron"), ZombieRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("metal_dog_copper"), ZombieRenderer::new);
        EntityRendererRegistry.register(LanbaiEntities.get("scripted_mob"), ZombieRenderer::new);
    }
}
