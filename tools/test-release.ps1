param()

# 离线测试脚本：验证 tools/release.ps1 的 UTF-8 单 BOM、PowerShell 5.1 语法、
# -DryRun 无副作用/不读凭据，以及完全隔离的假 git/gradle/HTTP 成功与失败分支。
# 不会执行任何真实 git 推送/标签操作、不会联网、不会读取真实 token。

$ErrorActionPreference = 'Stop'
$scriptDir = $PSScriptRoot
$releaseScript = Join-Path $scriptDir 'release.ps1'

$script:Passed = 0
$script:Failed = 0

function Assert-True {
    param([bool]$Condition, [string]$Message)
    if (-not $Condition) { throw "ASSERT FAILED: $Message" }
}

function Run-Test {
    param(
        [string]$Name,
        [scriptblock]$Body
    )
    try {
        & $Body
        $script:Passed++
        Write-Host "[PASS] $Name"
    } catch {
        $script:Failed++
        Write-Host "[FAIL] $Name :: $($_.Exception.Message)"
    }
}

function Test-SingleUtf8Bom {
    param([string]$Path)
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    Assert-True ($bytes.Length -ge 3) "$Path 长度不足 3 字节"
    Assert-True ($bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) "$Path 缺少 UTF-8 BOM"
    $hasSecondBom = $bytes.Length -ge 6 -and $bytes[3] -eq 0xEF -and $bytes[4] -eq 0xBB -and $bytes[5] -eq 0xBF
    Assert-True (-not $hasSecondBom) "$Path 存在重复 UTF-8 BOM"
    $tokens = $null
    $errors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($Path, [ref]$tokens, [ref]$errors)
    Assert-True ($errors.Count -eq 0) "$Path 存在 PowerShell 语法错误: $(($errors | ForEach-Object { $_.Message }) -join '; ')"
}

