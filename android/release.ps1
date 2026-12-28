# Builds the app and signs it with the release key, ready to publish: ..\Everythose.apk
# The key is not in this repository. Its folder also holds the proof ("lineage") that the release
# key replaces the test key used up to v0.4.0, so those versions can update without uninstalling.
param([string]$Keys = "$HOME\Everythose-signing")
$ErrorActionPreference = 'Stop'

if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr' }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$apksigner = Get-ChildItem "$sdk\build-tools\*\lib\apksigner.jar" |
    Sort-Object { [version]($_.Directory.Parent.Name -replace '-.*') } | Select-Object -Last 1 -ExpandProperty FullName
$java = "$env:JAVA_HOME\bin\java.exe"
foreach ($f in 'everythose-release.jks', 'password.txt', 'lineage.bin', 'old-test-key.keystore', 'old-test-key-password.txt') {
    if (-not (Test-Path "$Keys\$f")) { throw "Missing $Keys\$f - restore the signing folder from your backup." }
}

& "$PSScriptRoot\gradlew.bat" -p $PSScriptRoot assembleRelease --console=plain -q
if ($LASTEXITCODE) { throw 'Build failed' }

$out = Join-Path (Split-Path $PSScriptRoot) 'Everythose.apk'
& $java -jar $apksigner sign --out $out --v4-signing-enabled false --rotation-min-sdk-version 28 `
    --lineage "$Keys\lineage.bin" `
    --ks "$Keys\old-test-key.keystore" --ks-key-alias androiddebugkey --ks-pass "file:$Keys\old-test-key-password.txt" `
    --next-signer --ks "$Keys\everythose-release.jks" --ks-key-alias everythose --ks-pass "file:$Keys\password.txt" `
    "$PSScriptRoot\app\build\outputs\apk\release\app-release.apk"
if ($LASTEXITCODE) { throw 'Signing failed' }

$certs = & $java -jar $apksigner verify --min-sdk-version 30 --print-certs $out
if ($LASTEXITCODE -or -not ($certs -match 'CN=Everythose')) { throw 'The APK is not signed with the release key' }
"Signed: $out ({0:N0} KB)" -f ((Get-Item $out).Length / 1KB)
