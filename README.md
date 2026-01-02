
Linux performance troubleshooting lab - SOLUTION
================================================

In this lab, your task is to analyze performance problems on a Linux machine. Your goal is to pinpoint the root cause of the performance issues and suggest possible solutions.

The learning goals of this lab are:

By the end of this lab, you will be able to:

- Analyze CPU utilization and saturation issues
- Analyze RAM usage
- Analyze disk I/O performance problems
- Analyze file system saturation issues
- Analyze file descriptor and socket usage

**You will need a Linux virtual machine with root access to complete this lab. DO NOT run this lab on your local machine, since it may become unresponsive.**


> [!NOTE]
> Document your findings and results in a report. Use the file `Report.md` as a template. You can write it in English or French.


Problem description
-------------------

A Linux server is experiencing performance issues. Users have reported that applications are running slowly, and some services are timing out. Several processes are running on the server. Your task is to investigate which process is causing problems.

### Applications

All the applications are located in the `./applications` directory. Some of them are intentionally designed to create performance issues. Your task is to identify which applications are causing problems and determine the root cause of the issues.

Use the provided script `applications/run_apps.sh` to launch all applications simultaneously.

### Instructions

1. Launch all applications using the script `applications/run_apps.sh`.
2. Use the process described in the "Get a quick overview of the system status" section to check for performance issues.
3. If you identify an application that causes any performance problems, investigate further using appropriate tools.
4. Document your findings for that application in the `Report.md` file.
5. Disable the problematic application in the `run_apps.sh` script.
6. Repeat the process until all performance issues are identified and documented. Some applications may run normally without causing any performance issues.

### Report

Document your findings and results in a report. Use the file `Report.md` as a template. You can write it in English or French.


Troubleshooting process: get a quick overview of the system status
------------------------------------------------------------------

This section is based on the process described in Brendan Gregg's [Linux Performance Analysis in 60,000 Milliseconds](https://netflixtechblog.com/linux-performance-analysis-in-60-000-milliseconds-accc10403c55).

After logging into a Linux machine with performance problems, you should run a list of commands to get a quick overview of the system status.
Once you have identified a potential performance issue, you can use more specific tools to investigate further.

#### 1. Check the system load

```bash
uptime
```

Use this command to check the system load averages over the last 1, 5, and 15 minutes. This command is much lighter than `top` or `htop`, which provide similar information but use more system resources.

#### 2. Check for errors

```bash
dmesg | tail -20
```

Use this command to check for any recent kernel messages that may indicate hardware or driver issues.

#### 3. Disk space usage

```bash
df -h
```

Check that there is enough free disk space on all mounted filesystems. Low disk space can lead to performance issues.

#### 4. Memory usage

```bash
vmstat 1
```

Check the columns:

- **r**: number of processes waiting for CPU time. A value greater than the number of CPU cores indicates CPU saturation.
- **free**: amount of free memory. A low value indicates memory pressure.
- **si** and **so**: swap in and swap out. Non-zero values indicate that the server is out of RAM and is using swap space, which can significantly slow down performance.

#### 5. Per-CPU utilization

```bash
mpstat -P ALL 1
```

This shows the CPU utilization for each CPU core. Look for cores that are at 100% utilization, which indicates CPU saturation. If only one core is saturated, it may indicate a single-threaded application causing the issue.

#### 6. Per-process CPU usage

```bash
pidstat
pidstat 1
```

This shows the CPU usage for each process. It is lighter than `top` or `htop`. Look for processes with high CPU usage.

#### 7. Disk I/O statistics
```bash
iostat -xz 1
```

This shows disk I/O statistics per device.

Check the columns:

- **r/s, w/s, rkB/s, wkB/s**: delivered reads, writes, read Kbytes, and write Kbytes per second for the device. High values indicate heavy disk usage.
- **await**: average time (in milliseconds) for I/O requests to be completed. High values indicate disk saturation or slow disks.
- **%util**: busy time percentage for the device. A value greater than 60% typically lead to poor performance. Values close to 100% indicate disk saturation.

Use `pidstat -d 1` or `sudo iotop -o` to identify the process causing this.

#### 8. Free and used memory

```bash
free -h
```

Check that there is enough free memory and that swap usage is low.

The column *buff/cache* indicates memory used for kernel buffers (disk I/O) and cache (page cache). Values close to zero indicate that the system is not using available these buffers and cache, which can lead to higher disk I/O and lower performance. Confirm this using `iostat`.


#### 9. Network interface statistics

```bash
sar -n DEV 1
```

Check network interface traffic. Use the rxkB/s and txkB/s columns to check the load on each network interface. The %ifutil column indicates the interface utilization, but the value is often not accurate.

#### 10. TCP connection statistics

```bash
sar -n TCP,ETCP 1
```

The command shows statistics about TCP connections. In particular, check the following columns:

- **active/s**: number of active (outgoing) TCP connections established per second.
- **passive/s**: number of passive (incoming) TCP connections established per second.
- **retrans/s**: number of TCP segments retransmitted per second. High values may indicate network issues.

Use `ss -tnpi` to list all connections, check which have retransmission and the processes that create these connections.


#### 11. Open files and sockets

```bash
lsof -u $USER | wc -l # number of open file descriptors for the current user
ss -s                 # number of sockets. They are included in the lsof count above.
# List top 5 processes with most open file descriptors
lsof -u $USER | awk '{print $2}' | sort | uniq -c | sort -n | tail -5
ps -up <PID>          # show details of the process with PID <PID>
cat /proc/<PID>/limits # show limits for the process with PID <PID>
```

Linux has a per-process limit on the number of open file descriptors (files and sockets). If a process reaches this limit, it cannot open any new files or sockets (active/passive TCP connections). Use the above commands to check the number of open file descripors and the limits.


#### 12. `top` command

```bash
top
```

The `top` command shows many of the same statistics as above, but in a single interface. It is more resource-intensive than the previous commands and can itself contribute to performance issues. `top` updates in-place, which can make it harder to detect patterns compared to the rolling output of the previous commands.

By default, `top` does not show the complete command line, which may be a problem, e.g., for Python applications. To show the complete command line, press `c` while `top` is running.

You may also use `htop`, which provides a more user-friendly interface, but is also more resource-intensive.
