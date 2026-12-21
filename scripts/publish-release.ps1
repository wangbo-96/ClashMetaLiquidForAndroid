<#
.SYNOPSIS
    本地单架构（arm64-v8a）编译、生成 update.json 并发布到 GitHub Releases 的一键脚本。

.DESCRIPTION
    1. 校验本地 signing.properties 与专属签名文件，防止误打出 debug 签名包；
    2. 仅编译 metaRelease 的 arm64-v8a 单架构 APK（不编多余 ABI 和 universal 包）；
    3. 计算 APK 体积和 SHA-256 指纹，生成无 BOM 的 update.json 并整理到 release-dist/v<版本号>/；
    4. 若提供了 GitHub Token（参数 -Token / 环境变量 GITHUB_TOKEN / 根目录 github-token.txt），
       则自动调用 GitHub REST API 创建或更新对应 Tag 的 Release 并上传 APK 与 update.json；
       若未提供 Token，则保留本地成品目录供手动拖入 GitHub Releases 网页上传。

.EXAMPLE
    .\scripts\publish-release.ps1 -ReleaseNotes "- 新增应用内检查更新功能"

.EXAMPLE
    $env:GITHUB_TOKEN = "ghp_xxx"
    .\scripts\publish-release.ps1 -NotesFile .\changelog.txt
#>

[CmdletBinding()]
param(
    [string]$ReleaseNotes = "",
    [string]$NotesFile = "",
    [string]$Repo = "wangbo-96/ClashMetaLiquidForAndroid",
    [string]$Token = "",
    [switch]$SkipBuild,
    [switch]$SkipGeoDownload,
    [switch]$Draft
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

# PowerShell 5.1 默认 TLS 版本过低，访问 GitHub API 前强制启用 TLS 1.2
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

function Read-PropertiesFile {
    param([string]$FilePath)

    $result = @{}
    foreach ($rawLine in (Get-Content -Path $FilePath -Encoding UTF8)) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith("#") -or $line.StartsWith("!")) {
            continue
        }
        $sepIndex = $line.IndexOf("=")
        if ($sepIndex -lt 1) {
            continue
        }
        $key = $line.Substring(0, $sepIndex).Trim()
        $value = $line.Substring($sepIndex + 1).Trim()
        $result[$key] = $value
    }
    return $result
}

function Ensure-BuildToolchains {
    # 优先确保 JDK 21 可用（项目 compileOptions 要求 Java 21）
    if ([string]::IsNullOrWhiteSpace($env:JAVA_HOME) -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        $jdkCandidates = @(
            "C:\Program Files\Java\jdk-21",
            "D:\Android\Android Studio\jbr",
            "C:\Program Files\Android\Android Studio\jbr"
        )
        foreach ($candidate in $jdkCandidates) {
            if (Test-Path (Join-Path $candidate "bin\java.exe")) {
                $env:JAVA_HOME = $candidate
                $env:PATH = (Join-Path $candidate "bin") + ";" + $env:PATH
                Write-Host "[环境] 自动使用 JAVA_HOME: $candidate"
                break
            }
        }
    }

    # 若本机存在 D:\Go\bin（Go 1.26）优先置前；否则回退系统 PATH 中的 Go
    if (Test-Path "D:\Go\bin\go.exe") {
        if (-not $env:PATH.StartsWith("D:\Go\bin;", [System.StringComparison]::OrdinalIgnoreCase)) {
            $env:PATH = "D:\Go\bin;" + $env:PATH
            Write-Host "[环境] 优先使用 Go: D:\Go\bin"
        }
    }
}

