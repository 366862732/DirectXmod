package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import java.util.ArrayList;
import java.util.List;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.ShaderCompilationParameters;
import net.caffeinemc.mods.sodium.client.render.chunk.shader.SodiumTerrainPipelines;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkMeshFormats;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPassLayouts;

/**
 * Optional Sodium integration for {@link Dx12PipelineWarmup}. This class is
 * only loaded when Sodium is installed.
 */
final class Dx12SodiumWarmup {
    record Job(RenderPipeline pipeline, RenderPassLayout.Subpass subpass) {
    }

    private Dx12SodiumWarmup() {
    }

    static List<Job> collectJobs() {
        Minecraft mc = Minecraft.getInstance();
        boolean improvedFog = mc.options.improvedFog().get();
        boolean cloudsInFog = mc.gameRenderer.useImprovedTransparency();
        boolean sphericalFog = SodiumClientMod.options() != null
            && SodiumClientMod.options().performance != null
            && SodiumClientMod.options().performance.useSphericalRenderFog;
        ChunkVertexType vertexType = ChunkMeshFormats.getCurrent();
        RenderPassLayout.Subpass subpass = RenderPassLayouts.COLOR_DEPTH.subpass(0);

        TerrainRenderPass[] passes = {
            DefaultTerrainRenderPasses.SOLID,
            DefaultTerrainRenderPasses.CUTOUT,
            DefaultTerrainRenderPasses.TRANSLUCENT
        };
        List<Job> jobs = new ArrayList<>(passes.length * 2);
        for (TerrainRenderPass pass : passes) {
            // Water mask is true for shadow passes; ensure both parameter records
            // exist in SodiumTerrainPipelines' static cache so the runtime call
            // resolves to the exact precompiled pipeline instance.
            for (boolean useWaterMask : new boolean[] { false, true }) {
                ShaderCompilationParameters params = new ShaderCompilationParameters(
                    pass, null, improvedFog, cloudsInFog, useWaterMask, sphericalFog,
                    vertexType);
                RenderPipeline pipeline = SodiumTerrainPipelines.compileProgram(params);
                jobs.add(new Job(pipeline, subpass));
            }
        }
        return jobs;
    }
}