function Invoke-IsolatedScenario {
    param(
        [string]$ScenarioName,
        [hashtable]$Config
    )
    $tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("jm_rel_test_" + [guid]::NewGuid().ToString('N'))
    $fakeHome = Join-Path $tempRoot 'home'
    $fakeRepo = Join-Path $tempRoot 'repo'
    $fakeTools = Join-Path $fakeRepo 'tools'
    $fakeApp = Join-Path $fakeRepo 'app'
    $fakeConfigDir = Join-Path $fakeHome '.config\jmreader'
    $statePath = Join-Path $tempRoot 'state.json'
    $eventsPath = Join-Path $tempRoot 'events.jsonl'
    $runnerPath = Join-Path $tempRoot 'runner.ps1'

    New-Item -ItemType Directory -Path $fakeTools, $fakeApp, $fakeConfigDir -Force | Out-Null
    Copy-Item -LiteralPath $releaseScript -Destination (Join-Path $fakeTools 'release.ps1') -Force

    $versionName = if ($Config.ContainsKey('VersionName')) { $Config.VersionName } else { '1.2.3' }
    $versionCode = if ($Config.ContainsKey('VersionCode')) { [int]$Config.VersionCode } else { 99 }
    $gradleContent = @"
android {
    defaultConfig {
        applicationId = "com.jmreader"
        versionCode = $versionCode
        versionName = "$versionName"
    }
}
"@
    [System.IO.File]::WriteAllText((Join-Path $fakeApp 'build.gradle.kts'), $gradleContent, [System.Text.Encoding]::UTF8)

    $fakeToken = 'FAKE_SECRET_TOKEN_XYZ_987654321'
    $fakeBasic = [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("x-access-token:$fakeToken"))
    if (-not $Config.SkipToken) {
        [System.IO.File]::WriteAllText((Join-Path $fakeConfigDir 'token.txt'), $fakeToken, [System.Text.Encoding]::UTF8)
    }

    $headSha = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
    $wrongSha = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'

    $scenarioState = @{
        HeadSha             = $headSha
        WrongSha            = $wrongSha
        FetchUrl            = if ($Config.FetchUrl) { $Config.FetchUrl } else { 'https://github.com/cycle123123123/cc.git' }
        PushUrl             = if ($Config.PushUrl) { $Config.PushUrl } else { 'https://github.com/cycle123123123/cc.git' }
        Branch              = 'master'
        Dirty               = [bool]$Config.Dirty
        LocalTagExists      = [bool]$Config.LocalTagExists
        RemoteTagExists     = [bool]$Config.RemoteTagExists
        BuildExitCode       = if ($Config.ContainsKey('BuildExitCode')) { [int]$Config.BuildExitCode } else { 0 }
        BadManifest         = [bool]$Config.BadManifest
        BadCert             = [bool]$Config.BadCert
        NoMapping           = [bool]$Config.NoMapping
        InvalidApk          = [bool]$Config.InvalidApk
        BadMetaVersion      = [bool]$Config.BadMetaVersion
        PushMainExitCode    = if ($Config.ContainsKey('PushMainExitCode')) { [int]$Config.PushMainExitCode } else { 0 }
        PushMainLeakSecret  = [bool]$Config.PushMainLeakSecret
        TagCreateExitCode   = if ($Config.ContainsKey('TagCreateExitCode')) { [int]$Config.TagCreateExitCode } else { 0 }
        TagCommitMismatch   = [bool]$Config.TagCommitMismatch
        PushTagExitCode     = if ($Config.ContainsKey('PushTagExitCode')) { [int]$Config.PushTagExitCode } else { 0 }
        ExistingReleaseTag  = [bool]$Config.ExistingReleaseTag
        ExistingDraftTag    = [bool]$Config.ExistingDraftTag
        UploadFail          = [bool]$Config.UploadFail
        UploadLeakSecret    = [bool]$Config.UploadLeakSecret
        VerifySizeMismatch  = [bool]$Config.VerifySizeMismatch
        VerifyStateMismatch = [bool]$Config.VerifyStateMismatch
        PublishFail         = [bool]$Config.PublishFail
        DryRun              = [bool]$Config.DryRun
        Notes               = if ($Config.Notes) { $Config.Notes } else { '测试发布说明' }
        VersionName         = $versionName
        VersionCode         = $versionCode
        FakeToken           = $fakeToken
        FakeBasic           = $fakeBasic
        FakeRepo            = $fakeRepo
        EventsPath          = $eventsPath
        DraftId             = 777
        UploadedSize        = 0
    }
    [System.IO.File]::WriteAllText($statePath, ($scenarioState | ConvertTo-Json -Depth 6), [System.Text.Encoding]::UTF8)

    $runnerCode = @'
param([string]$StatePath, [string]$FakeHome)
$ErrorActionPreference = 'Stop'
$env:USERPROFILE = $FakeHome
$env:HOME = $FakeHome
$global:MockCfg = [System.IO.File]::ReadAllText($StatePath, [System.Text.Encoding]::UTF8) | ConvertFrom-Json
$global:MockEventsPath = $global:MockCfg.EventsPath
$global:MockTagCreated = $false
$global:MockDraftCreated = $false
$global:MockUploadedSize = 0

function Record-Event {
    param([string]$Type, [hashtable]$Data)
    $entry = @{ type = $Type; data = $Data } | ConvertTo-Json -Compress -Depth 6
    [System.IO.File]::AppendAllText($global:MockEventsPath, $entry + "`n", [System.Text.Encoding]::UTF8)
}

function New-HttpError {
    param([int]$StatusCode, [string]$Message)
    $ex = New-Object System.Exception($Message)
    $resp = New-Object psobject -Property @{ StatusCode = $StatusCode }
    $ex | Add-Member -NotePropertyName Response -NotePropertyValue $resp -Force
    $rec = New-Object System.Management.Automation.ErrorRecord($ex, "Http$StatusCode", [System.Management.Automation.ErrorCategory]::ProtocolError, $null)
    return $rec
}

function Get-ItemProperty {
    param($Path, $ErrorAction)
    return [pscustomobject]@{ ProxyEnable = 0; ProxyServer = $null }
}

function Test-NetConnection {
    return [pscustomobject]@{ TcpTestSucceeded = $false }
}

function git {
    $a = @($args | ForEach-Object { "$_" })
    Record-Event -Type 'git' -Data @{ args = $a; hasAuthEnv = [bool]$env:GIT_CONFIG_COUNT }
    if ($a[0] -eq 'for-each-ref') { $global:LASTEXITCODE = 0; return 'v0.8.15' }
    if ($a[0] -eq 'show') { $global:LASTEXITCODE = 0; return 'versionCode = 48' }
    if ($a.Count -ge 2 -and $a[0] -eq 'rev-parse' -and $a[1] -eq '--verify') {
        $ref = $a[2]
        if ($ref -eq 'HEAD') {
            $global:LASTEXITCODE = 0
            return $global:MockCfg.HeadSha
        }
        if ($ref -like 'refs/tags/*^{commit}') {
            $global:LASTEXITCODE = 0
            if ($global:MockCfg.TagCommitMismatch) { return $global:MockCfg.WrongSha }
            return $global:MockCfg.HeadSha
        }
    }
    if ($a.Count -ge 2 -and $a[0] -eq 'symbolic-ref') {
        $global:LASTEXITCODE = 0
        return $global:MockCfg.Branch
    }
    if ($a.Count -ge 3 -and $a[0] -eq 'remote' -and $a[1] -eq 'get-url') {
        $global:LASTEXITCODE = 0
        if ($a[2] -eq '--push') {
            $urls = $global:MockCfg.PushUrl -split "`n"
            if ($a -contains '--all') { return $urls }
            return $urls[0]
        }
        return $global:MockCfg.FetchUrl
    }
    if ($a.Count -ge 1 -and $a[0] -eq 'status') {
        $global:LASTEXITCODE = 0
        if ($global:MockCfg.Dirty) { return ' M app/build.gradle.kts' }
        return ''
    }
    if ($a.Count -ge 1 -and $a[0] -eq 'show-ref') {
        if ($global:MockCfg.LocalTagExists) { $global:LASTEXITCODE = 0 } else { $global:LASTEXITCODE = 1 }
        return ''
    }
    if ($a.Count -ge 1 -and $a[0] -eq 'ls-remote') {
        $global:LASTEXITCODE = 0
        if ($global:MockCfg.RemoteTagExists) {
            return "$($global:MockCfg.HeadSha)`trefs/tags/v$($global:MockCfg.VersionName)"
        }
        return ''
    }
    if ($a.Count -ge 3 -and $a[0] -eq 'push' -and $a[1] -eq 'origin' -and $a[2] -eq 'HEAD:main') {
        $global:LASTEXITCODE = [int]$global:MockCfg.PushMainExitCode
        if ($global:MockCfg.PushMainLeakSecret) {
            return "remote: Authorization: basic $($global:MockCfg.FakeBasic) token=$($global:MockCfg.FakeToken)"
        }
        return 'ok push main'
    }
    if ($a.Count -ge 3 -and $a[0] -eq 'tag') {
        $global:LASTEXITCODE = [int]$global:MockCfg.TagCreateExitCode
        if ($global:LASTEXITCODE -eq 0) { $global:MockTagCreated = $true }
        return ''
    }
    if ($a.Count -ge 3 -and $a[0] -eq 'push' -and $a[1] -eq 'origin' -and $a[2] -like 'refs/tags/*') {
        $global:LASTEXITCODE = [int]$global:MockCfg.PushTagExitCode
        return 'ok push tag'
    }
    $global:LASTEXITCODE = 99
    return "unexpected git args: $($a -join ' ')"
}

function gradle {
    $a = @($args | ForEach-Object { "$_" })
    Record-Event -Type 'gradle' -Data @{ args = $a }
    if ([int]$global:MockCfg.BuildExitCode -ne 0) {
        $global:LASTEXITCODE = [int]$global:MockCfg.BuildExitCode
        return 'BUILD FAILED in 1s'
    }
    $env:ANDROID_HOME = Join-Path $global:MockCfg.FakeRepo 'fake-sdk'
    $bin = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
    New-Item -ItemType Directory -Path $bin -Force | Out-Null
    $code = if ($global:MockCfg.BadManifest) { 1 } else { $global:MockCfg.VersionCode }
    [IO.File]::WriteAllText((Join-Path $bin 'aapt2.bat'), "@echo package: name='com.jmreader' versionCode='$code' versionName='$($global:MockCfg.VersionName)'`r`n@exit /b 0", [Text.Encoding]::ASCII)
    $digest = if ($global:MockCfg.BadCert) { 'invalid' } else { '10e9689734c2408c7fff02a3f923fc98fbcf4efb13731c5faa066fc34a056611' }
    [IO.File]::WriteAllText((Join-Path $bin 'apksigner.bat'), "@echo Signer #1 certificate SHA-256 digest: $digest`r`n@exit /b 0", [Text.Encoding]::ASCII)
    if (-not $global:MockCfg.NoMapping) {
        $map = Join-Path $global:MockCfg.FakeRepo 'app/build/outputs/mapping/release'
        New-Item -ItemType Directory -Path $map -Force | Out-Null
        [IO.File]::WriteAllText((Join-Path $map 'mapping.txt'), 'mock')
    }
    $outDir = Join-Path $global:MockCfg.FakeRepo 'app\build\outputs\apk\release'
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    $apkPath = Join-Path $outDir 'app-release.apk'
    if ($global:MockCfg.InvalidApk) {
        [System.IO.File]::WriteAllText($apkPath, 'NOT-A-ZIP', [System.Text.Encoding]::UTF8)
    } else {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $stage = Join-Path $global:MockCfg.FakeRepo 'apk_stage_tmp'
        New-Item -ItemType Directory -Path $stage -Force | Out-Null
        [System.IO.File]::WriteAllText((Join-Path $stage 'AndroidManifest.xml'), 'fake-manifest', [System.Text.Encoding]::UTF8)
        [System.IO.File]::WriteAllText((Join-Path $stage 'classes.dex'), 'fake-dex-0123456789', [System.Text.Encoding]::UTF8)
        if (Test-Path -LiteralPath $apkPath) { Remove-Item -LiteralPath $apkPath -Force }
        [System.IO.Compression.ZipFile]::CreateFromDirectory($stage, $apkPath)
        Remove-Item -LiteralPath $stage -Recurse -Force
    }
    $metaVersionName = if ($global:MockCfg.BadMetaVersion) { '0.0.1' } else { $global:MockCfg.VersionName }
    $metaVersionCode = if ($global:MockCfg.BadMetaVersion) { 1 } else { [int]$global:MockCfg.VersionCode }
    $metaJson = @{
        version = 3
        applicationId = 'com.jmreader'
        variantName = 'release'
        elements = @(
            @{
                type = 'SINGLE'
                versionCode = $metaVersionCode
                versionName = $metaVersionName
                outputFile = 'app-release.apk'
            }
        )
    } | ConvertTo-Json -Depth 5
    [System.IO.File]::WriteAllText((Join-Path $outDir 'output-metadata.json'), $metaJson, [System.Text.Encoding]::UTF8)
    $global:LASTEXITCODE = 0
    return 'BUILD SUCCESSFUL in 1s'
}

function Invoke-RestMethod {
    param(
        [string]$Method = 'Get',
        [string]$Uri,
        [hashtable]$Headers,
        $Body,
        [string]$ContentType,
        [string]$InFile
    )
    $m = $Method.ToUpperInvariant()
    $bodyText = $null
    if ($null -ne $Body) {
        if ($Body -is [byte[]]) {
            $bodyText = [System.Text.Encoding]::UTF8.GetString($Body)
        } else {
            $bodyText = "$Body"
        }
    }
    Record-Event -Type 'http' -Data @{ method = $m; uri = $Uri; body = $bodyText; inFile = $InFile }

    $tag = "v$($global:MockCfg.VersionName)"
    if ($m -eq 'GET' -and $Uri -eq "https://api.github.com/repos/cycle123123123/cc/releases/tags/$tag") {
        if ($global:MockCfg.ExistingReleaseTag) {
            return [pscustomobject]@{ id = 555; tag_name = $tag; draft = $false }
        }
        throw (New-HttpError -StatusCode 404 -Message 'Not Found')
    }
    if ($m -eq 'GET' -and $Uri -like 'https://api.github.com/repos/cycle123123123/cc/releases?per_page=100&page=*') {
        if ($global:MockCfg.ExistingDraftTag -and $Uri -like '*page=1') {
            return ,@([pscustomobject]@{ id = 666; tag_name = $tag; draft = $true })
        }
        return ,@()
    }
    if ($m -eq 'POST' -and $Uri -eq 'https://api.github.com/repos/cycle123123123/cc/releases') {
        $req = $bodyText | ConvertFrom-Json
        if ($req.draft -ne $true) {
            throw (New-HttpError -StatusCode 400 -Message 'Expected draft=true')
        }
        if ($req.tag_name -ne $tag) {
            throw (New-HttpError -StatusCode 400 -Message "Unexpected tag_name=$($req.tag_name)")
        }
        if ($req.target_commitish -ne $global:MockCfg.HeadSha) {
            throw (New-HttpError -StatusCode 400 -Message "Unexpected target_commitish")
        }
        $global:MockDraftCreated = $true
        return [pscustomobject]@{
            id = [int64]$global:MockCfg.DraftId
            tag_name = $tag
            draft = $true
            html_url = "https://github.com/cycle123123123/cc/releases/tag/untagged-draft"
            upload_url = "https://uploads.github.com/repos/cycle123123123/cc/releases/$($global:MockCfg.DraftId)/assets{?name,label}"
        }
    }
    if ($m -eq 'POST' -and $Uri -eq "https://uploads.github.com/repos/cycle123123123/cc/releases/$($global:MockCfg.DraftId)/assets?name=jmreader.apk") {
        if ($global:MockCfg.UploadFail) {
            $msg = if ($global:MockCfg.UploadLeakSecret) { "Upload failed token=$($global:MockCfg.FakeToken) Authorization: token $($global:MockCfg.FakeToken)" } else { 'Internal Server Error' }
            throw (New-HttpError -StatusCode 500 -Message $msg)
        }
        $size = (Get-Item -LiteralPath $InFile).Length
        $global:MockUploadedSize = [int64]$size
        return [pscustomobject]@{
            id = 9001
            name = 'jmreader.apk'
            state = 'uploaded'
            size = [int64]$size
        }
    }
    if ($m -eq 'GET' -and $Uri -eq "https://api.github.com/repos/cycle123123123/cc/releases/$($global:MockCfg.DraftId)") {
        $reportedSize = if ($global:MockCfg.VerifySizeMismatch) { $global:MockUploadedSize - 1 } else { $global:MockUploadedSize }
        $reportedState = if ($global:MockCfg.VerifyStateMismatch) { 'starter' } else { 'uploaded' }
        return [pscustomobject]@{
            id = [int64]$global:MockCfg.DraftId
            tag_name = $tag
            draft = $true
            assets = @(
                [pscustomobject]@{
                    id = 9001
                    name = 'jmreader.apk'
                    state = $reportedState
                    size = [int64]$reportedSize
                }
            )
        }
    }
    if ($m -eq 'PATCH' -and $Uri -eq "https://api.github.com/repos/cycle123123123/cc/releases/$($global:MockCfg.DraftId)") {
        if ($global:MockCfg.PublishFail) {
            throw (New-HttpError -StatusCode 502 -Message 'Bad Gateway')
        }
        $req = $bodyText | ConvertFrom-Json
        if ($req.draft -ne $false) {
            throw (New-HttpError -StatusCode 400 -Message 'Expected draft=false')
        }
        return [pscustomobject]@{
            id = [int64]$global:MockCfg.DraftId
            tag_name = $tag
            draft = $false
        }
    }
    throw (New-HttpError -StatusCode 500 -Message "Unexpected mock request: $m $Uri")
}

$targetScript = Join-Path $global:MockCfg.FakeRepo 'tools\release.ps1'
try {
    if ($global:MockCfg.DryRun) {
        & $targetScript -DryRun -Notes $global:MockCfg.Notes
    } else {
        & $targetScript -Notes $global:MockCfg.Notes
    }
    exit 0
} catch {
    Write-Host "ERROR: $($_.Exception.Message)"
    exit 1
}
'@
    [System.IO.File]::WriteAllText($runnerPath, $runnerCode, [System.Text.Encoding]::UTF8)

    try {
        $prevPref = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        $outLines = & powershell -NoProfile -ExecutionPolicy Bypass -File $runnerPath -StatePath $statePath -FakeHome $fakeHome 2>&1
        $exitCode = $LASTEXITCODE
        $ErrorActionPreference = $prevPref
        $output = ($outLines | ForEach-Object { "$_" }) -join "`n"
        $events = @()
        if (Test-Path -LiteralPath $eventsPath) {
            $rawLines = [System.IO.File]::ReadAllLines($eventsPath, [System.Text.Encoding]::UTF8)
            foreach ($line in $rawLines) {
                if (-not [string]::IsNullOrWhiteSpace($line)) {
                    $events += ($line | ConvertFrom-Json)
                }
            }
        }
        Assert-True (-not $output.Contains($fakeToken)) "$ScenarioName 输出泄漏了明文 token"
        Assert-True (-not $output.Contains($fakeBasic)) "$ScenarioName 输出泄漏了 Basic 凭据"
        return [pscustomobject]@{
            ExitCode = $exitCode
            Output   = $output
            Events   = $events
        }
    } finally {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# 1. BOM & PS 5.1 syntax
Run-Test 'release.ps1 single UTF-8 BOM and PS 5.1 syntax' {
    Test-SingleUtf8Bom $releaseScript
}

Run-Test 'test-release.ps1 single UTF-8 BOM and PS 5.1 syntax' {
    Test-SingleUtf8Bom (Join-Path $scriptDir 'test-release.ps1')
}

# 2. Static safety checks (no force flags, no delete method)
Run-Test 'release.ps1 static safety guards' {
    $text = [System.IO.File]::ReadAllText($releaseScript, [System.Text.Encoding]::UTF8)
    Assert-True ($text -cnotmatch "(?i)\bpush\b[^\r\n]*(\s-f\b|\s--force\b)") '包含强推参数'
    Assert-True ($text -cnotmatch "'push'[^\r\n]*'-f'") '包含数组形式强推参数'
    Assert-True ($text -cnotmatch "(?i)\btag\s+-f\b") '包含强制打 tag'
    Assert-True ($text -cnotmatch "'tag'[^\r\n]*'-f'") '包含数组形式强制打 tag'
    Assert-True ($text -cnotmatch "(?i)-Method\s+Delete\b") '包含删除 Release 调用'
    Assert-True ($text -cmatch "'origin',\s*'HEAD:main'") '未保留 origin HEAD:main 目标'
    Assert-True ($text -cmatch "jmreader\.apk") '未保留 jmreader.apk 附件名'
}

# 3. Direct -DryRun against real jmapp repo (no side effects, no credentials read)
Run-Test 'real repo -DryRun exits 0 with plan' {
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $out = (& powershell -NoProfile -File $releaseScript -DryRun -Notes '演练测试' 2>&1 | ForEach-Object { "$_" }) -join "`n"
    $code = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    Assert-True ($code -eq 0) "DryRun 退出码应为 0，实际 $code；输出: $out"
    Assert-True ($out -match '\[DryRun\]') '缺少 DryRun 标识'
    Assert-True ($out -match 'origin HEAD:main') '缺少推送目标说明'
    Assert-True ($out -match 'jmreader\.apk') '缺少附件名说明'
    Assert-True ($out -match 'Draft Release') '缺少 Draft 发布流程说明'
}

# 4. Isolated -DryRun with missing token & dirty tree
Run-Test 'isolated -DryRun skips token, build, push, http' {
    $r = Invoke-IsolatedScenario 'dryrun-no-token' @{ DryRun = $true; SkipToken = $true; Dirty = $true }
    Assert-True ($r.ExitCode -eq 0) "预期退出码 0，实际 $($r.ExitCode): $($r.Output)"
    Assert-True ($r.Output -match '\[WOULD STOP\]') '应提示真实发版将因脏工作区停止'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'gradle' }).Count -eq 0) 'DryRun 不应调用 gradle'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' }).Count -eq 0) 'DryRun 不应调用 HTTP'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -in @('push', 'tag', 'ls-remote') }).Count -eq 0) 'DryRun 不应执行远端或写 git 操作'
}

