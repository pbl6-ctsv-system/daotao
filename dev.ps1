#requires -Version 5.1
<#
.SYNOPSIS
    Launcher DEV cho Backend Dao tao (sis_dev V10 + Provider CT-26/27 HTTPS :9443).
.DESCRIPTION
    Dat tai goc repo daotao/ de tach biet ro voi launcher cua ctsv/.
    - .\dev.ps1 setup  : Dung sis_dev (V1-V10, Change Tracking 27 bang) va ghep khoa TLS/service-key voi ../ctsv.
    - .\dev.ps1 seed   : Nap 27 bang (452.247 dong) vao sis_dev tu daotao/.local/seed_sis_dev_27_tables.sql (hoac -SqlFile).
    - .\dev.ps1 start  : Khoi dong rieng Backend Dao tao (HTTPS :9443, mo du 27 tai nguyen).
    - .\dev.ps1 stop   : Dung rieng Backend Dao tao.
    - .\dev.ps1 status : Kiem tra trang thai Backend Dao tao va so dong 27 bang trong sis_dev.
#>
[CmdletBinding()]
param(
    [ValidateSet('setup', 'seed', 'start', 'stop', 'status')][string]$Action = 'status',
    [string]$CtsvRoot,
    [string]$SqlFile,
    [switch]$ForceReplace
)
$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($CtsvRoot)) { $CtsvRoot = Join-Path $PSScriptRoot '../ctsv' }

if ($PSVersionTable.PSVersion.Major -lt 7) {
    $candidates = @()
    $found = Get-Command pwsh.exe -ErrorAction SilentlyContinue
    if ($found) { $candidates += $found.Source }
    $candidates += (Join-Path $env:ProgramFiles 'PowerShell/7/pwsh.exe')
    foreach ($candidate in $candidates | Select-Object -Unique) {
        if (-not (Test-Path -LiteralPath $candidate -PathType Leaf)) { continue }
        $major = & $candidate -NoProfile -NonInteractive -Command '$PSVersionTable.PSVersion.Major'
        if ($LASTEXITCODE -ne 0 -or [int]$major -lt 7) { continue }
        $forward = @('-NoProfile', '-File', $PSCommandPath, '-Action', $Action, '-CtsvRoot', $CtsvRoot)
        if (-not [string]::IsNullOrWhiteSpace($SqlFile)) { $forward += @('-SqlFile', $SqlFile) }
        if ($ForceReplace) { $forward += '-ForceReplace' }
        & $candidate @forward
        exit $LASTEXITCODE
    }
    Write-Error 'PowerShell 7 required. Install Microsoft PowerShell 7 (pwsh.exe) before running this launcher.'
    exit 1
}

Set-StrictMode -Version Latest

try {
    $daotaoRoot = $PSScriptRoot
    $pwshExe = Join-Path $PSHOME 'pwsh.exe'
    $seedScript = Join-Path $daotaoRoot 'tools/dev/Seed-SisDev.ps1'

    if ($Action -eq 'seed') {
        $seedArgs = @('-NoProfile', '-File', $seedScript, '-Action', 'seed')
        if (-not [string]::IsNullOrWhiteSpace($SqlFile)) { $seedArgs += @('-SqlFile', $SqlFile) }
        if ($ForceReplace) { $seedArgs += '-ForceReplace' }
        & $pwshExe @seedArgs
        exit $LASTEXITCODE
    }

    if (-not (Test-Path -LiteralPath $CtsvRoot -PathType Container)) {
        throw "Khong tim thay repo ctsv/ tai: $CtsvRoot. Dat 2 repo ctsv/ va daotao/ canh nhau hoac truyen -CtsvRoot."
    }
    $resolvedCtsv = (Resolve-Path -LiteralPath $CtsvRoot).Path
    $devSyncScript = Join-Path $resolvedCtsv 'dev-sync.ps1'
    if (-not (Test-Path -LiteralPath $devSyncScript -PathType Leaf)) {
        throw "Khong tim thay $devSyncScript trong repo ctsv/."
    }

    $syncArgs = @('-NoProfile', '-File', $devSyncScript, '-Action', $Action, '-SisRoot', $daotaoRoot)
    if ($Action -eq 'setup') { $syncArgs += '-SkipDemoFixture' }

    & $pwshExe @syncArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    if ($Action -eq 'status') {
        & $pwshExe -NoProfile -File $seedScript -Action status
        exit $LASTEXITCODE
    }
} catch {
    Write-Error $_.Exception.Message
    exit 1
}