function Resolve-ProxyHostPort {
    # 优先读取环境变量代理，其次读取 Windows 系统代理设置，确保 Gradle 下载 Geo 文件和依赖不卡死
    $rawProxy = $null
    if (-not [string]::IsNullOrWhiteSpace($env:HTTPS_PROXY)) {
        $rawProxy = $env:HTTPS_PROXY.Trim()
    } elseif (-not [string]::IsNullOrWhiteSpace($env:HTTP_PROXY)) {
        $rawProxy = $env:HTTP_PROXY.Trim()
    } else {
        $inet = Get-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings" -ErrorAction SilentlyContinue
        if ($null -ne $inet -and $inet.ProxyEnable -eq 1 -and -not [string]::IsNullOrWhiteSpace($inet.ProxyServer)) {
            $rawProxy = $inet.ProxyServer.Trim()
        }
    }

    if ([string]::IsNullOrWhiteSpace($rawProxy)) {
        return $null
    }

    # 兼容 "http=127.0.0.1:7897;https=127.0.0.1:7897" 或 "127.0.0.1:7897" 或 "http://127.0.0.1:7897"
    $selected = $rawProxy
    if ($rawProxy.Contains(";")) {
        foreach ($entry in $rawProxy.Split(";")) {
            $trimmed = $entry.Trim()
            if ($trimmed.StartsWith("https=", [System.StringComparison]::OrdinalIgnoreCase)) {
                $selected = $trimmed.Substring(6).Trim()
                break
            }
            if ($trimmed.StartsWith("http=", [System.StringComparison]::OrdinalIgnoreCase)) {
                $selected = $trimmed.Substring(5).Trim()
            }
        }
    } elseif ($rawProxy.Contains("=")) {
        $selected = $rawProxy.Substring($rawProxy.IndexOf("=") + 1).Trim()
    }

    if ($selected -notmatch "^[a-zA-Z]+://") {
        $selected = "http://$selected"
    }

    try {
        $uri = [System.Uri]$selected
        if ([string]::IsNullOrWhiteSpace($uri.Host) -or $uri.Port -le 0) {
            return $null
        }
        return @{
            Host = $uri.Host
            Port = $uri.Port
            Url  = "http://$($uri.Host):$($uri.Port)"
        }
    } catch {
        return $null
    }
}

function Invoke-GitHubApiJson {
    param(
        [string]$Method,
        [string]$Uri,
        [hashtable]$Headers,
        [object]$Body = $null
    )

    if ($null -eq $Body) {
        return Invoke-RestMethod -Method $Method -Uri $Uri -Headers $Headers
    }

    $jsonBody = $Body | ConvertTo-Json -Depth 6
    $utf8Bytes = [System.Text.Encoding]::UTF8.GetBytes($jsonBody)
    return Invoke-RestMethod `
        -Method $Method `
        -Uri $Uri `
        -Headers $Headers `
        -ContentType "application/json; charset=utf-8" `
        -Body $utf8Bytes
}

function Upload-ReleaseAsset {
    param(
        [string]$UploadUrlTemplate,
        [string]$FilePath,
        [string]$ContentType,
        [hashtable]$Headers
    )

    $fileName = [System.IO.Path]::GetFileName($FilePath)
    $encodedName = [System.Uri]::EscapeDataString($fileName)
    $baseUploadUrl = $UploadUrlTemplate -replace "\{\?.*\}$", ""
    $uploadUri = "${baseUploadUrl}?name=${encodedName}"

    Write-Host "[上传] 正在上传 $fileName ..."
    $null = Invoke-RestMethod `
        -Method Post `
        -Uri $uploadUri `
        -Headers $Headers `
        -ContentType $ContentType `
        -InFile $FilePath
}

# 1. 校验本地正式签名配置，避免误打成 debug 签名导致后续无法覆盖升级
$signingPropsPath = Join-Path $projectRoot "signing.properties"
if (-not (Test-Path $signingPropsPath)) {
    throw "未找到 $signingPropsPath，请先配置本地正式签名后再发版。"
}

$signingProps = Read-PropertiesFile -FilePath $signingPropsPath
$keystoreFileName = if ($signingProps.ContainsKey("keystore.file") -and -not [string]::IsNullOrWhiteSpace($signingProps["keystore.file"])) {
    $signingProps["keystore.file"]
} else {
    "release.keystore"
}
$keystorePath = Join-Path $projectRoot $keystoreFileName
if (-not (Test-Path $keystorePath)) {
    throw "签名文件不存在：$keystorePath"
}

# 2. 解析当前版本号与版本码
$rootGradlePath = Join-Path $projectRoot "build.gradle.kts"
$gradleText = Get-Content -Path $rootGradlePath -Raw -Encoding UTF8

$versionNameMatch = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
$versionCodeMatch = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
if (-not $versionNameMatch.Success -or -not $versionCodeMatch.Success) {
    throw "无法从 $rootGradlePath 中解析 versionName 或 versionCode。"
}

$versionName = $versionNameMatch.Groups[1].Value.Trim()
$versionCode = [int]$versionCodeMatch.Groups[1].Value.Trim()
$tagName = "v$versionName"

Write-Host "=========================================="
Write-Host "目标仓库   : $Repo"
Write-Host "发布版本   : $tagName (versionCode=$versionCode)"
Write-Host "签名文件   : $keystoreFileName"
Write-Host "=========================================="

