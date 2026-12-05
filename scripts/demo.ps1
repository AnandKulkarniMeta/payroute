[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$bashCandidates = @(
    (Join-Path $env:ProgramFiles 'Git\bin\bash.exe'),
    (Join-Path $env:ProgramFiles 'Git\usr\bin\bash.exe'),
    (Join-Path ${env:ProgramFiles(x86)} 'Git\bin\bash.exe')
)
$bashPath = $bashCandidates | Where-Object { $_ -and (Test-Path -LiteralPath $_) } | Select-Object -First 1
if (-not $bashPath) {
    throw 'Git Bash was not found. Install Git for Windows or run scripts/demo-phase3.sh from Bash.'
}

$scriptPath = Join-Path $PSScriptRoot 'demo-phase3.sh'
Write-Output 'Launching the shared Phase 3 demo checks in Git Bash.'
$previousErrorActionPreference = $ErrorActionPreference
try {
    $ErrorActionPreference = 'Continue'
    & $bashPath $scriptPath
    $demoExitCode = $LASTEXITCODE
}
finally {
    $ErrorActionPreference = $previousErrorActionPreference
}

if ($demoExitCode -ne 0) {
    throw "Phase 3 demo failed in Git Bash with exit code $demoExitCode."
}
