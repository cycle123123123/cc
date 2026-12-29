param(
    [string]$Notes = "常规更新",
    [switch]$DryRun
)

# 发版脚本：校验 → 构建 release APK → 校验产物 → 冲突复核 → 推代码和 tag → 建 Draft Release → 上传并核验 APK → 发布
# token 存在 %USERPROFILE%\.config\jmreader\token.txt（不在仓库里）
# 安全参数：-DryRun 只做本地检查并打印计划，无任何副作用且不读取凭据。

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$owner = 'cycle123123123'
$repo = 'cc'
$expectedApplicationId = 'com.jmreader'
$assetName = 'jmreader.apk'
$apkRelPath = 'app/build/outputs/apk/release/app-release.apk'
$metadataRelPath = 'app/build/outputs/apk/release/output-metadata.json'
$tokenFile = Join-Path $env:USERPROFILE '.config\jmreader\token.txt'

# 运行期敏感凭据（仅在非 DryRun 的真实发版路径按需加载，并在 finally 中清空）
$script:ReleaseToken = $null
$script:ReleaseBasicAuth = $null

function Clear-ReleaseSecrets {
    $script:ReleaseToken = $null
    $script:ReleaseBasicAuth = $null
    Remove-Item Env:GIT_CONFIG_COUNT -ErrorAction SilentlyContinue
    Remove-Item Env:GIT_CONFIG_KEY_0 -ErrorAction SilentlyContinue
    Remove-Item Env:GIT_CONFIG_VALUE_0 -ErrorAction SilentlyContinue
}

function Protect-SecretText {
    param([AllowNull()][string]$Text)
    if ([string]::IsNullOrEmpty($Text)) { return $Text }
    $sanitized = $Text
    if (-not [string]::IsNullOrEmpty($script:ReleaseToken)) {
        $sanitized = $sanitized.Replace($script:ReleaseToken, '***')
    }
    if (-not [string]::IsNullOrEmpty($script:ReleaseBasicAuth)) {
        $sanitized = $sanitized.Replace($script:ReleaseBasicAuth, '***')
    }
    $sanitized = [regex]::Replace($sanitized, '(?i)(Authorization\s*:\s*(?:token|basic|bearer)\s+)\S+', '$1***')
    return $sanitized
}

function Get-HttpStatusCode {
    param($ErrorRecord)
    $ex = $ErrorRecord.Exception
    while ($null -ne $ex) {
        if ($null -ne $ex.PSObject.Properties['Response'] -and $null -ne $ex.Response) {
            $resp = $ex.Response
            if ($null -ne $resp.PSObject.Properties['StatusCode'] -and $null -ne $resp.StatusCode) {
                try {
                    return [int]$resp.StatusCode
                } catch {
                    # ignore conversion failures
                }
            }
        }
        if ($null -ne $ex.PSObject.Properties['StatusCode'] -and $null -ne $ex.StatusCode) {
            try {
                return [int]$ex.StatusCode
            } catch {
                # ignore conversion failures
            }
        }
        $ex = $ex.InnerException
    }
    return $null
}

function Get-SanitizedErrorMessage {
    param($ErrorRecord)
    $status = Get-HttpStatusCode $ErrorRecord
    $raw = if ($null -ne $ErrorRecord.Exception) { $ErrorRecord.Exception.Message } else { "$ErrorRecord" }
    $clean = (Protect-SecretText $raw) -replace '[\r\n]+', ' '
    if ($clean.Length -gt 240) {
        $clean = $clean.Substring(0, 240) + '...'
    }
    if ($null -ne $status) {
        return "HTTP ${status}: $clean"
    }
    return $clean
}

