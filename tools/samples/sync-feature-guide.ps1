param([switch]$Check)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$utf8 = [Text.UTF8Encoding]::new($false)

$providers = @(
    @{
        Id = 'postgresql'
        Title = 'PostgreSQL'
        DbName = 'PostgreSQL 16'
        Starter = 'cachedb-spring-boot-starter-postgres'
        AppPort = '8091'
        RedisPort = '56379'
        DbPort = '55432'
        JdbcUrl = 'jdbc:postgresql://127.0.0.1:55432/cachedb_sample'
        DbUser = 'cachedb'
        DriverEn = @"
    <dependency>
        <groupId>org.postgresql</groupId>
        <artifactId>postgresql</artifactId>
        <scope>runtime</scope>
    </dependency>
"@
        DriverTr = @"
    <dependency>
        <groupId>org.postgresql</groupId>
        <artifactId>postgresql</artifactId>
        <scope>runtime</scope>
    </dependency>
"@
    },
    @{
        Id = 'mssql'
        Title = 'SQL Server'
        DbName = 'SQL Server 2022'
        Starter = 'cachedb-spring-boot-starter-mssql'
        AppPort = '8092'
        RedisPort = '56380'
        DbPort = '14333'
        JdbcUrl = 'jdbc:sqlserver://127.0.0.1:14333;databaseName=cachedb_sample;encrypt=false;trustServerCertificate=true;loginTimeout=5'
        DbUser = 'sa'
        DriverEn = @"
    <dependency>
        <groupId>com.microsoft.sqlserver</groupId>
        <artifactId>mssql-jdbc</artifactId>
        <scope>runtime</scope>
    </dependency>
"@
        DriverTr = @"
    <dependency>
        <groupId>com.microsoft.sqlserver</groupId>
        <artifactId>mssql-jdbc</artifactId>
        <scope>runtime</scope>
    </dependency>
"@
    },
    @{
        Id = 'oracle'
        Title = 'Oracle Database'
        DbName = 'Oracle Database Free 23ai'
        Starter = 'cachedb-spring-boot-starter-oracle'
        AppPort = '8093'
        RedisPort = '56381'
        DbPort = '15212'
        JdbcUrl = 'jdbc:oracle:thin:@//127.0.0.1:15212/FREEPDB1'
        DbUser = 'cachedb'
        DriverEn = '    <!-- com.oracle.database.jdbc:ojdbc17 is included transitively by cachedb-spring-boot-starter-oracle -->'
        DriverTr = '    <!-- com.oracle.database.jdbc:ojdbc17 sürücüsü cachedb-spring-boot-starter-oracle ile geçişli gelir -->'
    }
)

foreach ($p in $providers) {
    $sampleDir = Join-Path $root "sample-cache-database-$($p.Id)"
    foreach ($lang in @('en', 'tr')) {
        $templatePath = Join-Path $PSScriptRoot "templates/readme.$lang.tmpl"
        $template = [IO.File]::ReadAllText($templatePath, $utf8).Replace("`r`n", "`n")
        $driver = $(if ($lang -eq 'en') { $p.DriverEn } else { $p.DriverTr }).Replace("`r`n", "`n").TrimEnd()
        $rendered = $template.
            Replace('{{PROVIDER_TITLE}}', $p.Title).
            Replace('{{PROVIDER_DB_NAME}}', $p.DbName).
            Replace('{{STARTER_ARTIFACT}}', $p.Starter).
            Replace('{{DRIVER_DEPENDENCY}}', $driver).
            Replace('{{APP_PORT}}', $p.AppPort).
            Replace('{{REDIS_PORT}}', $p.RedisPort).
            Replace('{{DB_PORT}}', $p.DbPort).
            Replace('{{JDBC_URL_DEFAULT}}', $p.JdbcUrl).
            Replace('{{DB_USER_DEFAULT}}', $p.DbUser).
            Replace('{{PROVIDER}}', $p.Id).
            TrimEnd() + "`n"

        $outName = if ($lang -eq 'en') { 'README.md' } else { 'README.tr.md' }
        $outPath = Join-Path $sampleDir $outName
        if ($Check) {
            if (-not (Test-Path -LiteralPath $outPath -PathType Leaf)) {
                throw "Missing sample README: $outPath"
            }
            $actual = [IO.File]::ReadAllText($outPath, $utf8).Replace("`r`n", "`n")
            if ($actual -cne $rendered) {
                throw "Sample README is out of sync with canonical template: $outPath"
            }
        } else {
            [IO.File]::WriteAllText($outPath, $rendered, $utf8)
        }
    }
}

Write-Host 'Synchronized clean EN/TR sample READMEs across PostgreSQL, SQL Server, and Oracle.'
