param(
    [string]$JavaHome = 'F:\Java17\JDK 17',
    [string]$MysqlHome = 'F:\software\Mysql\mysql-8.0.31-winx64',
    [string]$RedisHome = 'F:\software\Redis-x64-3.2.100',
    [int]$MysqlPort = 35407,
    [int]$RedisPort = 38480,
    [int]$NamesrvPort = 41976,
    [int]$BrokerPort = 42011,
    [string]$EvidenceSubdir = 'm3-raw-r2',
    [switch]$SkipM1,
    [switch]$SkipCrashFairness,
    [switch]$SkipMixedBench,
    [switch]$KeepRuntime
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
$state = Join-Path $project '.local\audit22'
$settings = Join-Path $state 'maven-settings.xml'
$credentialsFile = Join-Path $state 'credentials.json'
if (!(Test-Path -LiteralPath $credentialsFile)) {
    throw "Missing $credentialsFile"
}
$secret = Get-Content -LiteralPath $credentialsFile -Raw | ConvertFrom-Json
$maven = Get-ChildItem -LiteralPath (Join-Path $env:USERPROFILE '.m2\wrapper\dists\apache-maven-3.9.9') -Recurse -Filter mvn.cmd | Select-Object -First 1 -ExpandProperty FullName
if (!$maven) { $maven = (Get-Command mvn.cmd).Source }

$runId = [Guid]::NewGuid().ToString('N').Substring(0, 8)
$evidenceDir = Join-Path $project "docs\verification\2026-12-29-agent-authorized-commerce\$EvidenceSubdir"
New-Item -ItemType Directory -Force -Path $evidenceDir | Out-Null

# Dedicated ASCII temp runtime directory (avoids Windows MySQL non-ASCII path bugs & guarantees 100% isolation)
$runtimeDir = Join-Path ([IO.Path]::GetTempPath()) "qupiao-m3-$runId"
$mysqlData = Join-Path $runtimeDir 'mysql'
$redisData = Join-Path $runtimeDir 'redis'
$rmqData = Join-Path $runtimeDir 'rmq'
$logDir = Join-Path $runtimeDir 'logs'
New-Item -ItemType Directory -Force -Path $mysqlData, $redisData, $rmqData, $logDir | Out-Null

$mysqlIni = Join-Path $runtimeDir 'mysql.ini'
$rootCnf = Join-Path $runtimeDir 'root.cnf'
$redisConf = Join-Path $runtimeDir 'redis.conf'
$namesrvConf = Join-Path $runtimeDir 'namesrv.conf'
$brokerConf = Join-Path $runtimeDir 'broker.conf'

$mysqlIniText = @"
[mysqld]
basedir=$($MysqlHome -replace '\\','/')
datadir=$($mysqlData -replace '\\','/')
bind-address=127.0.0.1
port=$MysqlPort
mysqlx=0
character-set-server=utf8mb4
innodb-buffer-pool-size=128M
max-connections=80
default-time-zone=+00:00
log-bin-trust-function-creators=1
"@
[IO.File]::WriteAllText($mysqlIni, $mysqlIniText, [Text.UTF8Encoding]::new($false))

$rootCnfText = @"
[client]
host=127.0.0.1
port=$MysqlPort
user=root
"@
[IO.File]::WriteAllText($rootCnf, $rootCnfText, [Text.UTF8Encoding]::new($false))

$redisConfText = @"
bind 127.0.0.1
port $RedisPort
dir $($redisData -replace '\\','/')
requirepass $($secret.redisPassword)
save ""
appendonly no
"@
[IO.File]::WriteAllText($redisConf, $redisConfText, [Text.UTF8Encoding]::new($false))

$namesrvConfText = @"
listenPort=$NamesrvPort
"@
[IO.File]::WriteAllText($namesrvConf, $namesrvConfText, [Text.UTF8Encoding]::new($false))

$brokerConfText = @"
brokerClusterName=M3Cluster
brokerName=m3-broker-$runId
brokerId=0
namesrvAddr=127.0.0.1:$NamesrvPort
brokerIP1=127.0.0.1
listenPort=$BrokerPort
storePathRootDir=$($rmqData -replace '\\','/')
storePathCommitLog=$($rmqData -replace '\\','/')/commitlog
autoCreateTopicEnable=true
autoCreateSubscriptionGroup=true
timerWheelEnable=true
"@
[IO.File]::WriteAllText($brokerConf, $brokerConfText, [Text.UTF8Encoding]::new($false))

$owned = [ordered]@{}
function Test-Port([int]$port) {
    $c = New-Object Net.Sockets.TcpClient
    try { $c.Connect('127.0.0.1', $port); return $true } catch { return $false } finally { $c.Dispose() }
}
function Test-OwnedProcess($entry) {
    if (!$entry -or $entry.Process.HasExited) { return $false }
    try {
        $info = Get-CimInstance Win32_Process -Filter "ProcessId=$($entry.Process.Id)" -ErrorAction Stop
        return $info -and $info.CommandLine -and $info.CommandLine.Contains($entry.Marker)
    } catch { return $false }
}
function Start-Isolated($name, $exe, $argList, $port, $marker) {
    if (Test-Port $port) { throw "Port $port is already occupied before $name startup; refusing to touch external service." }
    $p = Start-Process -FilePath $exe -ArgumentList $argList -WorkingDirectory $runtimeDir -WindowStyle Hidden -PassThru `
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
function New-IsolatedDb([string]$dbName) {
    $sql = "CREATE DATABASE ``$dbName`` CHARACTER SET utf8mb4; GRANT ALL PRIVILEGES ON ``$dbName``.* TO 'assistant'@'127.0.0.1';"
    $sql | & (Join-Path $MysqlHome 'bin\mysql.exe') "--defaults-extra-file=$rootCnf"
    if ($LASTEXITCODE -ne 0) { throw "Failed to create isolated database $dbName" }
}

try {
    $env:JAVA_HOME = $JavaHome
    $env:MAVEN_OPTS = '-Dfile.encoding=UTF-8'

    Write-Output "Initializing isolated MySQL 8.0.31 datadir at $mysqlData ..."
    & (Join-Path $MysqlHome 'bin\mysqld.exe') "--defaults-file=$mysqlIni" '--initialize-insecure' 2>&1 | Out-File -FilePath (Join-Path $logDir 'mysql-init.log') -Encoding utf8
    if ($LASTEXITCODE -ne 0) { throw "MySQL initialize-insecure failed; see $logDir\mysql-init.log" }

    Start-Isolated 'mysql' (Join-Path $MysqlHome 'bin\mysqld.exe') @("--defaults-file=$mysqlIni", '--console') $MysqlPort $mysqlIni
    "CREATE USER 'assistant'@'127.0.0.1' IDENTIFIED BY '$($secret.mysqlPassword)'; FLUSH PRIVILEGES;" | & (Join-Path $MysqlHome 'bin\mysql.exe') "--defaults-extra-file=$rootCnf"
    if ($LASTEXITCODE -ne 0) { throw "Failed to create MySQL assistant user" }

    Start-Isolated 'redis' (Join-Path $RedisHome 'redis-server.exe') @("`"$redisConf`"") $RedisPort $redisConf

    if (!$SkipMixedBench) {
        $dist = Join-Path $project '.local\rocketmq\distribution\rocketmq-all-5.3.2-bin-release'
        $env:ROCKETMQ_HOME = $dist
        $rmqArgs = @('-Xms128m','-Xmx512m','-XX:MaxDirectMemorySize=256m','-Dfile.encoding=UTF-8',"`"-Drocketmq.home.dir=$dist`"",'-cp',"`"$(Join-Path $dist 'lib\*')`"")
        Start-Isolated 'namesrv' (Join-Path $JavaHome 'bin\java.exe') ($rmqArgs + @('org.apache.rocketmq.namesrv.NamesrvStartup','-c',"`"$namesrvConf`"")) $NamesrvPort $namesrvConf
        Start-Isolated 'broker' (Join-Path $JavaHome 'bin\java.exe') ($rmqArgs + @('org.apache.rocketmq.broker.BrokerStartup','-c',"`"$brokerConf`"")) $BrokerPort $brokerConf
    }

    $env:M3_RUN_ID = $runId
    $env:M3_EVIDENCE_DIR = $evidenceDir
    $env:M3_MYSQL_PORT = "$MysqlPort"
    $env:M3_DB_USER = 'assistant'
    $env:M3_DB_PASS = $secret.mysqlPassword
    $env:REDIS_HOST = '127.0.0.1'
    $env:REDIS_PORT = "$RedisPort"
    $env:UPGRADE_REDIS_PASSWORD = $secret.redisPassword
    $env:UPGRADE_TEST_REDIS_DB = '14'
    $env:ROCKETMQ_NAMESERVER = "127.0.0.1:$NamesrvPort"

    if (!$SkipM1) {
        $emptyDb = "m3_b_empty_$runId"
        $v22Db = "m3_b_v22_$runId"
        $v23Db = "m3_b_v23_$runId"
        New-IsolatedDb $emptyDb; New-IsolatedDb $v22Db; New-IsolatedDb $v23Db
        $env:M1_VERIFY = 'true'
        $env:M1_EMPTY_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$emptyDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        $env:M1_V22_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$v22Db`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        $env:M1_V23_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$v23Db`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        $env:M1_DB_USER = 'assistant'
        $env:M1_DB_PASS = $secret.mysqlPassword
        Write-Output "=== M3 Stage 1: M1AcceptanceVerificationTest (B1,B2,B4,B5-8stages,B6,B7-1000,B8-V22vsV23) ==="
        & $maven -o -s $settings -f (Join-Path $project 'backend\pom.xml') -B -ntp test "-Dtest=M1AcceptanceVerificationTest" | Tee-Object -FilePath (Join-Path $evidenceDir 'stage1-b-group.log')
        if ($LASTEXITCODE -ne 0) { throw "Stage 1 M1AcceptanceVerificationTest failed" }
    }

    if (!$SkipCrashFairness) {
        $crashDb = "m3_crash_$runId"
        $fairDb = "m3_fair_$runId"
        New-IsolatedDb $crashDb; New-IsolatedDb $fairDb
        $env:M3_VERIFY = 'true'
        $env:M3_CRASH_DB_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$crashDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        $env:M3_FAIRNESS_DB_URL = "jdbc:mysql://127.0.0.1:$MysqlPort/$fairDb`?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&socketTimeout=5000"
        Write-Output "=== M3 Stage 2: M3ContentionAndCrashRecoveryTest (B5 real JVM halt(137) + B7 3-round fairness) ==="
        & $maven -o -s $settings -f (Join-Path $project 'backend\pom.xml') -B -ntp test "-Dtest=M3ContentionAndCrashRecoveryTest" | Tee-Object -FilePath (Join-Path $evidenceDir 'stage2-crash-fairness.log')
        if ($LASTEXITCODE -ne 0) { throw "Stage 2 M3ContentionAndCrashRecoveryTest failed" }
    }

    if (!$SkipMixedBench) {
        New-IsolatedDb "m3_cal_$runId"
        $order = @('c0','c1','c2','c1','c2','c0','c2','c0','c1')
        for ($i = 0; $i -lt $order.Count; $i++) {
            New-IsolatedDb "m3_r$($i + 1)_$($order[$i])_$runId"
        }
        $env:M3_BENCH = 'true'
        Write-Output "=== M3 Stage 3: M3MixedTrafficBenchmarkTest (Calibration + Formal 9-Round C0/C1/C2) ==="
        & $maven -o -s $settings -f (Join-Path $project 'backend\pom.xml') -B -ntp test "-Dtest=M3MixedTrafficBenchmarkTest" | Tee-Object -FilePath (Join-Path $evidenceDir 'stage3-mixed-bench.log')
        if ($LASTEXITCODE -ne 0) { throw "Stage 3 M3MixedTrafficBenchmarkTest failed" }
    }

    Write-Output "M3_ALL_STAGES_SUCCEEDED runId=$runId evidenceDir=$evidenceDir"
}
finally {
    foreach ($name in @('broker', 'namesrv')) {
        if (Test-OwnedProcess $owned[$name]) {
            Stop-Process -Id $owned[$name].Process.Id -Force -ErrorAction SilentlyContinue
            Write-Output "Stopped owned $name (pid=$($owned[$name].Process.Id))"
        }
    }
    if (Test-OwnedProcess $owned['redis']) {
        @("AUTH $($secret.redisPassword)", 'SHUTDOWN NOSAVE') | & (Join-Path $RedisHome 'redis-cli.exe') -p $RedisPort | Out-Null
        Wait-Process -Id $owned['redis'].Process.Id -Timeout 15 -ErrorAction SilentlyContinue
        Write-Output "Stopped owned redis (pid=$($owned['redis'].Process.Id))"
    }
    if (Test-OwnedProcess $owned['mysql']) {
        & (Join-Path $MysqlHome 'bin\mysqladmin.exe') "--defaults-extra-file=$rootCnf" shutdown | Out-Null
        Wait-Process -Id $owned['mysql'].Process.Id -Timeout 15 -ErrorAction SilentlyContinue
        Write-Output "Stopped owned mysql (pid=$($owned['mysql'].Process.Id))"
    }
    if (!$KeepRuntime -and (Test-Path -LiteralPath $runtimeDir)) {
        Start-Sleep -Milliseconds 500
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $runtimeDir
    }
}
