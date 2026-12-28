param(
    [string]$JavaHome = 'F:\Java17\JDK 17',
    [string]$MysqlHome = 'F:\software\Mysql\mysql-8.0.31-winx64',
    [string]$RedisHome = 'F:\software\Redis-x64-3.2.100',
    [string]$RuntimeDir = '',
    [int]$MysqlPort = 35307,
    [int]$RedisPort = 38380,
    [int]$NamesrvPort = 41876,
    [int]$BrokerPort = 41911,
    [switch]$WithIntegration,
    [switch]$KeepDatabases
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$state = Join-Path $project '.local\audit22'
$settings = Join-Path $state 'maven-settings.xml'
$credentialsFile = Join-Path $state 'credentials.json'
if (!(Test-Path -LiteralPath $credentialsFile)) {
    throw "Missing $credentialsFile; initialize isolated local middleware first."
}
$portList = @($MysqlPort, $RedisPort)
if ($WithIntegration) { $portList += @($NamesrvPort, $BrokerPort) }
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
$redisConf = Join-Path $state 'redis.conf'
if (!(Test-Path -LiteralPath $mysqlIni) -or !(Test-Path -LiteralPath $rootCnf) -or !(Test-Path -LiteralPath $redisConf)) {
    throw "Missing mysql.ini, root.cnf, or redis.conf"
}
$iniPortMatch = Select-String -LiteralPath $mysqlIni -Pattern '^\s*port\s*=\s*(\d+)\s*$' | Select-Object -First 1
$cnfPortMatch = Select-String -LiteralPath $rootCnf -Pattern '^\s*port\s*=\s*(\d+)\s*$' | Select-Object -First 1
$redisPortMatch = Select-String -LiteralPath $redisConf -Pattern '^\s*port\s+(\d+)\s*$' | Select-Object -First 1
if (!$iniPortMatch -or [int]$iniPortMatch.Matches[0].Groups[1].Value -ne $MysqlPort) { throw "mysql.ini port mismatch" }
if (!$cnfPortMatch -or [int]$cnfPortMatch.Matches[0].Groups[1].Value -ne $MysqlPort) { throw "root.cnf port mismatch" }
if (!$redisPortMatch -or [int]$redisPortMatch.Matches[0].Groups[1].Value -ne $RedisPort) { throw "redis.conf port mismatch" }

$secret = Get-Content -LiteralPath $credentialsFile -Raw | ConvertFrom-Json
$maven = Get-ChildItem -LiteralPath (Join-Path $env:USERPROFILE '.m2\wrapper\dists\apache-maven-3.9.9') -Recurse -Filter mvn.cmd | Select-Object -First 1 -ExpandProperty FullName
if (!$maven) { $maven = (Get-Command mvn.cmd).Source }

$runId = [Guid]::NewGuid().ToString('N').Substring(0, 8)
$emptyDb = "m1_empty_v23_$runId"
$v22Db = "m1_v22_snap_$runId"
$v23Db = "m1_v22_to_v23_$runId"
$itDb = "m1_verify_it_$runId"
$logDir = Join-Path $state "m1-verify-$runId"
New-Item -ItemType Directory -Force -Path $logDir | Out-Null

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
    } catch { return $false }
}
function Start-Isolated($name, $exe, $argList, $port, $marker) {
    if (Test-Port $port) { throw "Port $port is already occupied before $name startup; refusing to touch external service." }
    $p = Start-Process -FilePath $exe -ArgumentList $argList -WorkingDirectory $state -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $logDir "$name.out.log") `
        -RedirectStandardError (Join-Path $logDir "$name.err.log")
    $owned[$name] = @{ Process = $p; Port = $port; Marker = $marker }
    for ($i = 0; $i -lt 120; $i++) {
        if (Test-Port $port) { Write-Output "$name started on $port (pid=$($p.Id))"; return }
        if ($p.HasExited) { throw "$name exited early; inspect $logDir\$name.err.log" }
        Start-Sleep -Milliseconds 300
    }
    throw "$name timed out waiting for port $port"
}

try {
    $env:JAVA_HOME = $JavaHome
    $env:MAVEN_OPTS = '-Dfile.encoding=UTF-8'
    Start-Isolated 'mysql' (Join-Path $MysqlHome 'bin\mysqld.exe') @("--defaults-file=$mysqlIni", '--console') $MysqlPort $mysqlIni
    Start-Isolated 'redis' (Join-Path $RedisHome 'redis-server.exe') @("`"$redisConf`"") $RedisPort $redisConf
    if ($WithIntegration) {
        $dist = Join-Path $project '.local\rocketmq\distribution\rocketmq-all-5.3.2-bin-release'
        $env:ROCKETMQ_HOME = $dist
        $namesrvConf = Join-Path $state 'namesrv.conf'
        $brokerConf = Join-Path $state 'broker.conf'
        $rmqArgs = @('-Xms64m','-Xmx384m','-XX:MaxDirectMemorySize=128m','-Dfile.encoding=UTF-8',"`"-Drocketmq.home.dir=$dist`"",'-cp',"`"$(Join-Path $dist 'lib\*')`"")
        Start-Isolated 'namesrv' (Join-Path $JavaHome 'bin\java.exe') ($rmqArgs + @('org.apache.rocketmq.namesrv.NamesrvStartup','-c',"`"$namesrvConf`"")) $NamesrvPort $namesrvConf
        Start-Isolated 'broker' (Join-Path $JavaHome 'bin\java.exe') ($rmqArgs + @('org.apache.rocketmq.broker.BrokerStartup','-c',"`"$brokerConf`"")) $BrokerPort $brokerConf
    }

    $toCreate = @($emptyDb, $v22Db, $v23Db)
    if ($WithIntegration) { $toCreate += $itDb }
    foreach ($dbName in $toCreate) {
        $sql = "CREATE DATABASE ``$dbName`` CHARACTER SET utf8mb4; GRANT ALL PRIVILEGES ON ``$dbName``.* TO 'assistant'@'127.0.0.1';"
        $sql | & (Join-Path $MysqlHome 'bin\mysql.exe') "--defaults-extra-file=$rootCnf"
        if ($LASTEXITCODE -ne 0) { throw "Failed to create isolated database $dbName" }
        $createdDbs.Add($dbName)
    }

    $env:M1_VERIFY = 'true'
    $env:M1_EMPTY_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$emptyDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
    $env:M1_V22_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$v22Db`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
    $env:M1_V23_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$v23Db`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
    $env:M1_DB_USER = 'assistant'
    $env:M1_DB_PASS = $secret.mysqlPassword
    $env:REDIS_HOST = '127.0.0.1'
    $env:REDIS_PORT = "$RedisPort"
    $env:UPGRADE_REDIS_PASSWORD = $secret.redisPassword
    $env:UPGRADE_TEST_REDIS_DB = '13'

    $tests = 'M1AcceptanceVerificationTest'
    if ($WithIntegration) {
        $env:UPGRADE_INTEGRATION = 'true'
        $env:UPGRADE_RELIABILITY_INTEGRATION = 'true'
        $env:UPGRADE_TEST_DB_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$itDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        $env:DATABASE_USERNAME = 'assistant'
        $env:UPGRADE_DB_PASSWORD = $secret.mysqlPassword
        $env:ROCKETMQ_NAMESERVER = "127.0.0.1:$NamesrvPort"
        $env:UPGRADE_TOPIC = "m1-verify-orders-$runId"
        $tests = 'M1AcceptanceVerificationTest,MiddlewareTest,ReliabilityIntegrationTest'
    }
    & $maven -o -s $settings -f (Join-Path $project 'backend\pom.xml') -B -ntp test "-Dtest=$tests"
    if ($LASTEXITCODE -ne 0) { throw "M1 verification failed ($tests)" }
    Write-Output "M1 verification succeeded (runId=$runId): $tests"
}
finally {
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
