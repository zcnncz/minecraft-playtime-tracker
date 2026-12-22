#requires -version 5
<#
  PCL2 时间统计主页 · 安装器
  ------------------------------------------------------------------
  第一次安装时跑一次：检测 Java / 游戏目录 / PCL 目录，让人确认或改，
  然后把配置写进 config.ini。之后 refresh.vbs 直接读配置，不再重复检测。

  命令行：
    powershell -ExecutionPolicy Bypass -File Install.ps1            图形界面
    powershell -ExecutionPolicy Bypass -File Install.ps1 -Check     只检测并打印（不写任何文件）
    powershell -ExecutionPolicy Bypass -File Install.ps1 -Apply ... 按参数静默安装（给自动化用）
#>
param(
    [string]$JavaPath = '',
    [object]$GameDir = @(),
    [object]$PclDir = @(),
    [string]$DataDir = '',
    [switch]$ReplaceHome,
    [switch]$RunOnce,
    [switch]$AutoSwitchHome,
    [switch]$Check,
    [switch]$Apply,
    [switch]$UiSmoke
)

$ErrorActionPreference = 'Continue'

# 程序目录（refresh.jar / config.ini / 统计产物 都放这儿）。两种布局都认：
#   新布局：根\ 安装.vbs + 根\Install.ps1，程序在 根\setup\  → Root = 根\setup
#   旧布局：根\setup\安装.vbs + 根\setup\Install.ps1，程序在 根\ → Root = 根
if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'setup\refresh.jar')) {
    $script:Root = Join-Path $PSScriptRoot 'setup'
} elseif (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'refresh.jar')) {
    $script:Root = $PSScriptRoot
} else {
    $script:Root = Split-Path -Parent $PSScriptRoot
}
if (-not $script:Root) { $script:Root = (Get-Location).Path }
$script:SetupDir = $PSScriptRoot
$script:LogDir = $PSScriptRoot   # 安装确定目录后改到安装目录，解压目录删了日志也不丢
$script:LogBox = $null
$script:Smoke = [bool]$UiSmoke
$script:OptReplace = $false
$script:OptRun = $true
$script:OptAutoSwitch = $false

function Log([string]$msg) {
    $line = '[' + (Get-Date -Format 'HH:mm:ss') + '] ' + $msg
    if ($script:LogBox) {
        $script:LogBox.AppendText($line + "`r`n")
        $script:LogBox.SelectionStart = $script:LogBox.TextLength
        $script:LogBox.ScrollToCaret()
        [System.Windows.Forms.Application]::DoEvents()
    } else {
        Write-Host $line
    }
    try {
        Add-Content -LiteralPath (Join-Path $script:LogDir 'install.log') -Value $line -Encoding UTF8 -ErrorAction SilentlyContinue
    } catch { }
}

# ---------------- Java ----------------

function Get-Major([string]$exe) {
    if (-not $exe -or -not (Test-Path -LiteralPath $exe)) { return 0 }
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $exe
        $psi.Arguments = '-version'
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardError = $true
        $psi.RedirectStandardOutput = $true
        $p = [System.Diagnostics.Process]::Start($psi)
        $txt = $p.StandardError.ReadToEnd() + $p.StandardOutput.ReadToEnd()
        [void]$p.WaitForExit(5000)
        if ($txt -match 'version "(\d+)(?:\.(\d+))?') {
            $maj = [int]$Matches[1]
            if ($maj -eq 1 -and $Matches[2]) { $maj = [int]$Matches[2] }
            return $maj
        }
    } catch { }
    return 0
}

function Find-JavaCandidates {
    param([string[]]$GameDirs = @())

    $raw = New-Object System.Collections.ArrayList

    $local = Join-Path $script:Root 'javaw.exe'
    if (Test-Path -LiteralPath $local) { [void]$raw.Add(@($local, '程序目录')) }

    if ($env:JAVA_HOME) {
        $p = Join-Path $env:JAVA_HOME 'bin\javaw.exe'
        if (Test-Path -LiteralPath $p) { [void]$raw.Add(@($p, 'JAVA_HOME')) }
    }

    $cmd = Get-Command javaw.exe -ErrorAction SilentlyContinue
    if ($cmd -and $cmd.Source) { [void]$raw.Add(@($cmd.Source, '系统 PATH')) }

    # PCL / PCLCE 自己维护的 Java 清单：用户用启动器下载的 Java 一定在里面
    foreach ($cfg in @((Join-Path $env:APPDATA 'PCL\config.json'), (Join-Path $env:APPDATA 'PCLCE\config.v1.json'))) {
        if (-not (Test-Path -LiteralPath $cfg)) { continue }
        try {
            $txt = Get-Content -LiteralPath $cfg -Raw -Encoding UTF8 -ErrorAction Stop
        } catch { continue }
        if (-not $txt) { continue }
        foreach ($m in [regex]::Matches($txt, '"((?:[^"\\]|\\.)*?[jJ]avaw\.exe)"')) {
            $path = $m.Groups[1].Value -replace '\\\\', '\'
            if (Test-Path -LiteralPath $path) { [void]$raw.Add(@($path, '启动器的 Java 列表')) }
        }
        foreach ($m in [regex]::Matches($txt, '"Folder"\s*:\s*"((?:[^"\\]|\\.)*)"')) {
            $folder = ($m.Groups[1].Value -replace '\\\\', '\').TrimEnd('\')
            $path = Join-Path $folder 'javaw.exe'
            if (Test-Path -LiteralPath $path) { [void]$raw.Add(@($path, '启动器的 Java 列表')) }
        }
    }

    # 常见安装位置，只往名字沾边的目录里钻
    $roots = @($env:ProgramFiles, ${env:ProgramFiles(x86)}, (Join-Path $env:LOCALAPPDATA 'Programs'), (Join-Path $env:USERPROFILE '.jdks'))
    foreach ($r in $roots) {
        if (-not $r -or -not (Test-Path -LiteralPath $r)) { continue }
        $first = @()
        try {
            $first = @(Get-ChildItem -LiteralPath $r -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '(?i)java|jdk|jre|microsoft|adoptium|temurin|zulu|corretto|semeru|graal|bellsoft|liberica' })
        } catch { }
        foreach ($d in $first) {
            $p1 = Join-Path $d.FullName 'bin\javaw.exe'
            if (Test-Path -LiteralPath $p1) { [void]$raw.Add(@($p1, '扫描 ' + $r)) }
            $second = @()
            try { $second = @(Get-ChildItem -LiteralPath $d.FullName -Directory -ErrorAction SilentlyContinue) } catch { }
            foreach ($d2 in $second) {
                $p2 = Join-Path $d2.FullName 'bin\javaw.exe'
                if (Test-Path -LiteralPath $p2) { [void]$raw.Add(@($p2, '扫描 ' + $r)) }
            }
        }
    }

    # 游戏目录里自带的 runtime（官方启动器 / PCL 下载的 Java 常在这里）
    foreach ($g in $GameDirs) {
        if (-not $g) { continue }
        $rt = Join-Path $g 'runtime'
        if (-not (Test-Path -LiteralPath $rt)) { continue }
        try {
            $hits = @(Get-ChildItem -LiteralPath $rt -Recurse -Filter 'javaw.exe' -File -ErrorAction SilentlyContinue | Select-Object -First 8)
        } catch { $hits = @() }
        foreach ($h in $hits) { [void]$raw.Add(@($h.FullName, '游戏目录的 runtime')) }
    }

    $result = New-Object System.Collections.ArrayList
    $seen = @{}
    foreach ($item in $raw) {
        $path = [string]$item[0]
        if (-not $path) { continue }
        $key = $path.ToLower()
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = 1
        $javaExe = $path -replace '(?i)javaw\.exe$', 'java.exe'
        $maj = Get-Major $javaExe
        $obj = New-Object PSObject -Property @{ Path = $path; Major = $maj; Source = [string]$item[1] }
        [void]$result.Add($obj)
    }
    return @($result | Sort-Object -Property @{ Expression = { $_.Major }; Descending = $true })
}

