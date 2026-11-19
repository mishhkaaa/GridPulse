# Kills leftover processes of the Person 2 standalone environment, matched by COMMAND LINE (never by port, never anything else).
# Called by scripts/p2-down.sh on Windows, where the Python launcher spawns a child process that a recorded PID does not cover.
$pattern = 'p1_stubs\.py|(vehicle|station|metering|incident-recovery|grid-capacity|allocation|charging-session)-service-[0-9.]+(-SNAPSHOT)?\.jar|(discovery-server|api-gateway)-[0-9.]+(-SNAPSHOT)?\.jar'
Get-CimInstance Win32_Process |
  Where-Object { $_.CommandLine -match $pattern -and $_.ProcessId -ne $PID -and $_.Name -match '^(java|python|py)' } |
  ForEach-Object {
    Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
    $c = $_.CommandLine; if ($c.Length -gt 90) { $c = $c.Substring(0, 90) }
    "stopped orphan $($_.ProcessId): $c"
  }
