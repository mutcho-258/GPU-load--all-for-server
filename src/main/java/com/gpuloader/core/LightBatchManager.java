package com.gpuloader.core;

import com.gpuloader.Config;
import com.gpuloader.gl.GPUComputeThread;
import com.gpuloader.gl.LightComputeTask;
import com.mojang.logging.LogUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.slf4j.Logger;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * チャンク生成・ロード時の一括光源伝播を管理するマネージャー。
 * バニラのセクションデータから不透明度と自己放射光を抽出し、
 * 近傍の未処理チャンクをまとめてバッチ化（先行バッチング）して
 * GPU Compute Shader による並列セル・オートマトン計算を行って一括流し込みを行います。
 */
public class LightBatchManager {
    private static final Logger LOGGER = LogUtils.getLogger();

    // 統計・診断用ステータス
    public static long totalGpuChunks = 0;
    public static long totalGpuBatches = 0; // 累計GPUバッチ数
    public static long totalFallbackChunks = 0;
    public static long totalGpuTimeMs = 0;
    public static double lastGpuElapsedMs = 0;
    public static String lastStatus = "未実行 (待機中)";
    public static String lastFallbackReason = "なし";

    // 処理済みチャンクのLRUキャッシュ (最大4096件保持)
    private static final Map<Long, Boolean> PROCESSED_CHUNKS = Collections.synchronizedMap(
            new LinkedHashMap<>(512, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                    return size() > 4096;
                }
            }
    );

    public static class LightRequest {
        public final ChunkPos pos;
        public final int minSection;
        public final int sectionCount;
        public final int[] blockData;
        public final CompletableFuture<LightComputeTask.LightResult> future = new CompletableFuture<>();

        public LightRequest(ChunkPos pos, int minSection, int sectionCount, int[] blockData) {
            this.pos = pos;
            this.minSection = minSection;
            this.sectionCount = sectionCount;
            this.blockData = blockData;
        }
    }

    /**
     * LevelLightEngine.propagateLightSources から呼ばれる。
     * 対象チャンクおよびその近傍の未処理チャンクをまとめてバッチ化し、GPU で一括伝播計算を行う。
     *
     * @return true: GPU処理成功（バニラのCPU処理をキャンセル可能）
     *         false: 失敗（バニラのCPU処理へフォールバック）
     */
    public static boolean processChunkBatch(LevelLightEngine lightEngine, ChunkPos targetPos, LightChunkGetter chunkSource) {
        if (!Config.gpuLighting) {
            lastFallbackReason = "コンフィグ (gpuloader-server.toml) で無効化中";
            lastStatus = "無効";
            return false;
        }

        long targetKey = ChunkPos.asLong(targetPos.x, targetPos.z);
        if (PROCESSED_CHUNKS.containsKey(targetKey)) {
            // すでに直前のバッチで先行計算・反映済み
            return true;
        }

        LightChunk targetLightChunk = chunkSource.getChunkForLighting(targetPos.x, targetPos.z);
        if (!(targetLightChunk instanceof ChunkAccess targetChunk)) {
            return false;
        }

        int batchLimit = Math.max(1, Config.lightBatchSize);
        List<LightRequest> batch = new ArrayList<>(batchLimit);

        // 1. 対象チャンクを追加
        int[] targetBlockData = extractBlockData(targetChunk);
        batch.add(new LightRequest(targetPos, targetChunk.getMinSection(), targetChunk.getSections().length, targetBlockData));
        PROCESSED_CHUNKS.put(targetKey, Boolean.TRUE);

        // 2. 近傍の未処理チャンクをスパイラル探索してバッチに収集
        if (batchLimit > 1) {
            int maxRadius = 2; // 半径2チャンク（最大5x5 = 25候補）まで探索
            for (int r = 1; r <= maxRadius && batch.size() < batchLimit; r++) {
                for (int dx = -r; dx <= r && batch.size() < batchLimit; dx++) {
                    for (int dz = -r; dz <= r && batch.size() < batchLimit; dz++) {
                        if (Math.abs(dx) != r && Math.abs(dz) != r) continue; // 外周のみ
                        int nx = targetPos.x + dx;
                        int nz = targetPos.z + dz;
                        long neighborKey = ChunkPos.asLong(nx, nz);
                        if (PROCESSED_CHUNKS.containsKey(neighborKey)) continue;

                        LightChunk neighborLightChunk = chunkSource.getChunkForLighting(nx, nz);
                        if (neighborLightChunk instanceof ChunkAccess neighborChunk) {
                            int[] nBlockData = extractBlockData(neighborChunk);
                            batch.add(new LightRequest(new ChunkPos(nx, nz), neighborChunk.getMinSection(), neighborChunk.getSections().length, nBlockData));
                            PROCESSED_CHUNKS.put(neighborKey, Boolean.TRUE);
                        }
                    }
                }
            }
        }

        long startTime = System.nanoTime();

        try {
            // GPU Compute Task を作成して一括実行
            LightComputeTask task = new LightComputeTask(batch);
            GPUComputeThread.submitTask(task);

            List<LightComputeTask.LightResult> results = task.getFuture().get(3, TimeUnit.SECONDS);

            long elapsedNs = System.nanoTime() - startTime;
            double elapsedMs = (double) elapsedNs / 1_000_000.0;
            lastGpuElapsedMs = elapsedMs;
            totalGpuChunks += batch.size();
            totalGpuBatches++;
            totalGpuTimeMs += (long) elapsedMs;
            lastStatus = String.format("GPU正常動作: %dチャンク一括 (%.2f ms)", batch.size(), elapsedMs);

            if (totalGpuChunks % 100 < batch.size() || totalGpuBatches == 1) {
                LOGGER.info("[GPU Light] Processed batch of {} chunks on GPU ({} ms, Total: {} chunks, {} batches, Avg: {} ms/chunk)",
                        batch.size(), (long) elapsedMs, totalGpuChunks, totalGpuBatches,
                        totalGpuChunks == 0 ? 0 : (double) totalGpuTimeMs / totalGpuChunks);
            }

            // バッチ内の全チャンクについてセクションデータを LevelLightEngine に一括反映
            for (int i = 0; i < batch.size(); i++) {
                LightRequest req = batch.get(i);
                LightComputeTask.LightResult lightResult = results.get(i);

                for (int s = 0; s < req.sectionCount; s++) {
                    int sectionY = req.minSection + s;
                    SectionPos sectionPos = SectionPos.of(req.pos, sectionY);

                    byte[] blockBytes = lightResult.blockLightSections[s];
                    byte[] skyBytes = lightResult.skyLightSections[s];

                    lightEngine.queueSectionData(LightLayer.BLOCK, sectionPos, new DataLayer(blockBytes));
                    lightEngine.queueSectionData(LightLayer.SKY, sectionPos, new DataLayer(skyBytes));
                }
            }

            return true;
        } catch (Throwable t) {
            totalFallbackChunks += batch.size();
            // 失敗時はキャッシュから削除してバニラCPUにフォールバックできるようにする
            for (LightRequest req : batch) {
                PROCESSED_CHUNKS.remove(ChunkPos.asLong(req.pos.x, req.pos.z));
            }
            lastFallbackReason = t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "null");
            lastStatus = "CPUフォールバック: " + lastFallbackReason;
            LOGGER.error("[GPU Light] GPU lighting failed for batch of {} chunks, falling back to CPU", batch.size(), t);
            return false;
        }
    }

    /**
     * チャンク内部 (16xheightx16) のデータをセクションから抽出してパディング付き配列 (18x(height+2)x18) を作成する。
     */
    private static int[] extractBlockData(ChunkAccess chunk) {
        LevelChunkSection[] sections = chunk.getSections();
        int sectionCount = sections.length;
        int height = sectionCount * 16;
        int gridX = 18;
        int gridZ = 18;
        int gridY = height + 2;
        int totalVoxels = gridX * gridZ * gridY;

        int[] blockData = new int[totalVoxels];

        for (int s = 0; s < sectionCount; s++) {
            LevelChunkSection section = sections[s];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }

            int sectionBaseY = s * 16;
            for (int y = 0; y < 16; y++) {
                int paddedY = (sectionBaseY + y) + 1;

                for (int z = 0; z < 16; z++) {
                    int paddedZ = z + 1;

                    for (int x = 0; x < 16; x++) {
                        int paddedX = x + 1;

                        BlockState state = section.getBlockState(x, y, z);
                        int opacity = state.getLightBlock(chunk, BlockPos.ZERO);
                        int emission = state.getLightEmission(chunk, BlockPos.ZERO);

                        int voxelIdx = (paddedY * gridX * gridZ) + (paddedZ * gridX) + paddedX;
                        blockData[voxelIdx] = ((opacity & 0x0F) << 16) | (emission & 0x0F);
                    }
                }
            }
        }

        // 天井 (paddedY = gridY - 1) は透明 (0)、地底 (paddedY = 0) は不透明 (15)
        for (int z = 0; z < gridZ; z++) {
            for (int x = 0; x < gridX; x++) {
                int bottomIdx = (0 * gridX * gridZ) + (z * gridX) + x;
                blockData[bottomIdx] = (15 << 16);

                int topIdx = ((gridY - 1) * gridX * gridZ) + (z * gridX) + x;
                blockData[topIdx] = 0;
            }
        }

        return blockData;
    }
}
