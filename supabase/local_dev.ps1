<#
.SYNOPSIS
  Laaper 多租户本地开发数据库：一键重建 + 跑隔离测试。

.DESCRIPTION
  用途：在没有 Supabase 云项目时（例如注册被 hCaptcha 拦住、或 Docker 不可用），
  用本机 PostgreSQL 复现 Supabase 的关键机制——auth.users / auth.uid() / RLS，
  验证「A 的数据 B 看不到、也写不进去」。

  这不是替代 Supabase，而是**在拿到云项目之前先让数据层可验证**。
  上云时只需把 supabase/migrations 拿过去，SQL 一模一样。

.EXAMPLE
  .\supabase\local_dev.ps1
#>

param(
    [string]$DbName = "laaper_dev",
    [string]$PgBin  = "C:\Program Files\PostgreSQL\18\bin",
    [string]$PgHost = "127.0.0.1",
    [string]$PgUser = "postgres"
)

$ErrorActionPreference = "Stop"
$env:PGCLIENTENCODING = "UTF8"
$root = Split-Path -Parent $PSScriptRoot
$psql = Join-Path $PgBin "psql.exe"

if (-not (Test-Path $psql)) { throw "找不到 psql：$psql" }

Write-Host "=== 1/4 重建数据库 $DbName ===" -ForegroundColor Cyan
& $psql -U $PgUser -h $PgHost -d postgres -q -c "DROP DATABASE IF EXISTS $DbName;" 2>&1 | Out-Null
& $psql -U $PgUser -h $PgHost -d postgres -q -c "CREATE DATABASE $DbName ENCODING 'UTF8';"

Write-Host "=== 2/4 装 Supabase 兼容层 ===" -ForegroundColor Cyan
& $psql -U $PgUser -h $PgHost -d $DbName -v ON_ERROR_STOP=1 -q `
    -f (Join-Path $root "supabase\tests\00_local_supabase_shim.sql")

Write-Host "=== 3/4 跑迁移 ===" -ForegroundColor Cyan
Get-ChildItem (Join-Path $root "supabase\migrations") -Filter "*.sql" | Sort-Object Name | ForEach-Object {
    Write-Host ("    " + $_.Name)
    & $psql -U $PgUser -h $PgHost -d $DbName -v ON_ERROR_STOP=1 -q -f $_.FullName
}

Write-Host "=== 4/4 隔离测试 ===" -ForegroundColor Cyan
& $psql -U $PgUser -h $PgHost -d $DbName -v ON_ERROR_STOP=1 `
    -f (Join-Path $root "supabase\tests\0002_isolation_test.sql") 2>&1 |
    ForEach-Object { $_ -replace '^.*?注意:\s*', '    ' -replace '^psql:.*?:\d+:\s*', '    ' }

if ($LASTEXITCODE -ne 0) {
    Write-Host "`n隔离测试失败" -ForegroundColor Red
    exit 1
}

Write-Host "`n完成。数据库 $DbName 就绪，可用 psql 连接：" -ForegroundColor Green
Write-Host "  & `"$psql`" -U $PgUser -h $PgHost -d $DbName"
