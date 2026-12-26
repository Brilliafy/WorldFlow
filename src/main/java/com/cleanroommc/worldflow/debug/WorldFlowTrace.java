package com.cleanroommc.worldflow.debug;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * One-run comprehensive diagnostics trace. Writes structured TSV logs to
 * logs/worldflow-trace-<timestamp>/ (trace.tsv, fingerprints.tsv, metrics.tsv, environment.txt).
 * Never throws into generation code.
 */
public final class WorldFlowTrace {
    private WorldFlowTrace() {}

    private static volatile boolean initialized;
    private static volatile boolean enabled;
    private static volatile boolean fingerprintsEnabled;
    private static volatile boolean closed;
    private static volatile File traceDir;
    private static PrintWriter traceWriter;
    private static PrintWriter fpWriter;
    private static PrintWriter metricsWriter;
    private static PrintWriter dtWriter;
    private static Thread metricsThread;
    private static final Object WRITE_LOCK = new Object();
    private static final int MAX_QUEUED_LINES = 65536;
    private static final int MAX_DT_QUEUED_LINES = 100000;
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> TRACE_QUEUE =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> FP_QUEUE =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> DT_QUEUE =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger TRACE_QUEUE_SIZE =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger FP_QUEUE_SIZE =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger DT_QUEUE_SIZE =
            new java.util.concurrent.atomic.AtomicInteger();
    public static final java.util.concurrent.atomic.AtomicLong TRACE_DROPPED =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong FP_DROPPED =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong DT_DROPPED =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile java.lang.reflect.Method chunkFlowSnapshotMethod;
    private static volatile boolean chunkFlowLookupDone;

