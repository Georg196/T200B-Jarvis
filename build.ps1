$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

$sdk = Join-Path $root 'sdk'
if (-not (Test-Path (Join-Path $sdk 'build-tools'))) {
    $candidates = @('C:\QuestDeck\sdk')
    foreach ($desk in (Get-ChildItem "$env:USERPROFILE\Desktop" -Directory -ErrorAction SilentlyContinue)) {
        $candidates += (Join-Path $desk.FullName 'android-sdk')
    }
    $found = $null
    foreach ($c in $candidates) {
        if (Test-Path (Join-Path $c 'build-tools')) { $found = (Resolve-Path $c).Path; break }
    }
    if (-not $found) { throw 'Android SDK not found' }
    New-Item -ItemType Junction -Path $sdk -Target $found | Out-Null
}
$bt = Join-Path $sdk 'build-tools\34.0.0'
if (-not (Test-Path $bt)) { $bt = (Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object Name | Select-Object -Last 1).FullName }
$androidJar = Join-Path $sdk 'platforms\android-34\android.jar'
if (-not (Test-Path $androidJar)) { $androidJar = (Get-ChildItem (Join-Path $sdk 'platforms') -Directory | Sort-Object Name | Select-Object -Last 1 | ForEach-Object { Join-Path $_.FullName 'android.jar' }) }
if (-not (Test-Path $androidJar)) { throw "android.jar not found" }
$lambdaStub = Join-Path $bt 'core-lambda-stubs.jar'

$jdk = $env:JAVA_HOME
if (-not $jdk -or -not (Test-Path (Join-Path $jdk 'bin\javac.exe'))) {
    $jdk = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot'
}
$javac = Join-Path $jdk 'bin\javac.exe'
$keytool = Join-Path $jdk 'bin\keytool.exe'
$jar = Join-Path $jdk 'bin\jar.exe'

Write-Host "SDK: $sdk"
Write-Host "JDK: $jdk"

foreach ($d in 'out', 'dist') {
    if (Test-Path $d) { Remove-Item $d -Recurse -Force }
}
New-Item -ItemType Directory -Force -Path 'out\gen', 'out\classes', 'out\dex', 'dist' | Out-Null

& (Join-Path $bt 'aapt2.exe') compile --dir 'app\res' -o 'out\res.zip'
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

& (Join-Path $bt 'aapt2.exe') link -o 'out\base.apk' -I $androidJar --manifest 'app\AndroidManifest.xml' `
    --java 'out\gen' 'out\res.zip' --min-sdk-version 29 --target-sdk-version 34 --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

$sources = @()
$sources += (Get-ChildItem 'app\src' -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$sources += (Get-ChildItem 'out\gen' -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& $javac -nowarn -Xlint:-options -source 8 -target 8 -bootclasspath "$androidJar;$lambdaStub" -classpath $androidJar `
    -encoding UTF-8 -d 'out\classes' $sources
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

$classes = Get-ChildItem 'out\classes' -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& (Join-Path $bt 'd8.bat') --release --min-api 29 --lib $androidJar --output 'out\dex' $classes
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

& $jar -u -M -f 'out\base.apk' -C 'out\dex' 'classes.dex'
if ($LASTEXITCODE -ne 0) { throw 'jar update failed' }

if (Test-Path 'app\assets') {
    $stage = 'out\stage'
    New-Item -ItemType Directory -Force -Path "$stage\assets" | Out-Null
    Copy-Item 'app\assets\*' "$stage\assets" -Force -ErrorAction SilentlyContinue
    if (Get-ChildItem "$stage\assets" -ErrorAction SilentlyContinue) {
        & $jar -u -f 'out\base.apk' -C $stage '.'
    }
}

& (Join-Path $bt 'zipalign.exe') -f -p 4 'out\base.apk' 'out\aligned.apk'
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

$keystore = Join-Path $root 't200bjarvis.keystore'
if (-not (Test-Path $keystore)) {
    & $keytool -genkeypair -keystore $keystore -alias t200bjarvis -keyalg RSA -keysize 2048 -validity 20000 `
        -storepass t200bjarvis -keypass t200bjarvis -dname 'CN=T200BJarvis' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'keytool failed' }
}

& (Join-Path $bt 'apksigner.bat') sign --ks $keystore --ks-pass 'pass:t200bjarvis' --key-pass 'pass:t200bjarvis' `
    --out 'dist\T200BJarvis.apk' 'out\aligned.apk'
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }

& (Join-Path $bt 'apksigner.bat') verify 'dist\T200BJarvis.apk'
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }

$size = (Get-Item 'dist\T200BJarvis.apk').Length
Write-Host ("Built dist\T200BJarvis.apk ({0:N0} bytes)" -f $size)
