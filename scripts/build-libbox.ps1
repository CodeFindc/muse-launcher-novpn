param(
    [string]$SingBoxVersion = "v1.14.9",
    [string]$Targets = "android/arm64"
)

$ErrorActionPreference = "Stop"

# Build full-featured sing-box libbox.aar (retaining all sing-box capabilities)
# Output: app\libs\libbox.aar
$Tags = "with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_acme,with_clash_api,badlinkname,tfogo_checklinkname0"
$RootDir = Split-Path -Parent $PSScriptRoot
$OutDir = Join-Path $RootDir "app\libs"
$WorkDir = Join-Path $RootDir ".build-libbox"
$RepoDir = Join-Path $WorkDir "sing-box"

New-Item -ItemType Directory -Force -Path $OutDir, $WorkDir | Out-Null

if (-not (Test-Path $RepoDir)) {
    git clone --depth 1 --branch $SingBoxVersion https://github.com/SagerNet/sing-box.git $RepoDir
}

Write-Host "==> Installing sagernet gomobile..."
go install -v github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
go install -v github.com/sagernet/gomobile/cmd/gobind@v0.1.13
$GoBin = Join-Path (go env GOPATH) "bin"
$env:PATH = "$GoBin;$env:PATH"

gomobile init

Write-Host "==> Building libbox.aar ($SingBoxVersion, targets=$Targets, tags=$Tags)..."
Push-Location $RepoDir
try {
    $OutAar = Join-Path $OutDir "libbox.aar"
    gomobile bind -v `
        -androidapi 29 `
        -target="$Targets" `
        -javapkg=io.nekohasekai `
        -libname=box `
        -tags="$Tags" `
        -trimpath `
        -ldflags="-s -w -buildid=" `
        -o $OutAar `
        ./experimental/libbox
    Write-Host "==> Done: $OutAar"
    Get-Item $OutAar | Select-Object FullName, Length
} finally {
    Pop-Location
}
