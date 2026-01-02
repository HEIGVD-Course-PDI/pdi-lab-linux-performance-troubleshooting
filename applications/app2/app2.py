#!/usr/bin/env python3
import sys
import time
import multiprocessing
import os
import signal

# --- Configuration ---
CHUNK_MB = 100
RESTART_DELAY_SEC = 2
MAX_RESTARTS = 50  # Prevent infinite looping

# A global list to hold references
container = []

# Global reference to child process for signal handler
child_process = None
shutdown_requested = None



def create_large_object(size_in_megabytes):
    """Generates a large, non-reusable byte string."""
    return ("X" * (size_in_megabytes * 1024 * 1024)).encode('utf-8')


def generate_closure(size_mb):
    """Creates a closure that captures and holds a reference to a large byte string."""
    massive_data = create_large_object(size_mb)

    def data_printer():
        return len(massive_data)

    return data_printer


def loop_forever():
    """The main function for the child process."""
    pid = os.getpid()
    print(f"\n[CHILD-{pid}] started.")
    try:
        while True:
            worker_func = generate_closure(CHUNK_MB)
            container.append(worker_func)
            worker_func()
            print(f"[CHILD PID: {pid}] - Still running... Total objects: {len(container)}")
            time.sleep(0.5)
    except KeyboardInterrupt:
        print(f"[CHILD-{pid}] Stopped by interrupt.")
        sys.exit(0)
    except Exception as e:
        print(f"[CHILD-{pid}] Unexpected error: {e}. Exiting with failure.")
        sys.exit(1)


def sigterm_handler(signum, frame):
    """Handle SIGTERM signal by stopping the child process and exiting."""
    global child_process, shutdown_requested

    print(f"\n[PARENT-{os.getpid()}] Received SIGTERM signal. Initiating graceful shutdown...")
    shutdown_requested = True

    if child_process is not None and child_process.is_alive():
        print("[PARENT] Terminating child process...")
        child_process.kill()
        child_process.join()

        print(f"[PARENT] Child process stopped (exit code: {child_process.exitcode}).")

    print("[PARENT] Parent process exiting due to SIGTERM.")
    sys.exit(0)


# --- Process Management Logic (Executed by the Parent Process) ---
def main():
    """Parent process that manages and restarts the child process."""
    global child_process, shutdown_requested

    # Register SIGTERM handler
    signal.signal(signal.SIGTERM, sigterm_handler)

    print(f"[PARENT-{os.getpid()}] Starting process monitor.")
    print(f"[PARENT] SIGTERM handler registered. Send 'kill {os.getpid()}' to gracefully stop.")

    restart_count = 0

    try:
        while restart_count < MAX_RESTARTS and not shutdown_requested:
            if child_process is None or not child_process.is_alive():
                if child_process is not None:
                    exit_code = child_process.exitcode
                    print("\n[PARENT] Child Process terminated.")
                    print(f"[PARENT] Exit Code: {exit_code}")

                    # Check if shutdown was requested (don't restart in that case)
                    if shutdown_requested:
                        break

                    if exit_code is None or exit_code != 0:
                        restart_count += 1
                        print(f"[PARENT] !!! Failure Detected. Restarting child ({restart_count}/{MAX_RESTARTS}) !!!")
                        time.sleep(RESTART_DELAY_SEC)
                    else:
                        print("[PARENT] Child exited cleanly. Shutting down parent process.")
                        break

                # Don't start new child if shutdown requested
                if shutdown_requested:
                    break

                print("[PARENT] Launching new child process...")
                child_process = multiprocessing.Process(target=loop_forever)
                child_process.start()

            time.sleep(1)

        if restart_count >= MAX_RESTARTS:
            print(f"\n[PARENT] Max restart limit ({MAX_RESTARTS}) reached. Exiting gracefully.")

    except KeyboardInterrupt:
        print("\n[PARENT] Parent process terminated by user interrupt.")
        if child_process is not None and child_process.is_alive():
            child_process.terminate()
            child_process.join()


if __name__ == '__main__':
    main()

