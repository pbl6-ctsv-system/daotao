#requires -Version 5.1
<#
.SYNOPSIS
    Nap du lieu mau 24 bang (44.720 dong) vao rieng DB sis_dev (Dao tao, V9) tu file .sql ngoai repo.
.DESCRIPTION
    Cong cu doc lap trong repo daotao/. KHONG bao gio ghi vao ctsv_dev hay DB test.
    Co the goi gian tiep qua .\dev.ps1 seed ngay tai goc repo daotao/.
    Sau khi nap sis_dev xong, chay .\dev.ps1 start (ben daotao/) va .\dev.ps1 start -EnableSync (ben ctsv/),
    roi mo /quan-tri/dong-bo -> chon "Toan bo" -> "Xem lai va chay" -> nhap ly do -> "Xac nhan chay".
#>
[CmdletBinding()]
param(
    [ValidateSet('seed', 'status')][string]$Action = 'seed',
    [string]$SqlFile,
    [switch]$ForceReplace
)
$ErrorActionPreference = 'Stop'

if ($PSVersionTable.PSVersion.Major -lt 7) {
    $candidates = @()
    $found = Get-Command pwsh.exe -ErrorAction SilentlyContinue
    if ($found) { $candidates += $found.Source }
    $candidates += (Join-Path $env:ProgramFiles 'PowerShell/7/pwsh.exe')
    foreach ($candidate in $candidates | Select-Object -Unique) {
        if (-not (Test-Path -LiteralPath $candidate -PathType Leaf)) { continue }
        $major = & $candidate -NoProfile -NonInteractive -Command '$PSVersionTable.PSVersion.Major'
        if ($LASTEXITCODE -ne 0 -or [int]$major -lt 7) { continue }
        $forward = @('-NoProfile', '-File', $PSCommandPath, '-Action', $Action)
        if (-not [string]::IsNullOrWhiteSpace($SqlFile)) { $forward += @('-SqlFile', $SqlFile) }
        if ($ForceReplace) { $forward += '-ForceReplace' }
        & $candidate @forward
        exit $LASTEXITCODE
    }
    Write-Error 'PowerShell 7 required. Install Microsoft PowerShell 7 (pwsh.exe) before running this tool.'
    exit 1
}

Set-StrictMode -Version Latest

$sisTables = @(
    'DonVi','DanToc','QuocTich','DiaPhuong','KeHoach','KhoaHoc','NganhQG','TieuThuc',
    'HoSoCanBo','Nganh','Lop','HoSoSV','CVHT_GV','PhanCongLop','GhepLopSinhHoat',
    'HocPhan','KhungCT','HocVu','PhanLopRenLuyen','DiemKyHoc',
    'PhongHoc','LichSuDungPhong','KhoaPhong','KhoaPhongChiTiet','HocPhiNop','HocPhiCanNop'
)

function Resolve-SeedSqlFile([string]$ExplicitPath, [string]$RootPath) {
    if (-not [string]::IsNullOrWhiteSpace($ExplicitPath)) {
        if (-not (Test-Path -LiteralPath $ExplicitPath -PathType Leaf)) {
            throw "Khong tim thay file SQL tai: $ExplicitPath"
        }
        return (Resolve-Path -LiteralPath $ExplicitPath).Path
    }
    $defaultPath = Join-Path $RootPath '.local/seed_sis_dev_24_tables.sql'
    if (Test-Path -LiteralPath $defaultPath -PathType Leaf) {
        return (Resolve-Path -LiteralPath $defaultPath).Path
    }
    throw "Khong tim thay file seed_sis_dev_24_tables.sql. Dat file vao 'daotao/.local/seed_sis_dev_24_tables.sql' (da .gitignore) hoac truyen tham so -SqlFile <duong-dan>."
}

function Get-Dev2022Port {
    $regPath = 'HKLM:\SOFTWARE\Microsoft\Microsoft SQL Server\MSSQL16.DEV2022\MSSQLServer\SuperSocketNetLib\Tcp\IPAll'
    $port = [int](Get-ItemProperty -Path $regPath).TcpDynamicPorts
    if ($port -lt 1 -or $port -gt 65535) { throw 'Khong doc duoc cong TCP dong cua SQL Server DEV2022.' }
    return $port
}

