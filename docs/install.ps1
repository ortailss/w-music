# W-music 1-line installer for Windows 10/11 (PowerShell)
# Zero pre-installed tools required: auto-discovers watch IP, fetches official Google ADB into TEMP, installs W-music, cleans up.
$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$Pkg = "ru.wmusic.watch"
$ApkUrl = if ($env:WMUSIC_APK_URL) { $env:WMUSIC_APK_URL } else { "https://github.com/ortailss/w-music/releases/latest/download/W-music.apk" }
$PtUrl = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"
$TmpDir = Join-Path $env:TEMP ("wmusic-install-" + [Guid]::NewGuid().ToString("N").Substring(0,8))

Write-Host "=== W-music Installer (Windows PowerShell) ===" -ForegroundColor Green

function Find-WatchAdb {
    Write-Host "Ищу часы с включённой «Отладкой по Wi-Fi» в локальной сети..."
    Write-Host "(Экран часов должен быть включён, VPN на ПК — временно выключен)" -ForegroundColor DarkGray
    $prefixes = New-Object System.Collections.Generic.HashSet[string]
    try {
        Get-NetIPAddress -AddressFamily IPv4 | Where-Object {
            $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)'
        } | ForEach-Object {
            $parts = $_.IPAddress.Split('.')
            [void]$prefixes.Add("$($parts[0]).$($parts[1]).$($parts[2])")
        }
    } catch {}
    if ($prefixes.Count -eq 0) {
        [void]$prefixes.Add("192.168.1")
        [void]$prefixes.Add("192.168.0")
    }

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
        while ([DateTime]::UtcNow -lt $deadline) {
            Start-Sleep -Milliseconds 60
        }
        foreach ($item in $tasks) {
            try {
                if ($item.Task.IsCompleted -and $item.Tcp.Connected) {
                    $found.Add("$($item.Ip):5555")
                }
            } catch {} finally {
                try { $item.Tcp.Dispose() } catch {}
            }
        }
    }
    return $found
}

try {
    New-Item -ItemType Directory -Path $TmpDir -Force | Out-Null

    $target = ""
    while (-not $target) {
        $found = Find-WatchAdb
        if ($found.Count -eq 1) {
            $target = $found[0]
            Write-Host "✓ Найдены часы: $target" -ForegroundColor Green
        } elseif ($found.Count -gt 1) {
            Write-Host "Найдено несколько устройств:"
            for ($i = 0; $i -lt $found.Count; $i++) { Write-Host "  $($i+1)) $($found[$i])" }
            $pick = Read-Host "Выберите номер [1]"
            $idx = 1
            if ($pick -match '^\d+$') { $idx = [int]$pick }
            if ($idx -lt 1 -or $idx -gt $found.Count) { $idx = 1 }
            $target = $found[$idx - 1]
        } else {
            Write-Host "Часы не найдены. Проверьте, что экран часов включён и VPN выключен." -ForegroundColor Yellow
            $raw = Read-Host "Нажмите Enter чтобы искать снова, введите IP часов вручную, или 'q' для выхода"
            if ($raw -eq "q" -or $raw -eq "Q") { return }
            if ($raw) {
                $cand = if ($raw -match ':') { $raw.Trim() } else { "$($raw.Trim()):5555" }
                if ($cand -notmatch '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[0-1])\.)\d{1,3}\.\d{1,3}:\d{2,5}$') {
                    Write-Host "Неверный формат локального IP:ПОРТ (пример: 192.168.1.42)" -ForegroundColor Red
                    continue
                }
                $target = $cand
            }
        }
    }

    # Use local adb if already installed, else download official Google platform-tools into TEMP
    $adbCmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($adbCmd) {
        $adb = $adbCmd.Source
    } else {
        Write-Host "Загрузка временного ADB от Google (удаляется после установки)..."
        $ptZip = Join-Path $TmpDir "pt.zip"
        Invoke-WebRequest -Uri $PtUrl -OutFile $ptZip -UseBasicParsing
        Expand-Archive -Path $ptZip -DestinationPath $TmpDir -Force
        $adb = Join-Path $TmpDir "platform-tools\adb.exe"
    }

    Write-Host "Скачивание W-music.apk..."
    $apkPath = Join-Path $TmpDir "W-music.apk"
    Invoke-WebRequest -Uri $ApkUrl -OutFile $apkPath -UseBasicParsing
    $apkBytes = [System.IO.File]::ReadAllBytes($apkPath)
    if ($apkBytes.Length -lt 1024 -or $apkBytes.Length -gt 26214400 -or $apkBytes[0] -ne 0x50 -or $apkBytes[1] -ne 0x4B -or $apkBytes[2] -ne 0x03 -or $apkBytes[3] -ne 0x04) {
        throw "Скачанный файл повреждён или не является APK"
    }

    Write-Host "Подключение к $target... (подтвердите отладку на экране часов: «Всегда разрешать» → ОК)" -ForegroundColor Cyan
    & $adb connect $target | Out-Host
    Start-Sleep -Seconds 2
    & $adb -s $target wait-for-device

    Write-Host "Установка W-music..."
    $out = (& $adb -s $target install -r $apkPath 2>&1) -join "`n"
    if ($out -notmatch "Success") {
        Write-Host "Применяю обход Huawei packageinstaller..." -ForegroundColor Yellow
        try {
            & $adb -s $target shell pm disable-user --user 0 com.android.packageinstaller | Out-Null
            $out = (& $adb -s $target install -r $apkPath 2>&1) -join "`n"
        } finally {
            & $adb -s $target shell pm enable com.android.packageinstaller | Out-Null
        }
    }
    if ($out -notmatch "Success") {
        throw "Ошибка установки: $out"
    }
    Write-Host "✓ W-music установлен!" -ForegroundColor Green

    Write-Host "Настройка прав фонового воспроизведения и автообновлений..."
    & $adb -s $target shell pm enable com.android.packageinstaller | Out-Null
    & $adb -s $target shell dumpsys deviceidle whitelist "+$Pkg" | Out-Null
    & $adb -s $target shell cmd appops set $Pkg RUN_IN_BACKGROUND allow | Out-Null
    & $adb -s $target shell cmd appops set $Pkg RUN_ANY_IN_BACKGROUND allow | Out-Null
    & $adb -s $target shell cmd appops set $Pkg WAKE_LOCK allow | Out-Null
    & $adb -s $target shell cmd appops set $Pkg REQUEST_INSTALL_PACKAGES allow | Out-Null
    & $adb -s $target shell am start -n "$Pkg/.MainActivity" | Out-Null

    Write-Host "✓ Готово! W-music запущен на часах." -ForegroundColor Green
    Write-Host "Совет: выключите «Отладку по Wi-Fi» на часах, чтобы экономить батарею." -ForegroundColor DarkGray
} finally {
    try { Remove-Item -Path $TmpDir -Recurse -Force -ErrorAction SilentlyContinue } catch {}
}
