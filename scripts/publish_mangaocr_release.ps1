<#
.SYNOPSIS
    Publish official mangaOCR v1.0.0 Release binary assets to GitHub so that
    https://github.com/capwhite9-a11y/mangaOCR/releases/download/v1.0.0/manifest.json
    resolves with HTTP 200 (instead of Release body user-attachments).

.NOTES
    DO NOT run without explicit owner confirmation.
    Requires GitHub CLI (`gh`) authenticated as `capwhite9-a11y`.
#>
param(
    [string]$Repo = "capwhite9-a11y/mangaOCR",
    [string]$Tag = "v1.0.0",
    [string]$AssetsDir = "C:\Users\zhi\.gemini\antigravity\brain\d460cc76-77dd-4cf8-ad8b-1a8b48a68ad4\scratch\mangaocr_v1.0.0_release"
)

$required = @(
    "mangaocr-release.aar",
    "ort-comic-arm64.aar",
    "manifest.json",
    "comic-jp-zh-v5.zip",
    "comic-ko-v5.zip"
)

foreach ($f in $required) {
    $full = Join-Path $AssetsDir $f
    if (-not (Test-Path $full)) {
        throw "Missing required release asset: $full"
    }
}

Write-Host "Uploading official release assets to $Repo ($Tag)..."
$paths = $required | ForEach-Object { Join-Path $AssetsDir $_ }
& gh release upload $Tag @paths --repo $Repo --clobber
if ($LASTEXITCODE -ne 0) {
    throw "gh release upload failed with exit code $LASTEXITCODE"
}
Write-Host "Done. Verify: https://github.com/$Repo/releases/download/$Tag/manifest.json"