function Split-SqlBatches([string]$RawSql) {
    $clean = $RawSql.TrimStart([char]0xFEFF)
    return @([regex]::Split($clean, '(?im)^[ \t]*GO[ \t]*(?:--[^\r\n]*)?\r?$') | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
}

function Invoke-SqlNonQuery([System.Data.SqlClient.SqlConnection]$Conn, [string]$Sql, [int]$TimeoutSeconds = 30) {
    $cmd = $Conn.CreateCommand()
    try {
        $cmd.CommandTimeout = $TimeoutSeconds
        $cmd.CommandText = $Sql
        [void]$cmd.ExecuteNonQuery()
    } finally {
        $cmd.Dispose()
    }
}

function Invoke-SqlScalar([System.Data.SqlClient.SqlConnection]$Conn, [string]$Sql, [int]$TimeoutSeconds = 30) {
    $cmd = $Conn.CreateCommand()
    try {
        $cmd.CommandTimeout = $TimeoutSeconds
        $cmd.CommandText = $Sql
        return $cmd.ExecuteScalar()
    } finally {
        $cmd.Dispose()
    }
}

function Assert-SisDevGuards([System.Data.SqlClient.SqlConnection]$Conn) {
    $cmd = $Conn.CreateCommand()
    try {
        $cmd.CommandText = @"
SELECT
    DB_NAME() AS db_name,
    CONVERT(nvarchar(128), SERVERPROPERTY('InstanceName')) AS instance_name,
    SUSER_SNAME(d.owner_sid) AS db_owner,
    SUSER_SNAME() AS current_login,
    d.compatibility_level AS compat,
    d.collation_name AS collation,
    d.snapshot_isolation_state AS snapshot_on,
    (SELECT CONVERT(nvarchar(128), value) FROM sys.extended_properties WHERE class = 0 AND name = N'sis_dev_owner') AS owner_marker,
    (SELECT CONVERT(nvarchar(128), value) FROM sys.extended_properties WHERE class = 0 AND name = N'sis_dev_epoch') AS source_epoch,
    (SELECT COUNT(*) FROM sys.change_tracking_tables) AS ct_tables,
    (SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE version = N'9' AND success = 1) AS has_v9,
    (SELECT COUNT(*) FROM dbo.flyway_schema_history WHERE success = 0) AS failed_migrations
FROM sys.databases d
WHERE d.database_id = DB_ID();
"@
        $r = $cmd.ExecuteReader()
        try {
            if (-not $r.Read()) { throw 'Khong doc duoc metadata cua sis_dev.' }
            $dbName = $r.GetString(0)
            $inst = if ($r.IsDBNull(1)) { '' } else { $r.GetString(1) }
            $owner = if ($r.IsDBNull(2)) { '' } else { $r.GetString(2) }
            $login = if ($r.IsDBNull(3)) { '' } else { $r.GetString(3) }
            $compat = [int]$r.GetValue(4)
            $collation = $r.GetString(5)
            $snapshotOn = [int]$r.GetValue(6)
            $marker = if ($r.IsDBNull(7)) { '' } else { $r.GetString(7) }
            $epoch = if ($r.IsDBNull(8)) { '' } else { $r.GetString(8) }
            $ctTables = [int]$r.GetValue(9)
            $hasV9 = [int]$r.GetValue(10)
            $failed = [int]$r.GetValue(11)

            if ($inst -ne 'DEV2022') { throw "Tu choi thao tac: instance phai la DEV2022 (hien tai: $inst)." }
            if ($dbName -ne 'sis_dev') { throw "Tu choi thao tac: DB phai la sis_dev (hien tai: $dbName)." }
            if ($owner -ne $login) { throw 'Tu choi thao tac: tai khoan Windows hien tai khong phai owner cua sis_dev.' }
            if ($compat -ne 160 -or $collation -ne 'Vietnamese_100_CI_AS_SC') { throw "Tu choi thao tac: compat=$compat, collation=$collation khong dung chuan DEV." }
            if ($marker -ne 'sis-local-dev-v1') { throw 'Tu choi thao tac: thieu marker sis_dev_owner=sis-local-dev-v1. Chay .\dev.ps1 setup tai repo daotao/ truoc.' }
            if ($hasV9 -lt 1 -or $failed -gt 0) { throw 'Tu choi thao tac: sis_dev chua dat Flyway V9 sach.' }
            if ($snapshotOn -ne 1 -or $ctTables -lt 26) { throw "Tu choi thao tac: can SNAPSHOT=ON va du 26 bang bat Change Tracking (hien co $ctTables)." }
            return @{ SourceEpoch = $epoch; CtTables = $ctTables }
        } finally {
            $r.Close()
        }
    } finally {
        $cmd.Dispose()
    }
}

function Get-SisDevCounts([System.Data.SqlClient.SqlConnection]$Conn, [string[]]$Tables) {
    $counts = [ordered]@{}
    foreach ($tbl in $Tables) {
        $counts[$tbl] = [long](Invoke-SqlScalar $Conn "SELECT COUNT_BIG(*) FROM dbo.[$tbl];")
    }
    return $counts
}

function Write-SisDevCounts([System.Collections.Specialized.OrderedDictionary]$Counts) {
    $total = 0L
    foreach ($kv in $Counts.GetEnumerator()) {
        $total += [long]$kv.Value
        Write-Output ("  {0,-20} {1,8}" -f $kv.Key, $kv.Value)
    }
    Write-Output ("  {0,-20} {1,8}" -f 'TONG (26 bang)', $total)
}

$mutex = [Threading.Mutex]::new($false, 'Local\CTSV-dev-sync-DEV2022')
$locked = $false
try {
    $daotaoRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
    try { $locked = $mutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $locked = $true }
    if (-not $locked) { throw 'Dang co lenh dev-sync khac chay. Cho hoan tat roi thu lai.' }

    if ($Action -eq 'seed') {
        $providerListening = @(Get-NetTCPConnection -LocalPort 9443 -State Listen -ErrorAction SilentlyContinue)
        if ($providerListening.Count -gt 0) {
            throw 'SIS Provider dang nghe tren cong 9443. Chay .\dev.ps1 stop tai repo daotao/ truoc khi seed sis_dev.'
        }
    }

    $port = Get-Dev2022Port
    $connStr = "Server=localhost,$port;Database=sis_dev;Integrated Security=True;Encrypt=True;TrustServerCertificate=True;Connect Timeout=5;"
    $conn = [System.Data.SqlClient.SqlConnection]::new($connStr)
    try {
        try {
            $conn.Open()
        } catch {
            throw "Khong ket noi duoc toi DB sis_dev tren localhost\DEV2022 (port $port). Kiem tra SQL Server DEV2022 dang chay va chay .\dev.ps1 setup tai repo daotao/ truoc."
        }

        $info = Assert-SisDevGuards $conn
        Write-Output "Target verified: localhost\DEV2022 / sis_dev (V9, CT=$($info.CtTables) tables, epoch=$($info.SourceEpoch))"

        if ($Action -eq 'status') {
            Invoke-SqlNonQuery $conn 'SET TRANSACTION ISOLATION LEVEL SNAPSHOT;'
            $counts = Get-SisDevCounts $conn $sisTables
            Write-SisDevCounts $counts
            return
        }

        if ($ForceReplace -and ([int](Invoke-SqlScalar $conn 'SELECT (SELECT COUNT(*) FROM dbo.HocPhiNop)+(SELECT COUNT(*) FROM dbo.HocPhiCanNop)') -gt 0)) {
            throw 'Tu choi ForceReplace khi da co hoc phi nguon. Dung patch append idempotent va review rieng.'
        }
        $resolvedSql = Resolve-SeedSqlFile $SqlFile $daotaoRoot
        $rawSql = [System.IO.File]::ReadAllText($resolvedSql, [System.Text.UTF8Encoding]::new($false))
        $batches = @(Split-SqlBatches $rawSql)
        if ($batches.Count -eq 0) { throw 'File SQL rong.' }

        Write-Output "Seeding sis_dev from: $resolvedSql (ForceReplace=$($ForceReplace.IsPresent))"
        Write-Output "Dang thuc thi file SQL seed tren sis_dev; giu nguyen du lieu nen khi dung patch append."

        $batchNo = 0
        $sw = [Diagnostics.Stopwatch]::StartNew()
        try {
            if ($ForceReplace) {
                Invoke-SqlNonQuery $conn "EXEC sys.sp_set_session_context @key = N'sis_seed_allow_replace', @value = 1;"
            }
            foreach ($batch in $batches) {
                $batchNo++
                Invoke-SqlNonQuery $conn $batch 120
            }
            $openTranCount = [int](Invoke-SqlScalar $conn 'SELECT @@TRANCOUNT;')
            if ($openTranCount -gt 0) {
                throw "File SQL ket thuc khi van con transaction chua COMMIT (@@TRANCOUNT=$openTranCount). Kiem tra file SQL co bi cat ngang khong."
            }
        } catch {
            try { Invoke-SqlNonQuery $conn 'IF @@TRANCOUNT > 0 ROLLBACK TRAN;' } catch {}
            throw "Seed sis_dev that bai tai batch #$batchNo : $($_.Exception.Message)"
        } finally {
            $sw.Stop()
        }

        $counts = Get-SisDevCounts $conn $sisTables
        Write-SisDevCounts $counts
        $total = ($counts.Values | Measure-Object -Sum).Sum
        Write-Output ("SEED OK: sis_dev hien co {0} dong / 26 bang sau khi thuc thi SQL trong {1:N1}s. Buoc tiep: chay .\dev.ps1 start (tai daotao/) va .\dev.ps1 start -EnableSync (tai ctsv/)" -f $total, $sw.Elapsed.TotalSeconds)
    } finally {
        $conn.Dispose()
    }
} catch {
    Write-Error $_.Exception.Message
    exit 1
} finally {
    if ($locked) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
