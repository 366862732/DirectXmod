param(
    [string]$SourceDir = (Join-Path $PSScriptRoot '1.7-Beta'),
    [string]$SiteRoot = $PSScriptRoot,
    [string]$BaseUrl = 'https://366862732.github.io/DirectXmod'
)

$ErrorActionPreference = 'Stop'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$mavenRoot = Join-Path $SiteRoot 'maven'
$dataDir = Join-Path $SiteRoot 'data'

# Only generated files are replaced here. index.html and assets/ are left untouched
# so the GitHub Pages UI can be edited freely.
if (Test-Path $mavenRoot) {
    Remove-Item -Recurse -Force $mavenRoot
}
New-Item -ItemType Directory -Force -Path $mavenRoot, $dataDir | Out-Null

function Write-TextFile([string]$Path, [string]$Text) {
    $parent = Split-Path -Parent $Path
    if ($parent) {
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
    }
    [System.IO.File]::WriteAllText($Path, $Text, $utf8NoBom)
}

function Write-Checksums([string]$Path) {
    foreach ($algo in @('MD5', 'SHA1', 'SHA256', 'SHA512')) {
        $ext = $algo.ToLowerInvariant()
        $hash = (Get-FileHash -Algorithm $algo -Path $Path).Hash.ToLowerInvariant()
        $sidecar = "$Path.$ext"
        [System.IO.File]::WriteAllText($sidecar, $hash, $utf8NoBom)
    }
}

$stemRegex = [regex]'^DirectXmod-(?<mod>.+)-(?<game>[0-9]+(?:\.[0-9]+)*(?:~[0-9.]+)?)(?:-(?<variant>perf|glcompat))?(?<src>-sources)?\.jar$'
$entries = @{}

foreach ($file in Get-ChildItem -Path $SourceDir -File -Filter '*.jar') {
    $m = $stemRegex.Match($file.Name)
    if (-not $m.Success) {
        Write-Warning "Skipping unrecognized artifact: $($file.Name)"
        continue
    }

    $modVersion = $m.Groups['mod'].Value
    $gameToken = $m.Groups['game'].Value
    $gameVersions = @($gameToken -split '~')
    $primaryGame = $gameVersions[0]
    $variant = if ($m.Groups['variant'].Success) { $m.Groups['variant'].Value } else { $null }
    $isSources = $m.Groups['src'].Success
    $key = "$modVersion|$gameToken|$variant"

    if (-not $entries.ContainsKey($key)) {
        if ($primaryGame.StartsWith('1.21')) {
            $groupId = 'com.xgdt'
            $artifactId = if ($variant) { "gl4dx11-$variant" } else { 'gl4dx11' }
        } else {
            $groupId = 'com.dx12'
            $artifactId = if ($variant) { "gl4dx12-$variant" } else { 'gl4dx12' }
        }
        $entries[$key] = [ordered]@{
            modVersion     = $modVersion
            gameToken      = $gameToken
            gameVersions   = $gameVersions
            variant        = $variant
            mavenVersion   = "$modVersion+$primaryGame"
            groupId        = $groupId
            artifactId     = $artifactId
            jarSource      = $null
            jarSourceFile  = $null
            sourcesSource  = $null
            sourcesSourceFile = $null
        }
    }

    if ($isSources) {
        $entries[$key].sourcesSource = $file.FullName
        $entries[$key].sourcesSourceFile = $file
    } else {
        $entries[$key].jarSource = $file.FullName
        $entries[$key].jarSourceFile = $file
    }
}

if ($entries.Count -eq 0) {
    throw "No DirectXmod jar artifacts found in $SourceDir"
}

$releases = New-Object System.Collections.Generic.List[object]
$artifactGroups = @{}