# 5. Full success flow
Run-Test 'isolated full release success (draft -> upload -> verify -> publish)' {
    $r = Invoke-IsolatedScenario 'success' @{ Notes = '中文测试说明 v1.2.3' }
    Assert-True ($r.ExitCode -eq 0) "预期退出码 0，实际 $($r.ExitCode): $($r.Output)"
    Assert-True ($r.Output -match '发布成功: v1\.2\.3 \(v1\.2\.3\)') '缺少发布成功摘要'

    $gradleCalls = @($r.Events | Where-Object { $_.type -eq 'gradle' })
    Assert-True ($gradleCalls[0].data.args -contains ':app:testDebugUnitTest' -and $gradleCalls[0].data.args -contains ':app:lintDebug') '缺少测试门禁'
    Assert-True ($gradleCalls.Count -eq 1) '应只构建一次'

    $gitWrites = @($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -in @('push', 'tag') })
    Assert-True ($gitWrites.Count -eq 3) "应有 3 次 git 写操作（push main, tag, push tag），实际 $($gitWrites.Count)"
    Assert-True (($gitWrites[0].data.args -join ' ') -eq 'push origin HEAD:main') '第 1 步应为 push origin HEAD:main'
    Assert-True (($gitWrites[1].data.args -join ' ') -eq 'tag v1.2.3 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa') '第 2 步应在固定 HEAD 上打 tag'
    Assert-True (($gitWrites[2].data.args -join ' ') -eq 'push origin refs/tags/v1.2.3') '第 3 步应推送 refs/tags/v1.2.3'

    $httpCalls = @($r.Events | Where-Object { $_.type -eq 'http' })
    $methods = ($httpCalls | ForEach-Object { $_.data.method }) -join ','
    Assert-True ($methods -eq 'GET,GET,POST,POST,GET,PATCH') "HTTP 顺序异常: $methods"
    $createBody = $httpCalls[2].data.body | ConvertFrom-Json
    Assert-True ($createBody.draft -eq $true) '创建 Release 必须先为 draft=true'
    Assert-True ($createBody.body -eq '中文测试说明 v1.2.3') 'Release Notes UTF-8 内容不匹配'
    Assert-True ($httpCalls[3].data.uri -like '*assets?name=jmreader.apk') '上传附件名必须为 jmreader.apk'
    $patchBody = $httpCalls[5].data.body | ConvertFrom-Json
    Assert-True ($patchBody.draft -eq $false) '核验后必须 PATCH draft=false'
}

