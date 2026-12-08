# Windows companion smoke test. No Android device required.
# Run: pwsh -NoProfile -File ./windows-companion/Test-Companion.ps1
$ErrorActionPreference = 'Stop'
# Parse every companion script, including optional startup configuration, before
# executing the integration tests. No registry changes are performed by CI.
foreach ($file in (Get-ChildItem -Path $PSScriptRoot -Filter '*.ps1')) {
    $tokens = $null
    $parseErrors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile(
        $file.FullName, [ref]$tokens, [ref]$parseErrors)
    if ($parseErrors.Count -gt 0) {
        throw ('PowerShell parse error in ' + $file.Name + ': ' + ($parseErrors | Out-String))
    }
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$temp = Join-Path $env:TEMP ('sendtopc-qa-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $temp | Out-Null
$identityPath = Join-Path $env:LOCALAPPDATA 'SendToPC\Companion\identity.json'
$existing = Test-Path $identityPath
if ($existing) {
    throw 'Smoke test refuses to use or overwrite an existing personal companion identity. Use a disposable CI runner.'
}
$process = $null
$http = [System.Net.Http.HttpClient]::new()
try {
    & (Join-Path $root 'Initialize-SendToPC.ps1') -Destination $temp
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { throw 'Identity generator failed' }
    $identity = Get-Content -Raw -Path $identityPath | ConvertFrom-Json
    $htmlPath = Join-Path $temp 'Send to PC - QR permanente.html'
    $html = Get-Content -Raw -Path $htmlPath
    if (-not $html.Contains('sendtopc-windows-identity') -or -not $html.Contains('QRCode')) {
        throw 'Public QR HTML was not generated'
    }
    # The exported public key must match the key encrypted with Windows DPAPI.
    $key = [System.Security.Cryptography.ECDsa]::Create()
    $read = 0
    $key.ImportSubjectPublicKeyInfo([Convert]::FromBase64String($identity.publicKeySpki), [ref]$read)
    $start = Join-Path $root 'Start-SendToPC.ps1'
    $stdout = Join-Path $temp 'companion.stdout'
    $stderr = Join-Path $temp 'companion.stderr'
    $env:SENDTOPC_TEST_MODE = '1'
    $process = Start-Process -FilePath 'pwsh' -PassThru -ArgumentList @(
        '-NoProfile','-File',('"' + $start + '"')
    ) -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $ready = $false
    for ($i=0; $i -lt 30; $i++) {
        if ($process.HasExited) { throw ('Companion exited early: ' + (Get-Content -Raw $stderr)) }
        try {
            $tcp = [System.Net.Sockets.TcpClient]::new()
            $ready = $tcp.ConnectAsync('127.0.0.1',8735).Wait(200)
            $tcp.Dispose()
            if ($ready) { break }
        } catch { }
        Start-Sleep -Milliseconds 250
    }
    if (-not $ready) { throw 'Companion did not start listening' }
    $nonceBytes = [byte[]]::new(32)
    [System.Security.Cryptography.RandomNumberGenerator]::Fill($nonceBytes)
    $nonce = [Convert]::ToBase64String($nonceBytes).TrimEnd('=').Replace('+','-').Replace('/','_')
    $content = [System.Net.Http.StringContent]::new(
        ('{"nonce":"' + $nonce + '"}'),[System.Text.Encoding]::UTF8,'application/json')
    $response = $http.PostAsync('http://127.0.0.1:8735/v1/challenge',$content).GetAwaiter().GetResult()
    if ([int]$response.StatusCode -ne 200) { throw ('Unexpected HTTP ' + $response.StatusCode) }
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
    if ($body.nonce -cne $nonce -or $body.id -cne $identity.id -or
        $body.type -ne 'sendtopc-windows-challenge') { throw 'Wrong challenge response fields' }
    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
    $verified = $key.VerifyData(
        [System.Text.Encoding]::UTF8.GetBytes($message),
        [Convert]::FromBase64String($body.signatureDer),
        [System.Security.Cryptography.HashAlgorithmName]::SHA256,
        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
    if (-not $verified) { throw 'P-256 signature verification failed' }
    $tampered = $key.VerifyData(
        [System.Text.Encoding]::UTF8.GetBytes($message + 'tampered'),
        [Convert]::FromBase64String($body.signatureDer),
        [System.Security.Cryptography.HashAlgorithmName]::SHA256,
        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
    if ($tampered) { throw 'Tampered challenge incorrectly accepted' }
    # Simulate the Windows consent request without opening a GUI on CI.
    $handoff = [System.Net.Http.StringContent]::new(
        '{"phoneIp":"127.0.0.1","port":8734}',
        [System.Text.Encoding]::UTF8, 'application/json')
    $handoffReply = $http.PostAsync('http://127.0.0.1:8735/v1/open-browser',$handoff).GetAwaiter().GetResult()
    if ([int]$handoffReply.StatusCode -ne 202) {
        throw ('Expected consent-requested 202, received ' + $handoffReply.StatusCode)
    }
    $malicious = [System.Net.Http.StringContent]::new(
        '{"phoneIp":"8.8.8.8","port":8734}',
        [System.Text.Encoding]::UTF8, 'application/json')
    $maliciousReply = $http.PostAsync('http://127.0.0.1:8735/v1/open-browser',$malicious).GetAwaiter().GetResult()
    if ([int]$maliciousReply.StatusCode -ne 403) {
        throw 'Public target was not rejected'
    }
    Write-Host 'PASS: safe browser handoff request, reject public/foreign target'
    Write-Host 'PASS: QR generation, DPAPI identity, Windows responder and signed challenge'
} finally {
    Remove-Item Env:SENDTOPC_TEST_MODE -ErrorAction SilentlyContinue
    $http.Dispose()
    if ($key) { $key.Dispose() }
    if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue }
    # Never leave test identity keys in the shared CI machine profile.
    if (-not $existing -and (Test-Path $identityPath)) { Remove-Item $identityPath -Force }
    if (Test-Path $temp) { Remove-Item $temp -Force -Recurse }
}
