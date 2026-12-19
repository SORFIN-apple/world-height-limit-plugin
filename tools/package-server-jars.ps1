param(
    [switch] $SkipBuild,
    [switch] $IncludeMods,
    [ValidateRange(0, 2147483647)] [int] $BStatsPluginId = 34825
)

$ErrorActionPreference = 'Stop'
if ($SkipBuild -and $PSBoundParameters.ContainsKey('BStatsPluginId')) {
    throw 'Pass -BStatsPluginId without -SkipBuild so the ID is embedded in the JAR.'
}

$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$version = '2.0.2'
$modVersion = '2.0.0'
$release = Join-Path $repo "release-v$version"

if (-not $SkipBuild) {
    Push-Location $repo
    try {
        & (Join-Path $repo 'gradlew.bat') test build --no-daemon "-PbstatsPluginId=$BStatsPluginId"
        if ($LASTEXITCODE -ne 0) { throw 'Server plugin build/tests failed.' }
    } finally {
        Pop-Location
    }
}

$serverJar = Join-Path $repo "build/libs/WorldHeightLimit-v$version-Server-1.17-26.3.jar"
if (-not (Test-Path -LiteralPath $serverJar -PathType Leaf)) {
    throw "Missing server JAR: $serverJar"
}

New-Item -ItemType Directory -Force -Path $release | Out-Null
Get-ChildItem -LiteralPath $release -File -Filter '*.jar' | Remove-Item -Force
Copy-Item -LiteralPath $serverJar -Destination $release

if ($IncludeMods) {
    $modProjects = @(
        'fabric',
        'fabric-1.20.5-1.20.6',
        'fabric-1.20.0-1.20.4',
        'fabric-1.19.x',
        'neoforge',
        'neoforge-1.20.5-1.20.6',
        'neoforge-1.20.2-1.20.4'
    )

    foreach ($mod in $modProjects) {
        $project = Join-Path $repo $mod
        if (-not $SkipBuild) {
            Push-Location $project
            try {
                & (Join-Path $project 'gradlew.bat') build --no-daemon
                if ($LASTEXITCODE -ne 0) { throw "Mod build failed for $mod" }
            } finally {
                Pop-Location
            }
        }
        Get-ChildItem -LiteralPath (Join-Path $project 'build/libs') -File -Filter "WorldHeightLimit-v$modVersion-*.jar" |
            Where-Object { $_.Name -notlike '*-sources.jar' } |
            ForEach-Object { Copy-Item -LiteralPath $_.FullName -Destination $release }
    }
}

$jars = Get-ChildItem -LiteralPath $release -File -Filter '*.jar' | Sort-Object Name
$checksums = foreach ($jar in $jars) {
    $hash = (Get-FileHash -LiteralPath $jar.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $($jar.Name)"
}
[System.IO.File]::WriteAllText(
    (Join-Path $release 'SHA256SUMS.txt'),
    (($checksums -join "`n") + "`n"),
    [System.Text.UTF8Encoding]::new($false)
)

$jars | Select-Object Name, Length
