import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class app4 {

    private static final int SERVER_PORT = 9999;
    private static final int BYTES_TO_READ = 10_000;

    public static void main(String[] args) throws InterruptedException {
        System.out.println("Starting FD exhaustion test (server + client in single process)");
        
        // Start server in a virtual thread
        var serverThread = Thread.startVirtualThread(app4::runServer);
        
        // Wait for server to be ready
        Thread.sleep(1000);
        
        // Start client in main thread
        runClient("localhost");
        
        serverThread.join();
    }

    // ==================== SERVER ====================

    private static void runServer() {
        System.out.println("Starting server on port " + SERVER_PORT);

        var activeConnections = new AtomicInteger(0);
        var totalConnections = new AtomicInteger(0);
        var fdErrors = new AtomicInteger(0);

        try (var serverSocket = new ServerSocket(SERVER_PORT);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {

            serverSocket.setReuseAddress(true);
            System.out.println("Server listening on port " + SERVER_PORT);

            // Status reporter using virtual thread
            executor.submit(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(2000);
                        System.out.printf("[Server Status] Active: %d, Total: %d, FD Errors: %d%n",
                                activeConnections.get(), totalConnections.get(), fdErrors.get());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            });

            // Accept loop
            while (true) {
                try {
                    var clientSocket = serverSocket.accept();
                    totalConnections.incrementAndGet();
                    activeConnections.incrementAndGet();

                    executor.submit(() -> handleClient(clientSocket, activeConnections, fdErrors));

                } catch (IOException e) {
                    if (isFdExhaustion(e)) {
                        fdErrors.incrementAndGet();
                        System.err.println("[Server] FD exhaustion on accept: " + e.getMessage());
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        System.err.println("[Server] Accept error: " + e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            if (isFdExhaustion(e)) {
                System.err.println("[Server] FD exhaustion creating server socket: " + e.getMessage());
            } else {
                System.err.println("[Server] Failed to start: " + e.getMessage());
            }
        }
    }

    private static void handleClient(Socket clientSocket, AtomicInteger activeConnections, AtomicInteger fdErrors) {
        try (clientSocket;
             var devZero = openDevZero(fdErrors)) {

            if (devZero == null) {
                return;
            }

            clientSocket.setSoTimeout(30000);

            // Read 10'000 bytes one by one from /dev/zero
            var buffer = new byte[BYTES_TO_READ];
            for (int i = 0; i < BYTES_TO_READ; i++) {
                int b = devZero.read();
                if (b == -1) break;
                buffer[i] = (byte) b;
            }

            // Send the data to the client
            var out = clientSocket.getOutputStream();
            out.write(buffer);
            out.flush();

        } catch (IOException e) {
            if (isFdExhaustion(e)) {
                fdErrors.incrementAndGet();
                System.err.println("[Server Handler] FD exhaustion: " + e.getMessage());
            }
            // Connection reset, broken pipe, etc. - normal during stress test
        } finally {
            activeConnections.decrementAndGet();
        }
    }

    private static FileInputStream openDevZero(AtomicInteger fdErrors) {
        try {
            return new FileInputStream("/dev/zero");
        } catch (FileNotFoundException e) {
            if (isFdExhaustion(e)) {
                fdErrors.incrementAndGet();
                System.err.println("[Server Handler] FD exhaustion opening /dev/zero: " + e.getMessage());
            } else {
                System.err.println("[Server Handler] Cannot open /dev/zero: " + e.getMessage());
            }
            return null;
        }
    }

    // ==================== CLIENT ====================

    private static void runClient(String host) {
        System.out.println("Starting client connecting to " + host + ":" + SERVER_PORT);

        var activeConnections = new AtomicInteger(0);
        var totalConnections = new AtomicInteger(0);
        var successfulConnections = new AtomicInteger(0);
        var fdErrors = new AtomicInteger(0);
        var otherErrors = new AtomicInteger(0);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {

            // Status reporter
            executor.submit(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(2000);
                        System.out.printf("[Client Status] Active: %d, Total: %d, Success: %d, FD Errors: %d, Other Errors: %d%n",
                                activeConnections.get(), totalConnections.get(),
                                successfulConnections.get(), fdErrors.get(), otherErrors.get());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            });

            // Slowly increase connection rate
            int batchSize = 10;
            int delayMs = 500;

            while (!Thread.currentThread().isInterrupted()) {
                // Launch a batch of connections
                for (int i = 0; i < batchSize; i++) {
                    totalConnections.incrementAndGet();
                    activeConnections.incrementAndGet();

                    executor.submit(() -> 
                        connectAndReceive(host, activeConnections, successfulConnections, fdErrors, otherErrors));
                }

                Thread.sleep(delayMs);

                // Ramp up pressure gradually
                if (batchSize < 100) {
                    batchSize += 5;
                }
                if (delayMs > 50) {
                    delayMs -= 25;
                }

                // Back off if seeing FD errors
                if (fdErrors.get() > 0 && fdErrors.get() % 10 == 0) {
                    System.out.println("[Client] FD errors detected, reducing rate temporarily");
                    delayMs = Math.min(delayMs + 100, 500);
                }
            }
        } catch (InterruptedException e) {
            System.out.println("[Client] Interrupted, shutting down");
        }
    }

    private static void connectAndReceive(String host, AtomicInteger activeConnections,
                                          AtomicInteger successfulConnections,
                                          AtomicInteger fdErrors, AtomicInteger otherErrors) {
        try (var socket = new Socket()) {
            socket.setSoTimeout(30000);
            socket.connect(new InetSocketAddress(host, SERVER_PORT), 10000);

            // Read the response
            var in = socket.getInputStream();
            var buffer = new byte[BYTES_TO_READ];
            int totalRead = 0;
            while (totalRead < BYTES_TO_READ) {
                int read = in.read(buffer, totalRead, BYTES_TO_READ - totalRead);
                if (read == -1) break;
                totalRead += read;
            }

            if (totalRead == BYTES_TO_READ) {
                successfulConnections.incrementAndGet();
            }

        } catch (IOException e) {
            if (isFdExhaustion(e)) {
                fdErrors.incrementAndGet();
                System.err.println("[Client] FD exhaustion: " + e.getMessage());
            } else {
                System.err.println("[Client] unknow error: " + e.getMessage());
                otherErrors.incrementAndGet();
            }
        } finally {
            activeConnections.decrementAndGet();
        }
    }

    // ==================== HELPER ====================

    private static boolean isFdExhaustion(Exception e) {
        var msg = e.getMessage();
        if (msg == null) return false;
        msg = msg.toLowerCase();

        return msg.contains("too many open files") ||
               msg.contains("no file descriptors") ||
               msg.contains("emfile") ||
               msg.contains("enfile") ||
               msg.contains("resource temporarily unavailable") ||
               msg.contains("cannot allocate memory");
    }
}

