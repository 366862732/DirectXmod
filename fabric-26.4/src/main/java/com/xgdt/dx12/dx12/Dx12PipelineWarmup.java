package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.ItemRenderPipelineVariant;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronous pre-warming for pipelines that vanilla's shader reload does not
 * include in {@code staticPipelinesToPrecompile()/dynamicPipelinesToPrecompile()}:
 *
 * <ul>
 *   <li>{@code minecraft:pipeline/item_cutout} and its D3D12 flipY variant
 *       (rendered lazily by the GUI item atlas when a container/backpack opens);</li>
 *   <li>{@code sodium:pipeline/terrain_solid/cutout/translucent} (created lazily
 *       by Sodium's chunk renderer);</li>
 *   <li>{@code minecraft:blur/0..5} (the pause-menu blur post chain).</li>
 * </ul>
 *
 * Warmup uses the same front-end {@link PipelineBuilder#compilePipeline} path
 * as vanilla's reload: GLSL→SPIR-V and our HLSL/PSO compilation run on a small
 * daemon executor, and completed pipelines are inserted into the current
 * {@link PipelineCache} on the render thread. A generation counter cancels
 * stale results when the resource reload installs a new cache.
 */
public final class Dx12PipelineWarmup {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12/warmup");

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "DX12 pipeline warmup");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private static final AtomicLong GENERATION = new AtomicLong();
    private static final List<CompletableFuture<?>> ACTIVE =
        Collections.synchronizedList(new ArrayList<>());
    private static volatile PipelineCache activeCache;

    private static volatile Field pipelineMapField;
    private static volatile Field currentCacheField;
    private static volatile boolean reflectionFailed;

    private Dx12PipelineWarmup() {
    }

    public static void onShaderApply(Object shaderManager) {
        if (!Dx12Device.isInitialized()) {
            return;
        }
        try {
            PipelineCache cache = currentPipelineCache();
            if (cache == null) {
                return;
            }
            ShaderSource source = extractShaderSource(shaderManager, cache);
            if (source == null) {
                return;
            }
            Dx12Device device = Dx12Device.current();
            if (device == null) {
                return;
            }

            long gen = GENERATION.incrementAndGet();
            activeCache = cache;
            cancelActive();
            LOGGER.info("[dx12] Pipeline warmup started (gen={}): item_cutout flipY, blur, terrain", gen);

            // Pause-menu blur post chain: loading it now creates passes 0..5 and
            // compiles their pipelines while the reload screen is still up,
            // instead of blocking the first pause/backpack screen.
            try {
                ShaderManager manager = Minecraft.getInstance().getShaderManager();
                if (manager != null) {
                    manager.getPostChain(Identifier.withDefaultNamespace("blur"),
                        LevelTargetBundle.MAIN_TARGETS);
                }
            } catch (Throwable t) {
                if (Dx12Native.LOG_VERBOSE) {
                    LOGGER.warn("blur post-chain warmup failed: {}", t.toString());
                }
            }

            RenderPassLayout.Subpass terrainSubpass =
                RenderPassLayouts.COLOR_DEPTH.subpass(0);

            // item_cutout + its D3D12 flipY variant.
            try {
                RenderPipeline itemCutout = RenderPipelines.item(
                    new RenderPipelines.ItemParameters(ItemRenderPipelineVariant.CUTOUT, null));
                scheduleVanilla(gen, cache, source, itemCutout, terrainSubpass, device, true);
            } catch (Throwable t) {
                if (Dx12Native.LOG_VERBOSE) {
                    LOGGER.warn("item_cutout warmup setup failed: {}", t.toString());
                }
            }

            // Sodium terrain pipelines (optional dependency).
            if (FabricLoader.getInstance().isModLoaded("sodium")) {
                try {
                    List<Dx12SodiumWarmup.Job> jobs = Dx12SodiumWarmup.collectJobs();
                    for (Dx12SodiumWarmup.Job job : jobs) {
                        scheduleVanilla(gen, cache, source, job.pipeline(), job.subpass(),
                            device, false);
                    }
                } catch (Throwable t) {
                    if (Dx12Native.LOG_VERBOSE) {
                        LOGGER.warn("sodium terrain warmup setup failed: {}", t.toString());
                    }
                }
            }
        } catch (Throwable t) {
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("pipeline warmup skipped: {}", t.toString());
            }
        }
    }

    private static void scheduleVanilla(long gen, PipelineCache cache, ShaderSource source,
        RenderPipeline pipeline, RenderPassLayout.Subpass subpass, Dx12Device device,
        boolean compileFlipYVariant) {
        PipelineCache.Key key = new PipelineCache.Key(pipeline, subpass);
        CompiledRenderPipeline existing = getCached(cache, key);
        if (existing != null) {
            if (compileFlipYVariant) {
                CompletableFuture<Void> variantTask = CompletableFuture.runAsync(() -> {
                    if (gen != GENERATION.get() || activeCache != cache) return;
                    try {
                        device.warmFlipYVariant(existing);
                        if (Dx12Native.LOG_VERBOSE) {
                            LOGGER.info("flipY variant prewarmed for {}", pipeline.getLocation());
                        }
                    } catch (Throwable t) {
                        if (Dx12Native.LOG_VERBOSE) {
                            LOGGER.warn("flipY warmup failed for {}: {}",
                                pipeline.getLocation(), t.toString());
                        }
                    }
                }, EXECUTOR);
                track(variantTask);
            }
            return;
        }

        PipelineBuilder builder;
        try {
            builder = RenderSystem.getPipelineBuilder();
        } catch (Throwable t) {
            return;
        }
        CompletableFuture<CompiledRenderPipeline> future;
        try {
            CompletableFuture<CompiledRenderPipeline.Pending> front =
                builder.compilePipeline(pipeline, subpass, source, EXECUTOR);
            future = front.thenApplyAsync(pending -> {
                if (pending == null || pending == CompiledRenderPipeline.Pending.NULL) {
                    return null;
                }
                return pending.finishCompile();
            }, EXECUTOR);
        } catch (Throwable t) {
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("failed to schedule warmup for {}: {}",
                    pipeline.getLocation(), t.toString());
            }
            return;
        }
        track(future);
        future.whenComplete((compiled, error) -> {
            if (error != null || compiled == null) {
                if (error != null && Dx12Native.LOG_VERBOSE) {
                    LOGGER.warn("warmup failed for {}: {}", pipeline.getLocation(),
                        error.toString());
                }
                return;
            }
            if (gen != GENERATION.get() || activeCache != cache) {
                closeQuietly(compiled);
                return;
            }
            if (compileFlipYVariant) {
                try {
                    if (gen == GENERATION.get() && activeCache == cache) {
                        device.warmFlipYVariant(compiled);
                    }
                } catch (Throwable t) {
                    if (Dx12Native.LOG_VERBOSE) {
                        LOGGER.warn("flipY warmup failed for {}: {}",
                            pipeline.getLocation(), t.toString());
                    }
                }
            }
            try {
                Minecraft.getInstance().execute(() -> {
                    if (gen != GENERATION.get() || activeCache != cache) {
                        closeQuietly(compiled);
                        return;
                    }
                    CompiledRenderPipeline existingNow = getCached(cache, key);
                    if (existingNow == null) {
                        cache.insert(key, compiled);
                    } else {
                        closeQuietly(compiled);
                    }
                });
            } catch (Throwable t) {
                closeQuietly(compiled);
            }
        });
    }

    private static void track(CompletableFuture<?> future) {
        ACTIVE.add(future);
        future.whenComplete((v, e) -> ACTIVE.remove(future));
    }

    private static void cancelActive() {
        synchronized (ACTIVE) {
            for (CompletableFuture<?> future : ACTIVE) {
                future.cancel(false);
            }
            ACTIVE.clear();
        }
    }

    private static void closeQuietly(CompiledRenderPipeline pipeline) {
        try {
            if (pipeline != null && !pipeline.isClosed()) {
                pipeline.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static PipelineCache currentPipelineCache() {
        try {
            Field f = currentCacheField;
            if (f == null) {
                f = RenderSystem.class.getDeclaredField("currentPipelineCache");
                f.setAccessible(true);
                currentCacheField = f;
            }
            return (PipelineCache) f.get(null);
        } catch (Throwable t) {
            if (!reflectionFailed) {
                reflectionFailed = true;
                if (Dx12Native.LOG_VERBOSE) {
                    LOGGER.warn("cannot access RenderSystem.currentPipelineCache: {}", t.toString());
                }
            }
            return null;
        }
    }

    private static ShaderSource extractShaderSource(Object shaderManager, PipelineCache cache) {
        try {
            if (shaderManager != null) {
                Field postChainsField = shaderManager.getClass().getDeclaredField("postChains");
                postChainsField.setAccessible(true);
                Object postChains = postChainsField.get(shaderManager);
                if (postChains != null) {
                    Field configsField = postChains.getClass().getDeclaredField("configs");
                    configsField.setAccessible(true);
                    Object configs = configsField.get(postChains);
                    if (configs instanceof ShaderSource source) {
                        return source;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Field sourceField = PipelineCache.class.getDeclaredField("shaderSource");
            sourceField.setAccessible(true);
            Object source = sourceField.get(cache);
            if (source instanceof ShaderSource shaderSource) {
                return shaderSource;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static CompiledRenderPipeline getCached(PipelineCache cache, PipelineCache.Key key) {
        try {
            Field f = pipelineMapField;
            if (f == null) {
                f = PipelineCache.class.getDeclaredField("cache");
                f.setAccessible(true);
                pipelineMapField = f;
            }
            Object map = f.get(cache);
            if (map instanceof Map<?, ?> m) {
                return (CompiledRenderPipeline) m.get(key);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
