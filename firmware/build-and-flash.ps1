# KeyFerry 一键构建 + 烧录（Windows PowerShell 7）
# 用法： .\build-and-flash.ps1 -Port COM3
#        .\build-and-flash.ps1 -Port COM3 -SkipBuild   # 只烧已编译的 prebuilt
#
# 🔴 中文路径会让 AGP/CMake 报错，所以工程自动复制到纯 ASCII 目录构建
#    （目录由环境变量 KF_ASCII_BUILD_DIR，即 <ascii-build-dir> 指定）。
# 🔴 esp_tinyusb v2.4 内置三个 MSC 强符号回调，与本项目的片内 SRAM RAM 盘冲突，
#    构建前必须先跑 patch_esp_tinyusb.py 把它们改成 weak（组件重拉后补丁会丢）。

param(
    [string]$Port = "",
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"
# 工具链路径全部来自环境变量：先运行 ESP-IDF 的 export.ps1，或自行设置 IDF_PATH。
$idfPath = $env:IDF_PATH
$idfPy   = if ($env:IDF_PYTHON_ENV_PATH) { Join-Path $env:IDF_PYTHON_ENV_PATH "Scripts\python.exe" } else { "python" }
$src     = Split-Path -Parent $MyInvocation.MyCommand.Path
$work    = $env:KF_ASCII_BUILD_DIR

# 本脚本以 PowerShell 7 运行；文件须保存为带 BOM 的 UTF-8。
# PowerShell 5.1 回落时会把无 BOM 的 UTF-8 按 GBK 解码，中文字符串会乱码。

if (-not $idfPath) { throw "请先设置环境变量 IDF_PATH（<idf-path>），或运行 ESP-IDF 的 export.ps1" }
if (-not $work)   { throw "请先设置环境变量 KF_ASCII_BUILD_DIR（<ascii-build-dir>，纯 ASCII 路径）" }

if (-not (Test-Path -LiteralPath $idfPy)) {
    throw "未找到 ESP-IDF 的 Python 环境：$idfPy（请检查 IDF_PYTHON_ENV_PATH）"
}

$env:IDF_PATH = $idfPath
Remove-Item Env:HTTP_PROXY, Env:HTTPS_PROXY, Env:ALL_PROXY, Env:http_proxy, Env:https_proxy -ErrorAction SilentlyContinue

$toolPaths = @()
if ($env:IDF_PYTHON_ENV_PATH) { $toolPaths += (Join-Path $env:IDF_PYTHON_ENV_PATH "Scripts") }
if ($env:IDF_TOOLS_PATH) {
    $toolPaths += @(
        (Join-Path $env:IDF_TOOLS_PATH "tools\cmake\3.30.2\bin"),
        (Join-Path $env:IDF_TOOLS_PATH "tools\ninja\1.12.1"),
        (Join-Path $env:IDF_TOOLS_PATH "tools\xtensa-esp-elf\esp-14.2.0_20260121\xtensa-esp-elf\bin"),
        (Join-Path $env:IDF_TOOLS_PATH "tools\idf-exe\1.0.3")
    )
}
foreach ($p in $toolPaths) { if (Test-Path -LiteralPath $p) { $env:PATH = "$p;$env:PATH" } }

if (-not $SkipBuild) {
    # 同步源码到 ASCII 构建目录（逐项复制，不用通配符 -LiteralPath）
    if (-not (Test-Path -LiteralPath $work)) { New-Item -ItemType Directory -Path $work | Out-Null }
    Get-ChildItem -LiteralPath $src -Force | ForEach-Object {
        if ($_.Name -ne "prebuilt") {
            Copy-Item -LiteralPath $_.FullName -Destination $work -Recurse -Force
        }
    }

    # 组件管理器首次拉取后才有 tinyusb_msc.c；补丁每次构建都要跑
    & $idfPy "$idfPath\tools\idf.py" -C $work reconfigure 2>&1 | Select-Object -Last 5
    & $idfPy (Join-Path $work "patch_esp_tinyusb.py") $work
    & $idfPy "$idfPath\tools\idf.py" -C $work build
    if ($LASTEXITCODE -ne 0) { throw "固件构建失败" }

    # 把新产物回写工作区的 prebuilt
    $pre = Join-Path $src "prebuilt"
    if (-not (Test-Path -LiteralPath $pre)) { New-Item -ItemType Directory -Path $pre | Out-Null }
    foreach ($f in @("bootloader\bootloader.bin", "partition_table\partition-table.bin",
                     "ota_data_initial.bin", "keyferry.bin")) {
        $s = Join-Path (Join-Path $work "build") $f
        if (Test-Path -LiteralPath $s) {
            Copy-Item -LiteralPath $s -Destination (Join-Path $pre (Split-Path $f -Leaf)) -Force
        }
    }
}

$pre = Join-Path $src "prebuilt"
$boot = Join-Path $pre "bootloader.bin"
$part = Join-Path $pre "partition-table.bin"
$ota  = Join-Path $pre "ota_data_initial.bin"
$app  = Join-Path $pre "keyferry.bin"
foreach ($f in @($boot, $part, $ota, $app)) {
    if (-not (Test-Path -LiteralPath $f)) { throw "缺少烧录文件：$f" }
}

if (-not $Port) {
    Write-Host "构建完成，未指定 -Port，跳过烧录。"
    Write-Host "接上板子后查设备管理器里的 COM 口，再运行： .\build-and-flash.ps1 -Port COM3 -SkipBuild"
    return
}

# esptool 用当前 Python 环境（需 pip install esptool）
# 🔴 USB-Serial-JTAG 上 hard_reset 拉的是 DTR（实为 GPIO0），会停在下载模式；
# 必须用 watchdog-reset，与 tools/kf_flash_usb.py 一致。
& python -m esptool --chip esp32s3 -p $Port -b 460800 --before no-reset --after watchdog-reset `
    write_flash --flash_mode dio --flash_freq 80m --flash_size 16MB `
    0x0 $boot 0x8000 $part 0xf000 $ota 0x20000 $app
if ($LASTEXITCODE -ne 0) { throw "烧录失败（认丝印 USB 的 native OTG 口，必要时按住 BOOT 再上电）" }
Write-Host "烧录完成。"
