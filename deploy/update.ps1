# 一键更新发布：构建 → 上传 → 重启 → 健康检查（支持多台服务器）
# 用法：在项目根目录或任意目录执行  .\deploy\update.ps1
#       只更新某台：.\deploy\update.ps1 -Hosts 8.163.89.253
param(
    [string[]]$Hosts = @('8.163.89.253')
)
$ErrorActionPreference = 'Stop'

$proj   = 'E:\ligua\Documents\demo1'
$key    = "$HOME\.ssh\bt_hupl"
$remote = '/www/wwwroot/image-translator/app'
$jar    = Join-Path $proj 'target\demo1-0.0.1-SNAPSHOT.jar'

Write-Host "[1/4] 构建（JDK 27）..." -ForegroundColor Cyan
Push-Location $proj
try {
    & .\mvnw.cmd -B -q clean package
    if ($LASTEXITCODE -ne 0) { throw "构建失败，退出码 $LASTEXITCODE" }
} finally { Pop-Location }
if (-not (Test-Path $jar)) { throw "没有找到构建产物 $jar" }

# 产物自检：IDE 增量编译有时会把带编译错误的 .class（"Unresolved compilation"）塞进 target，
# 这种 jar 能打包成功但一启动就 BeanCreationException，必须在发布前拦住。
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($jar)
$bad = @()
try {
    foreach ($e in $zip.Entries) {
        if ($e.FullName -like 'BOOT-INF/classes/*.class') {
            $ms = New-Object IO.MemoryStream
            $s = $e.Open(); $s.CopyTo($ms); $s.Close()
            $text = [Text.Encoding]::Latin1.GetString($ms.ToArray())
            $ms.Dispose()
            if ($text -like '*Unresolved compilation*') { $bad += $e.FullName }
        }
    }
} finally { $zip.Dispose() }
if ($bad.Count -gt 0) {
    throw "构建产物含编译错误的类，拒绝发布：$($bad -join ', ')。请先修复源码后重新 clean package。"
}
Write-Host "产物自检通过：无 Unresolved compilation 类" -ForegroundColor Gray

$md5 = (Get-FileHash $jar -Algorithm MD5).Hash.ToLower()
Write-Host "本地 jar: $((Get-Item $jar).Length) 字节, MD5 $md5" -ForegroundColor Gray

foreach ($h in $Hosts) {
    $target = "root@$h"
    Write-Host "=== $h ===" -ForegroundColor Yellow

    Write-Host "[2/4] 备份旧 jar..." -ForegroundColor Cyan
    ssh -i $key -o BatchMode=yes $target "cd $remote && rm -f app.jar.bak && [ -f app.jar ] && cp app.jar app.jar.bak || true"

    Write-Host "[3/4] 上传新 jar..." -ForegroundColor Cyan
    scp -i $key -o BatchMode=yes $jar "$target`:$remote/app.jar.new"
    $remoteMd5 = (ssh -i $key -o BatchMode=yes $target "md5sum $remote/app.jar.new" | ForEach-Object { ($_ -split ' ')[0] })
    if ($remoteMd5 -ne $md5) { throw "$h 上传校验失败：远端 $remoteMd5 ≠ 本地 $md5" }
    ssh -i $key -o BatchMode=yes $target "mv $remote/app.jar.new $remote/app.jar"

    Write-Host "[4/4] 重启并检查..." -ForegroundColor Cyan
    ssh -i $key -o BatchMode=yes $target "systemctl restart image-translator; for i in 1 2 3 4 5 6 7 8 9 10; do sleep 3; curl -s -m 5 http://127.0.0.1:18080/api/health | grep -q UP && break; done; systemctl is-active image-translator; curl -s -m 10 http://127.0.0.1:18080/api/health; echo"
}

Write-Host "完成：https://www.taolu.xin/  （当前只更新 8.163.89.253；旧机 39.107.28.88 已关停）" -ForegroundColor Green
