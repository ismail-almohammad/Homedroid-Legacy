<#
.SYNOPSIS
    Enables typing bare "smarthome.local" (no http://, no https://, no :8800) in any Windows browser.
.DESCRIPTION
    Stock unrooted Android 7.0 (Linux Kernel 3.18) forbids unprivileged apps from binding TCP port 80
    (EACCES; ip_unprivileged_port_start was added in Linux 4.11). On Windows, this script creates a
    native kernel-level TCP portproxy (127.0.0.1:80 -> <PhoneIp>:8800) and a managed hosts entry
    (127.0.0.1 smarthome.local) so typing "smarthome.local" opens Homedroid Legacy directly without
    any port or protocol prefix.

    Run from an elevated (Administrator) PowerShell prompt.
.EXAMPLE
    .\tools\enable-smarthome-no-port.ps1 -Action Enable -PhoneIp 192.168.0.250
.EXAMPLE
    .\tools\enable-smarthome-no-port.ps1 -Action Disable
#>
param(
    [ValidateSet("Enable", "Disable", "Status")]
    [string]$Action = "Status",
    [string]$PhoneIp = "192.168.0.250",
    [int]$PhonePort = 8800,
    [string]$Hostname = "smarthome.local"
)

$ErrorActionPreference = "Stop"
$hostsFile = "$env:SystemRoot\System32\drivers\etc\hosts"
$marker = "# Homedroid-Legacy zero-port"

function Test-Admin {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    return ([Security.Principal.WindowsPrincipal]$id).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

if ($Action -eq "Status") {
    Write-Host "=== Windows PortProxy Rules ==="
    netsh interface portproxy show v4tov4
    Write-Host "=== Hosts Entry ==="
    Select-String -Path $hostsFile -SimpleMatch $Hostname -ErrorAction SilentlyContinue
    exit 0
}

if (-not (Test-Admin)) {
    throw "Please run this script in an Administrator PowerShell prompt."
}

if ($Action -eq "Disable") {
    netsh interface portproxy delete v4tov4 listenaddress=127.0.0.1 listenport=80 2>$null | Out-Null
    $lines = Get-Content $hostsFile | Where-Object { $_ -notmatch [regex]::Escape($marker) }
    Set-Content -Path $hostsFile -Value $lines -Encoding ASCII
    ipconfig /flushdns | Out-Null
    Write-Host "Removed zero-port mapping for $Hostname."
    exit 0
}

# Enable
netsh interface portproxy delete v4tov4 listenaddress=127.0.0.1 listenport=80 2>$null | Out-Null
netsh interface portproxy add v4tov4 listenaddress=127.0.0.1 listenport=80 connectaddress=$PhoneIp connectport=$PhonePort | Out-Null

$lines = Get-Content $hostsFile | Where-Object { $_ -notmatch [regex]::Escape($marker) }
$lines += "127.0.0.1`t$Hostname`t$marker"
Set-Content -Path $hostsFile -Value $lines -Encoding ASCII
ipconfig /flushdns | Out-Null

Write-Host "Enabled! Open any browser and type: $Hostname"
Write-Host "Forwarding: http://$Hostname (127.0.0.1:80) -> http://${PhoneIp}:${PhonePort}"
