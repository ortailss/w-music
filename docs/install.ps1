# W-music 1-line installer for Windows 10/11 (PowerShell 5.1 & 7+)
# Pure ASCII (safe against PS 5.1 ISO-8859-1 / BOM decoding issues).
# Zero pre-installed tools required: uses real Python 3 if available (with SHA-256 pin),
# or auto-discovers watch over Wi-Fi ADB, verifies APK v2/v3 signing cert + public key,
# fetches pinned Google platform-tools (SHA-256 + ZipSlip check), installs W-music, and cleans up.
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$Repo = "ortailss/w-music"
$Pkg = "ru.wmusic.watch"
$ReleaseTag = "v2.2.1"
$PyUrl = "https://github.com/$Repo/releases/download/$ReleaseTag/iphone-install.py"
$PySha256 = "d2fa9b4f06bfc7fc125dedcc89e1e2f2595cf9b6f99a4c1ba84e40e387373a12"
$ApkUrl = if ($env:WMUSIC_APK_URL) { $env:WMUSIC_APK_URL } else { "https://github.com/$Repo/releases/download/$ReleaseTag/W-music.apk" }
$PinCertSha256 = "b77b76743135991a6ab9c9980e1bc5b925089f0016d2532675b927784055444e"
$PtUrl = "https://dl.google.com/android/repository/platform-tools_r37.0.4-win.zip"
$PtSha256 = "03970b47fa3fa4115287c1ed1a47226bbee4d7af467abf42b31ddcdbac02722a"
$TmpDir = Join-Path $env:TEMP ("wmusic-install-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
$TempAdbExe = $null

Write-Host "=== W-music Installer (Windows PowerShell) ===" -ForegroundColor Green

function Invoke-Native {
    param([string]$Exe, [string[]]$ArgList)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $out = & $Exe @ArgList 2>&1
        $code = $LASTEXITCODE
        $text = ($out | ForEach-Object { "$_" }) -join "`n"
        return [PSCustomObject]@{ Code = $code; Output = $text }
    } finally {
        $ErrorActionPreference = $prev
    }
}

function Find-RealPython {
    foreach ($name in @("python3", "python")) {
        $cmds = @(Get-Command $name -All -ErrorAction SilentlyContinue)
        foreach ($cmd in $cmds) {
            if (-not $cmd.Source -or $cmd.Source -match "WindowsApps") { continue }
            $res = Invoke-Native -Exe $cmd.Source -ArgList @("-c", "import sys; print('OK' if sys.version_info >= (3, 8) else 'NO')")
            if ($res.Code -eq 0 -and $res.Output.Trim() -eq "OK") {
                return [PSCustomObject]@{ Exe = $cmd.Source; Prefix = @() }
            }
        }
    }
    $pyLauncher = Get-Command "py" -ErrorAction SilentlyContinue
    if ($pyLauncher -and $pyLauncher.Source) {
        $res = Invoke-Native -Exe $pyLauncher.Source -ArgList @("-3", "-c", "import sys; print('OK' if sys.version_info >= (3, 8) else 'NO')")
        if ($res.Code -eq 0 -and $res.Output.Trim() -eq "OK") {
            return [PSCustomObject]@{ Exe = $pyLauncher.Source; Prefix = @("-3") }
        }
    }
    return $null
}

function Test-LocalTarget {
    param([string]$Cand)
    if ($Cand -notmatch '^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3}):(\d{1,5})$') { return $false }
    $a = [int]$Matches[1]; $b = [int]$Matches[2]; $c = [int]$Matches[3]; $d = [int]$Matches[4]; $port = [int]$Matches[5]
    if ($a -gt 255 -or $b -gt 255 -or $c -gt 255 -or $d -gt 255) { return $false }
    if ($port -lt 1 -or $port -gt 65535) { return $false }
    if ($a -eq 10) { return $true }
    if ($a -eq 192 -and $b -eq 168) { return $true }
    if ($a -eq 172 -and $b -ge 16 -and $b -le 31) { return $true }
    return $false
}

function Extract-ZipSafe {
    param([string]$ZipPath, [string]$DestDir)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $destFull = [System.IO.Path]::GetFullPath($DestDir)
    if (-not $destFull.EndsWith([System.IO.Path]::DirectorySeparatorChar)) {
        $destFull += [System.IO.Path]::DirectorySeparatorChar
    }
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ZipPath)
    try {
        foreach ($entry in $zip.Entries) {
            $rel = $entry.FullName -replace '/', '\'
            $targetPath = [System.IO.Path]::GetFullPath((Join-Path $DestDir $rel))
            if (-not $targetPath.StartsWith($destFull, [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "Blocked unsafe ZipSlip entry: $($entry.FullName)"
            }
            if ($entry.FullName.EndsWith("/") -or [string]::IsNullOrEmpty($entry.Name)) {
                [void][System.IO.Directory]::CreateDirectory($targetPath)
            } else {
                $parent = [System.IO.Path]::GetDirectoryName($targetPath)
                if ($parent) { [void][System.IO.Directory]::CreateDirectory($parent) }
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $targetPath, $true)
            }
        }
    } finally {
        $zip.Dispose()
    }
}

