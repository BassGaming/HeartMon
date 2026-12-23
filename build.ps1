# Builds everything into dist\. Uses the tools in .toolchain, or JAVA_HOME and android\local.properties if you have your own.
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$oldJava, $oldGradle = $env:JAVA_HOME, $env:GRADLE_USER_HOME
if (Test-Path "$root\.toolchain\jdk") { $env:JAVA_HOME = "$root\.toolchain\jdk"; $env:GRADLE_USER_HOME = "$root\.toolchain\gradle-home" }
New-Item -ItemType Directory -Force "$root\dist" | Out-Null
try {
    & "$root\android\gradlew.bat" -p "$root\android" :phone:testDebugUnitTest :phone:assembleRelease :wear:assembleRelease
    if ($LASTEXITCODE) { throw 'Android build failed' }
} finally { $env:JAVA_HOME, $env:GRADLE_USER_HOME = $oldJava, $oldGradle }
Copy-Item "$root\android\phone\build\outputs\apk\release\phone-release.apk" "$root\dist\heartmon-phone.apk"
Copy-Item "$root\android\wear\build\outputs\apk\release\wear-release.apk" "$root\dist\heartmon-watch.apk"
if (Get-Process HeartMon -ErrorAction SilentlyContinue) { Write-Warning 'PC overlay not updated: exit it from the tray, then run build.ps1 again.'; return }
dotnet publish "$root\pc" -c Release -o "$root\dist\pc" --nologo -v q -p:DebugType=none
if ($LASTEXITCODE) { throw 'PC build failed' }
$test = Start-Process "$root\dist\pc\HeartMon.exe" '--selftest' -Wait -PassThru
if ($test.ExitCode) { throw 'PC self-test failed' }
