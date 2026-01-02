import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class App {
    
    private static int NUM_THREADS = 4;
    private static int CHUNK_SIZE_MB = 64;           // Allocation chunk size
    private static double RAM_FILL_RATIO = 0.90;     // Fill 90% of RAM
    private static double SWAP_FILL_RATIO = 0.30;    // Fill 30% of swap
    private static int DURATION_SECONDS = 600;
    private static int ACCESS_STRIDE = 4099;
    private static double THROTTLE_RATIO = 0.05;
    private static boolean AUTO_DETECT = true;
    private static long MANUAL_TARGET_MB = 0;
    private static String ALLOC_MODE = "mmap";       // heap, direct, or mmap
    
    private static final AtomicBoolean running = new AtomicBoolean(true);
    private static final AtomicLong totalOperations = new AtomicLong(0);
    private static final AtomicLong totalBytesAccessed = new AtomicLong(0);
    private static final AtomicLong pageFaultEstimate = new AtomicLong(0);
    
    // Shared memory pools - different types based on allocation mode
    private static final List<byte[]> heapPool = Collections.synchronizedList(new ArrayList<>());
    private static final List<ByteBuffer> bufferPool = Collections.synchronizedList(new ArrayList<>());
    private static Path tempDir;
    
    public static void main(String[] args) {
        parseArgs(args);
        
        // Detect system memory
        MemoryInfo memInfo = getSystemMemoryInfo();
        if (memInfo == null) {
            System.err.println("Could not detect system memory. Use --target to set manually.");
            System.exit(1);
        }
        
        printSystemInfo(memInfo);
        
        // Calculate target allocation
        long targetMB;
        if (AUTO_DETECT && MANUAL_TARGET_MB == 0) {
            long ramTarget = (long) (memInfo.totalRamMB * RAM_FILL_RATIO);
            long swapTarget = (long) (memInfo.totalSwapMB * SWAP_FILL_RATIO);
            targetMB = ramTarget + swapTarget;
            
            // Ensure we exceed available RAM to force swapping
            if (targetMB <= memInfo.availableRamMB) {
                targetMB = memInfo.availableRamMB + Math.max(512, (long)(memInfo.totalSwapMB * 0.2));
            }
        } else {
            targetMB = MANUAL_TARGET_MB;
        }
        
        System.out.printf("%nTarget allocation: %,d MB (RAM: %,d MB available, Swap: %,d MB available)%n",
                         targetMB, memInfo.availableRamMB, memInfo.availableSwapMB);
        System.out.println("This should push " + (targetMB - memInfo.availableRamMB) + " MB into swap");
        
        // Print JVM heap info and recommendations
        Runtime runtime = Runtime.getRuntime();
        long maxHeapMB = runtime.maxMemory() / (1024 * 1024);
        System.out.printf("%nJVM Max Heap: %,d MB%n", maxHeapMB);
        
        if (ALLOC_MODE.equals("heap") && maxHeapMB < targetMB) {
            System.out.println("\n*** WARNING: JVM heap limit is less than target allocation! ***");
            System.out.printf("*** Run with: java -Xmx%dg App ***%n", (targetMB / 1024) + 1);
            System.out.println("*** Or use --mode mmap to bypass JVM heap limits ***\n");
        }
        
        System.out.printf("Allocation mode: %s%n%n", ALLOC_MODE);
        
        // Setup for mmap mode
        if (ALLOC_MODE.equals("mmap")) {
            try {
                tempDir = Files.createTempDirectory("memthrash_");
                System.out.println("Temp directory for mmap files: " + tempDir);
            } catch (IOException e) {
                System.err.println("Failed to create temp directory: " + e.getMessage());
                System.exit(1);
            }
        }
        
        // Install shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutdown requested...");
            running.set(false);
            cleanup();
        }));
        
        // Phase 1: Allocate memory gradually
        System.out.println("Phase 1: Allocating memory to fill RAM and push into swap...");
        long allocatedMB = allocateMemory(targetMB);
        
        if (allocatedMB < memInfo.availableRamMB) {
            System.err.println("Warning: Could not allocate enough to exceed available RAM");
        }
        
        System.out.printf("%nAllocated %,d MB across %d chunks%n", allocatedMB, 
                         ALLOC_MODE.equals("heap") ? heapPool.size() : bufferPool.size());
        printCurrentMemoryState();
        
        // Phase 2: Thrash the allocated memory
        System.out.println("\nPhase 2: Starting memory thrashing across allocated regions...");
        System.out.println("Press Ctrl+C to stop\n");
        
        ExecutorService executor = Executors.newFixedThreadPool(NUM_THREADS + 1);
        List<Future<?>> futures = new ArrayList<>();
        
        long startTime = System.currentTimeMillis();
        
        // Start thrashing threads
        for (int i = 0; i < NUM_THREADS; i++) {
            final int threadId = i;
            futures.add(executor.submit(() -> thrashMemory(threadId)));
        }
        
        // Start monitoring thread
        futures.add(executor.submit(() -> monitorWithVmstat(startTime)));
        
        // Wait for duration
        try {
            Thread.sleep(DURATION_SECONDS * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        
        running.set(false);
        executor.shutdown();
        
        try {
            executor.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            executor.shutdownNow();
        }
        
        printFinalStats(startTime);
    }
    
    /**
     * Allocate memory gradually until we hit the target or OOM.
     * On OOM, back off to 80% of successfully allocated memory.
     */
    private static long allocateMemory(long targetMB) {
        switch (ALLOC_MODE) {
            case "heap":
                return allocateHeapMemory(targetMB);
            case "direct":
                return allocateDirectMemory(targetMB);
            case "mmap":
                return allocateMmapMemory(targetMB);
            default:
                System.err.println("Unknown allocation mode: " + ALLOC_MODE);
                return 0;
        }
    }
    
    /**
     * Back off to specified percentage of allocated memory by removing chunks from the pool
     */
    private static long backOffAllocation(int currentChunks, String poolType, double keepRatio) {
        int targetChunks = (int) (currentChunks * keepRatio);
        int chunksToRemove = currentChunks - targetChunks;
        
        System.out.printf("  Backing off: keeping %d of %d chunks (%.0f%%)%n", 
                         targetChunks, currentChunks, keepRatio * 100);
        
        if (poolType.equals("heap")) {
            for (int i = 0; i < chunksToRemove && !heapPool.isEmpty(); i++) {
                heapPool.remove(heapPool.size() - 1);
            }
            // Force GC to actually free the memory
            System.gc();
            try { Thread.sleep(200); } catch (InterruptedException e) {}
            System.gc();
            return (long) heapPool.size() * CHUNK_SIZE_MB;
        } else {
            for (int i = 0; i < chunksToRemove && !bufferPool.isEmpty(); i++) {
                bufferPool.remove(bufferPool.size() - 1);
            }
            System.gc();
            try { Thread.sleep(200); } catch (InterruptedException e) {}
            System.gc();
            return (long) bufferPool.size() * CHUNK_SIZE_MB;
        }
    }
    
    /**
     * Safely touch all pages in a byte array, returns false if OOM occurs
     */
    private static boolean touchPages(byte[] chunk, Random random) {
        try {
            for (int i = 0; i < chunk.length; i += 4096) {
                chunk[i] = (byte) random.nextInt();
                if (i + 100 < chunk.length) {
                    chunk[i + 100] = (byte) random.nextInt();
                }
            }
            return true;
        } catch (OutOfMemoryError e) {
            return false;
        }
    }
    
    /**
     * Safely touch all pages in a ByteBuffer, returns false if OOM occurs
     */
    private static boolean touchPages(ByteBuffer buffer, Random random) {
        try {
            int capacity = buffer.capacity();
            for (int i = 0; i < capacity; i += 4096) {
                buffer.put(i, (byte) random.nextInt());
                if (i + 100 < capacity) {
                    buffer.put(i + 100, (byte) random.nextInt());
                }
            }
            return true;
        } catch (OutOfMemoryError e) {
            return false;
        }
    }
    
    /**
     * Allocate using standard heap byte arrays (limited by -Xmx)
     */
    private static long allocateHeapMemory(long targetMB) {
        long allocatedMB = 0;
        int chunkSizeBytes = CHUNK_SIZE_MB * 1024 * 1024;
        Random random = new Random();
        
        while (allocatedMB < targetMB && running.get()) {
            byte[] chunk = null;
            boolean success = false;
            
            try {
                chunk = new byte[chunkSizeBytes];
                success = touchPages(chunk, random);
                
                if (success) {
                    heapPool.add(chunk);
                    allocatedMB += CHUNK_SIZE_MB;
                    
                    if (heapPool.size() % 10 == 0) {
                        System.out.printf("  Allocated: %,d MB (%d chunks)%n", allocatedMB, heapPool.size());
                    }
                    Thread.sleep(10);
                }
            } catch (OutOfMemoryError e) {
                success = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            
            if (!success) {
                System.out.printf("  OOM hit at %,d MB allocated%n", allocatedMB);
                chunk = null; // Release the failed chunk
                
                if (heapPool.isEmpty()) {
                    System.err.println("  Could not allocate any memory!");
                    break;
                }
                
                // Back off to 80% of what we successfully allocated
                allocatedMB = backOffAllocation(heapPool.size(), "heap", 0.80);
                break;
            }
        }
        
        return allocatedMB;
    }
    
    /**
     * Allocate using direct ByteBuffers (off-heap, limited by -XX:MaxDirectMemorySize)
     */
    private static long allocateDirectMemory(long targetMB) {
        long allocatedMB = 0;
        int chunkSizeBytes = CHUNK_SIZE_MB * 1024 * 1024;
        Random random = new Random();
        
        while (allocatedMB < targetMB && running.get()) {
            ByteBuffer buffer = null;
            boolean success = false;
            
            try {
                buffer = ByteBuffer.allocateDirect(chunkSizeBytes);
                success = touchPages(buffer, random);
                
                if (success) {
                    bufferPool.add(buffer);
                    allocatedMB += CHUNK_SIZE_MB;
                    
                    if (bufferPool.size() % 10 == 0) {
                        System.out.printf("  Allocated: %,d MB (%d buffers)%n", allocatedMB, bufferPool.size());
                    }
                    Thread.sleep(10);
                }
            } catch (OutOfMemoryError e) {
                success = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            
            if (!success) {
                System.out.printf("  OOM hit at %,d MB allocated%n", allocatedMB);
                buffer = null;
                
                if (bufferPool.isEmpty()) {
                    System.err.println("  Could not allocate any memory!");
                    break;
                }
                
                allocatedMB = backOffAllocation(bufferPool.size(), "direct", 0.80);
                break;
            }
        }
        
        return allocatedMB;
    }
    
    /**
     * Allocate using memory-mapped files (bypasses JVM heap limits entirely)
     */
    private static long allocateMmapMemory(long targetMB) {
        long allocatedMB = 0;
        long chunkSizeBytes = (long) CHUNK_SIZE_MB * 1024 * 1024;
        Random random = new Random();
        int fileIndex = 0;
        
        while (allocatedMB < targetMB && running.get()) {
            MappedByteBuffer mmap = null;
            boolean success = false;
            Path filePath = null;
            
            try {
                filePath = tempDir.resolve("chunk_" + fileIndex + ".dat");
                
                try (RandomAccessFile raf = new RandomAccessFile(filePath.toFile(), "rw")) {
                    raf.setLength(chunkSizeBytes);
                    FileChannel channel = raf.getChannel();
                    mmap = channel.map(FileChannel.MapMode.READ_WRITE, 0, chunkSizeBytes);
                }
                
                // Touch pages - this is where real allocation happens
                success = touchPages(mmap, random);
                
                if (success) {
                    mmap.force();
                    bufferPool.add(mmap);
                    Files.deleteIfExists(filePath);
                    
                    allocatedMB += CHUNK_SIZE_MB;
                    fileIndex++;
                    
                    if (bufferPool.size() % 10 == 0) {
                        System.out.printf("  Allocated: %,d MB (%d mappings)%n", allocatedMB, bufferPool.size());
                    }
                    Thread.sleep(10);
                }
            } catch (OutOfMemoryError e) {
                success = false;
            } catch (IOException e) {
                System.out.printf("  IO error at %,d MB: %s%n", allocatedMB, e.getMessage());
                success = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            
            if (!success) {
                System.out.printf("  Limit hit at %,d MB allocated%n", allocatedMB);
                mmap = null;
                
                // Clean up failed file
                if (filePath != null) {
                    try { Files.deleteIfExists(filePath); } catch (IOException e) {}
                }
                
                if (bufferPool.isEmpty()) {
                    System.err.println("  Could not allocate any memory!");
                    break;
                }
                
                allocatedMB = backOffAllocation(bufferPool.size(), "mmap", 0.80);
                break;
            }
        }
        
        return allocatedMB;
    }
    
    /**
     * Thrash memory by accessing chunks in patterns that force page swaps
     */
    private static void thrashMemory(int threadId) {
        Random random = new Random(threadId * 31L + System.nanoTime());
        long localOps = 0;
        long localBytes = 0;
        
        System.out.printf("Thrash thread %d started%n", threadId);
        
        while (running.get()) {
            int poolSize = ALLOC_MODE.equals("heap") ? heapPool.size() : bufferPool.size();
            
            if (poolSize == 0) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            
            try {
                // Pick a random chunk
                int chunkIndex = random.nextInt(poolSize);
                int checksum = 0;
                int accessCount = 0;
                
                if (ALLOC_MODE.equals("heap")) {
                    byte[] chunk = heapPool.get(chunkIndex);
                    int startPos = random.nextInt(Math.max(1, chunk.length - ACCESS_STRIDE * 100));
                    
                    for (int i = 0; i < 5000 && running.get(); i++) {
                        int pos = (startPos + (i * ACCESS_STRIDE)) % chunk.length;
                        checksum ^= chunk[pos];
                        chunk[pos] = (byte) (checksum + i);
                        accessCount++;
                    }
                    
                    // Jump to different chunk
                    int otherIndex = (chunkIndex + random.nextInt(Math.max(1, poolSize - 1)) + 1) % poolSize;
                    byte[] otherChunk = heapPool.get(otherIndex);
                    startPos = random.nextInt(Math.max(1, otherChunk.length - ACCESS_STRIDE * 100));
                    
                    for (int i = 0; i < 5000 && running.get(); i++) {
                        int pos = (startPos + (i * ACCESS_STRIDE)) % otherChunk.length;
                        checksum ^= otherChunk[pos];
                        otherChunk[pos] = (byte) (checksum + i);
                        accessCount++;
                    }
                } else {
                    // direct or mmap mode - use ByteBuffer
                    ByteBuffer buffer = bufferPool.get(chunkIndex);
                    int capacity = buffer.capacity();
                    int startPos = random.nextInt(Math.max(1, capacity - ACCESS_STRIDE * 100));
                    
                    for (int i = 0; i < 5000 && running.get(); i++) {
                        int pos = (startPos + (i * ACCESS_STRIDE)) % capacity;
                        checksum ^= buffer.get(pos);
                        buffer.put(pos, (byte) (checksum + i));
                        accessCount++;
                    }
                    
                    // Jump to different buffer
                    int otherIndex = (chunkIndex + random.nextInt(Math.max(1, poolSize - 1)) + 1) % poolSize;
                    ByteBuffer otherBuffer = bufferPool.get(otherIndex);
                    int otherCapacity = otherBuffer.capacity();
                    startPos = random.nextInt(Math.max(1, otherCapacity - ACCESS_STRIDE * 100));
                    
                    for (int i = 0; i < 5000 && running.get(); i++) {
                        int pos = (startPos + (i * ACCESS_STRIDE)) % otherCapacity;
                        checksum ^= otherBuffer.get(pos);
                        otherBuffer.put(pos, (byte) (checksum + i));
                        accessCount++;
                    }
                }
                
                localOps++;
                localBytes += accessCount;
                
                if (localOps % 50 == 0) {
                    totalOperations.addAndGet(50);
                    totalBytesAccessed.addAndGet(localBytes);
                    localBytes = 0;
                }
                
                if (random.nextDouble() < THROTTLE_RATIO) {
                    Thread.sleep(1);
                }
                
                if (checksum == Integer.MIN_VALUE && random.nextBoolean()) {
                    System.out.print("");
                }
                
            } catch (IndexOutOfBoundsException e) {
                // Pool modified, continue
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        
        System.out.printf("Thrash thread %d completed%n", threadId);
    }
    
    /**
     * Monitor memory and swap usage using /proc/vmstat and /proc/meminfo
     */
    private static void monitorWithVmstat(long startTime) {
        long lastSwapIn = 0;
        long lastSwapOut = 0;
        long lastMajorFaults = 0;
        
        while (running.get()) {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                break;
            }
            
            long elapsed = (System.currentTimeMillis() - startTime) / 1000;
            
            // Read swap activity from /proc/vmstat
            Map<String, Long> vmstat = readProcFile("/proc/vmstat");
            long swapIn = vmstat.getOrDefault("pswpin", 0L);
            long swapOut = vmstat.getOrDefault("pswpout", 0L);
            long majorFaults = vmstat.getOrDefault("pgmajfault", 0L);
            
            // Read current memory state
            MemoryInfo memInfo = getSystemMemoryInfo();
            
            // Calculate rates
            long swapInRate = swapIn - lastSwapIn;
            long swapOutRate = swapOut - lastSwapOut;
            long majorFaultRate = majorFaults - lastMajorFaults;
            
            System.out.printf("[%4ds] SwapIn: %,6d/5s | SwapOut: %,6d/5s | MajorFaults: %,6d/5s | " +
                            "SwapUsed: %,d MB | Ops: %,d%n",
                            elapsed,
                            swapInRate, swapOutRate, majorFaultRate,
                            memInfo != null ? (memInfo.totalSwapMB - memInfo.availableSwapMB) : 0,
                            totalOperations.get());
            
            lastSwapIn = swapIn;
            lastSwapOut = swapOut;
            lastMajorFaults = majorFaults;
            
            pageFaultEstimate.addAndGet(majorFaultRate);
        }
    }
    
    /**
     * Read key-value pairs from a /proc file
     */
    private static Map<String, Long> readProcFile(String path) {
        Map<String, Long> values = new HashMap<>();
        try {
            for (String line : Files.readAllLines(Paths.get(path))) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    try {
                        values.put(parts[0], Long.parseLong(parts[1]));
                    } catch (NumberFormatException e) {
                        // Skip non-numeric values
                    }
                }
            }
        } catch (IOException e) {
            // Ignore
        }
        return values;
    }
    
    static class MemoryInfo {
        long totalRamMB;
        long availableRamMB;
        long totalSwapMB;
        long availableSwapMB;
        long buffersAndCacheMB;
    }
    
    /**
     * Get system memory information from /proc/meminfo
     */
    private static MemoryInfo getSystemMemoryInfo() {
        try {
            Map<String, Long> meminfo = new HashMap<>();
            for (String line : Files.readAllLines(Paths.get("/proc/meminfo"))) {
                String[] parts = line.split(":");
                if (parts.length == 2) {
                    String key = parts[0].trim();
                    String valueStr = parts[1].trim().split("\\s+")[0];
                    try {
                        meminfo.put(key, Long.parseLong(valueStr));
                    } catch (NumberFormatException e) {
                        // Skip
                    }
                }
            }
            
            MemoryInfo info = new MemoryInfo();
            info.totalRamMB = meminfo.getOrDefault("MemTotal", 0L) / 1024;
            info.availableRamMB = meminfo.getOrDefault("MemAvailable", 
                                  meminfo.getOrDefault("MemFree", 0L)) / 1024;
            info.totalSwapMB = meminfo.getOrDefault("SwapTotal", 0L) / 1024;
            info.availableSwapMB = meminfo.getOrDefault("SwapFree", 0L) / 1024;
            info.buffersAndCacheMB = (meminfo.getOrDefault("Buffers", 0L) + 
                                      meminfo.getOrDefault("Cached", 0L)) / 1024;
            
            return info;
        } catch (IOException e) {
            return null;
        }
    }
    
    private static void printSystemInfo(MemoryInfo info) {
        System.out.println("=".repeat(70));
        System.out.println("Memory Thrashing Simulator - Swap Edition");
        System.out.println("=".repeat(70));
        System.out.println("System Memory:");
        System.out.printf("  Total RAM:        %,8d MB%n", info.totalRamMB);
        System.out.printf("  Available RAM:    %,8d MB%n", info.availableRamMB);
        System.out.printf("  Buffers/Cache:    %,8d MB%n", info.buffersAndCacheMB);
        System.out.printf("  Total Swap:       %,8d MB%n", info.totalSwapMB);
        System.out.printf("  Available Swap:   %,8d MB%n", info.availableSwapMB);
        System.out.println("\nConfiguration:");
        System.out.printf("  Allocation mode:  %s%n", ALLOC_MODE);
        System.out.printf("  Threads:          %d%n", NUM_THREADS);
        System.out.printf("  Chunk size:       %d MB%n", CHUNK_SIZE_MB);
        System.out.printf("  RAM fill ratio:   %.0f%%%n", RAM_FILL_RATIO * 100);
        System.out.printf("  Swap fill ratio:  %.0f%%%n", SWAP_FILL_RATIO * 100);
        System.out.printf("  Duration:         %d seconds%n", DURATION_SECONDS);
        System.out.printf("  Throttle:         %.1f%%%n", THROTTLE_RATIO * 100);
        System.out.println("=".repeat(70));
    }
    
    private static void printCurrentMemoryState() {
        MemoryInfo info = getSystemMemoryInfo();
        if (info != null) {
            System.out.println("\nCurrent Memory State:");
            System.out.printf("  Available RAM:  %,8d MB%n", info.availableRamMB);
            System.out.printf("  Swap Used:      %,8d MB%n", info.totalSwapMB - info.availableSwapMB);
        }
    }
    
    private static void printFinalStats(long startTime) {
        long duration = System.currentTimeMillis() - startTime;
        MemoryInfo finalInfo = getSystemMemoryInfo();
        int poolSize = ALLOC_MODE.equals("heap") ? heapPool.size() : bufferPool.size();
        
        System.out.println();
        System.out.println("=".repeat(70));
        System.out.println("Final Statistics");
        System.out.println("=".repeat(70));
        System.out.printf("Runtime:              %.1f seconds%n", duration / 1000.0);
        System.out.printf("Memory allocated:     %,d MB in %d chunks%n", 
                         poolSize * CHUNK_SIZE_MB, poolSize);
        System.out.printf("Allocation mode:      %s%n", ALLOC_MODE);
        System.out.printf("Total operations:     %,d%n", totalOperations.get());
        System.out.printf("Total bytes touched:  %,d MB%n", totalBytesAccessed.get() / (1024 * 1024));
        System.out.printf("Est. major faults:    %,d%n", pageFaultEstimate.get());
        if (finalInfo != null) {
            System.out.printf("Final swap used:      %,d MB%n", 
                             finalInfo.totalSwapMB - finalInfo.availableSwapMB);
        }
        System.out.println("=".repeat(70));
    }
    
    /**
     * Cleanup resources on shutdown
     */
    private static void cleanup() {
        // Clear pools to release memory
        heapPool.clear();
        bufferPool.clear();
        
        // Clean up temp directory for mmap mode
        if (tempDir != null) {
            try {
                Files.walk(tempDir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            // Ignore
                        }
                    });
            } catch (IOException e) {
                // Ignore
            }
        }
    }
    
    private static void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-t":
                case "--threads":
                    NUM_THREADS = Integer.parseInt(args[++i]);
                    break;
                case "-c":
                case "--chunk":
                    CHUNK_SIZE_MB = Integer.parseInt(args[++i]);
                    break;
                case "-m":
                case "--mode":
                    ALLOC_MODE = args[++i].toLowerCase();
                    if (!ALLOC_MODE.equals("heap") && !ALLOC_MODE.equals("direct") && !ALLOC_MODE.equals("mmap")) {
                        System.err.println("Invalid mode. Use: heap, direct, or mmap");
                        System.exit(1);
                    }
                    break;
                case "--ram-ratio":
                    RAM_FILL_RATIO = Double.parseDouble(args[++i]);
                    break;
                case "--swap-ratio":
                    SWAP_FILL_RATIO = Double.parseDouble(args[++i]);
                    break;
                case "-d":
                case "--duration":
                    DURATION_SECONDS = Integer.parseInt(args[++i]);
                    break;
                case "--stride":
                    ACCESS_STRIDE = Integer.parseInt(args[++i]);
                    break;
                case "--throttle":
                    THROTTLE_RATIO = Double.parseDouble(args[++i]);
                    break;
                case "--target":
                    MANUAL_TARGET_MB = Long.parseLong(args[++i]);
                    AUTO_DETECT = false;
                    break;
                case "-h":
                case "--help":
                    printUsage();
                    System.exit(0);
                    break;
            }
        }
    }
    
    private static void printUsage() {
        System.out.println("Memory Thrashing Simulator - Swap Edition");
        System.out.println("\nAutomatically detects system RAM/swap and allocates enough to cause thrashing.");
        System.out.println("\nUsage: java App [options]");
        System.out.println("\nOptions:");
        System.out.println("  -t, --threads N      Number of thrashing threads (default: 4)");
        System.out.println("  -c, --chunk N        Chunk size in MB (default: 64)");
        System.out.println("  -m, --mode MODE      Allocation mode (default: mmap):");
        System.out.println("                         heap   - Standard byte[] (limited by -Xmx)");
        System.out.println("                         direct - ByteBuffer.allocateDirect (off-heap)");
        System.out.println("                         mmap   - Memory-mapped files (bypasses JVM limits)");
        System.out.println("  --ram-ratio N        Fraction of RAM to fill, 0.0-1.0 (default: 0.90)");
        System.out.println("  --swap-ratio N       Fraction of swap to fill, 0.0-1.0 (default: 0.30)");
        System.out.println("  -d, --duration N     Duration in seconds (default: 60)");
        System.out.println("  --stride N           Access stride (default: 4099)");
        System.out.println("  --throttle N         Sleep ratio 0.0-1.0 (default: 0.05)");
        System.out.println("  --target N           Manual target allocation in MB (overrides auto-detect)");
        System.out.println("  -h, --help           Show this help");
        System.out.println("\nExamples:");
        System.out.println("  # Default: auto-detect memory, use mmap to bypass JVM limits");
        System.out.println("  java App");
        System.out.println();
        System.out.println("  # Fill more swap for heavier thrashing");
        System.out.println("  java App --swap-ratio 0.5");
        System.out.println();
        System.out.println("  # Use heap mode with explicit -Xmx (for comparison/testing)");
        System.out.println("  java -Xmx16g App --mode heap");
        System.out.println();
        System.out.println("  # Manual target: allocate exactly 20GB");
        System.out.println("  java App --target 20480");
        System.out.println();
        System.out.println("Note: mmap mode (default) bypasses JVM heap limits entirely.");
    }
}
