import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.Random;

public class App1 {
    
    private static final int BUFFER_CAPACITY = 1024 * 1024; // 1MB sample blocks
    private static final String OUTPUT_DIRECTORY = "/tmp";
    private static final String SAMPLE_PREFIX = "entropy_sample_";
    
    private final Random entropySource;
    private final ByteBuffer sampleBuffer;
    private long totalSamplesGenerated;
    private FileChannel currentChannel;
    private Path currentPath;
    
    public App1() {
        this.entropySource = new Random();
        this.sampleBuffer = ByteBuffer.allocateDirect(BUFFER_CAPACITY);
        this.totalSamplesGenerated = 0;
    }
    
    private void populateSampleBuffer() {
        sampleBuffer.clear();
        while (sampleBuffer.hasRemaining()) {
            sampleBuffer.putInt(entropySource.nextInt());
        }
        sampleBuffer.flip();
    }
    
    private Path generateSamplePath() {
        return Paths.get(OUTPUT_DIRECTORY, 
            SAMPLE_PREFIX + System.nanoTime() + ".dat");
    }
    
    private void openNewChannel() {
        closeCurrentChannel();
        
        while (true) {
            try {
                currentPath = generateSamplePath();
                currentChannel = FileChannel.open(currentPath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND);
                return;
            } catch (IOException e) {
                System.out.println("Cannot create channel - waiting for resources...");
                sleep(2000);
            }
        }
    }
    
    private boolean isCurrentFileValid() {
        if (currentPath == null) {
            return false;
        }
        return Files.exists(currentPath);
    }
    
    private WriteResult tryWriteSample() {
        if (currentChannel == null || !currentChannel.isOpen()) {
            return WriteResult.NEEDS_NEW_FILE;
        }
        
        if (!isCurrentFileValid()) {
            System.out.println("Restarting entropy generation.");
            return WriteResult.NEEDS_NEW_FILE;
        }
        
        try {
            populateSampleBuffer();
            int written = currentChannel.write(sampleBuffer);
            
            if (written > 0) {
                totalSamplesGenerated += written;
                return WriteResult.SUCCESS;
            } else {
                return WriteResult.DISK_FULL;
            }
            
        } catch (ClosedChannelException e) {
            return WriteResult.NEEDS_NEW_FILE;
        } catch (IOException e) {
            String message = e.getMessage();
            if (message != null && message.contains("No space left")) {
                return WriteResult.DISK_FULL;
            }
            return WriteResult.NEEDS_NEW_FILE;
        }
    }
    
    private void closeCurrentChannel() {
        if (currentChannel != null) {
            try {
                currentChannel.close();
            } catch (IOException ignored) {
            }
            currentChannel = null;
            currentPath = null;
        }
    }
    
    private boolean isStorageAvailable() {
        File outputDir = new File(OUTPUT_DIRECTORY);
        long usableSpace = outputDir.getUsableSpace();
        return usableSpace > BUFFER_CAPACITY * 2;
    }
    
    public void generateContinuousSamples() {
        System.out.println("Starting entropy generation...");
        
        openNewChannel();
        
        long lastProgressReport = 0;
        boolean wasWaiting = false;
        
        while (true) {
            WriteResult result = tryWriteSample();
            
            switch (result) {
                case SUCCESS:
                    if (wasWaiting) {
                        System.out.println("Resources available - resuming generation");
                        wasWaiting = false;
                    }
                    
                    if (totalSamplesGenerated - lastProgressReport >= 100 * BUFFER_CAPACITY) {
                        System.out.printf("Samples generated: %.2f GB%n", 
                            totalSamplesGenerated / (1024.0 * 1024.0 * 1024.0));
                        lastProgressReport = totalSamplesGenerated;
                    }
                    break;
                    
                case DISK_FULL:
                    if (!wasWaiting) {
                        wasWaiting = true;
                    }
                    waitForStorageAvailability();
                    break;
                    
                case NEEDS_NEW_FILE:
                    openNewChannel();
                    break;
            }
        }
    }
    
    private void waitForStorageAvailability() {
        while (!isStorageAvailable()) {
            if (!isCurrentFileValid()) {
                return;
            }
            sleep(2000);
        }
    }
    
    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    
    public static void main(String[] args) {
        App1 generator = new App1();
        
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down entropy generator...");
            generator.closeCurrentChannel();
        }));
        
        generator.generateContinuousSamples();
    }
    
    private enum WriteResult {
        SUCCESS,
        DISK_FULL,
        NEEDS_NEW_FILE
    }
}