# 6. Pre-flight failure branches
Run-Test 'fails on dirty working tree before build/http' {
    $r = Invoke-IsolatedScenario 'dirty' @{ Dirty = $true }
    Assert-True ($r.ExitCode -ne 0) '脏工作区必须失败'
    Assert-True ($r.Output -match '工作区存在未提交改动') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -in @('gradle', 'http') }).Count -eq 0) '脏工作区不得触发构建或 HTTP'
}

Run-Test 'blocks pre-release, stale code, bad certificate and missing mapping before push' {
    foreach ($cfg in @(@{VersionName='1.0.0-rc1'}, @{VersionCode=48}, @{BadCert=$true}, @{NoMapping=$true})) {
        $r = Invoke-IsolatedScenario 'gates' $cfg
        Assert-True ($r.ExitCode -ne 0) '未阻止错误发版'
        Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -eq 'push' }).Count -eq 0) '不应推送'
    }
}

Run-Test 'rejects a stale APK even when metadata matches' {
    $r = Invoke-IsolatedScenario 'bad-manifest' @{BadManifest=$true}
    Assert-True ($r.ExitCode -ne 0 -and $r.Output -match 'APK 内清单') '未检查 APK 内部版本'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -eq 'push' }).Count -eq 0) '不应推送'
}

Run-Test 'fails on invalid versionName' {
    $r = Invoke-IsolatedScenario 'bad-version' @{ VersionName = 'bad/version' }
    Assert-True ($r.ExitCode -ne 0) '非法版本号必须失败'
    Assert-True ($r.Output -match 'versionName 格式无效') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -in @('gradle', 'http') }).Count -eq 0) '非法版本号不得触发构建或 HTTP'
}