# 3. 准备更新日志文案
if (-not [string]::IsNullOrWhiteSpace($NotesFile)) {
    if (-not (Test-Path $NotesFile)) {
        throw "指定的更新日志文件不存在：$NotesFile"
    }
    $ReleaseNotes = (Get-Content -Path $NotesFile -Raw -Encoding UTF8).Trim()
}
if ([string]::IsNullOrWhiteSpace($ReleaseNotes)) {
    $ReleaseNotes = "常规优化与问题修复。"
}

# 4. 执行 arm64-v8a 单架构 Release 编译
if (-not $SkipBuild) {
    Ensure-BuildToolchains

    $gradleArgs = @("app:assembleMetaRelease", "-PtargetAbi=arm64-v8a")
    if ($SkipGeoDownload) {
        $gradleArgs += @("-x", "downloadGeoFiles")
    }

    $proxyInfo = Resolve-ProxyHostPort
    if ($null -ne $proxyInfo) {
        Write-Host "[环境] 检测到代理 $($proxyInfo.Url)，自动传递给 Gradle"
        $gradleArgs += @(
            "-Dhttp.proxyHost=$($proxyInfo.Host)",
            "-Dhttp.proxyPort=$($proxyInfo.Port)",
            "-Dhttps.proxyHost=$($proxyInfo.Host)",
            "-Dhttps.proxyPort=$($proxyInfo.Port)"
        )
        if ([string]::IsNullOrWhiteSpace($env:HTTP_PROXY)) { $env:HTTP_PROXY = $proxyInfo.Url }
        if ([string]::IsNullOrWhiteSpace($env:HTTPS_PROXY)) { $env:HTTPS_PROXY = $proxyInfo.Url }
    }

    Push-Location $projectRoot
    try {
        Write-Host "[编译] 正在执行 arm64-v8a 单架构 Release 编译..."
        & .\gradlew.bat @gradleArgs
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle 编译失败（退出码 $LASTEXITCODE）。"
        }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "[编译] 已跳过编译，直接复用现有 arm64-v8a Release APK。"
}

# 5. 定位编译产物并整理到 release-dist/v<versionName>/
$apkOutputDir = Join-Path $projectRoot "app\build\outputs\apk\meta\release"
if (-not (Test-Path $apkOutputDir)) {
    throw "未找到 APK 输出目录：$apkOutputDir"
}

$allArm64Apks = @(
    Get-ChildItem -Path $apkOutputDir -Filter "*arm64-v8a*.apk" |
        Where-Object { $_.Name -notmatch "universal" } |
        Sort-Object LastWriteTime -Descending
)

if ($allArm64Apks.Count -eq 0) {
    throw "在 $apkOutputDir 下未找到 arm64-v8a Release APK。"
}

# 校验 APK 文件名必须精确包含当前版本号（按分隔符界定，防止如 2.11.38 误匹配 2.11.38.7），杜绝 -SkipBuild 误发旧包
$versionPattern = "(^|[-_])$([regex]::Escape($versionName))([-_]|\.apk$)"
$apkCandidate = $allArm64Apks |
    Where-Object { $_.Name -match $versionPattern } |
    Select-Object -First 1

if ($null -eq $apkCandidate) {
    $foundNames = ($allArm64Apks | ForEach-Object { $_.Name }) -join ", "
    throw "在 $apkOutputDir 下未找到匹配当前版本 $versionName 的 arm64-v8a Release APK（当前目录仅找到：$foundNames）。如使用了 -SkipBuild，请先重新编译当前版本。"
}

$distDir = Join-Path $projectRoot (Join-Path "release-dist" $tagName)
if (-not (Test-Path $distDir)) {
    New-Item -ItemType Directory -Path $distDir -Force | Out-Null
}

$apkFileName = $apkCandidate.Name
$distApkPath = Join-Path $distDir $apkFileName
Copy-Item -Path $apkCandidate.FullName -Destination $distApkPath -Force

