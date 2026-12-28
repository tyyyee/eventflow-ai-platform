param(
    [string]$JavaHome = 'F:\Java17\JDK 17',
    [string]$MysqlHome = 'F:\software\Mysql\mysql-8.0.31-winx64',
    [string]$RedisHome = 'F:\software\Redis-x64-3.2.100',
    [string]$RuntimeDir = '',
    [int]$MysqlPort = 35307,
    [int]$RedisPort = 38380,
    [int]$NamesrvPort = 41876,
    [int]$BrokerPort = 41911,
    [string]$TestFilter = '',
    [switch]$WithIntegration,
    [switch]$KeepDatabases
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$state = Join-Path $project '.local\audit22'
$settings = Join-Path $state 'maven-settings.xml'
$credentialsFile = Join-Path $state 'credentials.json'
if (!(Test-Path -LiteralPath $credentialsFile)) {
    throw "Missing $credentialsFile; initialize isolated local middleware first (see docs/engineering/M0-单库交易对账说明.md)."
}
$portList = @($MysqlPort)
if ($WithIntegration) { $portList += @($RedisPort, $NamesrvPort, $BrokerPort) }
foreach ($p in $portList) {
    if ($p -lt 1024 -or $p -gt 65535) { throw "Invalid port $p; expected 1024..65535." }
}
if (($portList | Select-Object -Unique).Count -ne $portList.Count) {
    throw "Configured ports must be distinct: $($portList -join ', ')"
}
if ([string]::IsNullOrWhiteSpace($RuntimeDir)) {
    $candidates = Get-ChildItem -LiteralPath ([IO.Path]::GetTempPath()) -Directory -Filter 'qupiao-audit22-*' -ErrorAction SilentlyContinue
    if ($candidates -and $candidates.Count -eq 1) {
        $RuntimeDir = $candidates[0].FullName
    } else {
        throw 'Pass -RuntimeDir pointing to the isolated qupiao-audit22-* directory containing mysql.ini and root.cnf.'
    }
}
$mysqlIni = Join-Path $RuntimeDir 'mysql.ini'
$rootCnf = Join-Path $RuntimeDir 'root.cnf'
if (!(Test-Path -LiteralPath $mysqlIni) -or !(Test-Path -LiteralPath $rootCnf)) {
    throw "Missing mysql.ini or root.cnf in $RuntimeDir"
}
# Verify mysql.ini port and root.cnf port match $MysqlPort so we never connect to an unexpected instance.
$iniPortMatch = Select-String -LiteralPath $mysqlIni -Pattern '^\s*port\s*=\s*(\d+)\s*$' | Select-Object -First 1
$cnfPortMatch = Select-String -LiteralPath $rootCnf -Pattern '^\s*port\s*=\s*(\d+)\s*$' | Select-Object -First 1
if (!$iniPortMatch -or [int]$iniPortMatch.Matches[0].Groups[1].Value -ne $MysqlPort) {
    throw "mysql.ini port does not match -MysqlPort $MysqlPort"
}
if (!$cnfPortMatch -or [int]$cnfPortMatch.Matches[0].Groups[1].Value -ne $MysqlPort) {
    throw "root.cnf port does not match -MysqlPort $MysqlPort"
}
if ($WithIntegration) {
    $redisConf = Join-Path $state 'redis.conf'
    $namesrvConf = Join-Path $state 'namesrv.conf'
    $brokerConf = Join-Path $state 'broker.conf'
    if (!(Test-Path -LiteralPath $redisConf) -or !(Test-Path -LiteralPath $namesrvConf) -or !(Test-Path -LiteralPath $brokerConf)) {
        throw "Missing Redis/RocketMQ config files under $state"
    }
    $redisPortMatch = Select-String -LiteralPath $redisConf -Pattern '^\s*port\s+(\d+)\s*$' | Select-Object -First 1
    if (!$redisPortMatch -or [int]$redisPortMatch.Matches[0].Groups[1].Value -ne $RedisPort) {
        throw "redis.conf port does not match -RedisPort $RedisPort"
    }
}

$secret = Get-Content -LiteralPath $credentialsFile -Raw | ConvertFrom-Json
$maven = Get-ChildItem -LiteralPath (Join-Path $env:USERPROFILE '.m2\wrapper\dists\apache-maven-3.9.9') -Recurse -Filter mvn.cmd | Select-Object -First 1 -ExpandProperty FullName
if (!$maven) {
    $maven = (Get-Command mvn.cmd).Source
}
$runId = [Guid]::NewGuid().ToString('N').Substring(0, 8)
$emptyDb = "m0_empty_v22_$runId"
$snapDb = "m0_v21_to_v22_$runId"
$itDb = "m0_verify_it_$runId"
$logDir = Join-Path $state "m0-verify-$runId"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

# Ownership records: ONLY services successfully started by THIS invocation may be stopped in finally.
$owned = [ordered]@{}
$createdDbs = New-Object System.Collections.Generic.List[string]
function Test-Port([int]$port) {
    $c = New-Object Net.Sockets.TcpClient
    try { $c.Connect('127.0.0.1', $port); return $true } catch { return $false } finally { $c.Dispose() }
}
function Test-OwnedProcess($entry) {
    if (!$entry -or $entry.Process.HasExited) { return $false }
    try {
        $info = Get-CimInstance Win32_Process -Filter "ProcessId=$($entry.Process.Id)" -ErrorAction Stop
        if (!$info) { return $false }
        return $info.CommandLine -and $info.CommandLine.Contains($entry.Marker)
    } catch {
        return $false
    }
}
function Start-Isolated($name, $exe, $argList, $port, $marker) {
    if (Test-Port $port) {
        throw "Port $port is already occupied before $name startup; refusing to start or stop existing service."
    }
    $p = Start-Process -FilePath $exe -ArgumentList $argList -WorkingDirectory $state -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logDir "$name.out.log") `
        -RedirectStandardError (Join-Path $logDir "$name.err.log")
    $owned[$name] = @{ Process = $p; Port = $port; Marker = $marker }
    for ($i = 0; $i -lt 120; $i++) {
        if (Test-Port $port) {
            Write-Output "$name started on $port (pid=$($p.Id))"
            return
        }
        if ($p.HasExited) {
            throw "$name exited early; inspect $logDir\$name.err.log"
        }
        Start-Sleep -Milliseconds 300
    }
    throw "$name timed out waiting for port $port"
}

try {
    $env:JAVA_HOME = $JavaHome
    $env:MAVEN_OPTS = '-Dfile.encoding=UTF-8'
    Start-Isolated 'mysql' (Join-Path $MysqlHome 'bin\mysqld.exe') @("--defaults-file=$mysqlIni", '--console') $MysqlPort $mysqlIni
    if ($WithIntegration) {
        $redisConf = Join-Path $state 'redis.conf'
        Start-Isolated 'redis' (Join-Path $RedisHome 'redis-server.exe') @("`"$redisConf`"") $RedisPort $redisConf
        $dist = Join-Path $project '.local\rocketmq\distribution\rocketmq-all-5.3.2-bin-release'
        $env:ROCKETMQ_HOME = $dist
        $namesrvConf = Join-Path $state 'namesrv.conf'
        $brokerConf = Join-Path $state 'broker.conf'
        $rmqArgs = @('-Xms64m','-Xmx384m','-XX:MaxDirectMemorySize=128m','-Dfile.encoding=UTF-8',"`"-Drocketmq.home.dir=$dist`"",'-cp',"`"$(Join-Path $dist 'lib\*')`"")
        Start-Isolated 'namesrv' (Join-Path $JavaHome 'bin\java.exe') ($rmqArgs + @('org.apache.rocketmq.namesrv.NamesrvStartup','-c',"`"$namesrvConf`"")) $NamesrvPort $namesrvConf
        Start-Isolated 'broker' (Join-Path $JavaHome 'bin\java.exe') ($rmqArgs + @('org.apache.rocketmq.broker.BrokerStartup','-c',"`"$brokerConf`"")) $BrokerPort $brokerConf
    }

    # Never DROP pre-existing databases: create unique per-run schemas only and fail if any already exist.
    $toCreate = @($emptyDb, $snapDb)
    if ($WithIntegration) { $toCreate += $itDb }
    foreach ($dbName in $toCreate) {
        $sql = "CREATE DATABASE ``$dbName`` CHARACTER SET utf8mb4; GRANT ALL PRIVILEGES ON ``$dbName``.* TO 'assistant'@'127.0.0.1';"
        $sql | & (Join-Path $MysqlHome 'bin\mysql.exe') "--defaults-extra-file=$rootCnf"
        if ($LASTEXITCODE -ne 0) { throw "Failed to create isolated database $dbName" }
        $createdDbs.Add($dbName)
    }

    $env:M0_MIGRATION_VERIFY = 'true'
    $env:M0_EMPTY_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$emptyDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
    $env:M0_SNAP_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$snapDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
    $env:M0_DB_USER = 'assistant'
    $env:M0_DB_PASS = $secret.mysqlPassword
    $tests = if (![string]::IsNullOrWhiteSpace($TestFilter)) { $TestFilter } else { 'M0MigrationVerificationTest' }
    if ($WithIntegration) {
        $env:UPGRADE_INTEGRATION = 'true'
        $env:UPGRADE_RELIABILITY_INTEGRATION = 'true'
        $env:UPGRADE_TEST_DB_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$itDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        $env:DATABASE_USERNAME = 'assistant'
        $env:UPGRADE_DB_PASSWORD = $secret.mysqlPassword
        $env:REDIS_PORT = "$RedisPort"
        $env:UPGRADE_REDIS_PASSWORD = $secret.redisPassword
        $env:UPGRADE_TEST_REDIS_DB = '13'
        $env:ROCKETMQ_NAMESERVER = "127.0.0.1:$NamesrvPort"
        $env:UPGRADE_TOPIC = "m0-verify-orders-$runId"
        if ([string]::IsNullOrWhiteSpace($TestFilter)) {
            $tests = 'M0MigrationVerificationTest,MiddlewareTest,ReliabilityIntegrationTest'
        }
    }
    & $maven -o -s $settings -f (Join-Path $project 'backend\pom.xml') -B -ntp test "-Dtest=$tests"
    if ($LASTEXITCODE -ne 0) { throw "Verification tests failed ($tests)" }
    Write-Output "M0 verification succeeded (runId=$runId): $tests"
}
finally {
    # Drop ONLY databases created during this run, and only on a MySQL process we own.
    if (!$KeepDatabases -and $createdDbs.Count -gt 0 -and (Test-OwnedProcess $owned['mysql'])) {
        foreach ($dbName in $createdDbs) {
            "DROP DATABASE IF EXISTS ``$dbName``;" | & (Join-Path $MysqlHome 'bin\mysql.exe') "--defaults-extra-file=$rootCnf" | Out-Null
        }
        Write-Output "Cleaned up databases: $($createdDbs -join ', ')"
    }
    foreach ($name in @('broker', 'namesrv')) {
        if (Test-OwnedProcess $owned[$name]) {
            Stop-Process -Id $owned[$name].Process.Id -Force -ErrorAction SilentlyContinue
            Write-Output "Stopped owned $name (pid=$($owned[$name].Process.Id))"
        }
    }
    if (Test-OwnedProcess $owned['redis']) {
        @("AUTH $($secret.redisPassword)", 'SHUTDOWN SAVE') | & (Join-Path $RedisHome 'redis-cli.exe') -p $RedisPort | Out-Null
        Wait-Process -Id $owned['redis'].Process.Id -Timeout 15 -ErrorAction SilentlyContinue
        Write-Output "Stopped owned redis (pid=$($owned['redis'].Process.Id))"
    }
    if (Test-OwnedProcess $owned['mysql']) {
        & (Join-Path $MysqlHome 'bin\mysqladmin.exe') "--defaults-extra-file=$rootCnf" shutdown | Out-Null
        Wait-Process -Id $owned['mysql'].Process.Id -Timeout 15 -ErrorAction SilentlyContinue
        Write-Output "Stopped owned mysql (pid=$($owned['mysql'].Process.Id))"
    }
}