    private static long[] readChunkFlowMetrics() {
        if (!chunkFlowLookupDone) {
            chunkFlowLookupDone = true;
            try {
                Class<?> c = Class.forName("com.cleanroommc.chunkflow.io.ChunkFlowMetrics");
                chunkFlowSnapshotMethod = c.getMethod("snapshot");
            } catch (Throwable ignored) {
            }
        }
        java.lang.reflect.Method m = chunkFlowSnapshotMethod;
        if (m == null) {
            return null;
        }
        try {
            Object res = m.invoke(null);
            return res instanceof long[] ? (long[]) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();
    private static final MemoryMXBean MEMORY_BEAN = ManagementFactory.getMemoryMXBean();
    private static final ThreadMXBean THREAD_BEAN = ManagementFactory.getThreadMXBean();

    public static boolean isEnabled() {
        if (!initialized) {
            // Config may be read before preInit on some call paths.
            try {
                return ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.enableTraceLogging;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return enabled && !closed;
    }

    public static boolean fingerprintsEnabled() {
        return isEnabled() && fingerprintsEnabled;
    }

    public static File getTraceDir() {
        return traceDir;
    }

    public static synchronized void init(File gameDir) {
        if (initialized) return;
        initialized = true;
        try {
            boolean cfgEnabled;
            try {
                cfgEnabled = ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.enableTraceLogging;
            } catch (Throwable t) {
                cfgEnabled = true;
            }
            String sysTrace = System.getProperty("worldflow.trace");
            enabled = sysTrace != null ? Boolean.parseBoolean(sysTrace) : cfgEnabled;
            try {
                fingerprintsEnabled = ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.traceChunkFingerprints;
            } catch (Throwable t) {
                fingerprintsEnabled = true;
            }
            String sysFp = System.getProperty("worldflow.trace.fingerprints");
            if (sysFp != null) fingerprintsEnabled = Boolean.parseBoolean(sysFp);
            if (!enabled) return;

            String sysDir = System.getProperty("worldflow.trace.dir");
            File base = sysDir != null && !sysDir.isEmpty()
                    ? new File(sysDir)
                    : new File(gameDir != null ? gameDir : new File("."),
                            "logs/worldflow-trace-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()));
            traceDir = base;
            if (!traceDir.exists() && !traceDir.mkdirs() && !traceDir.isDirectory()) {
                WorldFlow.LOGGER.warn("[WorldFlowTrace] Could not create trace directory {}", traceDir.getAbsolutePath());
                enabled = false;
                return;
            }
            traceWriter = newWriter(new File(traceDir, "trace.tsv"));
            fpWriter = newWriter(new File(traceDir, "fingerprints.tsv"));
            metricsWriter = newWriter(new File(traceDir, "metrics.tsv"));
            dtWriter = newWriter(new File(traceDir, "dt-forensics.tsv"));
            traceWriter.println("epoch_ms\tmono_ns\tthread\tevent\tfields");
            fpWriter.println("epoch_ms\tcx\tcz\tfull\tbiomes\theightmap\tblocks\tlight\ttile_entities\tnanos\textra");
            dtWriter.println("epoch_ms\tthread\tevent\tdim\tcenter_cx\tcenter_cz\troot_x\troot_y\troot_z\tspecies\tfacing\tradius\tcareful\tdetails");
            metricsWriter.println("epoch_ms\tmono_ns\theap_used\theap_committed\theap_max\tnonheap_used\t"
                    + "gc_count\tgc_time_ms\tsys_cpu_load\tproc_cpu_load\tos_load_avg\tthreads\tpeak_threads\tdaemon_threads\t"
                    + "sched_inflight\tsched_max_window\tsched_active_writers\tpub_pending\tstaged_blocks\t"
                    + "pool_active\tpool_queue\tpool_features_workers\tpool_total_workers\t"
                    + "base_count\tfeature_count\tpublish_count\tguard_blocked\tserialized_count\tparallel_count\t"
                    + "light_pass\tlight_avg_ms\tlight_max_ms\tlight_pop_true\tlight_pop_false\tlight_fallback_main\t"
                    + "light_errors\tlight_pkt_skip\tlight_onload_skip\tlight_queue_max\tlight_qwait_avg_ms\tlight_qwait_max_ms\t"
                    + "light_lwait_avg_ms\tlight_lwait_max_ms\tlight_ext_deltas\t"
                    + "pool_shards\tpool_local_pops\tpool_steals\tpool_parks\tpool_wakes\tpool_task_wait_avg_ms\tpool_task_wait_max_ms\t"
                    + "pool_wakelock_contend_ms\tpool_shard_queues\t"
                    + "rlock_acq\trlock_imm\trlock_contend\trlock_rel\trlock_active_tokens\trlock_slots\trlock_wait_avg_ms\trlock_wait_max_ms\t"
                    + "serial_fallback_tasks\t"
                    + "pkt_built\tpkt_failed\tpkt_build_avg_ms\tpkt_build_max_ms\tpkt_sent\tpkt_fb_null\tpkt_fb_late\t"
                    + "disk_chk_count\tdisk_chk_avg_ms\tdisk_chk_max_ms\t"
                    + "pub_tick_avg_ms\tpub_tick_max_ms\tpub_max_ms\tpub_max_pkts_tick\tlate_staged_blocks\t"
                    + "pub_pending_light\tpub_pending_unload\tte_orphan_removed\tte_hyg_scans\tte_hyg_ms\tte_hyg_removed\tloaded_tes\t"
                    + "staged_entities\tstaged_ticks\tstaged_tes\tstruct_nbt_pending\ttrace_dropped\tfp_dropped\t"
                    + "cf_zlib_decomp\tcf_zlib_comp\tcf_zlib_reuses\tcf_save_sub\tcf_save_done\tcf_save_pend\t"
                    + "cf_save_raw_bytes\tcf_save_comp_bytes\tcf_save_copy_ms\tcf_save_comp_ms\tcf_save_write_ms\t"
                    + "cf_save_max_ms\tcf_pending_save_hits\tcf_region_trims\tcf_region_cache");
            traceWriter.flush();
            fpWriter.flush();
            metricsWriter.flush();
            dtWriter.flush();
            writeEnvironment(gameDir);
            startMetricsThread();
            Runtime.getRuntime().addShutdownHook(new Thread(WorldFlowTrace::close, "WorldFlow-Trace-Shutdown"));
            WorldFlow.LOGGER.info("[WorldFlowTrace] Trace logging enabled -> {}", traceDir.getAbsolutePath());
        } catch (Throwable t) {
            enabled = false;
            WorldFlow.LOGGER.warn("[WorldFlowTrace] Failed to initialize trace logging", t);
        }
    }

    private static PrintWriter newWriter(File f) throws Exception {
        return new PrintWriter(new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(f, false), StandardCharsets.UTF_8), 1 << 16), false);
    }

    public static void log(String event, Object... kv) {
        if (!isEnabled() || traceWriter == null) return;
        try {
            StringBuilder sb = new StringBuilder(160);
            sb.append(System.currentTimeMillis()).append('\t')
              .append(System.nanoTime()).append('\t')
              .append(sanitize(Thread.currentThread().getName())).append('\t')
              .append(event).append('\t');
            if (kv != null) {
                for (int i = 0; i < kv.length; i += 2) {
                    if (i > 0) sb.append(' ');
                    sb.append(sanitize(String.valueOf(kv[i]))).append('=');
                    if (i + 1 < kv.length) sb.append(sanitize(format(kv[i + 1])));
                }
            }
            String line = sb.toString();
            // Lock-free enqueue: workers never contend on WRITE_LOCK or disk buffers.
            if (TRACE_QUEUE_SIZE.get() < MAX_QUEUED_LINES) {
                TRACE_QUEUE_SIZE.incrementAndGet();
                TRACE_QUEUE.add(line);
            } else {
                TRACE_DROPPED.incrementAndGet();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void logFingerprint(int cx, int cz, ChunkFingerprint.Digest d, long nanos, String extra) {
        if (!fingerprintsEnabled() || fpWriter == null || d == null) return;
        try {
            String line = System.currentTimeMillis() + "\t" + cx + "\t" + cz + "\t" + d.full + "\t"
                    + d.biomes + "\t" + d.heightmap + "\t" + d.blocks + "\t" + d.light + "\t"
                    + d.tileEntities + "\t" + nanos + "\t" + sanitize(extra == null ? "" : extra);
            if (FP_QUEUE_SIZE.get() < MAX_QUEUED_LINES) {
                FP_QUEUE_SIZE.incrementAndGet();
                FP_QUEUE.add(line);
            } else {
                FP_DROPPED.incrementAndGet();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void logDt(String event, int dim, int centerCx, int centerCz,
                             int rootX, int rootY, int rootZ,
                             String species, String facing, int radius, boolean careful,
                             String details) {
        if (!isEnabled() || dtWriter == null) return;
        try {
            String line = System.currentTimeMillis() + "\t"
                    + sanitize(Thread.currentThread().getName()) + "\t"
                    + sanitize(event) + "\t"
                    + dim + "\t" + centerCx + "\t" + centerCz + "\t"
                    + rootX + "\t" + rootY + "\t" + rootZ + "\t"
                    + sanitize(species) + "\t" + sanitize(facing) + "\t"
                    + radius + "\t" + careful + "\t"
                    + sanitize(details);
            if (DT_QUEUE_SIZE.get() < MAX_DT_QUEUED_LINES) {
                DT_QUEUE_SIZE.incrementAndGet();
                DT_QUEUE.add(line);
            } else {
                DT_DROPPED.incrementAndGet();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void drainQueuesLocked() {
        String s;
        while ((s = TRACE_QUEUE.poll()) != null) {
            TRACE_QUEUE_SIZE.decrementAndGet();
            if (traceWriter != null) traceWriter.println(s);
        }
        while ((s = FP_QUEUE.poll()) != null) {
            FP_QUEUE_SIZE.decrementAndGet();
            if (fpWriter != null) fpWriter.println(s);
        }
        while ((s = DT_QUEUE.poll()) != null) {
            DT_QUEUE_SIZE.decrementAndGet();
            if (dtWriter != null) dtWriter.println(s);
        }
    }

    private static void writeEnvironment(File gameDir) {
        try {
            File envFile = new File(traceDir, "environment.txt");
            PrintWriter env = newWriter(envFile);
            env.println("epoch_ms=" + System.currentTimeMillis());
            env.println("date=" + new Date());
            env.println("java.version=" + System.getProperty("java.version"));
            env.println("java.vm.name=" + System.getProperty("java.vm.name"));
            env.println("java.vendor=" + System.getProperty("java.vendor"));
            env.println("os.name=" + System.getProperty("os.name"));
            env.println("os.arch=" + System.getProperty("os.arch"));
            env.println("os.version=" + System.getProperty("os.version"));
            env.println("availableProcessors=" + Runtime.getRuntime().availableProcessors());
            env.println("runtime.maxMemory=" + Runtime.getRuntime().maxMemory());
            env.println("runtime.totalMemory=" + Runtime.getRuntime().totalMemory());
            env.println("runtime.freeMemory=" + Runtime.getRuntime().freeMemory());
            env.println("gameDir=" + (gameDir != null ? gameDir.getAbsolutePath() : "null"));
            env.println("user.dir=" + System.getProperty("user.dir"));
            env.println("worldflow.assertions=" + WorldFlowAssertionsEnabled());
            env.println("worldflow.trace.dir=" + traceDir.getAbsolutePath());
            env.println("cgroup.cpu.max=" + readSmall(new File("/sys/fs/cgroup/cpu.max")));
            env.println("cgroup.cpu.cfs_quota_us=" + readSmall(new File("/sys/fs/cgroup/cpu/cpu.cfs_quota_us")));
            env.println("cgroup.cpu.cfs_period_us=" + readSmall(new File("/sys/fs/cgroup/cpu/cpu.cfs_period_us")));
            env.println("cgroup.memory.max=" + readSmall(new File("/sys/fs/cgroup/memory.max")));
            env.println("--- CONFIG (ModConfig snapshot) ---");
            dumpConfig(env);
            if (gameDir != null) {
                File cfg = new File(gameDir, "config/worldflow.cfg");
                if (cfg.exists()) {
                    env.println("--- RAW config/worldflow.cfg ---");
                    env.println(new String(Files.readAllBytes(cfg.toPath()), StandardCharsets.UTF_8));
                }
                File modsDir = new File(gameDir, "mods");
                if (modsDir.isDirectory()) {
                    env.println("--- MOD JAR SHA-256 ---");
                    File[] files = modsDir.listFiles();
                    if (files != null) {
                        Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
                        for (File f : files) {
                            if (!f.isFile()) continue;
                            String n = f.getName().toLowerCase();
                            if (n.endsWith(".jar") || n.endsWith(".zip")) {
                                env.println(sha256(f) + "  " + f.getName());
                            }
                        }
                    }
                }
            }
            try {
                Map<String, net.minecraftforge.fml.common.ModContainer> mods =
                        net.minecraftforge.fml.common.Loader.instance().getIndexedModList();
                env.println("--- LOADED MODS ---");
                List<String> ids = new ArrayList<>(mods.keySet());
                Collections.sort(ids);
                for (String id : ids) {
                    net.minecraftforge.fml.common.ModContainer mc = mods.get(id);
                    env.println(id + "\t" + (mc != null ? mc.getVersion() : "?") + "\t"
                            + (mc != null ? mc.getName() : "?") + "\t"
                            + (mc != null && mc.getSource() != null ? mc.getSource().getAbsolutePath() : "?"));
                }
            } catch (Throwable t) {
                env.println("mods_list_error=" + t);
            }
            env.flush();
            env.close();
        } catch (Throwable t) {
            WorldFlow.LOGGER.warn("[WorldFlowTrace] Failed writing environment.txt", t);
        }
    }

    private static boolean WorldFlowAssertionsEnabled() {
        try {
            return Boolean.getBoolean("worldflow.assertions")
                    || (ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.enableRuntimeAssertions);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void dumpConfig(PrintWriter out) {
        try {
            dumpConfigObject(out, "NOISE", ModConfig.NOISE);
            dumpConfigObject(out, "GENERAL", ModConfig.GENERAL);
            dumpConfigObject(out, "PREGENERATOR", ModConfig.PREGENERATOR);
            dumpConfigObject(out, "CONCURRENCY", ModConfig.CONCURRENCY);
        } catch (Throwable t) {
            out.println("config_error=" + t);
        }
    }

    private static void dumpConfigObject(PrintWriter out, String prefix, Object obj) {
        if (obj == null) return;
        for (java.lang.reflect.Field f : obj.getClass().getFields()) {
            try {
                Object v = f.get(obj);
                String s;
                if (v != null && v.getClass().isArray()) {
                    s = Arrays.deepToString(new Object[]{v});
                } else {
                    s = String.valueOf(v);
                }
                out.println(prefix + "." + f.getName() + "=" + s);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String readSmall(File f) {
        try {
            if (f.isFile()) {
                String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                return s.replace('\n', ' ');
            }
        } catch (Throwable ignored) {
        }
        return "n/a";
    }

    private static String sha256(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Throwable t) {
            return "ERR:" + t.getClass().getSimpleName();
        }
    }

    private static void startMetricsThread() {
        metricsThread = new Thread(() -> {
            while (!closed) {
                try {
                    writeMetrics();
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "WorldFlow-Trace-Metrics");
        metricsThread.setDaemon(true);
        metricsThread.start();
    }

    private static final java.util.concurrent.atomic.AtomicInteger LAST_FD_WARN_LEVEL =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static void checkFdLeak() {
        try {
            File fdDir = new File("/proc/self/fd");
            if (!fdDir.isDirectory()) return;
            String[] names = fdDir.list();
            if (names == null) return;
            int count = names.length;
            int level = count >= 3700 ? 5 : count >= 3000 ? 4 : count >= 2000 ? 3 : count >= 1000 ? 1 : 0;
            if (level <= LAST_FD_WARN_LEVEL.get()) return;
            if (!LAST_FD_WARN_LEVEL.compareAndSet(LAST_FD_WARN_LEVEL.get(), level)) return;
            java.util.Map<String, Integer> freq = new java.util.HashMap<>();
            for (String n : names) {
                try {
                    String target = java.nio.file.Files.readSymbolicLink(
                            java.nio.file.Paths.get("/proc/self/fd", n)).toString();
                    // Group anon_inode/socket/pipe nicely while keeping exact jar/file paths.
                    if (target.startsWith("socket:[")) target = "socket:[*]";
                    else if (target.startsWith("pipe:[")) target = "pipe:[*]";
                    else if (target.startsWith("anon_inode:")) target = target;
                    freq.merge(target, 1, Integer::sum);
                } catch (Throwable ignored) {
                }
            }
            java.util.List<java.util.Map.Entry<String, Integer>> top = new java.util.ArrayList<>(freq.entrySet());
            top.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            StringBuilder sb = new StringBuilder();
            int lim = Math.min(15, top.size());
            for (int i = 0; i < lim; i++) {
                if (i > 0) sb.append(" | ");
                sb.append(top.get(i).getValue()).append("x ").append(top.get(i).getKey());
            }
            String summary = sb.toString();
            WorldFlow.LOGGER.warn("[WF-FD-DIAG] openFds={} level={} top={}", count, level, summary);
            log("FD_DIAG", "openFds", count, "level", level, "top", summary);
        } catch (Throwable ignored) {
        }
    }

    private static void writeMetrics() {
        if (metricsWriter == null) return;
        checkFdLeak();
        MemoryUsage heap = MEMORY_BEAN.getHeapMemoryUsage();
        MemoryUsage non = MEMORY_BEAN.getNonHeapMemoryUsage();
        long gcCount = 0, gcTime = 0;
        for (GarbageCollectorMXBean gc : GC_BEANS) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            if (c > 0) gcCount += c;
            if (t > 0) gcTime += t;
        }
        double sysCpu = -1, procCpu = -1;
        try {
            Object os = ManagementFactory.getOperatingSystemMXBean();
            java.lang.reflect.Method m1 = os.getClass().getMethod("getSystemCpuLoad");
            Object a = m1.invoke(os);
            if (a instanceof Number) sysCpu = ((Number) a).doubleValue();
            java.lang.reflect.Method m2 = os.getClass().getMethod("getProcessCpuLoad");
            Object b = m2.invoke(os);
            if (b instanceof Number) procCpu = ((Number) b).doubleValue();
        } catch (Throwable ignored) {
        }
        double loadAvg = -1;
        try { loadAvg = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage(); } catch (Throwable ignored) {}
        int threads = 0, peak = 0, daemon = 0;
        try {
            threads = THREAD_BEAN.getThreadCount();
            peak = THREAD_BEAN.getPeakThreadCount();
            daemon = THREAD_BEAN.getDaemonThreadCount();
            if (threads > 200) {
                logThreadPrefixSummary(threads, daemon);
            }
        } catch (Throwable ignored) {}
        long inFlight = -1, maxWindow = -1, activeWriters = -1, pubPending = -1, staged = -1;
        long poolActive = -1, poolQueue = -1, poolFeat = -1, poolTotal = -1;
        long baseCount = -1, featCount = -1, pubCount = -1, guard = -1, ser = -1, par = -1;
        try {
            com.cleanroommc.worldflow.pipeline.GenerationScheduler s =
                    com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance();
            inFlight = s.getInFlightCount();
            maxWindow = s.getMaxInFlightWindow();
            activeWriters = s.hasActiveFeatureWriters() ? 1 : 0;
            guard = s.getGuardsBlockedCount();
            baseCount = s.getTotalBaseGenCount();
            featCount = s.getTotalFeaturesCount();
            pubCount = com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.totalChunksPublished.get();
            pubPending = com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.getPendingCount();
            staged = com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer.INSTANCE.getCurrentlyStagedCount();
            com.cleanroommc.worldflow.pipeline.GenerationWorkerPool p =
                    com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getInstance();
            poolActive = p.getActiveWorkerCount();
            poolQueue = p.getQueueSize();
            poolFeat = p.getFeaturesWorkerCount();
            poolTotal = com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getMaxTotalWorkers();
            ser = s.getSerializedCount();
            par = s.getParallelCount();
        } catch (Throwable ignored) {
        }
        String extra = "";
        try {
            com.cleanroommc.worldflow.pipeline.PublishManager pm =
                    com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE;
            com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.StealingPool sp =
                    com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getInstance().getStealingPool();
            com.cleanroommc.worldflow.pipeline.AsyncRegionLock rl =
                    com.cleanroommc.worldflow.pipeline.AsyncRegionLock.INSTANCE;
            com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer cb =
                    com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer.INSTANCE;

            long lp = com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_PASS_COUNT.get();
            double lAvg = lp > 0 ? com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_PASS_NANOS.get() / 1_000_000.0 / lp : 0.0;
            double lMax = com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_MAX_PASS_NANOS.get() / 1_000_000.0;
            double lqwAvg = lp > 0 ? com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_QUEUE_WAIT_NANOS.get() / 1_000_000.0 / lp : 0.0;
            double lqwMax = com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_MAX_QUEUE_WAIT_NANOS.get() / 1_000_000.0;
            double llwAvg = lp > 0 ? com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_LOCK_WAIT_NANOS.get() / 1_000_000.0 / lp : 0.0;
            double llwMax = com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_MAX_LOCK_WAIT_NANOS.get() / 1_000_000.0;

            int pShards = sp != null ? sp.getShardCount() : 0;
            long pLocal = sp != null ? sp.localPopCount.get() : 0;
            long pSteal = sp != null ? sp.stealCount.get() : 0;
            long pPark = sp != null ? sp.parkCount.get() : 0;
            long pWake = sp != null ? sp.wakeCount.get() : 0;
            long pPops = Math.max(1L, pLocal + pSteal);
            double pWaitAvg = sp != null ? sp.taskWaitNanos.get() / 1_000_000.0 / pPops : 0.0;
            double pWaitMax = sp != null ? sp.maxTaskWaitNanos.get() / 1_000_000.0 : 0.0;
            double pWakeMs = sp != null ? sp.wakeLockContendNanos.get() / 1_000_000.0 : 0.0;
            String pShardQ = sp != null ? sp.getShardQueueSummary() : "[]";

            long rlAcq = rl.totalAcquires.get();
            double rlWaitAvg = rlAcq > 0 ? rl.totalWaitNanos.get() / 1_000_000.0 / rlAcq : 0.0;
            double rlWaitMax = rl.maxWaitNanos.get() / 1_000_000.0;

            long pkBuilt = com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.BUILT_COUNT.get();
            double pkAvg = pkBuilt > 0 ? com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.TOTAL_BUILD_NANOS.get() / 1_000_000.0 / pkBuilt : 0.0;
            double pkMax = com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.MAX_BUILD_NANOS.get() / 1_000_000.0;

            long dCnt = pm.diskCheckCount.get();
            double dAvg = dCnt > 0 ? pm.diskCheckNanos.get() / 1_000_000.0 / dCnt : 0.0;
            double dMax = pm.diskCheckMaxNanos.get() / 1_000_000.0;

            long ptCnt = pm.pubTickCount.get();
            double ptAvg = ptCnt > 0 ? pm.pubTickNanos.get() / 1_000_000.0 / ptCnt : 0.0;
            double ptMax = pm.pubTickMaxNanos.get() / 1_000_000.0;
            double pubMax = pm.maxPubNanos.get() / 1_000_000.0;
            double hygMs = pm.teHygieneScanNanos.get() / 1_000_000.0;

            long[] cf = readChunkFlowMetrics();
            String cfStr = cf != null && cf.length >= 15
                    ? cf[0] + "\t" + cf[1] + "\t" + cf[2] + "\t" + cf[3] + "\t" + cf[4] + "\t" + cf[5] + "\t"
                      + cf[6] + "\t" + cf[7] + "\t" + fmt(cf[8] / 1_000_000.0) + "\t" + fmt(cf[9] / 1_000_000.0) + "\t"
                      + fmt(cf[10] / 1_000_000.0) + "\t" + fmt(cf[11] / 1_000_000.0) + "\t"
                      + cf[12] + "\t" + cf[13] + "\t" + cf[14]
                    : "0\t0\t0\t0\t0\t0\t0\t0\t0.0000\t0.0000\t0.0000\t0.0000\t0\t0\t0";

            extra = "\t" + lp + "\t" + fmt(lAvg) + "\t" + fmt(lMax) + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_POPULATED_TRUE.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_POPULATED_FALSE.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_FALLBACK_MAIN.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_PACKET_SKIP_COUNT.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_ONLOAD_SKIP_COUNT.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_QUEUE_MAX_LEN.get() + "\t"
                    + fmt(lqwAvg) + "\t" + fmt(lqwMax) + "\t" + fmt(llwAvg) + "\t" + fmt(llwMax) + "\t"
                    + com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_EXT_DELTAS_QUEUED.get() + "\t"
                    + pShards + "\t" + pLocal + "\t" + pSteal + "\t" + pPark + "\t" + pWake + "\t"
                    + fmt(pWaitAvg) + "\t" + fmt(pWaitMax) + "\t" + fmt(pWakeMs) + "\t" + pShardQ + "\t"
                    + rlAcq + "\t" + rl.immediateAcquires.get() + "\t" + rl.contendedAcquires.get() + "\t"
                    + rl.totalReleases.get() + "\t" + rl.activeTokens.get() + "\t" + rl.getActiveSlotCount() + "\t"
                    + fmt(rlWaitAvg) + "\t" + fmt(rlWaitMax) + "\t"
                    + com.cleanroommc.worldflow.pipeline.StageExecutors.INSTANCE.serialFallbackTasks.get() + "\t"
                    + pkBuilt + "\t" + com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FAILED_COUNT.get() + "\t"
                    + fmt(pkAvg) + "\t" + fmt(pkMax) + "\t"
                    + com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.SENT_COUNT.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_NULL_COUNT.get() + "\t"
                    + com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_LATE_STAGED_COUNT.get() + "\t"
                    + dCnt + "\t" + fmt(dAvg) + "\t" + fmt(dMax) + "\t"
                    + fmt(ptAvg) + "\t" + fmt(ptMax) + "\t" + fmt(pubMax) + "\t"
                    + pm.maxPacketsPerTick.get() + "\t" + pm.lateStagedTotal.get() + "\t"
                    + pm.getPendingLightCount() + "\t" + pm.getPendingUnloadCount() + "\t"
                    + pm.teOrphanRemoved.get() + "\t" + pm.teHygieneScanCount.get() + "\t" + fmt(hygMs) + "\t"
                    + pm.teHygieneRemoved.get() + "\t" + pm.lastLoadedTeCount + "\t"
                    + cb.stagedEntityCount() + "\t" + cb.stagedTickCount() + "\t" + cb.stagedTileEntityCount() + "\t"
                    + com.cleanroommc.worldflow.pipeline.structure.StructureNbtStager.pending() + "\t"
                    + TRACE_DROPPED.get() + "\t" + FP_DROPPED.get() + "\t"
                    + cfStr;
        } catch (Throwable ignored) {
        }
        String line = System.currentTimeMillis() + "\t" + System.nanoTime() + "\t"
                + heap.getUsed() + "\t" + heap.getCommitted() + "\t" + heap.getMax() + "\t"
                + non.getUsed() + "\t" + gcCount + "\t" + gcTime + "\t"
                + fmt(sysCpu) + "\t" + fmt(procCpu) + "\t" + fmt(loadAvg) + "\t"
                + threads + "\t" + peak + "\t" + daemon + "\t"
                + inFlight + "\t" + maxWindow + "\t" + activeWriters + "\t" + pubPending + "\t" + staged + "\t"
                + poolActive + "\t" + poolQueue + "\t" + poolFeat + "\t" + poolTotal + "\t"
                + baseCount + "\t" + featCount + "\t" + pubCount + "\t" + guard + "\t" + ser + "\t" + par
                + extra;
        synchronized (WRITE_LOCK) {
            drainQueuesLocked();
            metricsWriter.println(line);
            metricsWriter.flush();
            if (traceWriter != null) traceWriter.flush();
            if (fpWriter != null) fpWriter.flush();
            if (dtWriter != null) dtWriter.flush();
        }
    }

    private static volatile long lastThreadDiagMs = 0L;

    private static void logThreadPrefixSummary(int threads, int daemon) {
        long now = System.currentTimeMillis();
        if (now - lastThreadDiagMs < 15_000L) {
            return;
        }
        lastThreadDiagMs = now;
        try {
            java.util.Map<String, Integer> counts = new java.util.HashMap<>();
            Thread[] buf = new Thread[threads + 64];
            ThreadGroup g = Thread.currentThread().getThreadGroup();
            while (g != null && g.getParent() != null) {
                g = g.getParent();
            }
            int n = g != null ? g.enumerate(buf, true) : 0;
            for (int i = 0; i < n; i++) {
                Thread t = buf[i];
                if (t == null) continue;
                String name = t.getName();
                String norm = name == null ? "null" : name.replaceAll("\\d+", "#");
                counts.merge(norm, 1, Integer::sum);
            }
            java.util.List<java.util.Map.Entry<String, Integer>> top = new java.util.ArrayList<>(counts.entrySet());
            top.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            StringBuilder sb = new StringBuilder();
            int lim = Math.min(10, top.size());
            for (int i = 0; i < lim; i++) {
                if (i > 0) sb.append(" | ");
                sb.append(top.get(i).getValue()).append("x ").append(top.get(i).getKey());
            }
            String aether = com.cleanroommc.worldflow.pipeline.compat.AetherMetrics.snapshot();
            String msg = "threads=" + threads + " daemon=" + daemon + " top=[" + sb + "]"
                    + (aether.isEmpty() ? "" : " " + aether);
            com.cleanroommc.worldflow.WorldFlow.LOGGER.warn("[WF-THREADS] {}", msg);
            log("THREAD_DIAG", "threads", threads, "daemon", daemon, "top", sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static String fmt(double d) {
        return String.format(java.util.Locale.ROOT, "%.4f", d);
    }

    private static String format(Object o) {
        if (o == null) return "null";
        if (o instanceof Throwable) {
            Throwable t = (Throwable) o;
            String msg = t.getMessage();
            return t.getClass().getName() + (msg != null ? ":" + msg : "");
        }
        return String.valueOf(o);
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    public static synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            WorldFlow.LOGGER.info("[WorldFlow PerfFinal] {} dtDrop={}",
                    DtForensics.snapshot(), DT_DROPPED.get());
            WorldFlow.LOGGER.info("[WorldFlow VerifyFinal] {}",
                    ModVerificationReport.compactSummary(true));
            ModVerificationReport.writeReport(traceDir, true);
            synchronized (WRITE_LOCK) {
                drainQueuesLocked();
                if (traceWriter != null) { traceWriter.flush(); traceWriter.close(); }
                if (fpWriter != null) { fpWriter.flush(); fpWriter.close(); }
                if (metricsWriter != null) { metricsWriter.flush(); metricsWriter.close(); }
                if (dtWriter != null) { dtWriter.flush(); dtWriter.close(); }
            }
        } catch (Throwable ignored) {
        }
    }
}
