#!/usr/bin/env python3
"""
DiskIOSimulator - Generates low, steady disk I/O for training purposes

Creates 10 files in /tmp and continuously rotates through them,
erasing and recreating each with random content.

Students can observe this with:
    iotop -o
    pidstat -d 1
    lsof -p <pid>
    ls -la /tmp/diskio_*
"""

import os
import signal
import sys
import time

NUM_FILES = 10
FILE_SIZE_KB = 100
DELAY_MS = 200
KEEP_OPEN_MS = 100
FILE_PREFIX = "/tmp/diskio_"


class DiskIOSimulator:
    def __init__(self):
        self.files = []
        self.running = True
        
        # Register signal handlers
        signal.signal(signal.SIGINT, self._signal_handler)
        signal.signal(signal.SIGTERM, self._signal_handler)
    
    def _signal_handler(self, signum, frame):
        sig_name = signal.Signals(signum).name
        print(f"\nReceived {sig_name}, cleaning up...")
        self.running = False
    
    def _write_random_content(self, filepath: str):
        content = os.urandom(FILE_SIZE_KB * 1024)
        
        with open(filepath, 'wb') as f:
            f.write(content)
            f.flush()
            
            # Keep file open for some time
            time.sleep(KEEP_OPEN_MS / 1000.0)
    
    def _create_initial_files(self):
        print(f"Creating {NUM_FILES} files in /tmp...")
        
        for i in range(NUM_FILES):
            filepath = f"{FILE_PREFIX}{i}.dat"
            self.files.append(filepath)
            self._write_random_content(filepath)
            print(f"  Created: {filepath}")
        
        print()
    
    def _cleanup(self):
        print("Removing files...")
        for filepath in self.files:
            try:
                if os.path.exists(filepath):
                    os.remove(filepath)
                    print(f"  Deleted: {filepath}")
            except OSError as e:
                print(f"  Failed to delete {filepath}: {e}")
        print("Cleanup complete.")
    
    def run(self):
        try:
            self._create_initial_files()
        except IOError as e:
            print(f"Failed to create initial files: {e}")
            return
        
        print("Starting I/O loop (Ctrl+C to stop)...")
        print(f"Writing {FILE_SIZE_KB} KB every {DELAY_MS} ms")
        print()
        
        file_index = 0
        total_written = 0
        start_time = time.time()
        
        while self.running:
            filepath = self.files[file_index]
            
            try:
                # Delete and recreate with new random content
                if os.path.exists(filepath):
                    os.remove(filepath)
                self._write_random_content(filepath)
                total_written += FILE_SIZE_KB
                
                elapsed = int(time.time() - start_time)
                filename = os.path.basename(filepath)
                print(f"\r[{elapsed:3d}s] Wrote to {filename} (total: {total_written} KB)    ", 
                      end='', flush=True)
                
            except IOError as e:
                print(f"\nWrite error: {e}")
            
            # Move to next file
            file_index = (file_index + 1) % NUM_FILES
            
            # Wait before next write
            time.sleep(DELAY_MS / 1000.0)
        
        print()
        self._cleanup()


def main():
    print("╔═══════════════════════════════════════════════════════════╗")
    print("║  DiskIOSimulator - Low disk I/O generator                 ║")
    print("╚═══════════════════════════════════════════════════════════╝")
    print()
    print("Monitor with:")
    print("  iotop -o")
    print("  pidstat -d 1")
    print("  watch ls -la /tmp/diskio_*")
    print()
    
    simulator = DiskIOSimulator()
    simulator.run()


if __name__ == '__main__':
    main()

