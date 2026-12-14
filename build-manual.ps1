#requires -Version 5.1
<#
.SYNOPSIS
  Build Hz120Switch without Gradle, using only Android SDK command line tools.

.DESCRIPTION
  Pipeline: aapt2 compile -> aapt2 link -> aidl -> javac -> d8 -> zipalign -> apksigner.
  Everything is resolved relative to this script (PSScriptRoot), so the project can be
  moved to another directory or machine without editing paths.

  SDK discovery order: -SdkPath, ANDROID_SDK_ROOT, ANDROID_HOME, local.properties,
  %LOCALAPPDATA%\Android\Sdk. The newest build-tools and platform are picked automatically.

  JDK discovery order: -JavaHome, JAVA_HOME, Android Studio JBR, javac on PATH.

.PARAMETER SdkPath
  Android SDK root.

.PARAMETER JavaHome
  JDK home containing bin\javac.exe.

.PARAMETER VersionCode
  Integer version code written into the manifest.

.PARAMETER VersionName
  Version string written into the manifest.

.PARAMETER MinSdk
  minSdkVersion for the built APK.

.PARAMETER TargetSdk
  targetSdkVersion for the built APK.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\build-manual.ps1

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\build-manual.ps1 -VersionCode 2 -VersionName 1.1
#>
param(
    [string]$SdkPath = '',
    [string]$JavaHome = '',
    [int]$VersionCode = 6,
    [string]$VersionName = '1.3.2',
    [int]$MinSdk = 26,
    [int]$TargetSdk = 37
)

$ErrorActionPreference = 'Stop'
$project = $PSScriptRoot

# ---------------------------------------------------------------- discovery

function Resolve-Sdk {
    param([string]$Explicit)

    $candidates = New-Object System.Collections.Generic.List[string]
    if ($Explicit) { $candidates.Add($Explicit) }
    if ($env:ANDROID_SDK_ROOT) { $candidates.Add($env:ANDROID_SDK_ROOT) }
    if ($env:ANDROID_HOME) { $candidates.Add($env:ANDROID_HOME) }

    $localProperties = Join-Path $project 'local.properties'
    if (Test-Path $localProperties) {
        $line = Get-Content $localProperties |
            Where-Object { $_ -match '^\s*sdk\.dir\s*=' } |
            Select-Object -First 1
        if ($line) {
            $value = ($line -split '=', 2)[1].Trim()
            $value = $value.Replace('\\', '\').Replace('\:', ':')
            $candidates.Add($value)
        }
    }

    $candidates.Add((Join-Path $env:LOCALAPPDATA 'Android\Sdk'))
    $candidates.Add((Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk'))

    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'build-tools'))) {
            return (Resolve-Path $candidate).Path
        }
    }
    throw 'Android SDK not found. Pass -SdkPath or set ANDROID_HOME / ANDROID_SDK_ROOT.'
}

function Resolve-JavaHome {
    param([string]$Explicit)

    $candidates = New-Object System.Collections.Generic.List[string]
    if ($Explicit) { $candidates.Add($Explicit) }
    if ($env:JAVA_HOME) { $candidates.Add($env:JAVA_HOME) }
    $candidates.Add((Join-Path $env:ProgramFiles 'Android\Android Studio\jbr'))
    $candidates.Add((Join-Path $env:LOCALAPPDATA 'Programs\Android Studio\jbr'))
    $candidates.Add((Join-Path $env:LOCALAPPDATA 'JetBrains\Toolbox\apps\AndroidStudio\ch-0\jbr'))

    $javac = Get-Command javac -ErrorAction SilentlyContinue
    if ($javac) {
        $candidates.Add((Split-Path (Split-Path $javac.Source -Parent) -Parent))
    }

    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'bin\javac.exe'))) {
            return (Resolve-Path $candidate).Path
        }
    }
    throw 'JDK not found. Pass -JavaHome or set JAVA_HOME.'
}

function Get-NewestBuildTools {
    param([string]$Sdk)

    $dirs = Get-ChildItem (Join-Path $Sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName 'aapt2.exe') }
    if (-not $dirs) { throw 'No build-tools directory with aapt2.exe found.' }

    $sorted = $dirs | Sort-Object -Descending -Property @{
        Expression = { try { [version]$_.Name } catch { [version]'0.0' } }
    }
    return $sorted[0].FullName
}

