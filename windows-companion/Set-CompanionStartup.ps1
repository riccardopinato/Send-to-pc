# Windows 10/11, PowerShell 7. Per-user autostart, no admin required.
# Run: pwsh -File ./windows-companion/Set-CompanionStartup.ps1
# Disable: pwsh -File ./windows-companion/Set-CompanionStartup.ps1 -Disable
param([switch]$Disable, [switch]$StartNow)
$ErrorActionPreference = 'Stop'
$key = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$name = 'SendToPC-Companion'
if ($Disable) {
    Remove-ItemProperty -Path $key -Name $name -ErrorAction SilentlyContinue
    Write-Host 'Send to PC will no longer start automatically at Windows login.'
    Write-Host 'An already running companion must be closed manually or Windows restarted.'
    return
}
$script = Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) 'Start-SendToPC.ps1'
if (-not (Test-Path $script)) { throw 'Missing companion service script.' }
$identityPath = Join-Path $env:LOCALAPPDATA 'SendToPC\Companion\identity.json'
if (-not (Test-Path $identityPath)) { throw 'Generate desktop identity with Initialize-SendToPC.ps1 first.' }
$pwsh = (Get-Command pwsh -CommandType Application -ErrorAction Stop).Source
# Windows Run key executes this in the signed-in user's session, where the
# consent dialog can be displayed. No file privileges are granted by autostart.
$command = '"' + $pwsh + '" -NoLogo -NoProfile -WindowStyle Hidden -File "' + $script + '"'
New-Item -Path $key -Force | Out-Null
New-ItemProperty -Path $key -Name $name -PropertyType String -Value $command -Force | Out-Null
Write-Host 'Send to PC companion will start at your next Windows login.'
if ($StartNow) {
    Start-Process -FilePath $pwsh -ArgumentList @(
        '-NoLogo', '-NoProfile', '-WindowStyle', 'Hidden',
        '-File', ('"' + $script + '"')
    ) -WindowStyle Hidden | Out-Null
    Write-Host 'Companion launch requested; verify ports TCP 8735 and UDP 8736.'
}