# ---------------- PCL ----------------

function Get-LnkFiles([string]$dir, [int]$depth) {
    $out = New-Object System.Collections.ArrayList
    if (-not $dir -or -not (Test-Path -LiteralPath $dir) -or $depth -lt 0) { return $out }
    try {
        Get-ChildItem -LiteralPath $dir -Filter *.lnk -File -ErrorAction SilentlyContinue |
            ForEach-Object { [void]$out.Add($_.FullName) }
    } catch { }
    if ($depth -gt 0) {
        try {
            Get-ChildItem -LiteralPath $dir -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                foreach ($f in (Get-LnkFiles $_.FullName ($depth - 1))) { [void]$out.Add($f) }
            }
        } catch { }
    }
    return $out
}

function Get-PclDirFromExe([string]$exe) {
    if (-not $exe) { return '' }
    $d = Split-Path -Parent $exe
    if (-not $d -or -not (Test-Path -LiteralPath $d)) { return '' }
    if (Test-Path -LiteralPath (Join-Path $d 'Setup.ini')) { return $d }
    if ($d.Length -gt 3) {
        try {
            foreach ($s in @(Get-ChildItem -LiteralPath $d -Directory -ErrorAction SilentlyContinue)) {
                if (Test-Path -LiteralPath (Join-Path $s.FullName 'Setup.ini')) { return $s.FullName }
            }
        } catch { }
    }
    $up = Split-Path -Parent $d
    if ($up -and (Test-Path -LiteralPath (Join-Path $up 'Setup.ini'))) { return $up }
    return ''
}

function Find-PclDirs {
    $found = New-Object System.Collections.ArrayList
    $seen = @{}

    $shell = New-Object -ComObject WScript.Shell
    $roots = @()
    foreach ($n in @('Desktop', 'AllUsersDesktop', 'Programs', 'AllUsersPrograms')) {
        try {
            $v = $shell.SpecialFolders($n)
            if ($v) { $roots += $v }
        } catch { }
    }
    $tb = Join-Path $env:APPDATA 'Microsoft\Internet Explorer\Quick Launch\User Pinned\TaskBar'
    if (Test-Path -LiteralPath $tb) { $roots += $tb }

    foreach ($r in $roots) {
        foreach ($f in (Get-LnkFiles $r 2)) {
            $target = ''
            try { $target = $shell.CreateShortcut($f).TargetPath } catch { }
            if (-not $target) { continue }
            if ($target -notmatch '(?i)pcl|plain craft') { continue }
            if (-not (Test-Path -LiteralPath $target)) { continue }
            $dir = Get-PclDirFromExe $target
            if (-not $dir) { continue }
            $key = $dir.ToLower()
            if ($seen.ContainsKey($key)) { continue }
            $seen[$key] = 1
            [void]$found.Add((New-Object PSObject -Property @{ Dir = $dir; Exe = $target; Source = '快捷方式' }))
        }
    }

    # 常见位置 + 安装器自己所在目录往上找
    $guess = @(
        (Join-Path ([Environment]::GetFolderPath('Desktop')) 'PCL'),
        (Join-Path ([Environment]::GetFolderPath('Desktop')) 'PCL2'),
        (Join-Path $env:APPDATA 'PCL')
    )
    $up = $script:Root
    for ($i = 0; $i -lt 3; $i++) {
        $up = Split-Path -Parent $up
        if (-not $up) { break }
        $guess += $up
        try {
            foreach ($s in @(Get-ChildItem -LiteralPath $up -Directory -ErrorAction SilentlyContinue)) { $guess += $s.FullName }
        } catch { }
    }
    foreach ($g in $guess) {
        if (-not $g) { continue }
        if (-not (Test-Path -LiteralPath (Join-Path $g 'Setup.ini'))) { continue }
        $key = $g.ToLower()
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = 1
        $exe = ''
        try {
            $e = @(Get-ChildItem -LiteralPath $g -Filter 'Plain Craft Launcher*.exe' -File -ErrorAction SilentlyContinue)
            if ($e.Count -gt 0) { $exe = $e[0].FullName }
        } catch { }
        [void]$found.Add((New-Object PSObject -Property @{ Dir = $g; Exe = $exe; Source = '常见位置' }))
    }
    return $found
}