function Get-NewestPlatform {
    param([string]$Sdk)

    $dirs = Get-ChildItem (Join-Path $Sdk 'platforms') -Directory -ErrorAction SilentlyContinue |
        Where-Object {
            (Test-Path (Join-Path $_.FullName 'android.jar')) -and
            (Test-Path (Join-Path $_.FullName 'framework.aidl'))
        }
    if (-not $dirs) { throw 'No platform with android.jar + framework.aidl found.' }

    $sorted = $dirs | Sort-Object -Descending -Property @{
        Expression = { if ($_.Name -match 'android-(\d+)') { [int]$Matches[1] } else { 0 } }
    }, @{
        Expression = { $_.Name }
    }
    return $sorted[0].FullName
}

$sdk = Resolve-Sdk $SdkPath
$javaHomeResolved = Resolve-JavaHome $JavaHome
$buildTools = Get-NewestBuildTools $sdk
$platform = Get-NewestPlatform $sdk
$androidJar = Join-Path $platform 'android.jar'
$frameworkAidl = Join-Path $platform 'framework.aidl'

Write-Host ("SDK      : {0}" -f $sdk)
Write-Host ("platform : {0}" -f (Split-Path $platform -Leaf))
Write-Host ("tools    : {0}" -f (Split-Path $buildTools -Leaf))
Write-Host ("JDK      : {0}" -f $javaHomeResolved)

$env:JAVA_HOME = $javaHomeResolved
$env:PATH = (Join-Path $javaHomeResolved 'bin') + ';' + $env:PATH

# ---------------------------------------------------------------- dependencies

# Shizuku AARs are downloaded on first build and kept in .\libs (git-ignored).
$libsDir = Join-Path $project 'libs'
$aarSources = @{
    'shizuku-api'      = 'https://repo1.maven.org/maven2/dev/rikka/shizuku/api/13.1.5/api-13.1.5.aar'
    'shizuku-provider' = 'https://repo1.maven.org/maven2/dev/rikka/shizuku/provider/13.1.5/provider-13.1.5.aar'
    'shizuku-aidl'     = 'https://repo1.maven.org/maven2/dev/rikka/shizuku/aidl/13.1.5/aidl-13.1.5.aar'
    'shizuku-shared'   = 'https://repo1.maven.org/maven2/dev/rikka/shizuku/shared/13.1.5/shared-13.1.5.aar'
}
foreach ($name in $aarSources.Keys) {
    $jar = Join-Path $libsDir "$name\classes.jar"
    if (Test-Path $jar) { continue }
    $aar = Join-Path $libsDir "$name.aar"
    New-Item -ItemType Directory -Force -Path $libsDir | Out-Null
    Write-Host ("download : {0}" -f $name)
    Invoke-WebRequest -Uri $aarSources[$name] -OutFile $aar -UseBasicParsing
    Expand-Archive -Path $aar -DestinationPath (Join-Path $libsDir $name) -Force
}
$annotationJar = Join-Path $libsDir 'annotation.jar'
if (-not (Test-Path $annotationJar)) {
    Invoke-WebRequest -Uri 'https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.9.1/annotation-1.9.1.jar' -OutFile $annotationJar -UseBasicParsing
}

$apiJar = Join-Path $libsDir 'shizuku-api\classes.jar'
$aidlJar = Join-Path $libsDir 'shizuku-aidl\classes.jar'
$sharedJar = Join-Path $libsDir 'shizuku-shared\classes.jar'
$providerJar = Join-Path $libsDir 'shizuku-provider\classes.jar'

# ---------------------------------------------------------------- workspace

$main = Join-Path $project 'app\src\main'
$out = Join-Path $project 'build-manual'

if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Path $out | Out-Null
New-Item -ItemType Directory -Path (Join-Path $out 'classes') | Out-Null
New-Item -ItemType Directory -Path (Join-Path $out 'dex') | Out-Null
New-Item -ItemType Directory -Path (Join-Path $out 'gen') | Out-Null

# aapt2 needs the package attribute; AGP projects must not have it, so inject it
# into a temporary copy of the manifest.
$manifest = [System.IO.File]::ReadAllText((Join-Path $main 'AndroidManifest.xml'),
    (New-Object System.Text.UTF8Encoding($false)))
$manifest = $manifest -replace '<manifest ', '<manifest package="com.dsh.hz120" '
$manifestPath = Join-Path $out 'AndroidManifest.xml'
[System.IO.File]::WriteAllText($manifestPath, $manifest, (New-Object System.Text.UTF8Encoding($false)))

