# Send to PC - Windows LAN identity responder (PowerShell 7, Windows 10/11)
# Experimental: signed challenge discovery ONLY. No file endpoints, no remote commands.
# Start manually after Initialize-SendToPC.ps1. Stop with Ctrl+C.
param([ValidateRange(1024,65535)][int]$Port = 8735)
$ErrorActionPreference = 'Stop'
$identityPath = Join-Path $env:LOCALAPPDATA 'SendToPC\Companion\identity.json'
if (-not (Test-Path $identityPath)) { throw 'Run Initialize-SendToPC.ps1 first.' }
$identity = Get-Content -Raw $identityPath | ConvertFrom-Json
$privateBytes = [System.Security.Cryptography.ProtectedData]::Unprotect(
    [Convert]::FromBase64String($identity.privateKeyDpapi), $null,
    [System.Security.Cryptography.DataProtectionScope]::CurrentUser)
$signer = [System.Security.Cryptography.ECDsa]::Create()
try {
    $bytesRead = 0
    $signer.ImportPkcs8PrivateKey($privateBytes, [ref]$bytesRead)
}
finally { [Array]::Clear($privateBytes, 0, $privateBytes.Length) }
# Start UDP discovery responder as a separate PowerShell 7 process.
# The UDP reply is a locator hint only; Android verifies a signed challenge.
$discoveryScript = Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) 'Start-Discovery.ps1'
if (-not (Test-Path $discoveryScript)) { throw 'Missing Start-Discovery.ps1' }
$discoveryProcess = Start-Process -FilePath 'pwsh' -ArgumentList @(
    '-NoProfile', '-File', ('"' + $discoveryScript + '"'), '-IdentityId', $identity.id
) -PassThru -WindowStyle Hidden
function Read-BoundedLine([System.IO.StreamReader]$source, [int]$limit) {
    $sb = [System.Text.StringBuilder]::new()
    while ($sb.Length -le $limit) {
        $c = $source.Read()
        if ($c -lt 0) { throw 'Unexpected end of HTTP header' }
        if ($c -eq 10) { return $sb.ToString().TrimEnd([char]13) }
        [void]$sb.Append([char]$c)
    }
    throw 'Oversized HTTP header'
}
$listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Any, $Port)
try {
    $listener.Start()
    Write-Host "Send to PC companion listening on LAN TCP $Port"
    Write-Host 'Signed identity and consent-gated browser handoff only. No file access. Ctrl+C to stop.'
    $nextBrowserRequestMillis = [long]0
    while ($true) {
        $client = $listener.AcceptTcpClient()
        try {
            $remoteIp = ([System.Net.IPEndPoint]$client.Client.RemoteEndPoint).Address.ToString()
            if ($remoteIp -notmatch '^(127\.|10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.|169\.254\.)') {
                continue
            }
            $client.ReceiveTimeout = 4000
            $client.SendTimeout = 4000
            $stream = $client.GetStream()
            $reader = [System.IO.StreamReader]::new($stream, [System.Text.Encoding]::ASCII, $false, 1024, $true)
            $line = Read-BoundedLine $reader 1024
            $headers = @{}
            for ($n = 0; $n -lt 30; $n++) {
                $h = Read-BoundedLine $reader 4096
                if ([string]::IsNullOrEmpty($h)) { break }
                $idx = $h.IndexOf(':')
                if ($idx -gt 0) { $headers[$h.Substring(0,$idx).Trim().ToLowerInvariant()] = $h.Substring($idx+1).Trim() }
            }
            $status = '400 Bad Request'
            $body = '{"error":"invalid_request"}'
            if (($line -match '^POST /v1/(challenge|open-browser) HTTP/1\.[01] -and
                $headers['content-length'] -match '^\d+$' -and
                [int]$headers['content-length'] -le 1024 -and [int]$headers['content-length'] -gt 0) {
                $count = [int]$headers['content-length']
                $chars = [char[]]::new($count)
                $read = 0
                while ($read -lt $count) {
                    $n = $reader.Read($chars,$read,$count-$read)
                    if ($n -le 0) { throw 'Disconnected' }
                    $read += $n
                }
                $request = (-join $chars) | ConvertFrom-Json
                if ($line -match '^POST /v1/open-browser HTTP/1\.[01]
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                    }
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
) -and
                $headers.ContainsKey('content-length') -and
                $headers['content-length'] -match '^\d+$' -and
                [int]$headers['content-length'] -le 1024 -and [int]$headers['content-length'] -gt 0) {
                $count = [int]$headers['content-length']
                $chars = [char[]]::new($count)
                $read = 0
                while ($read -lt $count) {
                    $n = $reader.Read($chars,$read,$count-$read)
                    if ($n -le 0) { throw 'Disconnected' }
                    $read += $n
                }
                $request = (-join $chars) | ConvertFrom-Json
                $nonce = [string]$request.nonce
                if ($nonce -cmatch '^[A-Za-z0-9_-]{32,128}$') {
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
) {
                    # A LAN peer cannot authorize access; only request a Windows
                    # confirmation dialog. No bearer tokens or file contents.
                    $phoneIp = [string]$request.phoneIp
                    $targetPort = 0
                    $portValid = [int]::TryParse([string]$request.port,[ref]$targetPort) -and
                        $targetPort -ge 1024 -and $targetPort -le 65535
                    $ipValid = $phoneIp -cmatch '^(127\.0\.0\.1|10\.([0-9]{1,3}\.){2}[0-9]{1,3}|192\.168\.[0-9]{1,3}\.[0-9]{1,3}|172\.(1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3})
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
) -and
                $headers.ContainsKey('content-length') -and
                $headers['content-length'] -match '^\d+$' -and
                [int]$headers['content-length'] -le 1024 -and [int]$headers['content-length'] -gt 0) {
                $count = [int]$headers['content-length']
                $chars = [char[]]::new($count)
                $read = 0
                while ($read -lt $count) {
                    $n = $reader.Read($chars,$read,$count-$read)
                    if ($n -le 0) { throw 'Disconnected' }
                    $read += $n
                }
                $request = (-join $chars) | ConvertFrom-Json
                $nonce = [string]$request.nonce
                if ($nonce -cmatch '^[A-Za-z0-9_-]{32,128}$') {
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}

                    $samePeer = $phoneIp -ceq $remoteIp
                    if ($ipValid -and $samePeer -and $portValid) {
                        $now = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
                        if ($now -lt $nextBrowserRequestMillis) {
                            $status = '429 Too Many Requests'
                            $body = '{"status":"rate_limited"}'
                        } else {
                            $nextBrowserRequestMillis = $now + 15000
                            if ($env:SENDTOPC_TEST_MODE -ne '1') {
                                $approvalScript = Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) 'Approve-BrowserOpen.ps1'
                                if (-not (Test-Path $approvalScript)) { throw 'Browser consent script missing' }
                                Start-Process -FilePath 'pwsh' -ArgumentList @(
                                    '-NoProfile','-File',('"' + $approvalScript + '"'),
                                    '-PhoneIp',$phoneIp,'-Port',([string]$targetPort)
                                ) -WindowStyle Hidden | Out-Null
                            }
                            $status = '202 Accepted'
                            $body = '{"status":"consent_requested"}'
                        }
                    } else {
                        $status = '403 Forbidden'
                        $body = '{"error":"invalid_local_peer"}'
                    }
                } else {
                    $nonce = [string]$request.nonce
                    if ($nonce -cmatch '^[A-Za-z0-9_-]{32,128}
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
) -and
                $headers.ContainsKey('content-length') -and
                $headers['content-length'] -match '^\d+$' -and
                [int]$headers['content-length'] -le 1024 -and [int]$headers['content-length'] -gt 0) {
                $count = [int]$headers['content-length']
                $chars = [char[]]::new($count)
                $read = 0
                while ($read -lt $count) {
                    $n = $reader.Read($chars,$read,$count-$read)
                    if ($n -le 0) { throw 'Disconnected' }
                    $read += $n
                }
                $request = (-join $chars) | ConvertFrom-Json
                $nonce = [string]$request.nonce
                if ($nonce -cmatch '^[A-Za-z0-9_-]{32,128}$') {
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
) {
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
) -and
                $headers.ContainsKey('content-length') -and
                $headers['content-length'] -match '^\d+$' -and
                [int]$headers['content-length'] -le 1024 -and [int]$headers['content-length'] -gt 0) {
                $count = [int]$headers['content-length']
                $chars = [char[]]::new($count)
                $read = 0
                while ($read -lt $count) {
                    $n = $reader.Read($chars,$read,$count-$read)
                    if ($n -le 0) { throw 'Disconnected' }
                    $read += $n
                }
                $request = (-join $chars) | ConvertFrom-Json
                $nonce = [string]$request.nonce
                if ($nonce -cmatch '^[A-Za-z0-9_-]{32,128}$') {
                    # Signed domain-separated challenge. Caller MUST verify against
                    # the QR public key; the responder itself grants no authorization.
                    $message = "sendtopc-windows-identity-v1`n$($identity.id)`n$nonce"
                    $bytes = [System.Text.Encoding]::UTF8.GetBytes($message)
                    $signature = $signer.SignData(
                        $bytes, [System.Security.Cryptography.HashAlgorithmName]::SHA256,
                        [System.Security.Cryptography.DSASignatureFormat]::Rfc3279DerSequence)
                    $body = [ordered]@{
                        type = 'sendtopc-windows-challenge'
                        version = 1
                        id = $identity.id
                        nonce = $nonce
                        signatureDer = [Convert]::ToBase64String($signature)
                    } | ConvertTo-Json -Compress
                    $status = '200 OK'
                }
            }
            $payload = [System.Text.Encoding]::UTF8.GetBytes($body)
            $response = "HTTP/1.1 $status`r`nContent-Type: application/json; charset=utf-8`r`nContent-Length: $($payload.Length)`r`nCache-Control: no-store`r`nConnection: close`r`n`r`n"
            $headerBytes = [System.Text.Encoding]::ASCII.GetBytes($response)
            $stream.Write($headerBytes,0,$headerBytes.Length)
            $stream.Write($payload,0,$payload.Length)
        } catch { Write-Warning $_.Exception.Message }
        finally { $client.Close() }
    }
} finally {
    $listener.Stop()
    if ($discoveryProcess -and -not $discoveryProcess.HasExited) { Stop-Process -Id $discoveryProcess.Id -Force }
    $signer.Dispose()
}
