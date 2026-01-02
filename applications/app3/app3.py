#!/usr/bin/env python3

import os
import sys
import mmap
import random
import signal
import tempfile
import threading
import time
import argparse
from pathlib import Path

# O_DIRECT requires aligned buffers and aligned offsets
BLOCK_SIZE = 4096
ALIGNMENT = 4096


def create_aligned_buffer(size: int) -> bytearray:
    """Create a buffer aligned to ALIGNMENT bytes (required for O_DIRECT)."""
    # Allocate extra space for alignment
    raw = mmap.mmap(-1, size + ALIGNMENT)
    address = id(raw) + raw.__sizeof__() - len(raw)
    offset = (ALIGNMENT - (address % ALIGNMENT)) % ALIGNMENT
    # Return a memoryview starting at aligned offset
    return raw, offset


class DiskReadStress:
    def __init__(self, file_size_mb: int, num_files: int, num_threads: int, work_dir: str = None):
        self.file_size_mb = file_size_mb
        self.file_size = file_size_mb * 1024 * 1024
        self.num_threads = num_threads
        self.running = True
        self.data_files: list[Path] = []
        self.stats = {'bytes_read': 0, 'reads': 0}
        self.stats_lock = threading.Lock()
        
        # Create working directory
        if work_dir:
            self.work_dir = Path(work_dir)
            self.work_dir.mkdir(parents=True, exist_ok=True)
            self.cleanup_dir = False
        else:
            self.work_dir = Path(tempfile.mkdtemp(prefix='diskstress_'))
            self.cleanup_dir = True
        
        print(f"Working directory: {self.work_dir}")
        print(f"Creating {num_files} data files of {file_size_mb}MB each...\n")
        
        for i in range(num_files):
            filepath = self.work_dir / f"data_{i}.bin"
            self._create_data_file(filepath)
            self.data_files.append(filepath)
        
        self._drop_caches()
    
    def _create_data_file(self, filepath: Path):
        """Create a file with random data."""
        print(f"  Creating {filepath.name}... ", end='', flush=True)
        
        chunk_size = 1024 * 1024  # 1MB chunks
        with open(filepath, 'wb') as f:
            for _ in range(self.file_size_mb):
                f.write(os.urandom(chunk_size))
        
        print("done")
    
    def _drop_caches(self):
        """Attempt to drop page cache (requires root)."""
        print("\nDropping page cache... ", end='', flush=True)
        try:
            with open('/proc/sys/vm/drop_caches', 'w') as f:
                f.write('3')
            print("done")
        except PermissionError:
            print("skipped (needs root)")
            print("  Hint: Run 'echo 3 > /proc/sys/vm/drop_caches' as root")
    
    def _read_direct(self, filepath: Path, offset: int, size: int) -> int:
        """Read from file using O_DIRECT (bypasses page cache)."""
        # Align offset and size to block boundaries
        aligned_offset = (offset // BLOCK_SIZE) * BLOCK_SIZE
        aligned_size = ((size + BLOCK_SIZE - 1) // BLOCK_SIZE) * BLOCK_SIZE
        
        try:
            fd = os.open(filepath, os.O_RDONLY | os.O_DIRECT)
            try:
                # Create aligned buffer
                buf = mmap.mmap(-1, aligned_size)
                os.lseek(fd, aligned_offset, os.SEEK_SET)
                bytes_read = os.readv(fd, [buf])
                buf.close()
                return bytes_read
            finally:
                os.close(fd)
        except OSError as e:
            # O_DIRECT not supported, fall back to normal read with cache drop hint
            return self._read_with_fadvise(filepath, offset, size)
    
    def _read_with_fadvise(self, filepath: Path, offset: int, size: int) -> int:
        """Fallback: read normally but advise kernel to drop from cache."""
        fd = os.open(filepath, os.O_RDONLY)
        try:
            os.lseek(fd, offset, os.SEEK_SET)
            data = os.read(fd, size)
            # Advise kernel we won't need this data again
            try:
                os.posix_fadvise(fd, offset, size, os.POSIX_FADV_DONTNEED)
            except (AttributeError, OSError):
                pass
            return len(data)
        finally:
            os.close(fd)
    
    def _random_reader(self, thread_id: int):
        """Thread that performs random reads across files."""
        local_random = random.Random(thread_id)
        read_size = 64 * 1024  # 64KB per read
        bytes_read = 0
        reads = 0
        
        print(f"Thread {thread_id} starting random reads...")
        
        while self.running:
            filepath = local_random.choice(self.data_files)
            max_offset = self.file_size - read_size
            offset = local_random.randint(0, max_offset)
            
            try:
                n = self._read_direct(filepath, offset, read_size)
                bytes_read += n
                reads += 1
            except Exception as e:
                if self.running:
                    print(f"Thread {thread_id} read error: {e}")
        
        with self.stats_lock:
            self.stats['bytes_read'] += bytes_read
            self.stats['reads'] += reads
        
        print(f"Thread {thread_id} finished: {bytes_read // (1024*1024)} MB in {reads} reads")
    
    def _sequential_reader(self, thread_id: int):
        """Thread that reads files sequentially."""
        file_index = thread_id % len(self.data_files)
        read_size = 1024 * 1024  # 1MB per read
        bytes_read = 0
        reads = 0
        
        print(f"Thread {thread_id} starting sequential reads...")
        
        while self.running:
            filepath = self.data_files[file_index]
            file_index = (file_index + 1) % len(self.data_files)
            
            offset = 0
            while offset < self.file_size and self.running:
                try:
                    n = self._read_direct(filepath, offset, read_size)
                    bytes_read += n
                    reads += 1
                    offset += read_size
                except Exception:
                    break
        
        with self.stats_lock:
            self.stats['bytes_read'] += bytes_read
            self.stats['reads'] += reads
        
        print(f"Thread {thread_id} finished: {bytes_read // (1024*1024)} MB in {reads} reads")
    
    def _stats_reporter(self):
        """Thread that reports statistics periodically."""
        start_time = time.time()
        last_bytes = 0
        last_time = start_time
        
        while self.running:
            time.sleep(5)
            if not self.running:
                break
            
            now = time.time()
            with self.stats_lock:
                current_bytes = self.stats['bytes_read']
            
            elapsed = now - last_time
            rate_mb = (current_bytes - last_bytes) / (1024 * 1024) / elapsed
            total_elapsed = int(now - start_time)
            
            print(f"[{total_elapsed//60:02d}:{total_elapsed%60:02d}] "
                  f"Read rate: {rate_mb:.1f} MB/s | "
                  f"Total: {current_bytes // (1024*1024)} MB")
            
            last_bytes = current_bytes
            last_time = now
    
    def cleanup(self):
        """Remove temporary files."""
        print("\nCleaning up...")
        for filepath in self.data_files:
            try:
                filepath.unlink()
            except Exception:
                pass
        if self.cleanup_dir:
            try:
                self.work_dir.rmdir()
            except Exception:
                pass
    
    def start(self):
        """Start the stress test."""
        print("\n" + "=" * 60)
        print("  DiskReadStress - High Disk Read I/O Generator")
        print("=" * 60)
        print(f"Threads: {self.num_threads}")
        print(f"Total data: {self.file_size_mb * len(self.data_files)} MB")
        print(f"Using O_DIRECT: bypasses page cache")
        print()
        print("Monitoring commands:")
        print("  sudo iotop -o         # processes doing I/O")
        print("  iostat -xm 1          # device utilization")
        print("  pidstat -d 1          # per-process disk I/O")
        print(f"  cat /proc/{os.getpid()}/io   # this process's I/O")
        print()
        print("Press Ctrl+C to stop...\n")
        
        # Handle Ctrl+C gracefully
        def signal_handler(sig, frame):
            print("\n\nStopping...")
            self.running = False
        
        signal.signal(signal.SIGINT, signal_handler)
        signal.signal(signal.SIGTERM, signal_handler)
        
        threads = []
        
        # Start reader threads (mix of random and sequential)
        for i in range(self.num_threads):
            if i % 2 == 0:
                t = threading.Thread(target=self._random_reader, args=(i,))
            else:
                t = threading.Thread(target=self._sequential_reader, args=(i,))
            t.start()
            threads.append(t)
        
        # Start stats reporter
        stats_thread = threading.Thread(target=self._stats_reporter)
        stats_thread.start()
        threads.append(stats_thread)
        
        # Wait for all threads
        for t in threads:
            t.join()
        
        # Final stats
        print(f"\nTotal bytes read: {self.stats['bytes_read'] // (1024*1024)} MB")
        print(f"Total read operations: {self.stats['reads']}")
        
        self.cleanup()


def main():
    parser = argparse.ArgumentParser(
        description='Generate high disk read I/O for sysadmin training',
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog='''
Examples:
  %(prog)s                          # defaults (4 files, 512MB each, 4 threads)
  %(prog)s -s 1024 -f 8 -t 8        # larger test
  %(prog)s -d /var/tmp              # use specific directory

Students should identify this process using I/O monitoring tools.
        '''
    )
    parser.add_argument('-s', '--size', type=int, default=512,
                        help='Size of each data file in MB (default: 512)')
    parser.add_argument('-f', '--files', type=int, default=4,
                        help='Number of data files (default: 4)')
    parser.add_argument('-t', '--threads', type=int, default=4,
                        help='Number of reader threads (default: 4)')
    parser.add_argument('-d', '--directory', type=str, default=None,
                        help='Working directory (default: system temp)')
    
    args = parser.parse_args()
    
    print("╔════════════════════════════════════════════════════════════╗")
    print("║  DiskReadStress - Disk Read I/O Generator (Python)        ║")
    print("╚════════════════════════════════════════════════════════════╝")
    print()
    
    stress = DiskReadStress(
        file_size_mb=args.size,
        num_files=args.files,
        num_threads=args.threads,
        work_dir=args.directory
    )
    stress.start()


if __name__ == '__main__':
    main()

