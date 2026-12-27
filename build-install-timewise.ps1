[CmdletBinding()]
param(
    [string]$Branch = "feature/m1-usagestats-probe",
    [string]$Serial
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

function Invoke-Checked {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [Parameter(Mandatory = $true)][string]$Step
    )

    Write-Host "`n==> $Step" -ForegroundColor Cyan
    & $FilePath @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Step 失败，退出代码：$LASTEXITCODE"
    }
}

try {
    # 本脚本应保存在 TimeWise 仓库根目录。
    $RepoRoot = $PSScriptRoot
    if (-not (Test-Path (Join-Path $RepoRoot "settings.gradle.kts"))) {
        throw "未找到 settings.gradle.kts。请将本脚本放在 TimeWise 项目根目录。"
    }

    Set-Location $RepoRoot
    Write-Host "项目目录：$RepoRoot" -ForegroundColor Gray
    Write-Host "目标分支：$Branch" -ForegroundColor Gray

    # 检查必要工具。
    $Git = Get-Command git -ErrorAction SilentlyContinue
    if (-not $Git) { throw "未找到 git。请先安装 Git 并确保 git 已加入 PATH。" }

    $Adb = Get-Command adb -ErrorAction SilentlyContinue
    if (-not $Adb) { throw "未找到 adb。请安装 Android SDK Platform-Tools，并将 adb 加入 PATH。" }

    # 避免切换分支或拉取代码时覆盖本地修改。
    $GitStatus = & git status --porcelain
    if ($LASTEXITCODE -ne 0) { throw "无法读取 Git 工作区状态。" }
    if ($GitStatus) {
        Write-Host ($GitStatus -join "`n") -ForegroundColor Yellow
        throw "工作区存在未提交或未跟踪文件。请先提交、备份或妥善处理后再运行，脚本不会自动覆盖本地修改。"
    }

    Invoke-Checked -FilePath "git" -Arguments @("fetch", "origin") -Step "拉取远程分支信息"

    $LocalBranch = & git branch --list $Branch
    if ($LASTEXITCODE -ne 0) { throw "检查本地分支失败。" }

    if (-not $LocalBranch) {
        Invoke-Checked -FilePath "git" -Arguments @("switch", "--track", "-c", $Branch, "origin/$Branch") -Step "切换到目标分支"
    }
    else {
        Invoke-Checked -FilePath "git" -Arguments @("switch", $Branch) -Step "切换到目标分支"
        Invoke-Checked -FilePath "git" -Arguments @("pull", "--ff-only", "origin", $Branch) -Step "更新本地代码"
    }

    # 确保 Java 17 可用。
    $Java = Get-Command java -ErrorAction SilentlyContinue
    if (-not $Java) { throw "未找到 Java。请安装并配置 JDK 17。" }
    & java -version
    if ($LASTEXITCODE -ne 0) { throw "Java 检查失败。" }

    # 仓库若未提交 Gradle Wrapper，则用 Gradle 8.9 临时生成。
    $Wrapper = Join-Path $RepoRoot "gradlew.bat"
    if (-not (Test-Path $Wrapper)) {
        Write-Host "`n未发现 gradlew.bat，准备使用 Gradle 8.9 生成 Wrapper。" -ForegroundColor Yellow

        $GradleHome = Join-Path $env:TEMP "timewise-gradle-8.9"
        $GradleBat = Join-Path $GradleHome "gradle-8.9\bin\gradle.bat"
        $ZipPath = Join-Path $env:TEMP "timewise-gradle-8.9-bin.zip"

        if (-not (Test-Path $GradleBat)) {
            Invoke-Checked -FilePath "powershell.exe" -Arguments @(
                "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command",
                "Invoke-WebRequest -Uri 'https://mirrors.cloud.tencent.com/gradle/gradle-8.9-bin.zip' -OutFile '$ZipPath'; Expand-Archive -LiteralPath '$ZipPath' -DestinationPath '$GradleHome' -Force"
            ) -Step "下载并解压 Gradle 8.9"
        }

        if (-not (Test-Path $GradleBat)) {
            throw "Gradle 8.9 下载或解压失败，未找到：$GradleBat"
        }

        Invoke-Checked -FilePath $GradleBat -Arguments @("wrapper", "--gradle-version", "8.9", "--gradle-distribution-url", "https://mirrors.cloud.tencent.com/gradle/gradle-8.9-bin.zip") -Step "生成 Gradle Wrapper"
    }

    # 固定 TimeWise Debug 签名：缺少密钥或指纹变化时立即停止，禁止静默生成新密钥。
    $ExpectedSigningSha256 = "48750fc2848adf1e7d89adf720e69d3ab65109291ae5b4aec4b030d583f40f54"
    $DebugKeystore = Join-Path $env:USERPROFILE ".android\debug.keystore"
    if (-not (Test-Path $DebugKeystore)) {
        throw "缺少 TimeWise 固定签名密钥：$DebugKeystore。请从安全备份恢复，禁止自动生成新密钥。"
    }

    $KeytoolOutput = & keytool -list -v -keystore $DebugKeystore -storepass android -alias androiddebugkey 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0) { throw "无法读取 TimeWise 固定签名密钥。请检查密钥文件和密码。" }
    $KeyShaMatch = [regex]::Match($KeytoolOutput, '(?im)^\s*SHA256:\s*([0-9A-F:]+)\s*$')
    if (-not $KeyShaMatch.Success) { throw "无法从 debug.keystore 读取 SHA-256 指纹。" }
    $KeySha256 = ($KeyShaMatch.Groups[1].Value -replace ":", "").ToLowerInvariant()
    if ($KeySha256 -ne $ExpectedSigningSha256) {
        throw "TimeWise 签名密钥指纹不匹配。期望：$ExpectedSigningSha256；实际：$KeySha256。停止构建，避免产生错误签名 APK。"
    }

    # 定位 Android SDK 中的 apksigner，用于构建后再次核验 APK 签名。
    $SdkRoots = @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, "D:\DevData\Android\Sdk") |
        Where-Object { $_ -and (Test-Path $_) } |
        Select-Object -Unique
    $ApkSigner = $null
    foreach ($SdkRoot in $SdkRoots) {
        $Candidate = Get-ChildItem (Join-Path $SdkRoot "build-tools") -Filter "apksigner.bat" -File -Recurse -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending |
            Select-Object -First 1 -ExpandProperty FullName
        if ($Candidate) { $ApkSigner = $Candidate; break }
    }
    if (-not $ApkSigner) { throw "未找到 Android SDK Build Tools 中的 apksigner.bat，无法核验 APK 签名。" }

    Invoke-Checked -FilePath $Wrapper -Arguments @("assembleDebug") -Step "构建 Debug APK"

    $ApkPath = Join-Path $RepoRoot "app\build\outputs\apk\debug\app-debug.apk"
    if (-not (Test-Path $ApkPath)) {
        throw "构建命令结束但未找到 APK：$ApkPath"
    }

    $ApkSignatureOutput = & $ApkSigner verify --print-certs $ApkPath 2>&1 | Out-String
    if ($LASTEXITCODE -ne 0) { throw "APK 签名验证失败：$ApkSignatureOutput" }
    $ApkShaMatch = [regex]::Match($ApkSignatureOutput, '(?im)certificate SHA-256 digest:\s*([0-9a-f]+)')
    if (-not $ApkShaMatch.Success) { throw "无法读取构建 APK 的签名 SHA-256。" }
    $ApkSha256 = $ApkShaMatch.Groups[1].Value.ToLowerInvariant()
    if ($ApkSha256 -ne $ExpectedSigningSha256) {
        throw "构建 APK 签名不匹配。期望：$ExpectedSigningSha256；实际：$ApkSha256。拒绝安装。"
    }
    Write-Host "签名核验通过：$ApkSha256" -ForegroundColor Green

    # 选择 Android 设备；多台设备时要求显式指定序列号。
    Write-Host "`n==> 检查 Android 设备" -ForegroundColor Cyan
    & adb start-server
    if ($LASTEXITCODE -ne 0) { throw "ADB 服务启动失败。" }

    $DeviceLines = @(& adb devices)
    if ($LASTEXITCODE -ne 0) { throw "读取 ADB 设备列表失败。" }

    $OnlineDevices = @(
        $DeviceLines |
        Select-Object -Skip 1 |
        Where-Object { $_ -match '^\s*(\S+)\s+device\s*$' } |
        ForEach-Object { $Matches[1] }
    )

    if ($Serial) {
        if ($OnlineDevices -notcontains $Serial) {
            throw "指定设备 $Serial 未处于 device 状态。请检查 USB 调试授权和连接。"
        }
    }
    else {
        if ($OnlineDevices.Count -eq 0) {
            Write-Host ($DeviceLines -join "`n")
            throw "没有发现已授权的 Android 设备。请连接手机、开启 USB 调试并在手机上允许此电脑调试。"
        }
        if ($OnlineDevices.Count -gt 1) {
            Write-Host ("已连接设备：" + ($OnlineDevices -join ", ")) -ForegroundColor Yellow
            throw "检测到多台设备。请使用 -Serial 指定设备序列号后重新运行。"
        }
        $Serial = $OnlineDevices[0]
    }

    Invoke-Checked -FilePath "adb" -Arguments @("-s", $Serial, "install", "-r", $ApkPath) -Step "安装 APK 到手机"

    Write-Host "`n完成：代码已更新、APK 已构建并安装。" -ForegroundColor Green
    Write-Host "设备：$Serial"
    Write-Host "APK：$ApkPath"
}
catch {
    Write-Host "`n执行失败：$($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
)
    if (-not $KeyShaMatch.Success) { throw "无法从 debug.keystore 读取 SHA-256 指纹。" }
    $KeySha256 = ($KeyShaMatch.Groups[1].Value -replace ":", "").ToLowerInvariant()
    if ($KeySha256 -ne $ExpectedSigningSha256) {
        throw "TimeWise 签名密钥指纹不匹配。期望：$ExpectedSigningSha256；实际：$KeySha256。停止构建，避免产生错误签名 APK。"
    }

    # 定位 Android SDK 中的 apksigner，用于构建后再次核验 APK 签名。
    $SdkRoots = @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, "D:\\DevData\\Android\\Sdk") |
        Where-Object { $_ -and (Test-Path $_) } |
        Select-Object -Unique
    $ApkSigner = $null
    foreach ($SdkRoot in $SdkRoots) {
        $Candidate = Get-ChildItem (Join-Path $SdkRoot "build-tools") -Filter "apksigner.bat" -File -Recurse -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending |
            Select-Object -First 1 -ExpandProperty FullName
        if ($Candidate) { $ApkSigner = $Candidate; break }
    }
    if (-not $ApkSigner) { throw "未找到 Android SDK Build Tools 中的 apksigner.bat，无法核验 APK 签名。" }

    # 构建 Debug APK。
    Invoke-Checked -FilePath $Wrapper -Arguments @("assembleDebug") -Step "构建 Debug APK"

    $ApkPath = Join-Path $RepoRoot "app\build\outputs\apk\debug\app-debug.apk"
    if (-not (Test-Path $ApkPath)) {
        throw "构建命令结束但未找到 APK：$ApkPath"
    }

    # 选择 Android 设备；多台设备时要求显式指定序列号。
    Write-Host "`n==> 检查 Android 设备" -ForegroundColor Cyan
    & adb start-server
    if ($LASTEXITCODE -ne 0) { throw "ADB 服务启动失败。" }

    $DeviceLines = @(& adb devices)
    if ($LASTEXITCODE -ne 0) { throw "读取 ADB 设备列表失败。" }

    $OnlineDevices = @(
        $DeviceLines |
        Select-Object -Skip 1 |
        Where-Object { $_ -match '^\s*(\S+)\s+device\s*$' } |
        ForEach-Object { $Matches[1] }
    )

    if ($Serial) {
        if ($OnlineDevices -notcontains $Serial) {
            throw "指定设备 $Serial 未处于 device 状态。请检查 USB 调试授权和连接。"
        }
    }
    else {
        if ($OnlineDevices.Count -eq 0) {
            Write-Host ($DeviceLines -join "`n")
            throw "没有发现已授权的 Android 设备。请连接手机、开启 USB 调试并在手机上允许此电脑调试。"
        }
        if ($OnlineDevices.Count -gt 1) {
            Write-Host ("已连接设备：" + ($OnlineDevices -join ", ")) -ForegroundColor Yellow
            throw "检测到多台设备。请使用 -Serial 指定设备序列号后重新运行。"
        }
        $Serial = $OnlineDevices[0]
    }

    Invoke-Checked -FilePath "adb" -Arguments @("-s", $Serial, "install", "-r", $ApkPath) -Step "安装 APK 到手机"

    Write-Host "`n完成：代码已更新、APK 已构建并安装。" -ForegroundColor Green
    Write-Host "设备：$Serial"
    Write-Host "APK：$ApkPath"
}
catch {
    Write-Host "`n执行失败：$($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