# ---------------------------------------------------------------- build

Write-Host '[1/8] aapt2 compile'
$resDir = Join-Path $main 'res'
$resZip = Join-Path $out 'res.zip'
if (Test-Path $resDir) {
    & (Join-Path $buildTools 'aapt2.exe') compile --dir $resDir -o $resZip
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }
}

Write-Host '[2/8] aapt2 link'
$baseApk = Join-Path $out 'base.apk'
$aapt2Args = @(
    'link',
    '-o', $baseApk,
    '-I', $androidJar,
    '--manifest', $manifestPath,
    '--min-sdk-version', "$MinSdk",
    '--target-sdk-version', "$TargetSdk",
    '--version-code', "$VersionCode",
    '--version-name', $VersionName,
    '--auto-add-overlay',
    '--java', (Join-Path $out 'gen')
)
if (Test-Path $resZip) {
    $aapt2Args += @('-R', $resZip)
}
& (Join-Path $buildTools 'aapt2.exe') @aapt2Args
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Write-Host '[3/8] aidl'
$aidlFile = Join-Path $main 'aidl\com\dsh\hz120\IUserService.aidl'
$aidlArgs = @(
    "-p$frameworkAidl",
    "-I$(Join-Path $main 'aidl')",
    "-o$(Join-Path $out 'gen')",
    $aidlFile
)
& (Join-Path $buildTools 'aidl.exe') @aidlArgs
if ($LASTEXITCODE -ne 0) { throw 'aidl failed' }

Write-Host '[4/8] javac'
$classpath = @($androidJar, $apiJar, $aidlJar, $sharedJar, $providerJar, $annotationJar) -join ';'
$sources = @(
    Get-ChildItem (Join-Path $main 'java') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
)
$sources += @(Get-ChildItem (Join-Path $out 'gen') -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$javacArgs = @('-encoding', 'UTF-8', '--release', '17', '-classpath', $classpath,
    '-d', (Join-Path $out 'classes')) + $sources
& (Join-Path $javaHomeResolved 'bin\javac.exe') @javacArgs
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Write-Host '[5/8] d8'
$classFiles = @(Get-ChildItem (Join-Path $out 'classes') -Recurse -Filter *.class | ForEach-Object { $_.FullName })
$d8Args = @('--lib', $androidJar, '--min-api', "$MinSdk", '--output', (Join-Path $out 'dex'))
if (Test-Path $annotationJar) { $d8Args += @('--classpath', $annotationJar) }
$d8Args += $classFiles
$d8Args += @($apiJar, $aidlJar, $sharedJar, $providerJar)
& (Join-Path $buildTools 'd8.bat') @d8Args
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '[6/8] package dex into apk'
Add-Type -AssemblyName System.IO.Compression.FileSystem
Add-Type -AssemblyName System.IO.Compression
$unsigned = Join-Path $out 'unsigned.apk'
Copy-Item $baseApk $unsigned
$zip = [System.IO.Compression.ZipFile]::Open($unsigned, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip,
        (Join-Path $out 'dex\classes.dex'),
        'classes.dex',
        [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
}
finally {
    $zip.Dispose()
}

Write-Host '[7/8] zipalign'
$aligned = Join-Path $out 'aligned.apk'
& (Join-Path $buildTools 'zipalign.exe') -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

Write-Host '[8/8] sign'
$keystore = Join-Path $project 'debug.keystore'
if (-not (Test-Path $keystore)) {
    & (Join-Path $javaHomeResolved 'bin\keytool.exe') -genkeypair -v `
        -keystore $keystore `
        -storepass android -alias androiddebugkey -keypass android `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname 'CN=Android Debug,O=Android,C=US'
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}

$signed = Join-Path $out 'Hz120Switch.apk'
& (Join-Path $buildTools 'apksigner.bat') sign `
    --ks $keystore --ks-pass pass:android --key-pass pass:android `
    --out $signed $aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner sign failed' }

& (Join-Path $buildTools 'apksigner.bat') verify $signed
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }

$item = Get-Item $signed
$hash = (Get-FileHash $signed -Algorithm SHA256).Hash
Write-Host ''
Write-Host ("OK  {0}" -f $item.FullName) -ForegroundColor Green
Write-Host ("    {0:N0} bytes  version {1} ({2})" -f $item.Length, $VersionName, $VersionCode)
Write-Host ("    sha256 {0}" -f $hash)
