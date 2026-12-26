<#
.SYNOPSIS
    Starts NetTunnel direct IP / WiFi Direct tunnel on Windows using hev-socks5-tunnel + wintun.
.EXAMPLE
    .\start-direct.ps1 -PhoneIp 192.168.49.1
#>
param(
    [Parameter(Mandatory = $true)]
    [string]$PhoneIp,
    [int]$Port = 1080,
    [string]$HevExe = "hev-socks5-tunnel.exe"
)

$ErrorActionPreference = "Stop"

# Require Administrator privileges for wintun & route table updates.
$isAdmin = ([Security.Principal.WindowsPrincipal] [Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator
)
if (-not $isAdmin) {
    Write-Error "Please run PowerShell as Administrator."
    exit 1
}

if (-not (Get-Command $HevExe -ErrorAction SilentlyContinue) -and -not (Test-Path $HevExe)) {
    Write-Error "$HevExe not found. Download hev-socks5-tunnel (Windows x86_64) + wintun.dll into this folder or PATH."
    exit 1
}

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$templatePath = Join-Path $scriptDir "config\hev-socks5-tunnel-direct.yml"
$tmpConfig = Join-Path $env:TEMP "hev-socks5-direct-$(Get-Random).yml"

$content = (Get-Content $templatePath -Raw) -replace "__PHONE_IP__", $PhoneIp
$content = $content -replace "port: 1080", "port: $Port"
Set-Content -Path $tmpConfig -Value $content -Encoding ASCII

$proc = $null
$tunIndex = $null
$origGw = (Get-NetRoute -DestinationPrefix "0.0.0.0/0" | Sort-Object RouteMetric | Select-Object -First 1).NextHop

try {
    Write-Host "[1/3] Starting hev-socks5-tunnel ($PhoneIp`:$Port, native UDP mode)..." -ForegroundColor Cyan
    $proc = Start-Process -FilePath $HevExe -ArgumentList "`"$tmpConfig`"" -PassThru -NoNewWindow

    for ($i = 0; $i -lt 40; $i++) {
        $adapter = Get-NetAdapter -Name "tun0" -ErrorAction SilentlyContinue
        if ($adapter) {
            $tunIndex = $adapter.ifIndex
            break
        }
        Start-Sleep -Milliseconds 150
    }

    if (-not $tunIndex) {
        throw "tun0 (wintun) interface did not come up."
    }

    Write-Host "[2/3] Adding bypass route for $PhoneIp/32 and routing via tun0..." -ForegroundColor Cyan
    if ($origGw) {
        route add $PhoneIp mask 255.255.255.255 $origGw metric 1 | Out-Null
    }
    route add 0.0.0.0 mask 128.0.0.0 198.18.0.2 if $tunIndex metric 5 | Out-Null
    route add 128.0.0.0 mask 128.0.0.0 198.18.0.2 if $tunIndex metric 5 | Out-Null

    Write-Host "[3/3] Direct tunnel active! TCP + native UDP now route via Android." -ForegroundColor Green
    Write-Host "      Press Ctrl+C to stop and restore routes."
    $proc.WaitForExit()
}
finally {
    Write-Host "`n[cleanup] Restoring Windows routes and stopping tunnel..." -ForegroundColor Yellow
    route delete 0.0.0.0 mask 128.0.0.0 198.18.0.2 2>$null | Out-Null
    route delete 128.0.0.0 mask 128.0.0.0 198.18.0.2 2>$null | Out-Null
    route delete $PhoneIp mask 255.255.255.255 2>$null | Out-Null
    if ($proc -and -not $proc.HasExited) {
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path $tmpConfig) {
        Remove-Item $tmpConfig -Force -ErrorAction SilentlyContinue
    }
    Write-Host "[cleanup] Done." -ForegroundColor Yellow
}
