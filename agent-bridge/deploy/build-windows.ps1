param([Parameter(Mandatory)][string]$OutputDirectory)
$ErrorActionPreference = 'Stop'
$destination = [IO.Path]::GetFullPath($OutputDirectory)
if (Test-Path -LiteralPath $destination) { throw '请选择新的候选输出目录' }
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    New-Item -ItemType Directory -Path $destination | Out-Null
    $binary = Join-Path $destination 'payload'
    $options = @('--noconfirm', '--clean', '--name', 'dormpanel-agent', '--distpath', $binary, '--workpath', 'build/desktop', '--specpath', 'build', '--paths', '.', '--collect-submodules', 'uvicorn', '--hidden-import', 'qrcode.image.pil', '--hidden-import', 'pystray._win32', '--recursive-copy-metadata', 'dormpanel-agent-bridge', '--recursive-copy-metadata', 'pystray', '--copy-metadata', 'colorama', '--copy-metadata', 'pyinstaller', 'deploy/windows_entry.py')
    uv run --locked --extra desktop --group package pyinstaller @options
    if ($LASTEXITCODE -ne 0) { throw 'Bridge 构建失败' }
    $payload = Join-Path $binary 'dormpanel-agent'
    Copy-Item -LiteralPath ../LICENSE -Destination $payload
    $pythonLicense = uv run --locked --extra desktop --group package python -c 'from pathlib import Path; import sys; print(Path(sys.base_prefix) / "LICENSE.txt")'
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $pythonLicense -PathType Leaf)) { throw '缺少 Python 运行时许可证' }
    Copy-Item -LiteralPath $pythonLicense -Destination (Join-Path $payload 'PYTHON-LICENSE.txt')
    Copy-Item -LiteralPath ../docs/agent-bridge-guide.md -Destination $payload
    Copy-Item -LiteralPath deploy/windows-desktop.cmd -Destination $payload
    uv export --locked --no-dev --no-group package --extra desktop --no-emit-project --no-hashes --output-file (Join-Path $payload 'dependencies.txt')
    if ($LASTEXITCODE -ne 0) { throw '依赖声明导出失败' }
    $version = & (Join-Path $payload 'dormpanel-agent.exe') --version
    if ($LASTEXITCODE -ne 0) { throw '候选入口自检失败' }
    $commit = git rev-parse HEAD
    $architecture = uv run --locked python -c 'import platform; print(platform.machine())'
    @("Source HEAD: $commit", "Runtime: $version", "Architecture: $architecture", 'Build OS: Windows') |
        Set-Content -LiteralPath (Join-Path $payload 'BUILD.txt') -Encoding utf8
    $zip = Join-Path $destination "DormPanel-Agent-Bridge-Windows-$architecture.zip"
    Compress-Archive -LiteralPath $payload -DestinationPath $zip
    $sha = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
    "$sha  $([IO.Path]::GetFileName($zip))" | Set-Content -LiteralPath (Join-Path $destination 'SHA256SUMS.txt') -Encoding ascii
} finally {
    Pop-Location
}