# 6. 计算 SHA-256 并生成无 BOM 的 update.json
$sha256 = (Get-FileHash -Path $distApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
$apkSize = (Get-Item -Path $distApkPath).Length
$apkDownloadUrl = "https://github.com/$Repo/releases/download/$tagName/$apkFileName"

$manifestObject = [ordered]@{
    versionCode  = $versionCode
    versionName  = $versionName
    releaseNotes = $ReleaseNotes
    apkName      = $apkFileName
    apkUrl       = $apkDownloadUrl
    apkSize      = $apkSize
    sha256       = $sha256
}

$manifestJson = $manifestObject | ConvertTo-Json -Depth 4
$distManifestPath = Join-Path $distDir "update.json"
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($distManifestPath, $manifestJson + "`n", $utf8NoBom)

Write-Host "[打包] 已生成本地发布产物："
Write-Host "  - APK        : $distApkPath"
Write-Host "  - 清单       : $distManifestPath"
Write-Host "  - 大小       : $apkSize 字节"
Write-Host "  - SHA-256    : $sha256"

# 7. 检查 GitHub Token：有则自动发布，无则提示手动拖入网页
$resolvedToken = $Token.Trim()
if ([string]::IsNullOrWhiteSpace($resolvedToken) -and -not [string]::IsNullOrWhiteSpace($env:GITHUB_TOKEN)) {
    $resolvedToken = $env:GITHUB_TOKEN.Trim()
}
if ([string]::IsNullOrWhiteSpace($resolvedToken)) {
    $localTokenPath = Join-Path $projectRoot "github-token.txt"
    if (Test-Path $localTokenPath) {
        $resolvedToken = (Get-Content -Path $localTokenPath -Raw -Encoding UTF8).Trim()
    }
}

if ([string]::IsNullOrWhiteSpace($resolvedToken)) {
    Write-Host ""
    Write-Host "[提示] 未检测到 GitHub Token，已跳过自动上传。"
    Write-Host "请打开以下地址新建 Release（Tag 填 $tagName），并把上述 2 个文件拖进去发布："
    Write-Host "  https://github.com/$Repo/releases/new?tag=$tagName"
    Write-Host ""
    Write-Host "如果希望下次自动上传，可将具备 Contents(Read and write) 权限的 Token 保存到："
    Write-Host "  $projectRoot\github-token.txt（已在 .gitignore 中忽略）或设置环境变量 GITHUB_TOKEN。"
    exit 0
}

# 8. 通过 GitHub REST API 自动创建或更新 Release 并上传资产
$apiHeaders = @{
    "Authorization"        = "Bearer $resolvedToken"
    "Accept"               = "application/vnd.github+json"
    "X-GitHub-Api-Version" = "2022-11-28"
    "User-Agent"           = "ClashMetaForAndroid-ReleaseScript"
}

$releaseByTagUri = "https://api.github.com/repos/$Repo/releases/tags/$tagName"
$release = $null

try {
    $release = Invoke-GitHubApiJson -Method "Get" -Uri $releaseByTagUri -Headers $apiHeaders
    Write-Host "[发布] 检测到已存在 Release（$tagName），将更新说明并覆盖同名附件..."
    $updateReleaseUri = "https://api.github.com/repos/$Repo/releases/$($release.id)"
    $release = Invoke-GitHubApiJson -Method "Patch" -Uri $updateReleaseUri -Headers $apiHeaders -Body @{
        name  = $tagName
        body  = $ReleaseNotes
        draft = [bool]$Draft
    }
} catch {
    $statusCode = $null
    if ($_.Exception.Response -and $_.Exception.Response.StatusCode) {
        $statusCode = [int]$_.Exception.Response.StatusCode
    }
    if ($statusCode -ne 404) {
        throw "查询现有 Release 失败：$($_.Exception.Message)"
    }

    Write-Host "[发布] 正在创建新的 GitHub Release（$tagName）..."
    $createReleaseUri = "https://api.github.com/repos/$Repo/releases"
    $release = Invoke-GitHubApiJson -Method "Post" -Uri $createReleaseUri -Headers $apiHeaders -Body @{
        tag_name   = $tagName
        name       = $tagName
        body       = $ReleaseNotes
        draft      = [bool]$Draft
        prerelease = $false
    }
}

# 若存在同名旧附件，先删除再重传避免 HTTP 422 冲突
$targetAssetNames = @($apkFileName, "update.json")
if ($release.assets) {
    foreach ($asset in $release.assets) {
        if ($targetAssetNames -contains $asset.name) {
            Write-Host "[清理] 删除旧附件：$($asset.name)"
            $deleteAssetUri = "https://api.github.com/repos/$Repo/releases/assets/$($asset.id)"
            $null = Invoke-RestMethod -Method Delete -Uri $deleteAssetUri -Headers $apiHeaders
        }
    }
}

Upload-ReleaseAsset `
    -UploadUrlTemplate $release.upload_url `
    -FilePath $distApkPath `
    -ContentType "application/vnd.android.package-archive" `
    -Headers $apiHeaders

Upload-ReleaseAsset `
    -UploadUrlTemplate $release.upload_url `
    -FilePath $distManifestPath `
    -ContentType "application/json" `
    -Headers $apiHeaders

Write-Host ""
Write-Host "[完成] 已成功发布 $tagName！"
Write-Host "  - Release 页面 : $($release.html_url)"
Write-Host "  - 更新清单直链 : https://github.com/$Repo/releases/latest/download/update.json"
