$ErrorActionPreference = 'Stop'
$backend = Split-Path $PSScriptRoot -Parent
$container = 'eeum-album-test-' + [guid]::NewGuid().ToString('N').Substring(0, 10)
$password = [guid]::NewGuid().ToString('N')
$names = @('SPRING_CONFIG_NAME', 'SPRING_DATASOURCE_USERNAME', 'SPRING_DATASOURCE_PASSWORD',
    'SPRING_DATASOURCE_URL', 'EEUM_ALBUM_SYNC_TEST', 'EEUM_VARIANT')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name) }
$started = $false

try {
    docker run --rm -d --name $container -p '127.0.0.1::3306' -e "MYSQL_ROOT_PASSWORD=$password" -e 'MYSQL_ROOT_HOST=%' -e 'MYSQL_DATABASE=eeum_album_test' mysql:8.4
    if ($LASTEXITCODE -ne 0) { throw 'Could not start temporary MySQL.' }
    $started = $true

    $binding = docker port $container 3306/tcp
    if ($LASTEXITCODE -ne 0 -or $binding -notmatch '^127\.0\.0\.1:\d+$') { throw 'Expected a loopback-only binding.' }
    $ready = $false
    for ($i = 0; $i -lt 120; $i++) {
        $null = docker exec -e "MYSQL_PWD=$password" $container mysql -h 127.0.0.1 -uroot -Nse 'SELECT 1' eeum_album_test 2>&1
        if ($LASTEXITCODE -eq 0) { $ready = $true; break }
        Start-Sleep -Milliseconds 500
    }
    if (!$ready) { throw 'Temporary MySQL did not become ready.' }

    $env:SPRING_CONFIG_NAME = 'album-sync-test'
    $env:SPRING_DATASOURCE_USERNAME = 'root'
    $env:SPRING_DATASOURCE_PASSWORD = $password
    $env:SPRING_DATASOURCE_URL = "jdbc:mysql://$binding/eeum_album_test?allowPublicKeyRetrieval=true&sslMode=DISABLED"
    $env:EEUM_ALBUM_SYNC_TEST = 'true'
    if ($env:EEUM_VARIANT -ne 'before') { $env:EEUM_VARIANT = 'after' }
    & "$backend/gradlew.bat" --no-daemon --max-workers=2 -p $backend test --rerun-tasks --tests '*AlbumSyncOrderingTest'
    if ($LASTEXITCODE -ne 0) { throw 'Album sync tests failed.' }
} finally {
    if ($started) { docker stop -t 3 $container | Out-Null }
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name]) }
}