function Configure-GitHubNetwork {
    try {
        [System.Net.ServicePointManager]::SecurityProtocol =
            [System.Net.ServicePointManager]::SecurityProtocol -bor [System.Net.SecurityProtocolType]::Tls12
    } catch {
        # 某些受限环境可能已锁定默认协议
    }

    $internet = (Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Internet Settings' -ErrorAction SilentlyContinue)
    $sysProxy = if ($internet.ProxyEnable -eq 1) { $internet.ProxyServer } else { $null }
    $proxyUsable = $false
    if ($sysProxy) {
        if ($sysProxy -notmatch '^https?://') { $sysProxy = "http://$sysProxy" }
        $m = [regex]::Match($sysProxy, '://([^:]+):(\d+)')
        if ($m.Success) {
            try {
                $proxyUsable = [bool](Test-NetConnection $m.Groups[1].Value -Port ([int]$m.Groups[2].Value) -WarningAction SilentlyContinue).TcpTestSucceeded
            } catch {
                $proxyUsable = $false
            }
        }
    }
    if ($proxyUsable) {
        $env:HTTP_PROXY = $sysProxy
        $env:HTTPS_PROXY = $sysProxy
        Remove-Item Env:no_proxy -ErrorAction SilentlyContinue
        Remove-Item Env:NO_PROXY -ErrorAction SilentlyContinue
        Write-Host "==> 使用代理 $sysProxy"
    } else {
        Remove-Item Env:HTTP_PROXY -ErrorAction SilentlyContinue
        Remove-Item Env:HTTPS_PROXY -ErrorAction SilentlyContinue
        $env:no_proxy = 'github.com,api.github.com,uploads.github.com'
        $env:NO_PROXY = $env:no_proxy
        [System.Net.WebRequest]::DefaultWebProxy = $null
        Write-Host '==> 代理不可用，直连 GitHub'
    }
}

function Get-ReleaseAuthHeaders {
    @{
        Authorization = "token $($script:ReleaseToken)"
        Accept        = 'application/vnd.github+json'
        'User-Agent'  = 'jmreader-release'
    }
}

function Read-ReleaseToken {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "缺少 token 文件: $Path"
    }
    $value = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8).Trim()
    if ([string]::IsNullOrWhiteSpace($value)) {
        throw "token 文件为空: $Path"
    }
    if ($value -match '\s') {
        throw "token 格式无效（包含空白字符）: $Path"
    }
    $script:ReleaseToken = $value
    $script:ReleaseBasicAuth = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("x-access-token:$value"))
}

function Invoke-Git {
    param(
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [switch]$WithAuth,
        [string]$RemoteUrlForAuth = ''
    )

    foreach ($arg in $Arguments) {
        if ($arg -eq '-f' -or $arg -eq '--force' -or $arg -like '--force-with-lease*' -or $arg -match '^\+') {
            throw "禁止执行强制或覆盖类 git 参数: $arg"
        }
    }

    $prevPref = $ErrorActionPreference
    $prevPrompt = $env:GIT_TERMINAL_PROMPT
    $env:GIT_TERMINAL_PROMPT = '0'
    $appliedAuth = $false
    try {
        if ($WithAuth -and $RemoteUrlForAuth -match '^https://github\.com/') {
            if ([string]::IsNullOrEmpty($script:ReleaseBasicAuth)) {
                throw '内部错误：缺少 Git 鉴权凭据'
            }
            $env:GIT_CONFIG_COUNT = '1'
            $env:GIT_CONFIG_KEY_0 = 'http.extraheader'
            $env:GIT_CONFIG_VALUE_0 = "AUTHORIZATION: basic $($script:ReleaseBasicAuth)"
            $appliedAuth = $true
        }
        $ErrorActionPreference = 'Continue'
        $rawOutput = & git @Arguments 2>&1
        $exitCode = $LASTEXITCODE
        $lines = @()
        if ($null -ne $rawOutput) {
            foreach ($item in @($rawOutput)) {
                $lines += (Protect-SecretText "$item")
            }
        }
        return [pscustomobject]@{
            ExitCode = [int]$exitCode
            Output   = $lines
            Text     = ($lines -join "`n").Trim()
        }
    } finally {
        $ErrorActionPreference = $prevPref
        if ($null -eq $prevPrompt) {
            Remove-Item Env:GIT_TERMINAL_PROMPT -ErrorAction SilentlyContinue
        } else {
            $env:GIT_TERMINAL_PROMPT = $prevPrompt
        }
        if ($appliedAuth) {
            Remove-Item Env:GIT_CONFIG_COUNT -ErrorAction SilentlyContinue
            Remove-Item Env:GIT_CONFIG_KEY_0 -ErrorAction SilentlyContinue
            Remove-Item Env:GIT_CONFIG_VALUE_0 -ErrorAction SilentlyContinue
        }
    }
}

function Invoke-GradleBuild {
    param([string[]]$Arguments)

    if (-not $env:JAVA_HOME) {
        $env:JAVA_HOME = 'C:\Android\jdk-17'
    }
    if (-not $env:ANDROID_HOME) {
        $env:ANDROID_HOME = 'C:\Android\Sdk'
    }
    if (-not (Get-Command gradle -ErrorAction SilentlyContinue)) {
        $env:PATH = "$env:JAVA_HOME\bin;C:\Android\gradle-8.9\bin;$env:ANDROID_HOME\platform-tools;$env:PATH"
    }

    $prevPref = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $rawOutput = & gradle @Arguments 2>&1
        $exitCode = $LASTEXITCODE
        $lines = @()
        if ($null -ne $rawOutput) {
            foreach ($item in @($rawOutput)) {
                $lines += (Protect-SecretText "$item")
            }
        }
        return [pscustomobject]@{
            ExitCode = [int]$exitCode
            Output   = $lines
            Text     = ($lines -join "`n").Trim()
        }
    } finally {
        $ErrorActionPreference = $prevPref
    }
}

