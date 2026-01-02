import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class CpuLoadGenerator {
    
    private static final AtomicBoolean running = new AtomicBoolean(true);
    
    public static void main(String[] args) {
        int cores = Runtime.getRuntime().availableProcessors();
	cores = 1;
        System.out.println("Available CPU cores: " + cores);
        System.out.println("Creating thread pool with " + cores + " threads");
        System.out.println("Press Ctrl+C to stop\n");
        
        ExecutorService executor = Executors.newFixedThreadPool(cores);
        
        // Add shutdown hook for graceful termination
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down...");
            running.set(false);
            executor.shutdownNow();
        }));
        
        // Submit a task for each core
        for (int i = 0; i < cores; i++) {
            final int threadId = i;
            executor.submit(() -> generateLoad(threadId));
        }
        
        // Keep main thread alive
        try {
            executor.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    
    private static void generateLoad(int threadId) {
        System.out.println("Thread " + threadId + " started on " + Thread.currentThread().getName());
        
        long iterations = 0;
        long lastReport = System.currentTimeMillis();
        
        while (running.get()) {
            // Compute phase: perform calculations to generate CPU load
            long computeStart = System.nanoTime();
            double result = 0;
            
            // Run computations for approximately 80ms
            while (System.nanoTime() - computeStart < 45_000_000) {
                // Math-heavy operations that keep the CPU busy
                for (int i = 0; i < 10000; i++) {
                    result += Math.sin(i) * Math.cos(i) * Math.tan(i % 89 + 1);
                    result = Math.sqrt(Math.abs(result) + 1);
                }
                iterations++;
            }
            
            // Sleep phase: give the CPU a brief rest (~20ms)
            // This creates ~80% CPU utilization per core
            try {
                Thread.sleep(55);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            
            // Report progress every 5 seconds
            long now = System.currentTimeMillis();
            if (now - lastReport >= 5000) {
                System.out.printf("Thread %d: %,d iteration batches completed (result: %.2f)%n", 
                                  threadId, iterations, result);
                lastReport = now;
            }
        }
        
        System.out.println("Thread " + threadId + " stopped");
    }
}