Run-Test 'fails on mismatched origin fetch url' {
    $r = Invoke-IsolatedScenario 'wrong-fetch' @{ FetchUrl = 'https://github.com/other/repo.git' }
    Assert-True ($r.ExitCode -ne 0) '错误 fetch 仓库必须失败'
    Assert-True ($r.Output -match 'origin fetch URL') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -in @('gradle', 'http') }).Count -eq 0) '错误 fetch 仓库不得触发构建或 HTTP'
}

Run-Test 'fails on mismatched origin push url' {
    $r = Invoke-IsolatedScenario 'wrong-push' @{ PushUrl = 'https://github.com/other/repo.git' }
    Assert-True ($r.ExitCode -ne 0) '错误 push 仓库必须失败'
    Assert-True ($r.Output -match 'origin push URL') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -in @('gradle', 'http') }).Count -eq 0) '错误 push 仓库不得触发构建或 HTTP'
}

Run-Test 'rejects multiple push destinations' {
    $r = Invoke-IsolatedScenario 'multi-push' @{ PushUrl = "https://github.com/cycle123123123/cc.git`nhttps://github.com/other/repo.git" }
    Assert-True ($r.ExitCode -ne 0 -and $r.Output -match '必须只有一个') '多个推送地址必须中止'
    Assert-True (@($r.Events | Where-Object { $_.type -in @('gradle', 'http') }).Count -eq 0) '禁止构建或联网'
}

