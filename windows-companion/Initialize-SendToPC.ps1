# Windows 10/11, PowerShell 7. Run from the checked-out Send-to-pc repository.
# Identity bootstrap ONLY: does not grant access or open a network listener.
param([string]$Destination = [Environment]::GetFolderPath('Desktop'))
$ErrorActionPreference = 'Stop'
$root = Join-Path $env:LOCALAPPDATA 'SendToPC\Companion'
New-Item -ItemType Directory -Force -Path $root | Out-Null
$identityPath = Join-Path $root 'identity.json'
if (Test-Path $identityPath) {
    $identity = Get-Content $identityPath -Raw | ConvertFrom-Json
} else {
    $ec = [System.Security.Cryptography.ECDsa]::Create([System.Security.Cryptography.ECCurve+NamedCurves]::nistP256)
    try {
        $private = $ec.ExportPkcs8PrivateKey()
        $public = $ec.ExportSubjectPublicKeyInfo()
        $protected = [System.Security.Cryptography.ProtectedData]::Protect(
            $private, $null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser)
        $identity = [pscustomobject]@{
            version = 1
            id = [guid]::NewGuid().ToString('D')
            name = $env:COMPUTERNAME
            publicKeySpki = [Convert]::ToBase64String($public)
            privateKeyDpapi = [Convert]::ToBase64String($protected)
        }
        $identity | ConvertTo-Json -Depth 3 | Set-Content -Path $identityPath -Encoding UTF8
    } finally { $ec.Dispose() }
}
$payload = [ordered]@{
    type = 'sendtopc-windows-identity'
    version = 1
    id = $identity.id
    name = $identity.name
    publicKeySpki = $identity.publicKeySpki
} | ConvertTo-Json -Compress
$payloadJson = ConvertTo-Json -InputObject $payload -Compress
$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$vendor = Join-Path $scriptRoot '..\pairing-service\public\vendor\qrcode.js'
if (-not (Test-Path $vendor)) {
    throw 'Missing vendored QR generator. Run this script from the checked-out repository.'
}
$js = Get-Content -Raw -Path $vendor
$html = @'
<!doctype html><html lang="it"><meta charset="utf-8"><title>Send to PC - QR permanente</title>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{font-family:system-ui;background:#f6f7fb;text-align:center;padding:35px;color:#1b2440}
main{max-width:480px;margin:auto;background:white;border-radius:20px;padding:24px}
#qr{display:flex;justify-content:center;margin:24px auto}small{color:#5d6576}</style>
<main><h1>Send to PC</h1><p>Identità permanente del computer</p>
<div id="qr"></div><small>Il QR identifica il PC ma non concede accesso ai file.
La connessione richiede un successivo consenso e una verifica crittografica.</small></main>
<script>__QR_LIBRARY__</script>
<script>
const payload=__QR_PAYLOAD__;
new QRCode(document.getElementById('qr'),{text:payload,width:280,height:280,
correctLevel:QRCode.CorrectLevel.M});
</script></html>
'@
$html = $html.Replace('__QR_LIBRARY__', $js).Replace('__QR_PAYLOAD__', $payloadJson)
New-Item -ItemType Directory -Force -Path $Destination | Out-Null
$target = Join-Path $Destination 'Send to PC - QR permanente.html'
[System.IO.File]::WriteAllText($target, $html, [System.Text.UTF8Encoding]::new($false))
Write-Host "QR created: $target"
Write-Host "Identity stored (DPAPI protected): $identityPath"
Write-Host 'Identity bootstrap only; no LAN connection is started.'
