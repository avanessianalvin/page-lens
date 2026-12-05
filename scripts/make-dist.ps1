# Packs the files needed to run PageLens on another machine into dist\PageLens-<date>.zip.
# Run it after a build (scripts\make-dist.cmd, or: powershell -File scripts\make-dist.ps1).
# It never packs .env (secrets): copy that privately, or fill in .env.example on the other machine.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

# Explicit list: nothing else goes in, so secrets and local data can't slip in.
$files = @(
    'PageLens.bat',
    '.env.example',
    'scripts\pagelens-web.cmd',
    'scripts\pagelens-web.sh',
    'scripts\pagelens-mcp.cmd',
    'scripts\pagelens-mcp.sh',
    'scripts\db\create-schema.sql',
    'app-web\target\pagelens-web.jar',
    'app-mcp\target\pagelens-mcp.jar',
    'docs\SETUP.md',
    'docs\RUNBOOK.md'
)

$missing = $files | Where-Object { -not (Test-Path (Join-Path $root $_)) }
if ($missing) {
    Write-Host "Missing: $($missing -join ', ')"
    Write-Host 'Build first:  cd frontend && npm run build && cd .. && mvnw.cmd -DskipTests package'
    exit 1
}

# Warn (don't stop) if source changed after the jars were built: the zip would hold an old build.
$oldestJar = ($files -like '*.jar' | ForEach-Object { (Get-Item (Join-Path $root $_)).LastWriteTime } | Measure-Object -Minimum).Minimum
$newer = 'core\src', 'app-web\src\main\java', 'app-mcp\src\main', 'frontend\src' |
    ForEach-Object { Get-ChildItem (Join-Path $root $_) -Recurse -File -ErrorAction SilentlyContinue } |
    Where-Object { $_.LastWriteTime -gt $oldestJar } | Select-Object -First 1
if ($newer) {
    Write-Host "WARNING: $($newer.FullName.Substring($root.Length + 1)) is newer than the jars. Rebuild if you want that change in the zip."
}

# Stage under a PageLens\ folder so the zip unpacks into one folder with the layout the scripts expect.
$dist = Join-Path $root 'dist'
$stage = Join-Path $dist 'stage'
if (Test-Path $stage) { Remove-Item $stage -Recurse -Force }
foreach ($f in $files) {
    $target = Join-Path (Join-Path $stage 'PageLens') $f
    New-Item -ItemType Directory -Force (Split-Path -Parent $target) | Out-Null
    Copy-Item (Join-Path $root $f) $target
}

$zip = Join-Path $dist ("PageLens-{0}.zip" -f (Get-Date -Format 'yyyy-MM-dd_HHmm'))
Compress-Archive -Path (Join-Path $stage 'PageLens') -DestinationPath $zip -CompressionLevel Optimal -Force
Remove-Item $stage -Recurse -Force

Write-Host "Created $zip ($([math]::Round((Get-Item $zip).Length / 1MB, 1)) MB)"
Write-Host 'On the other machine: unzip, copy your .env next to PageLens.bat (or fill in .env.example as .env), fix its paths, then run PageLens.bat.'