function Verify-ApkSigningCertPin {
    param([string]$ApkPath, [string]$ExpectedSha256)
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
    try {
        if (-not ($zip.Entries | Where-Object { $_.FullName -eq "AndroidManifest.xml" })) {
            throw "APK is missing AndroidManifest.xml"
        }
    } finally {
        $zip.Dispose()
    }

    $fs = [System.IO.File]::OpenRead($ApkPath)
    try {
        $size = $fs.Length
        if ($size -lt 64 -or $size -gt 26214400) { throw "Invalid APK size: $size" }
        $tailLen = [int][Math]::Min($size, 65557L)
        $tail = New-Object byte[] $tailLen
        [void]$fs.Seek($size - $tailLen, [System.IO.SeekOrigin]::Begin)
        [void]$fs.Read($tail, 0, $tailLen)

        $eocd = -1
        for ($i = $tail.Length - 22; $i -ge 0; $i--) {
            if ($tail[$i] -eq 0x50 -and $tail[$i + 1] -eq 0x4B -and $tail[$i + 2] -eq 0x05 -and $tail[$i + 3] -eq 0x06) {
                $clen = [BitConverter]::ToUInt16($tail, $i + 20)
                if ($i + 22 + $clen -eq $tail.Length) { $eocd = $i; break }
            }
        }
        if ($eocd -lt 0) { throw "ZIP EOCD not found in APK" }
        $cdOffset = [long][BitConverter]::ToUInt32($tail, $eocd + 16)
        if ($cdOffset -lt 32 -or $cdOffset -gt $size) { throw "Invalid APK Central Directory offset" }

        $footer = New-Object byte[] 24
        [void]$fs.Seek($cdOffset - 24, [System.IO.SeekOrigin]::Begin)
        [void]$fs.Read($footer, 0, 24)
        $magic = [System.Text.Encoding]::ASCII.GetString($footer, 8, 16)
        if ($magic -ne "APK Sig Block 42") { throw "APK is missing v2/v3 signing block" }

        $blockSize = [BitConverter]::ToInt64($footer, 0)
        if ($blockSize -lt 24 -or $blockSize -gt 4194304 -or ($cdOffset - $blockSize - 8) -lt 0) {
            throw "Invalid APK Signing Block size"
        }
        $block = New-Object byte[] ($blockSize + 8)
        [void]$fs.Seek($cdOffset - $blockSize - 8, [System.IO.SeekOrigin]::Begin)
        [void]$fs.Read($block, 0, $block.Length)
        if ([BitConverter]::ToInt64($block, 0) -ne $blockSize) { throw "Corrupted APK Signing Block" }
    } finally {
        $fs.Dispose()
    }

    $idV2 = [uint32]'0x7109871A'
    $idV3 = [uint32]'0xF05368C0'
    $idV31 = [uint32]'0x1B93AD61'
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $v2Blocks = 0; $v3Blocks = 0
        $pos = 8; $end = $block.Length - 24
        while ($pos + 12 -le $end) {
            $pairLenU = [BitConverter]::ToUInt64($block, $pos)
            $pos += 8
            if ($pairLenU -lt 4 -or $pairLenU -gt [uint64]($end - $pos)) { throw "Corrupted APK Signing Block" }
            $pairLen = [int]$pairLenU
            $id = [BitConverter]::ToUInt32($block, $pos)
            $valOff = $pos + 4
            $valEnd = $pos + $pairLen
            $pos = $valEnd

            if ($id -eq $idV31) { throw "Unsupported APK v3.1 signature scheme" }
            if ($id -ne $idV2 -and $id -ne $idV3) { continue }
            if ($id -eq $idV2) { $v2Blocks++ } else { $v3Blocks++ }

            if ($valOff + 4 -gt $valEnd) { throw "Corrupted APK signature block" }
            $signersLen = [BitConverter]::ToInt32($block, $valOff)
            $sp = $valOff + 4
            $sEnd = $sp + $signersLen
            if ($signersLen -le 0 -or $sEnd -gt $valEnd) { throw "Empty APK signers block" }

            $signerCount = 0
            while ($sp -lt $sEnd) {
                if ($sp + 4 -gt $sEnd) { throw "Corrupted APK signer" }
                $signerLen = [BitConverter]::ToInt32($block, $sp); $sp += 4
                if ($signerLen -lt 12 -or ($sp + $signerLen) -gt $sEnd) { throw "Invalid APK signer length" }
                $signerEnd = $sp + $signerLen

                $sdLen = [BitConverter]::ToInt32($block, $sp)
                $sdp = $sp + 4
                $sdEnd = $sdp + $sdLen
                if ($sdLen -lt 12 -or $sdEnd -gt $signerEnd) { throw "Invalid signed_data" }

                $digestsLen = [BitConverter]::ToInt32($block, $sdp)
                $cp = $sdp + 4 + $digestsLen
                if ($digestsLen -lt 0 -or ($cp + 4) -gt $sdEnd) { throw "Invalid digests block" }
                $certsLen = [BitConverter]::ToInt32($block, $cp); $cp += 4
                $cEnd = $cp + $certsLen
                if ($certsLen -le 4 -or $cEnd -gt $sdEnd) { throw "Missing APK certificates" }
                $cert0Len = [BitConverter]::ToInt32($block, $cp); $cp += 4
                if ($cert0Len -le 0 -or ($cp + $cert0Len) -gt $cEnd) { throw "Invalid cert[0]" }

                $cert0 = New-Object byte[] $cert0Len
                [Array]::Copy($block, $cp, $cert0, 0, $cert0Len)
                $gotHex = ([BitConverter]::ToString($sha.ComputeHash($cert0)) -replace "-", "").ToLowerInvariant()
                if ($gotHex -ne $ExpectedSha256.ToLowerInvariant()) {
                    throw "SECURITY ERROR: APK signing certificate mismatch!"
                }

                $sigPos = if ($id -eq $idV3) { $sdEnd + 8 } else { $sdEnd }
                if (($sigPos + 4) -gt $signerEnd) { throw "Missing signatures block" }
                $sigsLen = [BitConverter]::ToInt32($block, $sigPos)
                $pkPos = $sigPos + 4 + $sigsLen
                if ($sigsLen -lt 0 -or ($pkPos + 4) -gt $signerEnd) { throw "Missing public_key block" }
                $pkLen = [BitConverter]::ToInt32($block, $pkPos); $pkPos += 4
                if ($pkLen -le 0 -or ($pkPos + $pkLen) -gt $signerEnd) { throw "Invalid public_key length" }
                $pubBytes = New-Object byte[] $pkLen
                [Array]::Copy($block, $pkPos, $pubBytes, 0, $pkLen)

                $foundPk = $false
                for ($k = 0; $k -le ($cert0.Length - $pubBytes.Length); $k++) {
                    $match = $true
                    for ($j = 0; $j -lt $pubBytes.Length; $j++) {
                        if ($cert0[$k + $j] -ne $pubBytes[$j]) { $match = $false; break }
                    }
                    if ($match) { $foundPk = $true; break }
                }
                if (-not $foundPk) { throw "SECURITY ERROR: signer public_key does not match cert[0]" }

                $signerCount++
                $sp = $signerEnd
            }
            if ($signerCount -ne 1) { throw "Invalid APK signer count: $signerCount" }
        }
        if ($v2Blocks -ne 1 -or $v3Blocks -gt 1) {
            throw "Invalid APK signature block layout (v2=$v2Blocks, v3=$v3Blocks)"
        }
    } finally {
        $sha.Dispose()
    }
}

