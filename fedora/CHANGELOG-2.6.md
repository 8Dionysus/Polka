## Changed
- Live hardware readings next to the host name: average/max temperature, CPU usage/current max frequency, RAM and swap.
- One compact Android toolbar: search icon expands, live metrics open details, folder controls stay within reach.
- Optional live readings, paused off-screen; no fixed polling with live readings disabled and details closed.

## Added
- Linux hwmon and cpufreq sampling on demand; Fedora details include temperature, frequency and swap.

## Preview
- Unsupported sensor readings show unavailable, not zero. Average/max are across available hwmon readings; frequency is current, not advertised boost.
