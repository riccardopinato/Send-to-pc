# Companion browser handoff: explicit Windows user consent required.
# Never accept arbitrary URLs, paths, commands or tokens from the LAN.
param(
    [Parameter(Mandatory=$true)][string]$PhoneIp,
    [ValidateRange(1024,65535)][int]$Port = 8734
)
$ErrorActionPreference = 'Stop'
if ($PhoneIp -notmatch '^(127\.0\.0\.1|10\.([0-9]{1,3}\.){2}[0-9]{1,3}|192\.168\.[0-9]{1,3}\.[0-9]{1,3}|172\.(1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3})$') {
    throw 'Only private IPv4 addresses are accepted.'
}
$address = [System.Net.IPAddress]::Parse($PhoneIp)
if (-not ($address.IsIPv4MappedToIPv6 -eq $false -and
    ($address.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork))) {
    throw 'Invalid IPv4 endpoint.'
}
Add-Type -AssemblyName System.Windows.Forms
$answer = [System.Windows.Forms.MessageBox]::Show(
    "Il telefono $PhoneIp chiede di aprire Send to PC nel browser. Confermi?\n\nLa connessione HTTPS esistente richiede che questo browser sia già un PC fidato. Non vengono concessi accessi automaticamente.",
    "Send to PC - richiesta di collegamento",
    [System.Windows.Forms.MessageBoxButtons]::YesNo,
    [System.Windows.Forms.MessageBoxIcon]::Question,
    [System.Windows.Forms.MessageBoxDefaultButton]::Button2
)
if ($answer -eq [System.Windows.Forms.DialogResult]::Yes) {
    $target = "https://${PhoneIp}:${Port}/connect"
    Start-Process $target
}
