#!/bin/bash

# Array to store the process IDs (PIDs)
pids=()

# Function to kill all background processes
cleanup() {
    echo -e "\n[Control-C detected] Killing applications..."
    for pid in "${pids[@]}"; do
        if kill -0 "$pid" 2>/dev/null; then
            kill "$pid"
        fi
    done
    exit
}

# Trap the SIGINT signal (Ctrl+C)
trap cleanup SIGINT SIGTERM

echo "Starting applications in background (Output suppressed)..."

# 1. Java app1
java app1/app1.java > /dev/null 2>&1 &
pids+=($!)

# 2. Python app2
python3 app2/app2.py > /dev/null 2>&1 &
pids+=($!)

# 3. Python app3
python3 app3/app3.py > /dev/null 2>&1 &
pids+=($!)

# 4. Python app4
python3 app4/app4.py > /dev/null 2>&1 &
pids+=($!)

# 5. Python app5
python3 app5/app5.py > /dev/null 2>&1 &
pids+=($!)

# 6. Java app6
java app6/app6.java > /dev/null 2>&1 &
pids+=($!)

# 7. Python app7
python3 app7/app7.py > /dev/null 2>&1 &
pids+=($!)

# 8. Java app8 with heap limit
java -Xmx20g app8/app8.java --mode heap > /dev/null 2>&1 &
pid=$!
sudo echo -1000 > /proc/$pid/oom_score_adj # Disable OOM killer for this process
pids+=($pid)

# 9. Java app9
java app9/app9.java > /dev/null 2>&1 &
pids+=($!)

echo "Applications are running. Press Ctrl+C to stop them."
echo "PIDs: ${pids[*]}"

# Wait for background processes, but keep running if any die
# This loop continues as long as at least one process is alive
while true; do
    alive=0
    for pid in "${pids[@]}"; do
        if kill -0 "$pid" 2>/dev/null; then
            alive=1
            break
        fi
    done
    
    if [ "$alive" -eq 0 ]; then
        echo "All processes have exited."
        break
    fi
    
    # Sleep briefly then check again
    # Using sleep instead of wait allows the script to survive OOM kills
    sleep 1
done