Run-Test 'fails on existing local tag' {
    $r = Invoke-IsolatedScenario 'local-tag' @{ LocalTagExists = $true }
    Assert-True ($r.ExitCode -ne 0) '已存在本地 tag 必须失败'
    Assert-True ($r.Output -match '本地已存在 tag') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -in @('gradle', 'http') }).Count -eq 0) '已存在本地 tag 不得触发构建或 HTTP'
}

Run-Test 'fails on gradle build error' {
    $r = Invoke-IsolatedScenario 'build-fail' @{ BuildExitCode = 1 }
    Assert-True ($r.ExitCode -ne 0) '构建失败必须中止'
    Assert-True ($r.Output -match '构建失败') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' }).Count -eq 0) '构建失败不得调用 HTTP'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -in @('push', 'tag') }).Count -eq 0) '构建失败不得推送或打 tag'
}

Run-Test 'fails on invalid APK archive' {
    $r = Invoke-IsolatedScenario 'bad-apk' @{ InvalidApk = $true }
    Assert-True ($r.ExitCode -ne 0) '无效 APK 必须中止'
    Assert-True ($r.Output -match 'APK 产物无效') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' }).Count -eq 0) '无效 APK 不得调用 HTTP'
}

Run-Test 'fails on output-metadata version mismatch' {
    $r = Invoke-IsolatedScenario 'bad-meta' @{ BadMetaVersion = $true }
    Assert-True ($r.ExitCode -ne 0) '元数据版本不匹配必须中止'
    Assert-True ($r.Output -match 'output-metadata\.json 与目标版本不匹配') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' }).Count -eq 0) '元数据版本不匹配不得调用 HTTP'
}