function Find-WatchAdb {
    Write-Host "Scanning local Wi-Fi for smartwatch with Wi-Fi Debugging enabled (port 5555)..."
    Write-Host "(Keep watch screen awake and temporarily disable VPN on PC)" -ForegroundColor DarkGray
    $prefixes = New-Object System.Collections.Generic.HashSet[string]
    try {
        Get-NetIPAddress -AddressFamily IPv4 | Where-Object {
            $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)' -and
            $_.InterfaceAlias -notmatch 'vEthernet|WSL|Docker|VMware|VirtualBox|WireGuard|Tailscale|ZeroTier|VPN|TAP|TUN|Loopback|Radmin|Hamachi'
        } | ForEach-Object {
            $parts = $_.IPAddress.Split('.')
            [void]$prefixes.Add("$($parts[0]).$($parts[1]).$($parts[2])")
        }
    } catch {}
    if ($prefixes.Count -eq 0) {
        [void]$prefixes.Add("192.168.1")
        [void]$prefixes.Add("192.168.0")
    }

    # ADB CNXN packet for "host::\0" (len=7, sum=562=0x0232 -> LE bytes 0x32, 0x02, 0x00, 0x00)
    $cnxn = [byte[]](
        0x43,0x4E,0x58,0x4E, 0x00,0x00,0x00,0x01, 0x00,0x10,0x00,0x00,
        0x07,0x00,0x00,0x00, 0x32,0x02,0x00,0x00, 0xBC,0xB1,0xA7,0xB1,
        0x68,0x6F,0x73,0x74,0x3A,0x3A,0x00
    )

    $found = New-Object System.Collections.Generic.List[string]
    foreach ($p in $prefixes) {
        $tasks = @()
        for ($i = 1; $i -le 254; $i++) {
            $ip = "$p.$i"
            $tcp = New-Object System.Net.Sockets.TcpClient
            $t = $tcp.ConnectAsync($ip, 5555)
            $tasks += [PSCustomObject]@{ Ip = $ip; Tcp = $tcp; Task = $t }
        }
        $deadline = [DateTime]::UtcNow.AddMilliseconds(1600)
        while ([DateTime]::UtcNow -lt $deadline) { Start-Sleep -Milliseconds 50 }
        foreach ($item in $tasks) {
            try {
                if ($item.Task.IsCompleted -and $item.Tcp.Connected) {
                    $ns = $item.Tcp.GetStream()
                    $ns.ReadTimeout = 450; $ns.WriteTimeout = 450
                    $ns.Write($cnxn, 0, $cnxn.Length)
                    $resp = New-Object byte[] 4
                    $got = 0
                    while ($got -lt 4) {
                        $r = $ns.Read($resp, $got, 4 - $got)
                        if ($r -le 0) { break }
                        $got += $r
                    }
                    if ($got -eq 4) {
                        $tag = [System.Text.Encoding]::ASCII.GetString($resp)
                        if ($tag -eq "CNXN" -or $tag -eq "AUTH") {
                            $found.Add("$($item.Ip):5555")
                        }
                    }
                }
            } catch {} finally {
                try { $item.Tcp.Dispose() } catch {}
            }
        }
    }
    return ,$found
}

