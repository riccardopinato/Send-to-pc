# Send to PC - LAN UDP discovery responder (PowerShell 7).
# Only reveals public PC identity when queried; never grants authorization.
param([Parameter(Mandatory=$true)][string]$IdentityId)
$ErrorActionPreference = 'Stop'
if ($IdentityId -notmatch '^[0-9a-fA-F-]{36}$') { throw 'Invalid identity' }
$udp = [System.Net.Sockets.UdpClient]::new(8736)
$udp.Client.ReceiveTimeout = 1000
try {
    while ($true) {
        $remote = [System.Net.IPEndPoint]::new([System.Net.IPAddress]::Any,0)
        try {
            $bytes = $udp.Receive([ref]$remote)
            if ($bytes.Length -gt 200) { continue }
            $message = [System.Text.Encoding]::ASCII.GetString($bytes)
            $pattern = '^SENDTOPC_DISCOVER_V1 ' + [regex]::Escape($IdentityId) + ' ([A-Za-z0-9_-]{32,128})$'
            if ($message -cmatch $pattern) {
                $challengeNonce = $Matches[1]
                if ($remote.Address.ToString() -notmatch '^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.|169\.254\.)') { continue }
                $reply = "SENDTOPC_HERE_V1 $IdentityId $challengeNonce"
                $replyBytes = [System.Text.Encoding]::ASCII.GetBytes($reply)
                [void]$udp.Send($replyBytes,$replyBytes.Length,$remote)
            }
        } catch [System.Net.Sockets.SocketException] {
            if ($_.Exception.SocketErrorCode -ne [System.Net.Sockets.SocketError]::TimedOut) { throw }
        }
    }
} finally { $udp.Close() }
