package com.gpuloader.mixin;

import com.gpuloader.Config;
import com.gpuloader.core.LightBatchManager;
import com.gpuloader.gl.GLShaderManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelLightEngine.class)
public abstract class LevelLightEngineMixin {

    @Unique
    private LightChunkGetter gpu_chunkSource;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void onInit(LightChunkGetter chunkSource, boolean hasBlockLight, boolean hasSkyLight, CallbackInfo ci) {
        this.gpu_chunkSource = chunkSource;
    }

    @Inject(method = {"propagateLightSources", "m_142519_"}, at = @At("HEAD"), cancellable = true)
    private void onPropagateLightSources(ChunkPos pos, CallbackInfo ci) {
        if (Config.gpuLighting && GLShaderManager.isSupported()) {
            LightChunkGetter chunkSource = this.gpu_chunkSource;
            if (chunkSource != null) {
                boolean handled = LightBatchManager.processChunkBatch(
                        (LevelLightEngine) (Object) this, pos, chunkSource);
                if (handled) {
                    ci.cancel(); // バニラの重い CPU BFS をキャンセル
                }
            }
        }
    }
}