foreach ($entry in $entries.Values) {
    if (-not $entry.jarSource) {
        Write-Warning "Skipping $($entry.gameToken): missing main jar"
        continue
    }

    $groupPath = $entry.groupId -replace '\.', '/'
    $artifactDir = Join-Path $mavenRoot (Join-Path $groupPath $entry.artifactId)
    $versionDir = Join-Path $artifactDir $entry.mavenVersion
    New-Item -ItemType Directory -Force -Path $versionDir | Out-Null

    $jarName = "$($entry.artifactId)-$($entry.mavenVersion).jar"
    $sourcesName = "$($entry.artifactId)-$($entry.mavenVersion)-sources.jar"
    $pomName = "$($entry.artifactId)-$($entry.mavenVersion).pom"
    $jarTarget = Join-Path $versionDir $jarName
    $sourcesTarget = Join-Path $versionDir $sourcesName
    $pomTarget = Join-Path $versionDir $pomName

    Copy-Item -LiteralPath $entry.jarSource -Destination $jarTarget -Force
    Write-Checksums $jarTarget

    $sourcesRel = $null
    $sourcesSize = $null
    if ($entry.sourcesSource) {
        Copy-Item -LiteralPath $entry.sourcesSource -Destination $sourcesTarget -Force
        Write-Checksums $sourcesTarget
        $sourcesRel = $sourcesTarget.Substring($SiteRoot.Length).TrimStart('\', '/') -replace '\\', '/'
        $sourcesSize = (Get-Item -LiteralPath $sourcesTarget).Length
    }

    $gameLabel = $entry.gameVersions -join ' / '
    $variantLabel = if ($entry.variant) { " ($($entry.variant) layer)" } else { '' }
    $pom = @"
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$($entry.groupId)</groupId>
  <artifactId>$($entry.artifactId)</artifactId>
  <version>$($entry.mavenVersion)</version>
  <packaging>jar</packaging>
  <name>DirectXmod</name>
  <description>DirectXmod for Minecraft $gameLabel$variantLabel</description>
</project>
"@
    Write-TextFile $pomTarget $pom
    Write-Checksums $pomTarget

    $artifactKey = "$($entry.groupId):$($entry.artifactId)"
    if (-not $artifactGroups.ContainsKey($artifactKey)) {
        $artifactGroups[$artifactKey] = [ordered]@{
            groupId    = $entry.groupId
            artifactId = $entry.artifactId
            dir        = $artifactDir
            versions   = New-Object System.Collections.Generic.List[string]
        }
    }
    $artifactGroups[$artifactKey].versions.Add($entry.mavenVersion)

    $jarRel = $jarTarget.Substring($SiteRoot.Length).TrimStart('\', '/') -replace '\\', '/'
    $mavenJarUrl = "$BaseUrl/maven/$groupPath/$($entry.artifactId)/$($entry.mavenVersion)/$jarName"
    # Public download links point at the source folder next to the site.
    $sourceFolderName = Split-Path -Leaf $SourceDir
    $rawDownloadUrl = "$BaseUrl/$sourceFolderName/$($entry.jarSourceFile.Name)"

    $releases.Add([ordered]@{
        version       = $entry.mavenVersion
        modVersion    = $entry.modVersion
        gameVersions  = $entry.gameVersions
        variant       = $entry.variant
        groupId       = $entry.groupId
        artifactId    = $entry.artifactId
        maven         = [ordered]@{
            groupId    = $entry.groupId
            artifactId = $entry.artifactId
            version    = $entry.mavenVersion
            jarUrl     = $mavenJarUrl
        }
        jar           = [ordered]@{
            fileName = $entry.jarSourceFile.Name
            path     = "$sourceFolderName/$($entry.jarSourceFile.Name)"
            url      = $rawDownloadUrl
            mavenPath = $jarRel
            size     = (Get-Item -LiteralPath $jarTarget).Length
            sha256   = (Get-FileHash -Algorithm SHA256 -Path $jarTarget).Hash.ToLowerInvariant()
        }
        sources       = if ($entry.sourcesSource) {
            $sourcesFile = Split-Path -Leaf $entry.sourcesSource
            [ordered]@{
                fileName = $sourcesFile
                path     = "$sourceFolderName/$sourcesFile"
                url      = "$BaseUrl/$sourceFolderName/$sourcesFile"
                mavenPath = $sourcesRel
                size     = $sourcesSize
                sha256   = (Get-FileHash -Algorithm SHA256 -Path $sourcesTarget).Hash.ToLowerInvariant()
            }
        } else { $null }
        pomUrl        = "$BaseUrl/maven/$groupPath/$($entry.artifactId)/$($entry.mavenVersion)/$pomName"
    })
}

$now = [DateTime]::UtcNow
$lastUpdated = $now.ToString('yyyyMMddHHmmss')

foreach ($group in $artifactGroups.Values) {
    $versions = @($group.versions | Sort-Object)
    $latest = $versions[-1]
    $versionXml = ($versions | ForEach-Object { "      <version>$_</version>" }) -join "`n"
    $metadata = @"
<?xml version="1.0" encoding="UTF-8"?>
<metadata>
  <groupId>$($group.groupId)</groupId>
  <artifactId>$($group.artifactId)</artifactId>
  <versioning>
    <latest>$latest</latest>
    <release>$latest</release>
    <versions>
$versionXml
    </versions>
    <lastUpdated>$lastUpdated</lastUpdated>
  </versioning>
</metadata>
"@
    $metaPath = Join-Path $group.dir 'maven-metadata.xml'
    Write-TextFile $metaPath $metadata
    Write-Checksums $metaPath
}

$releasesSorted = @($releases | Sort-Object { $_.version })
$manifest = [ordered]@{
    generatedAt = $now.ToString('o')
    repository  = [ordered]@{
        baseUrl    = "$BaseUrl/maven/"
        groupId    = 'com.dx12'
        artifactId = 'gl4dx12'
    }
    releases    = $releasesSorted
}
$json = $manifest | ConvertTo-Json -Depth 8
Write-TextFile (Join-Path $dataDir 'releases.json') ($json + "`n")

# Build the flat file index used by the Reposilite-style file browser.
# Site-internal paths are excluded so the browser focuses on published artifacts.
$siteInternalTopLevel = @(
    'assets', 'data', 'licenses', '.nojekyll',
    'index.html', 'GH-PAGES.md', 'THIRD-PARTY-NOTICES.md', 'rebuild-maven-repo.ps1'
)
$siteRootFull = [System.IO.Path]::GetFullPath($SiteRoot).TrimEnd('\', '/')
$repoFiles = New-Object System.Collections.Generic.List[object]

foreach ($file in Get-ChildItem -LiteralPath $SiteRoot -Recurse -File -Force) {
    $relative = $file.FullName.Substring($siteRootFull.Length).TrimStart('\', '/') -replace '\\', '/'
    $topLevel = ($relative -split '/')[0]
    if ($siteInternalTopLevel -contains $topLevel) {
        continue
    }
    $repoFiles.Add([ordered]@{
        path     = $relative
        name     = $file.Name
        size     = $file.Length
        modified = $file.LastWriteTimeUtc.ToString('o')
    })
}

$repositoryIndex = [ordered]@{
    generatedAt = $now.ToString('o')
    files       = @($repoFiles | Sort-Object { $_.path })
}
$repoJson = $repositoryIndex | ConvertTo-Json -Depth 5
Write-TextFile (Join-Path $dataDir 'repository.json') ($repoJson + "`n")

Write-Host "Maven repository rebuilt: $mavenRoot"
Write-Host "Release manifest: $(Join-Path $dataDir 'releases.json')"
Write-Host "Browser index: $(Join-Path $dataDir 'repository.json') ($($repoFiles.Count) files)"
Write-Host "Published versions: $(($releasesSorted | ForEach-Object { $_.version }) -join ', ')"
