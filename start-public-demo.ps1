# ============================================================================
# 一键生成公网演示地址（localhost.run SSH 隧道，免费、无需注册、无需下载）
#
# 用法：双击 start-public-demo.bat
# 作用：检查/启动本地服务 → 建立 SSH 隧道 → 输出 https://xxx.lhr.life
#
# 前提：本机 MySQL 和 RabbitMQ 已启动（与本地开发一致）
# 保持本窗口打开，关闭窗口或电脑关机后链接失效
# ============================================================================
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

function Test-Port([int]$port) {
    $conn = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
    return [bool]$conn
}

function Wait-Port([int]$port, [int]$timeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Port $port) { return $true }
        Start-Sleep -Seconds 3
    }
    return Test-Port $port
}

Write-Host "[1/4] 检查本地服务..." -ForegroundColor Cyan
if (-not (Test-Port 5173)) {
    Write-Host "前端 5173 未启动，正在调用 start-demo.bat（会弹出 3 个窗口，请勿关闭）..."
    Start-Process -FilePath "cmd.exe" -ArgumentList '/c', 'start-demo.bat' -WorkingDirectory $root
    if (-not (Wait-Port 5173 240)) {
        throw "前端 5173 在 4 分钟内未启动。请先双击 start-demo.bat，确认三个窗口都正常后再运行本脚本。"
    }
}
Write-Host "前端 5173 已就绪"

if (-not (Wait-Port 8080 240)) {
    Write-Warning "后端 8080 未监听：页面能打开，但登录/接口会失败。请检查 MySQL、RabbitMQ 和 start-demo.bat 的后端窗口。"
} else {
    Write-Host "后端 8080 已就绪"
}

Write-Host "[2/4] 检查 SSH 客户端..." -ForegroundColor Cyan
$ssh = Get-Command ssh.exe -ErrorAction SilentlyContinue
if (-not $ssh) {
    throw "未找到 ssh.exe。请安装 Windows OpenSSH 客户端（设置 → 应用 → 可选功能 → OpenSSH 客户端）后重试。"
}
Write-Host "SSH 客户端：$($ssh.Source)"

Write-Host "[3/4] 建立公网隧道..." -ForegroundColor Cyan
$logDir = Join-Path $root 'logs'
New-Item -ItemType Directory -Force $logDir | Out-Null
$outLog = Join-Path $logDir 'localhost-run.out.log'
$errLog = Join-Path $logDir 'localhost-run.err.log'
Remove-Item $outLog, $errLog -ErrorAction SilentlyContinue

$proc = Start-Process -FilePath $ssh.Source `
    -ArgumentList '-T',
        '-o', 'StrictHostKeyChecking=no',
        '-o', 'ServerAliveInterval=30',
        '-o', 'ExitOnForwardFailure=yes',
        '-R', '80:localhost:5173',
        'nokey@localhost.run' `
    -RedirectStandardOutput $outLog -RedirectStandardError $errLog `
    -PassThru -WindowStyle Hidden

$publicUrl = $null
for ($i = 0; $i -lt 45; $i++) {
    Start-Sleep -Seconds 2
    foreach ($file in @($outLog, $errLog)) {
        if (Test-Path $file) {
            $match = Select-String -Path $file -Pattern 'https://[a-z0-9]+\.(app\.lhr\.life|lhr\.life)' -AllMatches |
                Select-Object -First 1
            if ($match) {
                $publicUrl = $match.Matches[0].Value
                break
            }
        }
    }
    if ($publicUrl) { break }
    $proc.Refresh()
    if ($proc.HasExited) { break }
}

if (-not $publicUrl) {
    Write-Host "隧道日志：" -ForegroundColor Yellow
    if (Test-Path $outLog) { Get-Content $outLog -Tail 30 }
    if (Test-Path $errLog) { Get-Content $errLog -Tail 30 }
    throw "未获取到公网地址，请把上面的日志发给我。"
}

Write-Host ""
Write-Host "==============================================" -ForegroundColor Green
Write-Host " 公网演示地址：$publicUrl" -ForegroundColor Green
Write-Host " 登录页：      $publicUrl/m/login" -ForegroundColor Green
Write-Host "==============================================" -ForegroundColor Green
Write-Host "SSH 进程 PID：$($proc.Id)"
Write-Host "保持本窗口打开；关闭窗口或按 Ctrl+C 即停止隧道。"
Write-Host "注意：免费隧道有 0.7 秒左右延迟，域名每次重新连接会变化。"

Start-Process $publicUrl
Wait-Process -Id $proc.Id