Run-Test 'fails on existing remote tag' {
    $r = Invoke-IsolatedScenario 'remote-tag' @{ RemoteTagExists = $true }
    Assert-True ($r.ExitCode -ne 0) '已存在远端 tag 必须中止'
    Assert-True ($r.Output -match '远端已存在 tag') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -in @('push', 'tag') }).Count -eq 0) '远端 tag 冲突不得推送或打 tag'
}

Run-Test 'fails on existing published release without deleting' {
    $r = Invoke-IsolatedScenario 'existing-release' @{ ExistingReleaseTag = $true }
    Assert-True ($r.ExitCode -ne 0) '已存在 Release 必须中止'
    Assert-True ($r.Output -match 'GitHub 已存在 tag .* Release') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -in @('DELETE', 'POST', 'PATCH') }).Count -eq 0) '不得删除或覆盖已存在 Release'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -in @('push', 'tag') }).Count -eq 0) '冲突时不得推送'
}

Run-Test 'fails on existing draft release without deleting' {
    $r = Invoke-IsolatedScenario 'existing-draft' @{ ExistingDraftTag = $true }
    Assert-True ($r.ExitCode -ne 0) '已存在 Draft Release 必须中止'
    Assert-True ($r.Output -match 'GitHub 已存在 tag .* Draft Release') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -in @('DELETE', 'POST', 'PATCH') }).Count -eq 0) '不得删除或覆盖已存在 Draft Release'
}

