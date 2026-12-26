package com.cleanroommc.worldflow.debug;

import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic SHA-256 fingerprint of full chunk state for oracle/regression gates.
 *
 * <p>Byte-for-byte identical digest layout to the original implementation, but streams
 * directly into thread-local {@link MessageDigest} instances using a cached
 * {@code IBlockState -> UTF-8 length-prefixed bytes} table (zero per-block
 * {@code state.toString()} / {@code ByteArrayOutputStream} allocation).</p>
 */
public final class ChunkFingerprint {
    private static final ConcurrentHashMap<IBlockState, byte[]> STATE_BYTES_CACHE =
            new ConcurrentHashMap<>(4096);
    private static final byte[] ZERO_INT = new byte[] {0, 0, 0, 0};
    private static final byte[] HEX_DIGITS = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private static final class Scratch {
        final MessageDigest full = newSha256();
        final MessageDigest sub = newSha256();
        final byte[] intBuf = new byte[4];
        final byte[] digestBuf = new byte[32];
        final byte[] hexBuf = new byte[64];

        void resetAll() {
            this.full.reset();
            this.sub.reset();
        }
    }

    private ChunkFingerprint() {}

    public static final class Digest {
        public final String full;
        public final String biomes;
        public final String heightmap;
        public final String blocks;
        public final String light;
        public final String tileEntities;
        public Digest(String full, String biomes, String heightmap, String blocks, String light, String tileEntities) {
            this.full = full;
            this.biomes = biomes;
            this.heightmap = heightmap;
            this.blocks = blocks;
            this.light = light;
            this.tileEntities = tileEntities;
        }
    }

    public static Digest digest(Chunk chunk) {
        if (chunk == null) return new Digest("null", "null", "null", "null", "null", "null");
        Scratch s = SCRATCH.get();
        s.resetAll();

        // 1. Biomes
        byte[] biomes = chunk.getBiomeArray();
        if (biomes != null && biomes.length > 0) {
            s.sub.update(biomes);
            s.full.update(biomes);
        }
        String biomesHex = finishHex(s.sub, s.digestBuf, s.hexBuf);

        // 2. Heightmap
        s.sub.reset();
        int[] hm = chunk.getHeightMap();
        if (hm != null && hm.length > 0) {
            for (int v : hm) {
                putInt(s.intBuf, v);
                s.sub.update(s.intBuf, 0, 4);
                s.full.update(s.intBuf, 0, 4);
            }
        }
        String hmHex = finishHex(s.sub, s.digestBuf, s.hexBuf);

        // 3. Blocks
        s.sub.reset();
        ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        if (storage != null) {
            for (int sec = 0; sec < storage.length; sec++) {
                ExtendedBlockStorage ebs = storage[sec];
                if (ebs == null) continue;
                putInt(s.intBuf, sec);
                s.sub.update(s.intBuf, 0, 4);
                s.full.update(s.intBuf, 0, 4);
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            IBlockState state = ebs.get(x, y, z);
                            byte[] encoded = state == null ? ZERO_INT : encodedState(state);
                            s.sub.update(encoded, 0, encoded.length);
                            s.full.update(encoded, 0, encoded.length);
                        }
                    }
                }
            }
        }
        String blocksHex = finishHex(s.sub, s.digestBuf, s.hexBuf);

        // 4. Light
        s.sub.reset();
        if (storage != null) {
            for (int sec = 0; sec < storage.length; sec++) {
                ExtendedBlockStorage ebs = storage[sec];
                if (ebs == null) continue;
                putInt(s.intBuf, sec);
                s.sub.update(s.intBuf, 0, 4);
                s.full.update(s.intBuf, 0, 4);
                NibbleArray sky = ebs.getSkyLight();
                NibbleArray block = ebs.getBlockLight();
                if (sky != null) {
                    byte[] data = sky.getData();
                    s.sub.update(data, 0, data.length);
                    s.full.update(data, 0, data.length);
                }
                if (block != null) {
                    byte[] data = block.getData();
                    s.sub.update(data, 0, data.length);
                    s.full.update(data, 0, data.length);
                }
            }
        }
        String lightHex = finishHex(s.sub, s.digestBuf, s.hexBuf);

        // 5. Tile entities
        s.sub.reset();
        byte[] teBytes = tileEntityBytes(chunk);
        if (teBytes.length > 0) {
            s.sub.update(teBytes, 0, teBytes.length);
            s.full.update(teBytes, 0, teBytes.length);
        }
        String teHex = finishHex(s.sub, s.digestBuf, s.hexBuf);

        // 6. Full
        String fullHex = finishHex(s.full, s.digestBuf, s.hexBuf);
        return new Digest(fullHex, biomesHex, hmHex, blocksHex, lightHex, teHex);
    }

    private static byte[] encodedState(IBlockState state) {
        byte[] cached = STATE_BYTES_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        byte[] utf8 = state.toString().getBytes(StandardCharsets.UTF_8);
        byte[] framed = new byte[4 + utf8.length];
        putInt(framed, utf8.length);
        System.arraycopy(utf8, 0, framed, 4, utf8.length);
        // Guard against unbounded cache growth from modded dynamic states.
        if (STATE_BYTES_CACHE.size() < 65536) {
            STATE_BYTES_CACHE.putIfAbsent(state, framed);
        }
        return framed;
    }

    private static byte[] tileEntityBytes(Chunk chunk) {
        Map<BlockPos, TileEntity> map = chunk.getTileEntityMap();
        if (map == null || map.isEmpty()) return new byte[0];
        List<Map.Entry<BlockPos, TileEntity>> entries = new ArrayList<>(map.entrySet());
        entries.sort(Comparator.comparingInt((Map.Entry<BlockPos, TileEntity> e) -> e.getKey().getX())
                .thenComparingInt(e -> e.getKey().getY())
                .thenComparingInt(e -> e.getKey().getZ()));
        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        for (Map.Entry<BlockPos, TileEntity> e : entries) {
            TileEntity te = e.getValue();
            if (te == null) continue;
            BlockPos p = e.getKey();
            writeInt(out, p.getX()); writeInt(out, p.getY()); writeInt(out, p.getZ());
            try {
                NBTTagCompound nbt = te.writeToNBT(new NBTTagCompound());
                ByteArrayOutputStream nbtOut = new ByteArrayOutputStream(256);
                CompressedStreamTools.writeCompressed(nbt, nbtOut);
                byte[] bytes = nbtOut.toByteArray();
                writeInt(out, bytes.length);
                out.write(bytes, 0, bytes.length);
            } catch (Throwable t) {
                writeString(out, "TE_ERROR:" + te.getClass().getName());
            }
        }
        return out.toByteArray();
    }

    private static void putInt(byte[] buf, int v) {
        buf[0] = (byte) ((v >>> 24) & 0xFF);
        buf[1] = (byte) ((v >>> 16) & 0xFF);
        buf[2] = (byte) ((v >>> 8) & 0xFF);
        buf[3] = (byte) (v & 0xFF);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF); out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF); out.write(v & 0xFF);
    }

    private static void writeString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeInt(out, b.length);
        out.write(b, 0, b.length);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String finishHex(MessageDigest md, byte[] digestBuf, byte[] hexBuf) {
        try {
            md.digest(digestBuf, 0, 32);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        for (int i = 0; i < 32; i++) {
            int v = digestBuf[i] & 0xFF;
            hexBuf[i << 1] = HEX_DIGITS[v >>> 4];
            hexBuf[(i << 1) | 1] = HEX_DIGITS[v & 0x0F];
        }
        return new String(hexBuf, 0, 64, StandardCharsets.US_ASCII);
    }
}
