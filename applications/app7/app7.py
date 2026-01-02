import socket
import time

DEAD_IP = "10.255.255.1" 
PORT = 80
BATCH_SIZE = 10  # Connections to start per second
DURATION = 600   # How long to keep adding new attempts

def steady_retrans_flood():
    sockets = []
    print(f"[*] Starting steady drip of connections to {DEAD_IP}...")

    try:
        for second in range(DURATION):
            # Start a new batch every second
            for _ in range(BATCH_SIZE):
                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                s.setblocking(False)
                try:
                    s.connect((DEAD_IP, PORT))
                except BlockingIOError:
                    pass
                sockets.append(s)
            
            print(f"  [Time: {second}s] Active attempts: {len(sockets)}")
            time.sleep(1)

        print("[*] Drip finished. Waiting for final retransmission cycles...")
        time.sleep(20)
        
    except KeyboardInterrupt:
        pass
    finally:
        for s in sockets:
            s.close()

if __name__ == "__main__":
    steady_retrans_flood()