# 7. Git failure & secret redaction branches
Run-Test 'fails on git push main error and redacts secrets' {
    $r = Invoke-IsolatedScenario 'push-main-fail' @{ PushMainExitCode = 1; PushMainLeakSecret = $true }
    Assert-True ($r.ExitCode -ne 0) 'push main 失败必须中止'
    Assert-True ($r.Output -match 'push origin HEAD:main 失败') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -eq 'tag' }).Count -eq 0) 'push main 失败不得打 tag'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -eq 'POST' }).Count -eq 0) 'push main 失败不得创建 Release'
}

Run-Test 'fails on git tag creation error' {
    $r = Invoke-IsolatedScenario 'tag-create-fail' @{ TagCreateExitCode = 1 }
    Assert-True ($r.ExitCode -ne 0) 'tag 创建失败必须中止'
    Assert-True ($r.Output -match '创建本地 tag') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -eq 'POST' }).Count -eq 0) 'tag 失败不得创建 Release'
}

Run-Test 'fails on tag commit mismatch' {
    $r = Invoke-IsolatedScenario 'tag-mismatch' @{ TagCommitMismatch = $true }
    Assert-True ($r.ExitCode -ne 0) 'tag 指向错误提交必须中止'
    Assert-True ($r.Output -match '未指向目标提交') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'git' -and $_.data.args[0] -eq 'push' -and $_.data.args[2] -like 'refs/tags/*' }).Count -eq 0) 'tag 错误不得推送 tag'
}

Run-Test 'fails on git push tag error' {
    $r = Invoke-IsolatedScenario 'push-tag-fail' @{ PushTagExitCode = 1 }
    Assert-True ($r.ExitCode -ne 0) 'push tag 失败必须中止'
    Assert-True ($r.Output -match 'push tag .* 失败') "错误信息不符: $($r.Output)"
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -eq 'POST' }).Count -eq 0) 'push tag 失败不得创建 Release'
}

# 8. Draft preservation failure branches
Run-Test 'upload failure preserves draft and redacts secret' {
    $r = Invoke-IsolatedScenario 'upload-fail' @{ UploadFail = $true; UploadLeakSecret = $true }
    Assert-True ($r.ExitCode -ne 0) '上传失败必须中止'
    Assert-True ($r.Output -match 'Draft Release 已保留.*id=777') '应明确提示保留 Draft id=777'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -in @('DELETE', 'PATCH') }).Count -eq 0) '上传失败不得删除或发布 Draft'
}

Run-Test 'verify size mismatch preserves draft' {
    $r = Invoke-IsolatedScenario 'size-mismatch' @{ VerifySizeMismatch = $true }
    Assert-True ($r.ExitCode -ne 0) '附件大小不匹配必须中止'
    Assert-True ($r.Output -match 'Draft Release 已保留.*id=777') '应明确提示保留 Draft id=777'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -in @('DELETE', 'PATCH') }).Count -eq 0) '大小不匹配不得删除或发布 Draft'
}

Run-Test 'verify state mismatch preserves draft' {
    $r = Invoke-IsolatedScenario 'state-mismatch' @{ VerifyStateMismatch = $true }
    Assert-True ($r.ExitCode -ne 0) '附件状态异常必须中止'
    Assert-True ($r.Output -match 'Draft Release 已保留.*id=777') '应明确提示保留 Draft id=777'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -in @('DELETE', 'PATCH') }).Count -eq 0) '状态异常不得删除或发布 Draft'
}

Run-Test 'publish failure reports uncertain status' {
    $r = Invoke-IsolatedScenario 'publish-fail' @{ PublishFail = $true }
    Assert-True ($r.ExitCode -ne 0) '发布失败必须中止'
    Assert-True ($r.Output -match '发布状态未确认.*id=777' -and $r.Output -notmatch 'Draft Release 已保留') '发布请求失败时不能断言草稿状态'
    Assert-True (@($r.Events | Where-Object { $_.type -eq 'http' -and $_.data.method -eq 'DELETE' }).Count -eq 0) '发布失败不得删除 Draft'
}

Write-Host ''
Write-Host "测试完成: passed=$($script:Passed), failed=$($script:Failed)"
if ($script:Failed -gt 0) { exit 1 }
exit 0
