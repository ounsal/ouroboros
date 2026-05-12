# Register Windows Task Scheduler entries for daily ring sync at 9am / 12pm / 4pm local time.
# Smart settings:
#   - StartWhenAvailable: if the laptop was off / asleep at trigger time, runs ASAP after wake
#   - DontStopIfGoingOnBatteries / AllowStartIfOnBatteries: don't be blocked by battery state
#   - ExecutionTimeLimit 30 min: kill stuck runs
# Run this script ONCE to install. Re-run safely to update (uses -Force).

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$BatPath = Join-Path $ScriptDir "run_sync.bat"

if (-not (Test-Path $BatPath)) {
    Write-Error "run_sync.bat not found at $BatPath"
    exit 1
}

$Action = New-ScheduledTaskAction -Execute $BatPath -WorkingDirectory $ScriptDir

$Settings = New-ScheduledTaskSettingsSet `
    -StartWhenAvailable `
    -DontStopIfGoingOnBatteries `
    -AllowStartIfOnBatteries `
    -ExecutionTimeLimit (New-TimeSpan -Minutes 30) `
    -MultipleInstances IgnoreNew

$Times = @("09:00", "12:00", "16:00")
foreach ($t in $Times) {
    $Name = "RingSync_$($t -replace ':','')"
    $Trigger = New-ScheduledTaskTrigger -Daily -At $t
    Write-Host "Registering $Name at $t..."
    Register-ScheduledTask `
        -TaskName $Name `
        -Action $Action `
        -Trigger $Trigger `
        -Settings $Settings `
        -Description "Sync R11M and R99 rings to PostgreSQL. Idempotent." `
        -Force | Out-Null
}

Write-Host ""
Write-Host "Installed tasks:"
Get-ScheduledTask -TaskName "RingSync_*" | Select-Object TaskName, State, @{N='NextRun';E={(Get-ScheduledTaskInfo $_).NextRunTime}} | Format-Table -AutoSize