function Get-GameFromPcl([string]$pcl) {
    if (-not $pcl) { return '' }
    $ini = Join-Path $pcl 'Setup.ini'
    if (-not (Test-Path -LiteralPath $ini)) { return '' }
    $line = ''
    try {
        $line = @(Get-Content -LiteralPath $ini -Encoding UTF8 -ErrorAction Stop | Where-Object { $_ -match '^\s*LaunchFolderSelect\s*[:=]' }) | Select-Object -First 1
    } catch {
        try { $line = @(Get-Content -LiteralPath $ini -ErrorAction Stop | Where-Object { $_ -match '^\s*LaunchFolderSelect\s*[:=]' }) | Select-Object -First 1 } catch { }
    }
    if (-not $line) { return '' }
    $v = ($line -replace '^\s*LaunchFolderSelect\s*[:=]\s*', '').Trim().Trim('"').TrimEnd('\')
    if (-not $v) { return '' }
    if ($v.StartsWith('$')) {
        $rest = $v.Substring(1).TrimStart('\', '/')
        $base = Split-Path -Parent $pcl
        if (-not $base) { return '' }
        $v = Join-Path $base $rest
    }
    if (Test-Path -LiteralPath $v) { return $v }
    return ''
}

function Find-GameDirs {
    param([string[]]$PclDirs = @())

    $found = New-Object System.Collections.ArrayList
    $seen = @{}
    $cand = @()
    foreach ($p in $PclDirs) {
        if (-not $p) { continue }
        $g = Get-GameFromPcl $p
        if ($g) { $cand += $g }
        $g2 = Join-Path (Split-Path -Parent $p) '.minecraft'
        if (Test-Path -LiteralPath $g2) { $cand += $g2 }
    }
    $cand += (Join-Path $env:APPDATA '.minecraft')
    $cand += (Join-Path ([Environment]::GetFolderPath('Desktop')) '.minecraft')
    $cand += (Join-Path $script:Root '..\.minecraft')

    foreach ($g in $cand) {
        if (-not $g) { continue }
        if (-not (Test-Path -LiteralPath $g)) { continue }
        if (-not (Test-Path -LiteralPath (Join-Path $g 'versions'))) { continue }
        $full = ''
        try { $full = (Resolve-Path -LiteralPath $g).Path } catch { $full = $g }
        $key = $full.ToLower()
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = 1
        [void]$found.Add($full)
    }
    return $found
}

function Get-InstCount([string]$game) {
    if (-not $game) { return 0 }
    $v = Join-Path $game 'versions'
    if (-not (Test-Path -LiteralPath $v)) { return 0 }
    try { return @(Get-ChildItem -LiteralPath $v -Directory -ErrorAction SilentlyContinue).Count } catch { return 0 }
}

# ---------------- 配置 / 安装 ----------------

function Read-ExistingConfig {
    $cfg = Join-Path $script:Root 'config.ini'
    $map = @{}
    if (-not (Test-Path -LiteralPath $cfg)) { return $map }
    try {
        foreach ($line in (Get-Content -LiteralPath $cfg -Encoding UTF8 -ErrorAction Stop)) {
            if ($line -match '^\s*#' -or $line -notmatch '=') { continue }
            $i = $line.IndexOf('=')
            if ($i -le 0) { continue }
            $map[$line.Substring(0, $i).Trim().ToLower()] = $line.Substring($i + 1).Trim()
        }
    } catch { }
    return $map
}

function Write-Config([string]$java, [string[]]$games, [string[]]$pcls, [string]$data, [string]$cfgDir = '') {
    if (-not $cfgDir) { $cfgDir = $script:Root }
    $lines = New-Object System.Collections.ArrayList
    [void]$lines.Add('# PCL2 时间统计主页 · 由安装器生成（UTF-8）。想改路径直接改这里，refresh.vbs 会照着跑。')
    [void]$lines.Add('# game= 和 pcl= 都可以写多行，一行一个目录，所有目录会一起统计。')
    [void]$lines.Add('java=' + $java)
    if ($data -and ($data.TrimEnd('\') -ne $cfgDir.TrimEnd('\'))) {
        [void]$lines.Add('# 统计产物（sessions.json、面板、主页快照）写到这个目录；删掉这行就回到程序目录')
        [void]$lines.Add('data=' + $data)
    }
    foreach ($g in @($games)) {
        if ($g) { [void]$lines.Add('game=' + $g) }
    }
    foreach ($p in @($pcls)) {
        if ($p) { [void]$lines.Add('pcl=' + $p) }
    }
    [void]$lines.Add('replaceHome=' + [int]$script:OptReplace)
    [void]$lines.Add('installedAt=' + (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'))
    [void]$lines.Add('installer=1')
    $path = Join-Path $cfgDir 'config.ini'
    $enc = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($path, ($lines -join "`r`n") + "`r`n", $enc)
    Log ('配置已写入 config.ini（' + @($games).Count + ' 个游戏目录，' + @($pcls).Count + ' 个 PCL）')
}

# 把运行文件装进数据目录：装完之后 data 目录自成一套（jar/vbs/模板/配置/产物都在里面）
function Install-AppFiles([string]$appDir) {
    if (-not $appDir) { return '没指定安装目录' }
    if ($appDir.TrimEnd('\') -eq $script:Root.TrimEnd('\')) { return '' }
    $files = @('refresh.jar', 'refresh.vbs', 'PCL主页.tpl.xaml', 'panel.tpl.html')
    foreach ($f in $files) {
        $src = Join-Path $script:Root $f
        if (-not (Test-Path -LiteralPath $src)) {
            if ($f -eq 'refresh.jar') { return '安装源里找不到 refresh.jar' }
            continue
        }
        try {
            Copy-Item -LiteralPath $src -Destination (Join-Path $appDir $f) -Force
        } catch {
            return ('复制 ' + $f + ' 失败：' + $_.Exception.Message)
        }
    }
    Log ('运行文件已装到：' + $appDir)
    return ''
}

function Invoke-Refresh([string]$java, [string[]]$games, [string[]]$pcls, [string]$appDir = '') {
    if (-not $appDir) { $appDir = $script:Root }
    $jar = Join-Path $appDir 'refresh.jar'
    if (-not (Test-Path -LiteralPath $jar)) { return '找不到 refresh.jar' }
    $exe = $java -replace '(?i)javaw\.exe$', 'java.exe'
    if (-not (Test-Path -LiteralPath $exe)) { $exe = $java }
    $argLine = '-Dfile.encoding=UTF-8 -jar "' + $jar + '"'
    foreach ($g in @($games)) { if ($g) { $argLine += ' --mc "' + $g + '"' } }
    foreach ($p in @($pcls)) { if ($p) { $argLine += ' --pcl "' + $p + '"' } }
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $exe
        $psi.Arguments = $argLine
        $psi.WorkingDirectory = $appDir
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $p = [System.Diagnostics.Process]::Start($psi)
        $o = $p.StandardOutput.ReadToEnd()
        $e = $p.StandardError.ReadToEnd()
        [void]$p.WaitForExit(120000)
        return ($o + $e)
    } catch {
        return ('启动统计失败：' + $_.Exception.Message)
    }
}

function Get-DefaultDataDir([string[]]$pcls) {
    # 默认把统计产物放在「第一个 PCL 目录的上一层 \ MCPlaytimeTracker \ data」，
    # 它跟着 PCL 走，不占用解压目录；一个 PCL 都没有就退回程序目录。
    $first = ''
    foreach ($p in @($pcls)) { if ($p) { $first = [string]$p; break } }
    if ($first) {
        $parent = Split-Path -Parent $first
        if ($parent) { return (Join-Path (Join-Path $parent 'MCPlaytimeTracker') 'data') }
    }
    return $script:Root
}

function Set-PclLocalHomepage([string]$pcl, [string]$backupDir) {
    # 把 PCL 的 Setup.ini 里 UiCustomType 改成 1（自定义主页来源 = 读取本地文件），其余行原样保留
    $ini = Join-Path $pcl 'Setup.ini'
    if (-not (Test-Path -LiteralPath $ini)) { return '找不到 Setup.ini：' + $pcl }
    try {
        $lines = [System.IO.File]::ReadAllLines($ini, [System.Text.Encoding]::UTF8)
    } catch { return '读取 Setup.ini 失败：' + $_.Exception.Message }

    $found = $false
    $changed = $false
    $out = New-Object System.Collections.ArrayList
    foreach ($ln in $lines) {
        if ($ln -match '^\s*UiCustomType\s*:') {
            $found = $true
            if ($ln.Trim() -ne 'UiCustomType:1') { $changed = $true }
            [void]$out.Add('UiCustomType:1')
        } else {
            [void]$out.Add($ln)
        }
    }
    if (-not $found) { [void]$out.Add('UiCustomType:1'); $changed = $true }
    if (-not $changed) {
        Log ('PCL 主页来源已经是「读取本地文件」，无需修改：' + $pcl)
        return 'UNCHANGED'
    }

    if ($backupDir) {
        try {
            if (-not (Test-Path -LiteralPath $backupDir)) { [void](New-Item -ItemType Directory -Path $backupDir -Force) }
            $leaf = Split-Path -Leaf $pcl
            if (-not $leaf) { $leaf = 'PCL' }
            $bak = Join-Path $backupDir ('Setup_' + $leaf + '_' + (Get-Date -Format 'yyyyMMdd_HHmmss') + '.ini')
            Copy-Item -LiteralPath $ini -Destination $bak -Force
            Log ('已备份 Setup.ini → ' + $bak)
        } catch { Log ('⚠ 备份 Setup.ini 失败：' + $_.Exception.Message) }
    }
    try {
        $enc = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllLines($ini, [string[]]$out.ToArray(), $enc)
    } catch { return '写入 Setup.ini 失败：' + $_.Exception.Message }
    Log ('已把 PCL 主页来源切到「读取本地文件」（UiCustomType:1）：' + $pcl)
    return ''
}

function Invoke-Install([string]$java, [string[]]$games, [string[]]$pcls, [string]$data) {
    $result = New-Object System.Collections.ArrayList

    if (-not $java -or -not (Test-Path -LiteralPath $java)) {
        return 'Java 路径无效：' + $java
    }
    $maj = Get-Major ($java -replace '(?i)javaw\.exe$', 'java.exe')
    if ($maj -gt 0 -and $maj -lt 17) {
        return ('这个 Java 是 ' + $maj + '，太旧了。统计程序要求 Java 17 或更高。' + "`r`n" +
                'PCL 里「设置 → Java」可以下载一个 17/21，再来装一次。')
    }

    $games = @($games | Where-Object { $_ })
    $pcls = @($pcls | Where-Object { $_ })
    if ($games.Count -eq 0) { return '没有指定游戏目录' }

    foreach ($game in $games) {
        if (-not (Test-Path -LiteralPath $game)) { return '游戏目录无效：' + $game }
        if (-not (Test-Path -LiteralPath (Join-Path $game 'versions'))) {
            return '游戏目录里没有 versions 文件夹，请确认选的是 .minecraft 那一层：' + $game
        }
    }
    foreach ($pcl in $pcls) {
        if (-not (Test-Path -LiteralPath (Join-Path $pcl 'Setup.ini'))) { return 'PCL 目录里没有 Setup.ini：' + $pcl }
    }

    foreach ($game in $games) {
        Log ('游戏目录：' + $game + '（' + (Get-InstCount $game) + ' 个实例）')
    }

    # 数据目录：没指定就用默认值（第一个 PCL 的上一层 \ MCPlaytimeTracker \ data，
    # 一个 PCL 都没有才退回程序目录）。换目录时把旧的会话索引带过去，历史不丢。
    $dataDir = Get-DefaultDataDir $pcls
    if ($data -and $data.Trim()) { $dataDir = $data.Trim().TrimEnd('\') }
    if (-not (Test-Path -LiteralPath $dataDir)) {
        try { [void](New-Item -ItemType Directory -Path $dataDir -Force) }
        catch { return '数据目录建不出来：' + $dataDir }
    }
    if (-not (Test-Path -LiteralPath $dataDir -PathType Container)) {
        return '数据目录不是一个文件夹：' + $dataDir
    }
    $appDir = $dataDir

    # 绿色安装：解压目录（Install.ps1 所在处）迟早会被删，日志和备份从这之后都写进安装目录
    if ($appDir -and ($script:LogDir.TrimEnd('\') -ne $appDir.TrimEnd('\'))) {
        try { $script:LogDir = $appDir } catch { }
    }

    if ($appDir.TrimEnd('\') -ne $script:Root.TrimEnd('\')) {
        Log ('数据目录：' + $dataDir + '（运行文件也装到这里）')
        $newIdx = Join-Path $dataDir 'sessions.json'
        if (-not (Test-Path -LiteralPath $newIdx)) {
            # 旧索引可能在安装源目录，也可能在上一次安装目录（旧 config.ini 的 data= 指向那边）
            $cands = @((Join-Path $script:Root 'sessions.json'))
            try {
                $oldCfg = Join-Path $script:Root 'config.ini'
                if (Test-Path -LiteralPath $oldCfg) {
                    foreach ($ln in (Get-Content -LiteralPath $oldCfg -Encoding UTF8 -ErrorAction SilentlyContinue)) {
                        if ($ln -match '^\s*data\s*=\s*(.+?)\s*$') { $cands += (Join-Path $Matches[1].Trim() 'sessions.json') }
                    }
                }
            } catch { }
            foreach ($cand in $cands) {
                if (-not (Test-Path -LiteralPath $cand)) { continue }
                if ([IO.Path]::GetFullPath($cand) -eq [IO.Path]::GetFullPath($newIdx)) { continue }
                try {
                    Copy-Item -LiteralPath $cand -Destination $newIdx -Force
                    Log '已把原来的会话索引复制过去（历史记录不会丢）'
                    [void]$result.Add('旧会话索引已复制到新数据目录')
                    break
                } catch { Log ('⚠ 复制旧索引失败：' + $_.Exception.Message) }
            }
        }
    } else {
        Log ('数据目录：' + $dataDir + '（跟程序放一起）')
    }
    # 运行文件（refresh.jar / refresh.vbs / 模板）一起装进数据目录，装完 data 目录自成一套
    $copyErr = Install-AppFiles $appDir
    if ($copyErr) { return $copyErr }

    $backupDir = Join-Path $appDir '备份'
    if ($script:OptReplace -and $pcls.Count -gt 0) {
        foreach ($pcl in $pcls) {
            $custom = Join-Path $pcl 'Custom.xaml'
            if (Test-Path -LiteralPath $custom) {
                if (-not (Test-Path -LiteralPath $backupDir)) { [void](New-Item -ItemType Directory -Path $backupDir -Force) }
                $leaf = Split-Path -Leaf $pcl
                if (-not $leaf) { $leaf = 'PCL' }
                # 内容跟已有备份一模一样就不再存一份（反复重装不会堆垃圾）
                try {
                    $hash = (Get-FileHash -LiteralPath $custom -Algorithm SHA256).Hash
                    $same = Get-ChildItem -LiteralPath $backupDir -Filter ('Custom_' + $leaf + '_*.xaml') -ErrorAction SilentlyContinue |
                        Where-Object { (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash -eq $hash } |
                        Select-Object -First 1
                    if ($same) {
                        Log ('原主页和已有备份一致，跳过 → 备份\' + $same.Name)
                        continue
                    }
                } catch { }
                $bak = Join-Path $backupDir ('Custom_' + $leaf + '_' + (Get-Date -Format 'yyyyMMdd_HHmmss') + '.xaml')
                Copy-Item -LiteralPath $custom -Destination $bak -Force
                Log ('已备份原主页 → ' + $bak)
                [void]$result.Add('原主页已备份（' + $leaf + '）')
            }
        }
    }

    Write-Config $java $games $pcls $dataDir $appDir

    if ($script:OptRun -or $script:OptReplace) {
        Log '正在统计（第一次要解析全部日志，稍等几秒）…'
        $out = Invoke-Refresh $java $games $pcls $appDir
        foreach ($l in ($out -split "`r?`n")) { if ($l.Trim()) { Log ('  ' + $l.Trim()) } }
    }

    if ($script:OptReplace) {
        if ($pcls.Count -eq 0) {
            Log '⚠ 没指定 PCL 目录，跳过替换主页'
            [void]$result.Add('未接入 PCL（没找到 PCL 目录）')
        } else {
            $src = Join-Path $dataDir 'PCL主页.xaml'
            if (Test-Path -LiteralPath $src) {
                foreach ($pcl in $pcls) {
                    $dst = Join-Path $pcl 'Custom.xaml'
                    Copy-Item -LiteralPath $src -Destination $dst -Force
                    Log ('主页已写入 ' + $dst)
                }
                [void]$result.Add(('' + $pcls.Count + ' 个 PCL 的主页已替换'))
            } else {
                Log '⚠ 还没有生成 PCL主页.xaml，跳过替换'
            }
        }
    }

    if ($script:OptAutoSwitch) {
        if ($pcls.Count -eq 0) {
            Log '⚠ 没指定 PCL 目录，跳过自动切换主页来源'
        } else {
            $switched = 0
            foreach ($pcl in $pcls) {
                $err = Set-PclLocalHomepage $pcl $backupDir
                if ($err -eq 'UNCHANGED') { continue }
                if ($err) { Log ('⚠ ' + $err); [void]$result.Add('自动切换主页来源失败（' + (Split-Path -Leaf $pcl) + '）') }
                else { $switched++ }
            }
            if ($switched -gt 0) {
                Log '提示：如果 PCL 正开着，请关掉再打开，设置才会生效'
                [void]$result.Add(('' + $switched + ' 个 PCL 的主页来源已切到本地文件（重开 PCL 生效）'))
            }
        }
    }

    Log '安装完成'
    return ($result -join '；')
}

# ---------------- 检测汇总 ----------------

function Show-Check {
    Write-Host '=== Java ==='
    $pclDirs = @(Find-PclDirs)
    $pclList = @()
    foreach ($p in $pclDirs) { $pclList += $p.Dir }
    $gameDirs = @(Find-GameDirs -PclDirs $pclList)
    $javaList = @(Find-JavaCandidates -GameDirs $gameDirs)
    if ($javaList.Count -eq 0) { Write-Host '  （没找到）' }
    foreach ($j in $javaList) { Write-Host ('  v' + $j.Major + '  ' + $j.Path + '   [' + $j.Source + ']') }

    Write-Host '=== PCL ==='
    if ($pclDirs.Count -eq 0) { Write-Host '  （没找到）' }
    foreach ($p in $pclDirs) { Write-Host ('  ' + $p.Dir + '   exe=' + $p.Exe + '   [' + $p.Source + ']') }

    Write-Host '=== 游戏目录 ==='
    if ($gameDirs.Count -eq 0) { Write-Host '  （没找到）' }
    foreach ($g in $gameDirs) { Write-Host ('  ' + $g + '   ' + (Get-InstCount $g) + ' 个实例') }
}

# ---------------- 图形界面 ----------------

function Show-Ui {
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing
    [System.Windows.Forms.Application]::EnableVisualStyles()

    $form = New-Object System.Windows.Forms.Form
    $form.Text = 'PCL2 时间统计主页 · 安装'
    $form.ClientSize = New-Object System.Drawing.Size(724, 830)
    $form.StartPosition = 'CenterScreen'
    $form.FormBorderStyle = 'FixedDialog'
    $form.MaximizeBox = $false
    $form.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 9)

    $title = New-Object System.Windows.Forms.Label
    $title.Text = '装好之后，主页上就能看到总时长、每个实例、每个存档和每天的统计。'
    $title.Location = New-Object System.Drawing.Point(16, 12)
    $title.Size = New-Object System.Drawing.Size(694, 20)
    $form.Controls.Add($title)

    function New-Group([string]$text, [int]$y, [int]$h) {
        $g = New-Object System.Windows.Forms.GroupBox
        $g.Text = $text
        $g.Location = New-Object System.Drawing.Point(14, $y)
        $g.Size = New-Object System.Drawing.Size(696, $h)
        $form.Controls.Add($g)
        return $g
    }

    $gJava = New-Group 'Java 运行时（统计程序靠它跑，17 或更高）' 38 92
    $cbJava = New-Object System.Windows.Forms.ComboBox
    $cbJava.Location = New-Object System.Drawing.Point(14, 26)
    $cbJava.Size = New-Object System.Drawing.Size(470, 24)
    $cbJava.DropDownStyle = 'DropDown'
    $gJava.Controls.Add($cbJava)
    $btnJava = New-Object System.Windows.Forms.Button
    $btnJava.Text = '浏览…'
    $btnJava.Location = New-Object System.Drawing.Point(490, 25)
    $btnJava.Size = New-Object System.Drawing.Size(74, 26)
    $gJava.Controls.Add($btnJava)

    $btnJavaDl = New-Object System.Windows.Forms.Button
    $btnJavaDl.Text = '下载 Java 21'
    $btnJavaDl.Location = New-Object System.Drawing.Point(570, 25)
    $btnJavaDl.Size = New-Object System.Drawing.Size(112, 26)
    $gJava.Controls.Add($btnJavaDl)
    $tipDl = New-Object System.Windows.Forms.ToolTip
    $tipDl.SetToolTip($btnJavaDl, '打开 Adoptium 的 Java 21 LTS 下载页')
    $lblJava = New-Object System.Windows.Forms.Label
    $lblJava.Location = New-Object System.Drawing.Point(16, 58)
    $lblJava.Size = New-Object System.Drawing.Size(660, 22)
    $lblJava.ForeColor = [System.Drawing.Color]::DimGray
    $gJava.Controls.Add($lblJava)

    $gGame = New-Group 'Minecraft 游戏目录（.minecraft 那一层，可以放多个；不要求装 PCL）' 134 150
    $lstGame = New-Object System.Windows.Forms.CheckedListBox
    $lstGame.Location = New-Object System.Drawing.Point(14, 20)
    $lstGame.Size = New-Object System.Drawing.Size(566, 100)
    $lstGame.CheckOnClick = $true
    $lstGame.HorizontalScrollbar = $true
    $gGame.Controls.Add($lstGame)
    $btnGameAdd = New-Object System.Windows.Forms.Button
    $btnGameAdd.Text = '添加…'
    $btnGameAdd.Location = New-Object System.Drawing.Point(590, 18)
    $btnGameAdd.Size = New-Object System.Drawing.Size(90, 26)
    $gGame.Controls.Add($btnGameAdd)
    $btnGameDel = New-Object System.Windows.Forms.Button
    $btnGameDel.Text = '删除'
    $btnGameDel.Location = New-Object System.Drawing.Point(590, 48)
    $btnGameDel.Size = New-Object System.Drawing.Size(90, 26)
    $gGame.Controls.Add($btnGameDel)
    $lblGame = New-Object System.Windows.Forms.Label
    $lblGame.Location = New-Object System.Drawing.Point(16, 124)
    $lblGame.Size = New-Object System.Drawing.Size(660, 20)
    $lblGame.ForeColor = [System.Drawing.Color]::DimGray
    $gGame.Controls.Add($lblGame)

    $gPcl = New-Group 'PCL 数据目录（可选，可以放多个；每个都会写一份主页）' 290 150
    $lstPcl = New-Object System.Windows.Forms.CheckedListBox
    $lstPcl.Location = New-Object System.Drawing.Point(14, 20)
    $lstPcl.Size = New-Object System.Drawing.Size(566, 100)
    $lstPcl.CheckOnClick = $true
    $lstPcl.HorizontalScrollbar = $true
    $gPcl.Controls.Add($lstPcl)
    $btnPclAdd = New-Object System.Windows.Forms.Button
    $btnPclAdd.Text = '添加…'
    $btnPclAdd.Location = New-Object System.Drawing.Point(590, 18)
    $btnPclAdd.Size = New-Object System.Drawing.Size(90, 26)
    $gPcl.Controls.Add($btnPclAdd)
    $btnPclDel = New-Object System.Windows.Forms.Button
    $btnPclDel.Text = '删除'
    $btnPclDel.Location = New-Object System.Drawing.Point(590, 48)
    $btnPclDel.Size = New-Object System.Drawing.Size(90, 26)
    $gPcl.Controls.Add($btnPclDel)
    $lblPcl = New-Object System.Windows.Forms.Label
    $lblPcl.Location = New-Object System.Drawing.Point(16, 124)
    $lblPcl.Size = New-Object System.Drawing.Size(660, 20)
    $lblPcl.ForeColor = [System.Drawing.Color]::DimGray
    $gPcl.Controls.Add($lblPcl)

    $gOpt = New-Group '安装选项' 446 92
    $cbReplace = New-Object System.Windows.Forms.CheckBox
    $cbReplace.Text = '把统计卡片写进 PCL 主页（每个勾选的 PCL 都写；原 Custom.xaml 自动备份到安装目录的「备份」文件夹）'
    $cbReplace.Location = New-Object System.Drawing.Point(16, 22)
    $cbReplace.Size = New-Object System.Drawing.Size(660, 22)
    $cbReplace.Checked = $true
    $gOpt.Controls.Add($cbReplace)

    $cbRun = New-Object System.Windows.Forms.CheckBox
    $cbRun.Text = '安装完成后立刻统计一次'
    $cbRun.Location = New-Object System.Drawing.Point(16, 46)
    $cbRun.Size = New-Object System.Drawing.Size(660, 22)
    $cbRun.Checked = $true
    $gOpt.Controls.Add($cbRun)

    $cbAuto = New-Object System.Windows.Forms.CheckBox
    $cbAuto.Text = '把 PCL 主页来源自动切到「读取本地文件」（改 Setup.ini 的 UiCustomType，原文件备份到安装目录的「备份」文件夹）'
    $cbAuto.Location = New-Object System.Drawing.Point(16, 70)
    $cbAuto.Size = New-Object System.Drawing.Size(660, 22)
    $cbAuto.Checked = $true
    $gOpt.Controls.Add($cbAuto)

    $gData = New-Group '安装目录（refresh.jar / refresh.vbs / 模板 / config.ini / 统计产物 全装到这里）' 548 76
    $tbData = New-Object System.Windows.Forms.TextBox
    $tbData.Location = New-Object System.Drawing.Point(14, 24)
    $tbData.Size = New-Object System.Drawing.Size(566, 24)
    $tbData.Text = $script:Root
    $script:LastDefaultData = $script:Root
    $gData.Controls.Add($tbData)
    $btnData = New-Object System.Windows.Forms.Button
    $btnData.Text = '浏览…'
    $btnData.Location = New-Object System.Drawing.Point(590, 23)
    $btnData.Size = New-Object System.Drawing.Size(74, 26)
    $gData.Controls.Add($btnData)
    $lblData = New-Object System.Windows.Forms.Label
    $lblData.Location = New-Object System.Drawing.Point(16, 51)
    $lblData.Size = New-Object System.Drawing.Size(660, 20)
    $lblData.ForeColor = [System.Drawing.Color]::DimGray
    $lblData.Text = '默认放在第一个 PCL 目录旁边的 MCPlaytimeTracker\data。运行文件、统计产物、备份和日志都装到这里，装完整个目录可单独拷走。'
    $gData.Controls.Add($lblData)

    $tip = New-Object System.Windows.Forms.Label
    $tip.Text = '列表里的每一行都可以勾选/取消，路径不对就「添加…」或选中后「删除」。Java 只在这里检测一次，之后启动统计不再重复扫描。'
    $tip.Location = New-Object System.Drawing.Point(16, 656)
    $tip.Size = New-Object System.Drawing.Size(694, 20)
    $tip.ForeColor = [System.Drawing.Color]::DimGray
    $form.Controls.Add($tip)

    $logBox = New-Object System.Windows.Forms.TextBox
    $logBox.Location = New-Object System.Drawing.Point(16, 680)
    $logBox.Size = New-Object System.Drawing.Size(694, 104)
    $logBox.Multiline = $true
    $logBox.ReadOnly = $true
    $logBox.ScrollBars = 'Vertical'
    $logBox.BackColor = [System.Drawing.Color]::White
    $form.Controls.Add($logBox)
    $script:LogBox = $logBox

    $btnRe = New-Object System.Windows.Forms.Button
    $btnRe.Text = '重新检测'
    $btnRe.Location = New-Object System.Drawing.Point(16, 792)
    $btnRe.Size = New-Object System.Drawing.Size(96, 30)
    $form.Controls.Add($btnRe)

    $btnOk = New-Object System.Windows.Forms.Button
    $btnOk.Text = '开始安装'
    $btnOk.Location = New-Object System.Drawing.Point(506, 792)
    $btnOk.Size = New-Object System.Drawing.Size(110, 30)
    $form.Controls.Add($btnOk)
    $form.AcceptButton = $btnOk

    $btnCancel = New-Object System.Windows.Forms.Button
    $btnCancel.Text = '取消'
    $btnCancel.Location = New-Object System.Drawing.Point(626, 792)
    $btnCancel.Size = New-Object System.Drawing.Size(84, 30)
    $form.Controls.Add($btnCancel)
    $form.CancelButton = $btnCancel

    # 小屏幕自适应：按屏幕工作区高度压缩两个列表和日志框；还放不下就允许纵向滚动
    $wa = [System.Windows.Forms.Screen]::PrimaryScreen.WorkingArea
    $wantClient = 830
    $clientH = [Math]::Max(520, [Math]::Min($wantClient, $wa.Height - 56))  # 56 = 标题栏 + 边框 + 上下留白
    $need = $wantClient - $clientH
    $gapTip = 32
    $logH = 104
    $instH = 150
    if ($need -gt 0) {
        $cut = [Math]::Min($need, 24); $gapTip -= $cut; $need -= $cut
        $cut = [Math]::Min($need, 58); $logH -= $cut; $need -= $cut
        $cut = [Math]::Min($need, 116)
        $instH -= [int][Math]::Ceiling($cut / 2.0)
        $need -= $cut
    }
    $gameY = 134
    $pclY = $gameY + $instH + 6
    $optY = $pclY + $instH + 6
    $dataY = $optY + 92 + 10
    $tipY = $dataY + 76 + $gapTip
    $logY = $tipY + 20 + 4
    $btnY = $logY + $logH + 8
    $contentH = $btnY + 30 + 8
    $lstH = [Math]::Max(40, $instH - 50)

    $gGame.Location = New-Object System.Drawing.Point(14, $gameY)
    $gGame.Size = New-Object System.Drawing.Size(696, $instH)
    $lstGame.Size = New-Object System.Drawing.Size(566, $lstH)
    $lblGame.Location = New-Object System.Drawing.Point(16, ($instH - 26))
    $gPcl.Location = New-Object System.Drawing.Point(14, $pclY)
    $gPcl.Size = New-Object System.Drawing.Size(696, $instH)
    $lstPcl.Size = New-Object System.Drawing.Size(566, $lstH)
    $lblPcl.Location = New-Object System.Drawing.Point(16, ($instH - 26))
    $gOpt.Location = New-Object System.Drawing.Point(14, $optY)
    $gData.Location = New-Object System.Drawing.Point(14, $dataY)
    $tip.Location = New-Object System.Drawing.Point(16, $tipY)
    $logBox.Location = New-Object System.Drawing.Point(16, $logY)
    $logBox.Size = New-Object System.Drawing.Size(694, $logH)
    $btnRe.Location = New-Object System.Drawing.Point(16, $btnY)
    $btnOk.Location = New-Object System.Drawing.Point(506, $btnY)
    $btnCancel.Location = New-Object System.Drawing.Point(626, $btnY)

    if ($contentH -le $clientH) {
        $form.ClientSize = New-Object System.Drawing.Size(724, $clientH)
    } else {
        $form.AutoScroll = $true
        $form.AutoScrollMinSize = New-Object System.Drawing.Size(724, $contentH)
        $form.ClientSize = New-Object System.Drawing.Size(742, $clientH)  # 多 18 给纵向滚动条让位
    }
    $script:LayoutInfo = ('窗口客户区 ' + $form.ClientSize.Width + 'x' + $form.ClientSize.Height + '，内容高 ' + $contentH + '，滚动=' + [bool]$form.AutoScroll)

    $script:JavaPaths = @{}

    $detect = {
        $logBox.Clear()
        Log '开始检测…'
        $form.Cursor = [System.Windows.Forms.Cursors]::WaitCursor
        $pclDirs = @(Find-PclDirs)
        $gameDirs = @(Find-GameDirs -PclDirs @($pclDirs | ForEach-Object { $_.Dir }))
        $javaList = @(Find-JavaCandidates -GameDirs $gameDirs)
        $form.Cursor = [System.Windows.Forms.Cursors]::Default

        $cbJava.Items.Clear()
        $script:JavaPaths = @{}
        foreach ($j in $javaList) {
            $text = $j.Path
            [void]$cbJava.Items.Add($text)
            $script:JavaPaths[$text] = $j.Path
        }
        if ($javaList.Count -gt 0) {
            $cbJava.Text = $javaList[0].Path
            $lblJava.Text = ('找到 ' + $javaList.Count + ' 个 Java，已选主版本 ' + $javaList[0].Major + '；可以下拉换，也可以手填路径。')
            Log ('Java：' + $javaList.Count + ' 个，选中最高的 v' + $javaList[0].Major)
        } else {
            $lblJava.Text = '没找到 Java。点右边「下载 Java 21」装一个（.msi 一路下一步），装完点「重新检测」；也可以手动指定 javaw.exe。'
            Log '⚠ 没找到 Java'
        }

        $lstGame.Items.Clear()
        foreach ($g in $gameDirs) { [void]$lstGame.Items.Add($g, $true) }
        if ($gameDirs.Count -gt 0) {
            $lblGame.Text = ('检测到 ' + $gameDirs.Count + ' 个游戏目录，默认全勾上；不想统计的取消勾选即可。多个目录的数字会合并成一份。')
            foreach ($g in $gameDirs) { Log ('游戏目录：' + $g + '，' + (Get-InstCount $g) + ' 个实例') }
        } else {
            $lblGame.Text = '没自动找到游戏目录，点「添加…」选到 .minecraft 那一层（可以加多个）。'
            Log '⚠ 没找到游戏目录'
        }

        $lstPcl.Items.Clear()
            foreach ($p in $pclDirs) {
            [void]$lstPcl.Items.Add($p.Dir, $true)
            Log ('PCL：' + $p.Dir + '  exe=' + $p.Exe)
        }
        if ($pclDirs.Count -gt 0) {
            $lblPcl.Text = ('检测到 ' + $pclDirs.Count + ' 个 PCL 目录，默认全接上；每个 PCL 的主页都会写一份统计卡片。')
        } else {
            $lblPcl.Text = '没检测到 PCL（不影响统计，只是主页那张卡片接不进去）。'
            Log '· 没找到 PCL'
        }
        # 数据目录的默认值跟着「第一个 PCL」走；用户自己改过就保留他填的
        $newDefault = Get-DefaultDataDir @($pclDirs | ForEach-Object { $_.Dir })
        $cur = $tbData.Text.Trim()
        if (-not $cur -or $cur -eq $script:LastDefaultData) {
            $tbData.Text = $newDefault
            Log ('安装目录默认：' + $newDefault)
        }
        $script:LastDefaultData = $newDefault

        Log '检测完成，确认下面的内容没问题就点「开始安装」。'
    }

    $btnRe.Add_Click($detect)

    if ($script:Smoke) {
        $form.Show()
        [System.Windows.Forms.Application]::DoEvents()
        & $detect
        [System.Windows.Forms.Application]::DoEvents()
        Write-Host ('SMOKE java=[' + $cbJava.Text + '] ' + $lblJava.Text)
        Write-Host ('SMOKE game=' + $lstGame.CheckedItems.Count + ' 项 [' + (($lstGame.CheckedItems | ForEach-Object { $_ }) -join ' | ') + '] ' + $lblGame.Text)
        Write-Host ('SMOKE pcl=' + $lstPcl.CheckedItems.Count + ' 项 [' + (($lstPcl.CheckedItems | ForEach-Object { $_ }) -join ' | ') + '] ' + $lblPcl.Text)
        Write-Host ('SMOKE data=[' + $tbData.Text + '] ' + $lblData.Text)
        Write-Host ('SMOKE 日志 ' + $logBox.Lines.Count + ' 行；选项 ' + $cbReplace.Checked + '/' + $cbRun.Checked + '/' + $cbAuto.Checked)
        Write-Host ('SMOKE 布局 ' + $script:LayoutInfo + '；按钮底=' + ($btnOk.Location.Y + $btnOk.Height) + '；工作区高=' + [System.Windows.Forms.Screen]::PrimaryScreen.WorkingArea.Height)
        $form.Close()
        return
    }

    $form.Add_Shown($detect)

    $btnJava.Add_Click({
        $dlg = New-Object System.Windows.Forms.OpenFileDialog
        $dlg.Title = '选择 javaw.exe'
        $dlg.Filter = 'javaw.exe|javaw.exe|所有程序|*.exe'
        if ($dlg.ShowDialog() -eq 'OK') {
            $cbJava.Text = $dlg.FileName
            $maj = Get-Major ($dlg.FileName -replace '(?i)javaw\.exe$', 'java.exe')
            if ($maj -gt 0) { $lblJava.Text = '手动指定：主版本 ' + $maj } else { $lblJava.Text = '手动指定（读不到版本号，可能不是有效的 Java）' }
        }
    })

    $btnJavaDl.Add_Click({
        try {
            Start-Process 'https://adoptium.net/temurin/releases/?version=21&os=windows&arch=x64&package=jdk'
            $lblJava.Text = '下载页已打开。装完（.msi 一路下一步）回来点「重新检测」就行。'
        } catch {
            [void][System.Windows.Forms.MessageBox]::Show('打不开浏览器，手动访问：https://adoptium.net/temurin/releases/?version=21', 'PCL2 时间统计主页')
        }
    })

    $btnGameAdd.Add_Click({
        $dlg = New-Object System.Windows.Forms.FolderBrowserDialog
        $dlg.Description = '选择 .minecraft 文件夹（里面要有 versions）'
        if ($dlg.ShowDialog() -eq 'OK') {
            $p = $dlg.SelectedPath
            $n = Get-InstCount $p
            if ($n -le 0) {
                $lblGame.Text = '⚠ 这个目录里没有 versions，可能选错了一层：' + $p
                return
            }
            if (-not $lstGame.Items.Contains($p)) { [void]$lstGame.Items.Add($p, $true) }
            $lblGame.Text = ('已加入 ' + $p + '（' + $n + ' 个实例）。现在共勾选 ' + $lstGame.CheckedItems.Count + ' 个目录。')
        }
    })

    $btnGameDel.Add_Click({
        $idx = $lstGame.SelectedIndex
        if ($idx -ge 0) {
            $lstGame.Items.RemoveAt($idx)
            $lblGame.Text = ('已删除，还剩 ' + $lstGame.CheckedItems.Count + ' 个目录被勾选。')
        } else {
            $lblGame.Text = '先在列表里选中一行，再点「删除」。'
        }
    })

    $btnPclAdd.Add_Click({
        $dlg = New-Object System.Windows.Forms.FolderBrowserDialog
        $dlg.Description = '选择 PCL 数据目录（里面要有 Setup.ini）'
        if ($dlg.ShowDialog() -eq 'OK') {
            $p = $dlg.SelectedPath
            if (-not (Test-Path -LiteralPath (Join-Path $p 'Setup.ini'))) {
                $lblPcl.Text = '⚠ 这个目录里没有 Setup.ini，可能不是 PCL 的数据目录：' + $p
                return
            }
            if (-not $lstPcl.Items.Contains($p)) { [void]$lstPcl.Items.Add($p, $true) }
            $lblPcl.Text = ('已加入 ' + $p + '。现在共 ' + $lstPcl.CheckedItems.Count + ' 个 PCL 会被接入。')
        }
    })

    $btnPclDel.Add_Click({
        $idx = $lstPcl.SelectedIndex
        if ($idx -ge 0) {
            $lstPcl.Items.RemoveAt($idx)
            $lblPcl.Text = ('已删除，还剩 ' + $lstPcl.CheckedItems.Count + ' 个 PCL 会被接入。')
        } else {
            $lblPcl.Text = '先在列表里选中一行，再点「删除」。'
        }
    })

    $btnData.Add_Click({
        $dlg = New-Object System.Windows.Forms.FolderBrowserDialog
        $dlg.Description = '选一个文件夹作为安装目录（refresh.jar 和统计产物都装到这里）'
        if ($dlg.ShowDialog() -eq 'OK') {
            $tbData.Text = $dlg.SelectedPath
            $lblData.Text = '已改到别的文件夹；原来程序目录里的 sessions.json 会自动复制过去，历史不会丢。'
        }
    })

    $btnCancel.Add_Click({ $form.Close() })

    $btnOk.Add_Click({
        $java = $cbJava.Text.Trim()
        $games = @($lstGame.CheckedItems | ForEach-Object { [string]$_ })
        $pcls = @($lstPcl.CheckedItems | ForEach-Object { [string]$_ })
        if (-not $java) { [void][System.Windows.Forms.MessageBox]::Show('请先指定 Java。', 'PCL2 时间统计主页'); return }
        if ($games.Count -eq 0) { [void][System.Windows.Forms.MessageBox]::Show('请至少勾选一个游戏目录（点「添加…」也能加）。', 'PCL2 时间统计主页'); return }

        $script:OptReplace = $cbReplace.Checked
        $script:OptRun = $cbRun.Checked
        $script:OptAutoSwitch = $cbAuto.Checked

        $summary = @()
        $summary += 'Java：' + $java
        $summary += ('游戏目录（' + $games.Count + '）：')
        foreach ($g in $games) { $summary += '  · ' + $g }
        if ($pcls.Count -gt 0) {
            $summary += ('PCL 目录（' + $pcls.Count + '）：')
            foreach ($p in $pcls) { $summary += '  · ' + $p }
        } else {
            $summary += 'PCL 目录：不使用'
        }
        $data = $tbData.Text.Trim()
        $summary += '替换主页：' + $(if ($script:OptReplace) { '是' } else { '否' })
        $summary += '自动切换 PCL 主页来源：' + $(if ($script:OptAutoSwitch) { '是' } else { '否' })
        $summary += '安装目录（程序+数据）：' + $(if ($data) { $data } else { $script:Root + '（跟程序放一起）' })
        $summary += ''
        $summary += '确认按这个装？'
        $r = [System.Windows.Forms.MessageBox]::Show(($summary -join "`r`n"), '最后确认', 'OKCancel', 'Question')
        if ($r -ne 'OK') { return }

        $btnOk.Enabled = $false
        $form.Cursor = [System.Windows.Forms.Cursors]::WaitCursor
        try {
            $msg = Invoke-Install $java $games $pcls $data
        } catch {
            $msg = '出错了：' + $_.Exception.Message
            Log $msg
        }
        $form.Cursor = [System.Windows.Forms.Cursors]::Default
        $btnOk.Enabled = $true
        if ($msg -like '*无效*' -or $msg -like '*没有*' -or $msg -like '*太旧*' -or $msg -like '*出错*' -or $msg -like '*找不到*') {
            [void][System.Windows.Forms.MessageBox]::Show($msg, '没装成', 'OK', 'Warning')
            return
        }
        [void][System.Windows.Forms.MessageBox]::Show(('装好了。' + $(if ($msg) { "`r`n`r`n" + $msg } else { '' }) + "`r`n`r`n现在打开 PCL 主页，就能看到统计卡片了。"), 'PCL2 时间统计主页', 'OK', 'Information')
        $form.Close()
    })

    [void]$form.ShowDialog()
}

# ---------------- 入口 ----------------

if ($Check) {
    Show-Check
    exit 0
}

if ($Apply) {
    $script:OptReplace = [bool]$ReplaceHome
    $script:OptRun = [bool]$RunOnce
    $script:OptAutoSwitch = [bool]$AutoSwitchHome

    $j = $JavaPath
    # -GameDir / -PclDir 都支持用分号写多个，也支持数组
    $games = @()
    foreach ($g in @($GameDir)) {
        foreach ($x in ([string]$g -split ';')) {
            if ($x.Trim()) { $games += $x.Trim().TrimEnd('\') }
        }
    }
    $pcls = @()
    foreach ($p in @($PclDir)) {
        foreach ($x in ([string]$p -split ';')) {
            if ($x.Trim()) { $pcls += $x.Trim().TrimEnd('\') }
        }
    }

    if (-not $j -or $games.Count -eq 0) {
        $pclDirs = @(Find-PclDirs)
        $gameDirs = @(Find-GameDirs -PclDirs @($pclDirs | ForEach-Object { $_.Dir }))
        $javaList = @(Find-JavaCandidates -GameDirs $gameDirs)
        if (-not $j -and $javaList.Count -gt 0) { $j = $javaList[0].Path }
        if ($games.Count -eq 0) { $games = @($gameDirs) }
        if (@($PclDir).Count -eq 0 -and $pcls.Count -eq 0) {
            $pcls = @($pclDirs | ForEach-Object { $_.Dir })
        }
    }

    $msg = Invoke-Install $j $games $pcls $DataDir
    Write-Host $msg
    if ($msg -like '*无效*' -or $msg -like '*没有*' -or $msg -like '*太旧*') { exit 1 }
    exit 0
}

Show-Ui
