# check-env.ps1 —— 第 1 周 D2 环境验收（自动跑完 4 条验收）
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File docs\scripts\check-env.ps1
#   powershell -ExecutionPolicy Bypass -File docs\scripts\check-env.ps1 -Full   # 额外跑 mvn package（慢，1-3 分钟）
#
# 退出码：0 = 全绿；1 = 有失败项
#
# 刻意不使用 .NET 静态方法（如 [string]::IsNullOrWhiteSpace）与 New-Object 非核心类型，
# 这样在受限语言模式（ConstrainedLanguage）下也能运行。

param([switch]$Full)

$script:pass = 0
$script:fail = 0

function Ok($m) {
    Write-Host "  [PASS] $m" -ForegroundColor Green
    $script:pass++
}
function No($m, $d) {
    Write-Host "  [FAIL] $m" -ForegroundColor Red
    if ($d) { Write-Host "         -> $d" -ForegroundColor Yellow }
    $script:fail++
}

Write-Host ""
Write-Host "===== hmdp D2 环境验收 =====" -ForegroundColor Cyan

# ---------------------------------------------------------------- 1. JAVA_HOME
Write-Host ""
Write-Host "[1/4] JAVA_HOME（Maven 编译用的是它，不是 PATH）" -ForegroundColor Cyan
$jh = $env:JAVA_HOME
if (-not $jh) {
    No "JAVA_HOME 未设置" 'setx JAVA_HOME "C:\My_App\JDK8" 然后重开终端'
} elseif ($jh -like '*JDK8*' -or $jh -like '*jdk1.8*' -or $jh -like '*jre1.8*') {
    Ok "JAVA_HOME = $jh"
} else {
    No "JAVA_HOME = $jh（指向的不是 JDK8）" 'setx JAVA_HOME "C:\My_App\JDK8" 然后重开终端；用 JDK21 编译 Boot 2.3 + Lombok 的报错极具迷惑性'
}

# ---------------------------------------------------------------- 2. Maven
Write-Host ""
Write-Host "[2/4] Maven（需独立安装，且编译时用 JDK8）" -ForegroundColor Cyan
$mvnCmd = Get-Command mvn -ErrorAction SilentlyContinue
if (-not $mvnCmd) {
    No "mvn 不在 PATH" '解压 apache-maven-3.9.9 到 C:\My_App\Maven，把 bin 目录加进 PATH（模板见 docs\scripts\settings.xml）'
} else {
    $out = (& mvn -v 2>&1 | Out-String)
    $lines = $out -split "`r?`n"
    $javaLine = ($lines | Where-Object { $_ -match 'Java version' } | Select-Object -First 1)
    $homeLine = ($lines | Where-Object { $_ -match 'Maven home' } | Select-Object -First 1)

    if ($javaLine -match '1\.8') {
        Ok "mvn 使用 JDK :: $($javaLine.Trim())"
    } else {
        No "mvn 使用的 Java 不是 1.8 :: $javaLine" '改 JAVA_HOME 后必须重开终端'
    }

    if ($homeLine -match 'IntelliJ') {
        No "当前 mvn 来自 IDEA 内置 :: $($homeLine.Trim())" '独立安装 Maven 后把它的 bin 放到 PATH 更靠前的位置'
    } elseif ($homeLine) {
        Ok "mvn 来源 :: $($homeLine.Trim())"
    }
}

# ---------------------------------------------------------------- 3. 隧道端口
Write-Host ""
Write-Host "[3/4] SSH 隧道端口（3307 = MySQL, 6380 = Redis）" -ForegroundColor Cyan
foreach ($p in 3307, 6380) {
    $name = 'Redis'
    if ($p -eq 3307) { $name = 'MySQL' }

    $reachable = $false
    try {
        $reachable = Test-NetConnection 127.0.0.1 -Port $p -InformationLevel Quiet -WarningAction SilentlyContinue
    } catch {
        $reachable = $false
    }

    if ($reachable) {
        Ok "127.0.0.1:$p ($name) 可达"
    } else {
        No "127.0.0.1:$p ($name) 不可达" '先启动 Ubuntu 虚拟机，再运行 docs\scripts\tunnel.cmd（隧道窗口不能关）'
    }
}

# ---------------------------------------------------------------- 4. 构建
Write-Host ""
Write-Host "[4/4] 构建" -ForegroundColor Cyan
if ($Full) {
    Write-Host "  正在执行 mvn clean package -DskipTests ..." -ForegroundColor DarkGray
    $projRoot = (Get-Item $PSScriptRoot).Parent.Parent.FullName
    Push-Location $projRoot
    $buildOut = (& mvn clean package -DskipTests 2>&1 | Out-String)
    $code = $LASTEXITCODE
    Pop-Location

    if ($code -eq 0) {
        Ok "mvn clean package -DskipTests -> BUILD SUCCESS"
    } else {
        $errs = ($buildOut -split "`r?`n") | Where-Object { $_ -match 'ERROR' } | Select-Object -First 6
        No "构建失败（exit=$code）" ("关键错误：" + ($errs -join ' | '))
    }
} else {
    Write-Host "  已跳过（加 -Full 参数可执行 mvn clean package -DskipTests）" -ForegroundColor DarkGray
}

# ---------------------------------------------------------------- 汇总
Write-Host ""
if ($script:fail -eq 0) {
    Write-Host "===== 结果：$script:pass 项通过，0 项失败 =====" -ForegroundColor Green
    Write-Host "D2 完成。" -ForegroundColor Green
    Write-Host "别忘了两条 SQL（决定 BUG-4 的结论）：" -ForegroundColor Cyan
    Write-Host "  SHOW CREATE TABLE tb_voucher_order;" -ForegroundColor Gray
    Write-Host "  SELECT COUNT(*) FROM tb_voucher_order;" -ForegroundColor Gray
    Write-Host "结果填进 docs\week1-review.md，然后进入 D3：docs\reading-guide.md" -ForegroundColor Cyan
    exit 0
} else {
    Write-Host "===== 结果：$script:pass 项通过，$script:fail 项失败 =====" -ForegroundColor Red
    Write-Host "按上面 -> 的提示逐条修，改完重跑本脚本。" -ForegroundColor Yellow
    exit 1
}
