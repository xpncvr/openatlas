package xpncvr.openatlas;

import com.mojang.blaze3d.platform.NativeImage;

import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class DiskCache {
    private static final DateTimeFormatter VISIT_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    public static final DiskCache INSTANCE = new DiskCache();

    public static final int REGION_PX = 512;

    private static final Path BACKUP_DIR = Settings.BASE_DIR.resolve("backups");
    private static final int REPLACED_COLUMNS = 128;

    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "openatlas-io");
        t.setDaemon(true);
        return t;
    });

    private volatile String visit = LocalDateTime.now().format(VISIT_FORMAT);

    private DiskCache() {}

    public void startVisit() {
        visit = LocalDateTime.now().format(VISIT_FORMAT);
    }

    public static Path serverDir(String server) {
        return Settings.BASE_DIR.resolve(sanitize(server));
    }

    public static Path layerDir(LayerKey key) {
        Path dir = serverDir(key.server()).resolve(sanitize(key.dimension()));
        return key.isSurface() ? dir : dir.resolve("caves").resolve(Integer.toString(key.layer()));
    }

    public void saveAsync(LayerKey key, int rx, int rz, int[] abgrPixels, short[] heights) {
        NativeImage img = image(abgrPixels, REGION_PX);
        NativeImage[] mips = new NativeImage[MipCache.LEVELS.length];
        for (int i = 0; i < mips.length; i++) {
            MipCache level = MipCache.LEVELS[i];
            mips[i] = image(level.downsample(abgrPixels), level.size);
        }
        byte[] hb = new byte[heights.length * 2];
        ByteBuffer.wrap(hb).asShortBuffer().put(heights);
        String savedVisit = visit;
        io.execute(() -> {
            try (img) {
                Path file = regionFile(key, rx, rz);
                Files.createDirectories(file.getParent());
                backup(savedVisit, key, rx, rz, hb);
                unlink(file);
                img.writeToFile(file);
                for (int i = 0; i < mips.length; i++) {
                    Path mf = mipFile(MipCache.LEVELS[i], key, rx, rz);
                    unlink(mf);
                    mips[i].writeToFile(mf);
                }
                unlink(heightFile(key, rx, rz));
                try (OutputStream os = new GZIPOutputStream(Files.newOutputStream(heightFile(key, rx, rz)))) {
                    os.write(hb);
                }
            } catch (IOException e) {
                OpenAtlas.LOGGER.error("Failed to save region {} {},{}: {}", key, rx, rz, e.getMessage());
            } finally {
                for (NativeImage m : mips) m.close();
            }
        });
    }

    public void loadAsync(LayerKey key, int rx, int rz, Consumer<MapCache.Region> callback) {
        io.execute(() -> callback.accept(loadSync(key, rx, rz)));
    }

    public void submit(Runnable task) {
        io.execute(task);
    }

    private static Path regionFile(LayerKey key, int rx, int rz) {
        return layerDir(key).resolve("r." + rx + "." + rz + ".png");
    }

    private static NativeImage image(int[] abgr, int size) {
        NativeImage img = new NativeImage(size, size, false);
        MemoryUtil.memIntBuffer(img.getPointer(), size * size).put(abgr);
        return img;
    }

    private static Path mipFile(MipCache level, LayerKey key, int rx, int rz) {
        String suffix = level == MipCache.EIGHTH ? ".mip.png" : ".mip" + level.shift + ".png";
        return layerDir(key).resolve("r." + rx + "." + rz + suffix);
    }

    public int[] loadMip(MipCache level, LayerKey key, int rx, int rz) {
        Path file = mipFile(level, key, rx, rz);
        if (Files.exists(file)) {
            try (InputStream is = Files.newInputStream(file);
                 NativeImage img = NativeImage.read(is)) {
                if (img.getWidth() == level.size && img.getHeight() == level.size) return img.getPixelsABGR();
            } catch (IOException e) {
                OpenAtlas.LOGGER.warn("Failed to load mip {} {},{}: {}", key, rx, rz, e.getMessage());
            }
        }
        MapCache.Region region = loadSync(key, rx, rz);
        if (region == null) return null;
        int[] mip = level.downsample(region.px());
        try (NativeImage img = image(mip, level.size)) {
            unlink(file);
            img.writeToFile(file);
        } catch (IOException e) {
            OpenAtlas.LOGGER.warn("Failed to save mip {} {},{}: {}", key, rx, rz, e.getMessage());
        }
        return mip;
    }

    private static Path heightFile(LayerKey key, int rx, int rz) {
        return layerDir(key).resolve("r." + rx + "." + rz + ".hgt");
    }

    public MapCache.Region loadSync(LayerKey key, int rx, int rz) {
        Path file = regionFile(key, rx, rz);
        if (!Files.exists(file)) return null;
        int[] px;
        try (InputStream is = Files.newInputStream(file);
             NativeImage img = NativeImage.read(is)) {
            if (img.getWidth() != REGION_PX || img.getHeight() != REGION_PX) return null;
            px = img.getPixelsABGR();
        } catch (IOException e) {
            OpenAtlas.LOGGER.error("Failed to load region {} {},{}: {}", key, rx, rz, e.getMessage());
            return null;
        }
        short[] h = loadHeights(key, rx, rz);
        if (h == null) {
            h = new short[REGION_PX * REGION_PX];
            Arrays.fill(h, MapCache.NO_HEIGHT);
        }
        return new MapCache.Region(px, h);
    }

    private static short[] loadHeights(LayerKey key, int rx, int rz) {
        Path hf = heightFile(key, rx, rz);
        if (!Files.exists(hf)) return null;
        try (InputStream is = new GZIPInputStream(Files.newInputStream(hf))) {
            byte[] hb = is.readAllBytes();
            if (hb.length != REGION_PX * REGION_PX * 2) return null;
            short[] h = new short[REGION_PX * REGION_PX];
            ByteBuffer.wrap(hb).asShortBuffer().get(h);
            return h;
        } catch (IOException e) {
            OpenAtlas.LOGGER.warn("Failed to load heights {} {},{}: {}", key, rx, rz, e.getMessage());
            return null;
        }
    }

    private static Path worldBackups(String world) {
        return BACKUP_DIR.resolve(sanitize(world));
    }

    private static void backup(String visit, LayerKey key, int rx, int rz, byte[] newHeights) throws IOException {
        Path file = regionFile(key, rx, rz);
        if (!Files.exists(file)) return;
        Path dir = worldBackups(key.server()).resolve(visit).resolve(serverDir(key.server()).relativize(layerDir(key)));
        Path saved = dir.resolve(file.getFileName());
        if (Files.exists(saved)) return;
        short[] old = loadHeights(key, rx, rz);
        if (old != null && !replacesChunk(old, newHeights)) return;
        Files.createDirectories(dir);
        Path hf = heightFile(key, rx, rz);
        if (Files.exists(hf)) link(hf, dir.resolve(hf.getFileName()));
        link(file, saved);
    }

    private static boolean replacesChunk(short[] old, byte[] newHeights) {
        short[] now = new short[old.length];
        ByteBuffer.wrap(newHeights).asShortBuffer().get(now);
        int[] changed = new int[MapCache.REGION_CHUNKS * MapCache.REGION_CHUNKS];
        for (int i = 0; i < old.length; i++) {
            if (old[i] == MapCache.NO_HEIGHT || old[i] == now[i]) continue;
            int chunk = (i / REGION_PX >> 4) * MapCache.REGION_CHUNKS + (i % REGION_PX >> 4);
            if (++changed[chunk] >= REPLACED_COLUMNS) return true;
        }
        return false;
    }

    public static List<String> listBackups(LayerKey surface) {
        Path dir = worldBackups(surface.server());
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> visits = Files.list(dir)) {
            return visits.filter(p -> Files.isDirectory(p.resolve(sanitize(surface.dimension()))))
                    .map(p -> p.getFileName().toString())
                    .sorted(Comparator.reverseOrder())
                    .toList();
        } catch (IOException e) {
            OpenAtlas.LOGGER.warn("Failed to list backups in {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    public static int swapBackup(LayerKey surface, String backup) throws IOException {
        Path from = worldBackups(surface.server()).resolve(backup).resolve(sanitize(surface.dimension()));
        Path to = layerDir(surface);
        List<Path> regions;
        try (Stream<Path> files = Files.walk(from)) {
            regions = files.filter(p -> p.getFileName().toString().endsWith(".png")).toList();
        }
        for (Path saved : regions) {
            Path live = to.resolve(from.relativize(saved).toString());
            String name = saved.getFileName().toString();
            String base = name.substring(0, name.length() - ".png".length());
            Files.createDirectories(live.getParent());
            swap(saved.resolveSibling(base + ".hgt"), live.resolveSibling(base + ".hgt"));
            swap(saved, live);
            unlink(live.resolveSibling(base + ".mip.png"));
            for (MipCache level : MipCache.LEVELS) unlink(live.resolveSibling(base + ".mip" + level.shift + ".png"));
        }
        return regions.size();
    }

    private static void swap(Path saved, Path live) throws IOException {
        Path held = saved.resolveSibling(saved.getFileName() + ".tmp");
        if (Files.exists(live)) Files.move(live, held);
        if (Files.exists(saved)) Files.move(saved, live);
        if (Files.exists(held)) Files.move(held, saved);
    }

    public static List<int[]> listRegions(LayerKey key) {
        List<int[]> out = new ArrayList<>();
        Path dir = layerDir(key);
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(p -> {
                String n = p.getFileName().toString();
                if (!n.startsWith("r.") || !n.endsWith(".png")) return;
                String[] parts = n.substring(2, n.length() - 4).split("\\.");
                if (parts.length != 2) return;
                try {
                    out.add(new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])});
                } catch (NumberFormatException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
        return out;
    }

    public static List<Integer> listCaveLayers(LayerKey surface) {
        List<Integer> out = new ArrayList<>();
        Path caves = layerDir(surface).resolve("caves");
        if (!Files.isDirectory(caves)) return out;
        try (Stream<Path> dirs = Files.list(caves)) {
            dirs.forEach(p -> {
                try {
                    out.add(Integer.parseInt(p.getFileName().toString()));
                } catch (NumberFormatException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
        return out;
    }

    public static void importRegions(String fromWorld, String toWorld) {
        copyRegions(serverDir(fromWorld), serverDir(toWorld));
    }

    public static void importDimension(String fromWorld, String toWorld, String dimension) {
        copyRegions(serverDir(fromWorld).resolve(sanitize(dimension)), serverDir(toWorld).resolve(sanitize(dimension)));
    }

    private static void copyRegions(Path from, Path to) {
        if (!Files.isDirectory(from)) return;
        try (Stream<Path> files = Files.walk(from)) {
            files.filter(Files::isRegularFile).forEach(src -> {
                String n = src.getFileName().toString();
                if (!n.startsWith("r.")) return;
                String[] parts = n.split("\\.");
                if (parts.length < 4) return;
                Path dst = to.resolve(from.relativize(src).toString());
                if (Files.exists(dst.resolveSibling(parts[0] + "." + parts[1] + "." + parts[2] + ".png"))) return;
                try {
                    Files.createDirectories(dst.getParent());
                    link(src, dst);
                } catch (IOException e) {
                    OpenAtlas.LOGGER.warn("Failed to import {}: {}", src, e.getMessage());
                }
            });
        } catch (IOException e) {
            OpenAtlas.LOGGER.warn("Failed to import from {}: {}", from, e.getMessage());
        }
    }

    private static void link(Path src, Path dst) throws IOException {
        try {
            Files.createLink(dst, src);
        } catch (IOException | UnsupportedOperationException e) {
            Files.copy(src, dst);
        }
    }

    private static void unlink(Path file) throws IOException {
        Files.deleteIfExists(file);
    }

    public static String sanitize(String s) {
        return s.replaceAll("[^a-zA-Z0-9._\\-]", "_");
    }
}
