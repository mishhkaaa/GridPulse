# Prevents Windows from sleeping while a long experiment runs (chaos, soak). It only holds the process-level
# "system required" execution state: no power setting is changed, and it ends when this process ends or the stop file appears.
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts/keep-awake.ps1 [-StopFile .run/keep-awake.stop]
param([string]$StopFile = ".run/keep-awake.stop")
Add-Type -Namespace Win -Name Power -MemberDefinition '[DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint f);'
$ES_CONTINUOUS = [uint32]2147483648; $ES_SYSTEM_REQUIRED = [uint32]1
Remove-Item $StopFile -ErrorAction SilentlyContinue
Write-Output "keep-awake active (pid $PID); create $StopFile to end it"
while (-not (Test-Path $StopFile)) {
    [void][Win.Power]::SetThreadExecutionState($ES_CONTINUOUS -bor $ES_SYSTEM_REQUIRED)
    Start-Sleep -Seconds 30
}
[void][Win.Power]::SetThreadExecutionState($ES_CONTINUOUS)
Write-Output "keep-awake ended"