try {
    New-Item -ItemType Directory -Path $TmpDir -Force | Out-Null

    # Fast path: use real Python 3 (zero ADB download, full pure-Python ADB + cert pin)
    $pyInfo = Find-RealPython
    if ($pyInfo) {
        $pyFile = Join-Path $TmpDir "iphone-install.py"
        Invoke-WebRequest -Uri $PyUrl -OutFile $pyFile -UseBasicParsing -TimeoutSec 60
        $gotHash = (Get-FileHash -Path $pyFile -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($gotHash -ne $PySha256) {
            throw "SECURITY ERROR: SHA-256 mismatch for iphone-install.py!"
        }
        $env:PYTHONUTF8 = "1"
        $pyArgs = @($pyInfo.Prefix) + @($pyFile)
        if ($env:WMUSIC_APK_URL) { $pyArgs += $env:WMUSIC_APK_URL }
        & $pyInfo.Exe @pyArgs
        return
    }

    $target = ""
    while (-not $target) {
        $found = @(Find-WatchAdb)
        if ($found.Count -eq 1) {
            $target = $found[0]
            Write-Host "[OK] Found watch: $target" -ForegroundColor Green
        } elseif ($found.Count -gt 1) {
            Write-Host "Multiple devices found:"
            for ($i = 0; $i -lt $found.Count; $i++) { Write-Host "  $($i + 1)) $($found[$i])" }
            $pick = Read-Host "Select number [1]"
            $idx = 1
            if ($pick -match '^\d+$') { $idx = [int]$pick }
            if ($idx -lt 1 -or $idx -gt $found.Count) { $idx = 1 }
            $target = $found[$idx - 1]
        } else {
            Write-Host "Watch not found. Check: watch screen awake, VPN off, same Wi-Fi." -ForegroundColor Yellow
            $raw = (Read-Host "Press Enter to scan again, enter watch IP:PORT manually, or 'q' to quit").Trim()
            if ($raw -eq "q" -or $raw -eq "Q") { return }
            if ($raw) {
                $cand = if ($raw -match ':') { $raw } else { "${raw}:5555" }
                if (-not (Test-LocalTarget -Cand $cand)) {
                    Write-Host "Invalid local IPv4:PORT (allowed: 192.168.x.x, 10.x.y.z, 172.16-31.x.x)" -ForegroundColor Red
                    continue
                }
                $target = $cand
            }
        }
    }

    $adbCmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($adbCmd -and $adbCmd.Source) {
        $adb = $adbCmd.Source
    } else {
        Write-Host "Downloading pinned Google ADB platform-tools r37.0.4 (deleted after install)..."
        $ptZip = Join-Path $TmpDir "pt.zip"
        Invoke-WebRequest -Uri $PtUrl -OutFile $ptZip -UseBasicParsing -TimeoutSec 120
        $gotPt = (Get-FileHash -Path $ptZip -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($gotPt -ne $PtSha256) {
            throw "SECURITY ERROR: Google platform-tools SHA-256 mismatch!"
        }
        Extract-ZipSafe -ZipPath $ptZip -DestDir $TmpDir
        $adb = Join-Path $TmpDir "platform-tools\adb.exe"
        $TempAdbExe = $adb
    }

    Write-Host "Downloading W-music.apk..."
    $apkPath = Join-Path $TmpDir "W-music.apk"
    Invoke-WebRequest -Uri $ApkUrl -OutFile $apkPath -UseBasicParsing -TimeoutSec 60
    Write-Host "Verifying W-music APK signature (v2/v3 cert SHA-256 + public key)..."
    Verify-ApkSigningCertPin -ApkPath $apkPath -ExpectedSha256 $PinCertSha256
    Write-Host "[OK] APK signature verified!" -ForegroundColor Green

    Write-Host "Connecting to $target (accept debugging prompt on watch: Always allow -> OK)..." -ForegroundColor Cyan
    [void](Invoke-Native -Exe $adb -ArgList @("connect", $target))

    # Wait up to 60s for watch authorization instead of hanging forever in wait-for-device
    $ready = $false
    $waitEnd = [DateTime]::UtcNow.AddSeconds(60)
    while ([DateTime]::UtcNow -lt $waitEnd) {
        $st = Invoke-Native -Exe $adb -ArgList @("-s", $target, "get-state")
        if ($st.Code -eq 0 -and $st.Output.Trim() -eq "device") { $ready = $true; break }
        Start-Sleep -Seconds 2
    }
    if (-not $ready) {
        throw "Timed out waiting for watch authorization at $target. Keep screen awake and accept the prompt."
    }

    function Install-WatchApk {
        $r = Invoke-Native -Exe $adb -ArgList @("-s", $target, "install", "-r", $apkPath)
        if ($r.Output -notmatch "Success") {
            Write-Host "Applying Huawei packageinstaller workaround..." -ForegroundColor Yellow
            try {
                [void](Invoke-Native -Exe $adb -ArgList @("-s", $target, "shell", "pm disable-user --user 0 com.android.packageinstaller"))
                $r = Invoke-Native -Exe $adb -ArgList @("-s", $target, "install", "-r", $apkPath)
            } finally {
                [void](Invoke-Native -Exe $adb -ArgList @("-s", $target, "shell", "pm enable com.android.packageinstaller"))
            }
        }
        return $r.Output
    }

    Write-Host "Installing W-music..."
    $out = Install-WatchApk
    if ($out -match "INSTALL_FAILED_UPDATE_INCOMPATIBLE") {
        Write-Host "Replacing previous build with different signing key..." -ForegroundColor Yellow
        [void](Invoke-Native -Exe $adb -ArgList @("-s", $target, "uninstall", $Pkg))
        $out = Install-WatchApk
    }
    if ($out -notmatch "Success") {
        throw "Install failed: $out"
    }
    Write-Host "[OK] W-music installed!" -ForegroundColor Green

    Write-Host "Granting background playback & in-app update permissions..."
    foreach ($shCmd in @(
        "pm enable com.android.packageinstaller",
        "dumpsys deviceidle whitelist +$Pkg",
        "cmd appops set $Pkg RUN_IN_BACKGROUND allow",
        "cmd appops set $Pkg RUN_ANY_IN_BACKGROUND allow",
        "cmd appops set $Pkg WAKE_LOCK allow",
        "cmd appops set $Pkg REQUEST_INSTALL_PACKAGES allow",
        "am start -n $Pkg/.MainActivity"
    )) {
        [void](Invoke-Native -Exe $adb -ArgList @("-s", $target, "shell", $shCmd))
    }

    Write-Host "[OK] DONE! W-music is now running on your watch." -ForegroundColor Green
    Write-Host "Tip: disable Wi-Fi Debugging on the watch to save battery." -ForegroundColor DarkGray
} finally {
    if ($TempAdbExe -and (Test-Path $TempAdbExe)) {
        [void](Invoke-Native -Exe $TempAdbExe -ArgList @("kill-server"))
        Start-Sleep -Milliseconds 300
    }
    try { Remove-Item -Path $TmpDir -Recurse -Force -ErrorAction SilentlyContinue } catch {}
}
