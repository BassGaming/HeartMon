# Publishes a version that the phone and watch apps then offer as an update: .\release.ps1 1.2
param([Parameter(Mandatory)][ValidatePattern('^\d+(\.\d+)+$')][string]$Version)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$file = "$PSScriptRoot\android\gradle.properties"
$text = Get-Content $file -Raw
$code = [int][regex]::Match($text, 'heartmon\.code=(\d+)').Groups[1].Value
if ($text -notmatch "heartmon\.name=$([regex]::Escape($Version))\s") {
    $code++
    $text = $text -replace 'heartmon\.code=\d+', "heartmon.code=$code" -replace 'heartmon\.name=\S+', "heartmon.name=$Version"
    Set-Content $file $text -NoNewline
}
.\build.ps1
Set-Content dist\version.txt "$code $Version"
git add -A; if ($LASTEXITCODE) { throw 'git add failed' }
git diff --cached --quiet
if ($LASTEXITCODE) { git commit -m "Release $Version"; if ($LASTEXITCODE) { throw 'Commit failed' } }
git push origin HEAD; if ($LASTEXITCODE) { throw 'Push failed' }
gh release create "v$Version" dist\heartmon-phone.apk dist\heartmon-watch.apk dist\version.txt --target (git rev-parse HEAD) --title "HeartMon $Version" --generate-notes
if ($LASTEXITCODE) { throw 'Release failed' }