function Test-RepoUrlMatches {
    param(
        [string]$Url,
        [string]$ExpectedOwner,
        [string]$ExpectedRepo
    )
    if ([string]::IsNullOrWhiteSpace($Url)) { return $false }
    $trimmed = $Url.Trim()
    $escapedOwner = [regex]::Escape($ExpectedOwner)
    $escapedRepo = [regex]::Escape($ExpectedRepo)
    $pattern = "^(?:https://github\.com/|git@github\.com:|ssh://git@github\.com/)$escapedOwner/$escapedRepo(?:\.git)?/?$"
    return [regex]::IsMatch($trimmed, $pattern, [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)
}

function Get-VersionInfo {
    param([string]$GradleFilePath)
    if (-not (Test-Path -LiteralPath $GradleFilePath -PathType Leaf)) {
        throw "找不到 Gradle 配置文件: $GradleFilePath"
    }
    $gradleText = [System.IO.File]::ReadAllText($GradleFilePath, [System.Text.Encoding]::UTF8)
    $nameMatch = [regex]::Match($gradleText, 'versionName\s*=\s*"([^"]+)"')
    if (-not $nameMatch.Success) {
        throw '无法从 app/build.gradle.kts 解析 versionName'
    }
    $codeMatch = [regex]::Match($gradleText, 'versionCode\s*=\s*(\d+)')
    if (-not $codeMatch.Success) {
        throw '无法从 app/build.gradle.kts 解析 versionCode'
    }
    $versionName = $nameMatch.Groups[1].Value.Trim()
    if ($versionName -notmatch '^[0-9]+\.[0-9]+\.[0-9]+$') {
        throw "versionName 格式无效: $versionName"
    }
    $versionCode = [int]$codeMatch.Groups[1].Value
    if ($versionCode -le 0) {
        throw "versionCode 必须大于 0: $versionCode"
    }
    return [pscustomobject]@{
        VersionName = $versionName
        VersionCode = $versionCode
        Tag         = "v$versionName"
    }
}

function Test-ApkArtifact {
    param(
        [string]$ApkPath,
        [string]$MetadataPath,
        [string]$ExpectedAppId,
        [string]$ExpectedVersionName,
        [int]$ExpectedVersionCode
    )
    if (-not (Test-Path -LiteralPath $ApkPath -PathType Leaf)) {
        throw "找不到 APK 产物: $ApkPath"
    }
    $fullApkPath = (Resolve-Path -LiteralPath $ApkPath).Path
    $apkItem = Get-Item -LiteralPath $fullApkPath
    if ($apkItem.Length -le 0) {
        throw "APK 产物为空文件: $fullApkPath"
    }

    if (-not (Test-Path -LiteralPath $MetadataPath -PathType Leaf)) {
        throw "找不到构建元数据文件: $MetadataPath"
    }
    $metaText = [System.IO.File]::ReadAllText($MetadataPath, [System.Text.Encoding]::UTF8)
    try {
        $meta = $metaText | ConvertFrom-Json
    } catch {
        throw "构建元数据 JSON 解析失败: $MetadataPath"
    }
    if ($meta.applicationId -ne $ExpectedAppId) {
        throw "APK applicationId 不匹配: 期望 $ExpectedAppId，实际 $($meta.applicationId)"
    }
    if ($meta.variantName -ne 'release') {
        throw "APK variantName 不匹配: 期望 release，实际 $($meta.variantName)"
    }
    $elements = @($meta.elements)
    $matching = @($elements | Where-Object {
        $_.outputFile -eq 'app-release.apk' -and
        [int]$_.versionCode -eq $ExpectedVersionCode -and
        $_.versionName -eq $ExpectedVersionName
    })
    if ($matching.Count -ne 1) {
        throw "output-metadata.json 与目标版本不匹配: 期望 app-release.apk ($ExpectedVersionName / $ExpectedVersionCode)"
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = $null
    try {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($fullApkPath)
        if ($zip.Entries.Count -le 0) {
            throw "APK 压缩包无内容: $fullApkPath"
        }
        $manifest = $zip.GetEntry('AndroidManifest.xml')
        if ($null -eq $manifest) {
            throw "APK 缺少 AndroidManifest.xml: $fullApkPath"
        }
    } catch {
        throw "APK 产物无效（不是有效 ZIP/APK）: $(Get-SanitizedErrorMessage $_)"
    } finally {
        if ($null -ne $zip) { $zip.Dispose() }
    }

    $sha256 = (Get-FileHash -LiteralPath $fullApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
    return [pscustomobject]@{
        Path   = $fullApkPath
        Size   = [int64]$apkItem.Length
        Sha256 = $sha256
    }
}

function Assert-NoExistingRelease {
    param(
        [string]$Owner,
        [string]$Repo,
        [string]$Tag,
        [hashtable]$Headers
    )
    $byTagUri = "https://api.github.com/repos/$Owner/$Repo/releases/tags/$Tag"
    $existingByTag = $null
    try {
        $existingByTag = Invoke-RestMethod -Method Get -Uri $byTagUri -Headers $Headers
    } catch {
        $code = Get-HttpStatusCode $_
        if ($code -ne 404) {
            throw "检查已存在 Release 失败（$Tag）: $(Get-SanitizedErrorMessage $_)"
        }
    }
    if ($null -ne $existingByTag) {
        throw "GitHub 已存在 tag $Tag 的 Release（id=$($existingByTag.id)），拒绝覆盖或删除"
    }

    # releases/tags/{tag} 不会返回 draft release，需额外分页扫描全部 releases
    $maxPages = 20
    for ($page = 1; $page -le $maxPages; $page++) {
        $listUri = "https://api.github.com/repos/$Owner/$Repo/releases?per_page=100&page=$page"
        try {
            $batch = Invoke-RestMethod -Method Get -Uri $listUri -Headers $Headers
        } catch {
            throw "列举 GitHub Releases 失败（第 $page 页）: $(Get-SanitizedErrorMessage $_)"
        }
        $items = @($batch)
        if ($items.Count -eq 0) { break }
        foreach ($rel in $items) {
            if ($null -ne $rel -and $rel.tag_name -eq $Tag) {
                $kind = if ($rel.draft -eq $true) { 'Draft Release' } else { 'Release' }
                throw "GitHub 已存在 tag $Tag 的 $kind（id=$($rel.id)），拒绝覆盖或删除"
            }
        }
        if ($items.Count -lt 100) { break }
        if ($page -eq $maxPages) { throw 'Release 列表未扫描完，无法排除同名草稿，已停止发版' }
    }
}

function Assert-CleanWorkingTree {
    $status = Invoke-Git -Arguments @('status', '--porcelain', '--untracked-files=all')
    if ($status.ExitCode -ne 0) {
        throw "检查工作区状态失败（exit=$($status.ExitCode)）: $($status.Text)"
    }
    if (-not [string]::IsNullOrWhiteSpace($status.Text)) {
        throw "工作区存在未提交改动或未跟踪文件，拒绝发版。请先提交或清理。"
    }
}

function Get-PinnedHead {
    $rev = Invoke-Git -Arguments @('rev-parse', '--verify', 'HEAD')
    if ($rev.ExitCode -ne 0) {
        throw "读取 HEAD 失败（exit=$($rev.ExitCode)）: $($rev.Text)"
    }
    $sha = $rev.Text.Trim()
    if ($sha -notmatch '^[0-9a-f]{40}$') {
        throw "HEAD 提交 SHA 无效: $sha"
    }
    return $sha
}

function Assert-OriginRepository {
    param(
        [string]$ExpectedOwner,
        [string]$ExpectedRepo
    )
    $fetchUrlRes = Invoke-Git -Arguments @('remote', 'get-url', 'origin')
    if ($fetchUrlRes.ExitCode -ne 0) {
        throw "读取 origin fetch URL 失败（exit=$($fetchUrlRes.ExitCode)）: $($fetchUrlRes.Text)"
    }
    $fetchUrl = $fetchUrlRes.Text.Trim()
    if (-not (Test-RepoUrlMatches -Url $fetchUrl -ExpectedOwner $ExpectedOwner -ExpectedRepo $ExpectedRepo)) {
        throw "origin fetch URL 与目标仓库 $ExpectedOwner/$ExpectedRepo 不匹配: $fetchUrl"
    }

    $pushUrlRes = Invoke-Git -Arguments @('remote', 'get-url', '--push', '--all', 'origin')
    if ($pushUrlRes.ExitCode -ne 0) {
        throw "读取 origin push URL 失败（exit=$($pushUrlRes.ExitCode)）: $($pushUrlRes.Text)"
    }
    if ($pushUrlRes.Output.Count -ne 1) {
        throw 'origin push URL 必须只有一个，已停止发版'
    }
    $pushUrl = $pushUrlRes.Text.Trim()
    if (-not (Test-RepoUrlMatches -Url $pushUrl -ExpectedOwner $ExpectedOwner -ExpectedRepo $ExpectedRepo)) {
        throw "origin push URL 与目标仓库 $ExpectedOwner/$ExpectedRepo 不匹配: $pushUrl"
    }

    return [pscustomobject]@{
        FetchUrl = $fetchUrl
        PushUrl  = $pushUrl
    }
}

function Test-LocalTagExists {
    param([string]$Tag)
    $res = Invoke-Git -Arguments @('show-ref', '--verify', '--quiet', "refs/tags/$Tag")
    if ($res.ExitCode -eq 0) { return $true }
    if ($res.ExitCode -eq 1) { return $false }
    throw "检查本地 tag 失败（exit=$($res.ExitCode)）: $($res.Text)"
}

function Assert-NoRemoteTagConflict {
    param(
        [string]$Tag,
        [string]$FetchUrl
    )
    $lsRemote = Invoke-Git -Arguments @('ls-remote', '--refs', '--tags', 'origin', "refs/tags/$Tag") -WithAuth -RemoteUrlForAuth $FetchUrl
    if ($lsRemote.ExitCode -ne 0) {
        throw "检查远端 tag 冲突失败（exit=$($lsRemote.ExitCode)）: $($lsRemote.Text)"
    }
    foreach ($line in $lsRemote.Output) {
        if ($line -match "refs/tags/$([regex]::Escape($Tag))(\s|$)") {
            throw "远端已存在 tag $Tag，拒绝覆盖或删除"
        }
    }
}

$apkPath = Join-Path $root $apkRelPath
$metadataPath = Join-Path $root $metadataRelPath
$gradleBuildFile = Join-Path $root 'app/build.gradle.kts'

Push-Location $root
try {
    # 1. 校验版本号
    $versionInfo = Get-VersionInfo -GradleFilePath $gradleBuildFile
    $version = $versionInfo.VersionName
    $versionCode = $versionInfo.VersionCode
    $tag = $versionInfo.Tag

    # 2. 校验仓库 URL 与 HEAD
    $targetCommit = Get-PinnedHead
    $originInfo = Assert-OriginRepository -ExpectedOwner $owner -ExpectedRepo $repo
    $branchRes = Invoke-Git -Arguments @('symbolic-ref', '--short', '-q', 'HEAD')
    $currentBranch = if ($branchRes.ExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace($branchRes.Text)) {
        $branchRes.Text.Trim()
    } else {
        '(detached HEAD)'
    }
    $localTagExists = Test-LocalTagExists -Tag $tag

    if ($DryRun) {
        $statusRes = Invoke-Git -Arguments @('status', '--porcelain', '--untracked-files=all')
        if ($statusRes.ExitCode -ne 0) {
            throw "DryRun 检查工作区状态失败（exit=$($statusRes.ExitCode)）: $($statusRes.Text)"
        }
        $treeClean = [string]::IsNullOrWhiteSpace($statusRes.Text)
        $apkExists = Test-Path -LiteralPath $apkPath -PathType Leaf
        $metaExists = Test-Path -LiteralPath $metadataPath -PathType Leaf

        Write-Host '==> [DryRun] 仅执行本地检查，无构建/推送/标签/API 调用，不读取凭据'
        Write-Host "    仓库: $owner/$repo ($($originInfo.PushUrl))"
        Write-Host "    版本: $version (versionCode=$versionCode), tag=$tag"
        Write-Host "    分支/HEAD: $currentBranch @ $targetCommit"
        Write-Host "    推送目标: origin HEAD:main"
        Write-Host "    发布附件: $assetName ($apkRelPath)"
        Write-Host "    Release 备注: $Notes"
        if ($treeClean) {
            Write-Host '    [OK] 工作区干净'
        } else {
            Write-Host '    [WOULD STOP] 工作区存在未提交改动或未跟踪文件，真实发版将在此停止'
        }
        if ($localTagExists) {
            Write-Host "    [WOULD STOP] 本地已存在 tag $tag，真实发版将在此停止"
        } else {
            Write-Host "    [OK] 本地无 tag $tag 冲突"
        }
        if ($apkExists -and $metaExists) {
            Write-Host '    [INFO] 本地已存在 APK 与 output-metadata.json（真实发版会重新构建并严格校验）'
        } else {
            Write-Host '    [INFO] 尚未找到完整 release 产物（真实发版将执行 :app:assembleRelease 并校验）'
        }
        Write-Host '    计划步骤:'
        Write-Host '      1. 校验版本、干净工作区、固定 HEAD、origin 仓库、本地 tag 冲突'
        Write-Host '      2. 校验分支和历史版本，执行单测、Lint、:app:assembleRelease，核验版本与生产签名并归档 mapping'
        Write-Host '      3. 读取 token（仅真实发版），检查远端 tag 与已存在 Release/Draft 冲突'
        Write-Host '      4. 非强推执行 git push origin HEAD:main（校验 HEAD 仍为固定提交）'
        Write-Host "      5. 非强制创建并核验 tag $tag 指向 $targetCommit，非强推 refs/tags/$tag"
        Write-Host '      6. 创建 Draft Release → 上传 jmreader.apk → 核验文件名/state=uploaded/大小 → 发布 Draft'
        return
    }

    # --- 以下为真实发版路径 ---

    # 3. 校验源树干净 & 本地无 tag 冲突（在构建与任何网络操作之前立即拦截）
    Assert-CleanWorkingTree
    if ($localTagExists) {
        throw "本地已存在 tag $tag，拒绝覆盖或删除"
    }

    Write-Host "==> 目标版本 v$version (versionCode=$versionCode), 分支 $currentBranch, 固定 HEAD=$targetCommit"

    if ($currentBranch -notin @('master', 'main')) { throw '只允许从 master/main 发版' }
    $tags = Invoke-Git -Arguments @('for-each-ref', '--sort=-v:refname', '--format=%(refname:short)', 'refs/tags/v*')
    $previous = $tags.Output | Where-Object { $_ -match '^v[0-9]+\.[0-9]+\.[0-9]+$' } | Select-Object -First 1
    if ($tags.ExitCode -ne 0 -or -not $previous) { throw '无法确定上一正式版本，请先同步标签' }
    $baseline = Invoke-Git -Arguments @('show', ($previous + ':app/build.gradle.kts'))
    if ($baseline.ExitCode -ne 0 -or $baseline.Text -notmatch 'versionCode\s*=\s*([0-9]+)') { throw '旧版 versionCode 不可用' }
    if ($versionCode -le [int]$Matches[1] -or [version]$version -le [version]$previous.Substring(1)) {
        throw "版本号与 versionCode 都必须高于 $previous"
    }
    # 4. 构建 release APK 并严格校验产物
    Write-Host '==> 构建 :app:assembleRelease'
    $buildRes = Invoke-GradleBuild -Arguments @(':app:testDebugUnitTest', ':app:lintDebug', ':app:assembleRelease', '--console=plain')
    $buildSummary = @($buildRes.Output | Where-Object { $_ -match '^e: |FAILED|BUILD' })
    if ($buildSummary.Count -gt 0) {
        $buildSummary | ForEach-Object { Write-Host "    $_" }
    }
    if ($buildRes.ExitCode -ne 0) {
        $tail = $buildRes.Output | Select-Object -Last 20
        if ($tail) {
            Write-Host '==> 构建失败输出摘要:'
            $tail | ForEach-Object { Write-Host "    $_" }
        }
        throw "构建失败（exit=$($buildRes.ExitCode)）"
    }

    $apkInfo = Test-ApkArtifact `
        -ApkPath $apkPath `
        -MetadataPath $metadataPath `
        -ExpectedAppId $expectedApplicationId `
        -ExpectedVersionName $version `
        -ExpectedVersionCode $versionCode
    # 同时读取 APK 内清单，避免仅凭旁边的 output-metadata.json 放行旧包。
    $aapt = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0\aapt2'
    $badging = @(& $aapt dump badging $apkInfo.Path)
    $packageLine = "package: name='$expectedApplicationId' versionCode='$versionCode' versionName='$version'"
    if ($LASTEXITCODE -ne 0 -or !$badging.Count -or !$badging[0].StartsWith($packageLine, [StringComparison]::Ordinal)) {
        throw 'APK 内清单与目标包名或版本不匹配'
    }
    $signer = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0\apksigner.bat'
    $certs = @(& $signer verify --print-certs $apkInfo.Path)
    $digests = @($certs | Where-Object { $_ -match '^Signer #[0-9]+ certificate SHA-256 digest:' })
    if ($LASTEXITCODE -ne 0 -or $digests.Count -ne 1 -or
        $digests[0] -notmatch '^Signer #1 certificate SHA-256 digest: 10e9689734c2408c7fff02a3f923fc98fbcf4efb13731c5faa066fc34a056611$') {
        throw 'APK 生产签名不匹配'
    }
    $mapping = Join-Path $root 'app/build/outputs/mapping/release/mapping.txt'
    if (!(Test-Path -LiteralPath $mapping -PathType Leaf) -or (Get-Item -LiteralPath $mapping).Length -eq 0) {
        throw '缺少 R8 mapping'
    }
    $archive = Join-Path $root "release-mappings/$tag-$($apkInfo.Sha256)"
    New-Item -ItemType Directory -Path $archive -Force | Out-Null
    Copy-Item -LiteralPath $mapping -Destination (Join-Path $archive 'mapping.txt') -ErrorAction Stop
    Write-Host "    产物校验通过: size=$($apkInfo.Size) bytes, sha256=$($apkInfo.Sha256)"

    # 构建后再次确认源树仍干净、HEAD 未变化
    Assert-CleanWorkingTree
    $postBuildHead = Get-PinnedHead
    if ($postBuildHead -ne $targetCommit) {
        throw "构建后 HEAD 发生变化（期望 $targetCommit，实际 $postBuildHead），中止发版"
    }

    # 5. 所有本地校验与构建通过后，才读取凭据并配置网络
    Read-ReleaseToken -Path $tokenFile
    Configure-GitHubNetwork
    $headers = Get-ReleaseAuthHeaders

    # 6. 远端 tag 与已存在 Release/Draft 冲突检查（任一冲突立即停止）
    Write-Host "==> 检查远端 tag 与 Release 冲突 ($tag)"
    Assert-NoRemoteTagConflict -Tag $tag -FetchUrl $originInfo.FetchUrl
    Assert-NoExistingRelease -Owner $owner -Repo $repo -Tag $tag -Headers $headers

    # 7. 推送代码到 origin HEAD:main（禁止强推，且推送前再次校验 HEAD 仍为固定提交）
    $prePushHead = Get-PinnedHead
    if ($prePushHead -ne $targetCommit) {
        throw "推送前 HEAD 发生变化（期望 $targetCommit，实际 $prePushHead），中止发版"
    }
    Write-Host "==> 推送代码 origin HEAD:main ($targetCommit)"
    $pushMain = Invoke-Git -Arguments @('push', 'origin', 'HEAD:main') -WithAuth -RemoteUrlForAuth $originInfo.PushUrl
    $pushMain.Output | ForEach-Object { Write-Host "    $_" }
    if ($pushMain.ExitCode -ne 0) {
        throw "push origin HEAD:main 失败（exit=$($pushMain.ExitCode)）"
    }

    # 8. 在固定目标提交上创建并推送 tag（禁止 -f / 覆盖 / 删除）
    Write-Host "==> 创建并核验 tag $tag -> $targetCommit"
    $tagCreate = Invoke-Git -Arguments @('tag', $tag, $targetCommit)
    if ($tagCreate.ExitCode -ne 0) {
        throw "创建本地 tag $tag 失败（注意：代码已推送至 origin/main @ $targetCommit，请勿重复覆盖）。exit=$($tagCreate.ExitCode): $($tagCreate.Text)"
    }
    $tagCommitRes = Invoke-Git -Arguments @('rev-parse', '--verify', "refs/tags/$tag^{commit}")
    if ($tagCommitRes.ExitCode -ne 0 -or $tagCommitRes.Text.Trim() -ne $targetCommit) {
        throw "本地 tag $tag 未指向目标提交 $targetCommit（实际: $($tagCommitRes.Text.Trim())）"
    }

    Write-Host "==> 推送 tag refs/tags/$tag"
    $pushTag = Invoke-Git -Arguments @('push', 'origin', "refs/tags/$tag") -WithAuth -RemoteUrlForAuth $originInfo.PushUrl
    $pushTag.Output | ForEach-Object { Write-Host "    $_" }
    if ($pushTag.ExitCode -ne 0) {
        throw "push tag $tag 失败（注意：代码已推送至 origin/main @ $targetCommit，本地 tag 已创建，未创建 Release）。exit=$($pushTag.ExitCode)"
    }

    # 9. 先创建 Draft Release
    Write-Host "==> 创建 Draft Release ($tag)"
    $createBody = @{
        tag_name         = $tag
        target_commitish = $targetCommit
        name             = "JMReader $tag"
        body             = $Notes
        draft            = $true
        prerelease       = $false
    } | ConvertTo-Json
    $createUri = "https://api.github.com/repos/$owner/$repo/releases"
    try {
        $release = Invoke-RestMethod -Method Post -Uri $createUri `
            -Headers $headers `
            -Body ([System.Text.Encoding]::UTF8.GetBytes($createBody)) `
            -ContentType 'application/json; charset=utf-8'
    } catch {
        throw "创建 Draft Release 失败（代码与 tag 已推送，请检查后补建 Release）: $(Get-SanitizedErrorMessage $_)"
    }
    if ($null -eq $release -or $null -eq $release.id -or [int64]$release.id -le 0) {
        throw '创建 Draft Release 返回无效响应（缺少有效 id）'
    }
    if ($release.tag_name -ne $tag -or $release.draft -ne $true) {
        throw "创建 Draft Release 返回状态异常（tag=$($release.tag_name), draft=$($release.draft)），已停止发布"
    }
    $draftId = [int64]$release.id
    $draftUrl = if ($release.html_url) { "$($release.html_url)" } else { "https://github.com/$owner/$repo/releases" }
    Write-Host "    已创建 Draft Release: id=$draftId"

    # 10. 发出发布请求后，网络错误不能证明草稿仍未发布。
    $publishAttempted = $false
    try {
        Write-Host "==> 上传 $assetName ($($apkInfo.Size) bytes)"
        $uploadUri = "https://uploads.github.com/repos/$owner/$repo/releases/$draftId/assets?name=$assetName"
        $uploaded = Invoke-RestMethod -Method Post -Uri $uploadUri `
            -Headers $headers `
            -ContentType 'application/vnd.android.package-archive' `
            -InFile $apkInfo.Path

        if ($null -eq $uploaded) {
            throw '上传返回空响应'
        }
        if ($uploaded.name -ne $assetName) {
            throw "上传响应文件名不匹配: 期望 $assetName，实际 $($uploaded.name)"
        }
        if ($uploaded.state -ne 'uploaded') {
            throw "上传响应状态异常: 期望 uploaded，实际 $($uploaded.state)"
        }
        if ([int64]$uploaded.size -ne $apkInfo.Size) {
            throw "上传响应文件大小不匹配: 期望 $($apkInfo.Size)，实际 $($uploaded.size)"
        }

        Write-Host '==> 核验 Draft Release 附件状态'
        $releaseGetUri = "https://api.github.com/repos/$owner/$repo/releases/$draftId"
        $verified = Invoke-RestMethod -Method Get -Uri $releaseGetUri -Headers $headers
        if ($null -eq $verified -or [int64]$verified.id -ne $draftId) {
            throw '核验 Draft Release 返回无效 id'
        }
        if ($verified.tag_name -ne $tag -or $verified.draft -ne $true) {
            throw "核验 Draft Release 状态异常（tag=$($verified.tag_name), draft=$($verified.draft)）"
        }
        $matchedAssets = @($verified.assets | Where-Object { $_.name -eq $assetName })
        if ($matchedAssets.Count -ne 1) {
            throw "核验 Draft Release 附件数量异常: 期望 1 个 $assetName，实际 $($matchedAssets.Count)"
        }
        $verifiedAsset = $matchedAssets[0]
        if ($verifiedAsset.state -ne 'uploaded') {
            throw "核验附件状态异常: 期望 uploaded，实际 $($verifiedAsset.state)"
        }
        if ([int64]$verifiedAsset.size -ne $apkInfo.Size) {
            throw "核验附件大小不匹配: 期望 $($apkInfo.Size)，实际 $($verifiedAsset.size)"
        }

        Write-Host "==> 核验通过，发布 Draft Release (id=$draftId)"
        $publishBody = @{ draft = $false } | ConvertTo-Json
        $publishAttempted = $true
        $published = Invoke-RestMethod -Method Patch -Uri $releaseGetUri `
            -Headers $headers `
            -Body ([System.Text.Encoding]::UTF8.GetBytes($publishBody)) `
            -ContentType 'application/json; charset=utf-8'

        if ($null -eq $published -or [int64]$published.id -ne $draftId -or $published.draft -ne $false -or $published.tag_name -ne $tag) {
            throw "发布响应状态异常（id=$($published.id), tag=$($published.tag_name), draft=$($published.draft)）"
        }
    } catch {
        $reason = Get-SanitizedErrorMessage $_
        if ($publishAttempted) {
            throw "发布状态未确认：id=$draftId, tag=$tag, url=$draftUrl。请先在 GitHub 核实是否已发布，避免重复操作。原因: $reason"
        }
        throw "Release 发布流程失败，Draft Release 已保留（未发布、未删除）：id=$draftId, tag=$tag, url=$draftUrl。原因: $reason。请登录 GitHub 检查附件并手动发布或处理该 Draft。"
    }

    Write-Host ''
    Write-Host "发布成功: v$version ($tag) @ $targetCommit"
    Write-Host "发布页: https://github.com/$owner/$repo/releases/tag/$tag"
    Write-Host "固定下载: https://github.com/$owner/$repo/releases/latest/download/$assetName"
} finally {
    Clear-ReleaseSecrets
    Pop-Location
}
