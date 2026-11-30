# 在 Windows 开发机上编译 Azahar(3DS) core 静态库，给 DualPane JNI 用。
# 参考机器：i5-9400 (6C/6T) / 8GB 内存 —— 实测 -j3 峰值仍剩 1.7GB 以上，够用。
# 产物：E:\Refs\azahar\build-android-core\src\core\libcitra_core.a（约 81MB）

$ErrorActionPreference = 'Stop'

$AZAHAR   = 'E:\Refs\azahar'
$NDK      = 'E:\DevKit\android-sdk\ndk\26.3.11579264'
$CMAKE    = 'E:\DevKit\android-sdk\cmake\3.31.6\bin\cmake.exe'   # 必须 >= 3.25
$NINJA    = 'E:\DevKit\android-sdk\cmake\3.31.6\bin\ninja.exe'
$BUILD    = "$AZAHAR\build-android-core"
$JOBS     = 3                                                    # 8GB 内存不要超过 3

# 开发版开关：设 $env:ENABLE_DEVELOPER_OPTIONS='ON' 时内置密钥 blob，正式构建默认 OFF。
$DevArgs = @()
if ($env:ENABLE_DEVELOPER_OPTIONS -eq 'ON') {
    $DevArgs = @('-DENABLE_DEVELOPER_OPTIONS=ON')
    Write-Host '== 开发版构建：将内置密钥 blob（ENABLE_DEVELOPER_OPTIONS=ON）'
}

# 1) 依赖：36 个 submodule。GitHub 直连不稳，已用 ghfast.top 加速（见 git config url.insteadOf）
if (-not (Test-Path "$AZAHAR\externals\dynarmic\src")) {
    Write-Host '== 拉取 submodule'
    Push-Location $AZAHAR
    git submodule update --init --recursive --depth 1 --jobs 2
    Pop-Location
}

# 2) 配置：只出 core，关掉 Qt/SDL2/OpenGL/Vulkan/LTO
Write-Host '== 配置'
& $CMAKE -G Ninja -S $AZAHAR -B $BUILD -DCMAKE_MAKE_PROGRAM="$NINJA" `
    -DCMAKE_TOOLCHAIN_FILE="$NDK\build\cmake\android.toolchain.cmake" `
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 `
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_FLAGS="-O1 -g0" -DCMAKE_C_FLAGS="-O1 -g0" `
    -DENABLE_QT=OFF -DENABLE_SDL2=OFF -DENABLE_OPENGL=OFF -DENABLE_VULKAN=OFF -DENABLE_LTO=OFF `
    -DENABLE_TESTS=OFF -DENABLE_CUBEB=OFF -DENABLE_OPENAL=OFF -DENABLE_LIBUSB=OFF `
    -DENABLE_GDBSTUB=OFF -DENABLE_WEB_SERVICE=OFF -DENABLE_SCRIPTING=OFF `
    -DENABLE_SOFTWARE_RENDERER=ON `
    @DevArgs

# 3) 编译（目标名是 citra_core，不是 core）
Write-Host '== 编译 citra_core'
& $NINJA -C $BUILD -j $JOBS citra_core

# 4) 产物清单
Write-Host '== 产物'
Get-ChildItem $BUILD -Recurse -Filter *.a |
    Select-Object @{n='rel'; e={ $_.FullName.Replace("$BUILD\", '') } }, @{n='MB'; e={ [math]::Round($_.Length / 1MB, 1) } } |
    Sort-Object MB -Descending | Format-Table -AutoSize
