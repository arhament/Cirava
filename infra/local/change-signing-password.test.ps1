# Test of change-signing-password.ps1 (2026-11-26). Builds throwaway PKCS12 keystores in TEMP and checks every refusal
# and the whole good path; the last check is that the real keystore, its backup and both real settings files are
# unchanged by checksum. Run: powershell -ExecutionPolicy Bypass -File infra\local\change-signing-password.test.ps1
param([string]$Script = (Join-Path $PSScriptRoot "change-signing-password.ps1"))
$ErrorActionPreference = "Continue"   # keytool writes progress to stderr, which Windows PowerShell treats as an error
$jdk = "C:\Program Files\Android\Android Studio\jbr\bin"; $keytool = Join-Path $jdk "keytool.exe"
$real = @("D:\CiravaSecrets\cirava-upload.jks", "D:\CiravaBackups\signing\cirava-upload.jks", "D:\CiravaBackups\signing\release-signing.properties", "D:\AndroidProjects\Cirava\local.properties")
$realBefore = $real | ForEach-Object { (Get-FileHash $_).Hash }
$root = Join-Path $env:TEMP ("pwtest-" + [Guid]::NewGuid().ToString("N").Substring(0, 8))
$results = New-Object System.Collections.Generic.List[string]
function Check([string]$name, [bool]$ok) { $results.Add(("{0}  {1}" -f ($(if ($ok) { "PASS" } else { "FAIL" }), $name))) }
function Sec([string]$s) { ConvertTo-SecureString $s -AsPlainText -Force }
function Fingerprint([string]$store, [string]$pass) {
    $env:PWT = $pass
    $out = (& $keytool -list -v -keystore $store -storepass:env PWT -alias upload 2>$null) -join "`n"
    Remove-Item Env:PWT
    if ($out -match "SHA256:\s*([0-9A-F:]+)") { $Matches[1] } else { $null }
}
function New-World([string]$name) {
    $d = Join-Path $root $name; New-Item -ItemType Directory $d | Out-Null
    $store = Join-Path $d "upload.jks"
    $env:PWT = "OldPassword-0001"
    & $keytool -genkeypair -keystore $store -storetype PKCS12 -alias upload -keyalg RSA -keysize 2048 -validity 400 -dname "CN=Throwaway" -storepass:env PWT -keypass:env PWT 2>$null | Out-Null
    Remove-Item Env:PWT
    $escaped = $store.Replace("\", "\\").Replace(":", "\:")   # how a .properties file writes a Windows path
    $props = Join-Path $d "local.properties"
    @("sdk.dir=C\:\\Sdk", "CIRAVA_RELEASE_STORE_FILE=$escaped", "CIRAVA_RELEASE_STORE_PASSWORD=OldPassword-0001", "CIRAVA_RELEASE_KEY_ALIAS=upload", "CIRAVA_RELEASE_KEY_PASSWORD=OldPassword-0001", "OTHER=kept") | Set-Content -Encoding ascii $props
    $backup = Join-Path $d "backup"; New-Item -ItemType Directory $backup | Out-Null
    Copy-Item $store (Join-Path $backup "upload.jks")
    # The backup's own settings, written with spaces round the = sign: the case the last fix was for.
    @("CIRAVA_RELEASE_STORE_FILE = elsewhere", "CIRAVA_RELEASE_STORE_PASSWORD = OldPassword-0001", "  CIRAVA_RELEASE_KEY_PASSWORD=OldPassword-0001", "CIRAVA_RELEASE_KEY_ALIAS = upload") | Set-Content -Encoding ascii (Join-Path $backup "release-signing.properties")
    [pscustomobject]@{ Dir = $d; Store = $store; Props = $props; Backup = $backup; Fp = (Fingerprint $store "OldPassword-0001") }
}
function Snapshot($w) { Get-ChildItem -Recurse -File $w.Dir | Sort-Object FullName | ForEach-Object { $_.FullName + "=" + (Get-FileHash $_.FullName).Hash } }
function Run($w, [string]$new, [string]$again, [string]$fp) {
    $out = & powershell -NoProfile -ExecutionPolicy Bypass -Command "& '$Script' -Properties '$($w.Props)' -BackupFolder '$($w.Backup)' -Fingerprint '$fp' -NewPassword (ConvertTo-SecureString '$new' -AsPlainText -Force) -Repeat (ConvertTo-SecureString '$again' -AsPlainText -Force)" 2>&1
    [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($out -join " ") }
}
New-Item -ItemType Directory $root | Out-Null
try {
    # ---- refusals: each leaves every file exactly as it was ----
    $cases = @(
        @{ Name = "two passwords that differ"; New = "NewPassword-0002"; Again = "NewPassword-0003"; Fp = $null },
        @{ Name = "a short password"; New = "short"; Again = "short"; Fp = $null },
        @{ Name = "a forbidden character"; New = "NewPassword=0002"; Again = "NewPassword=0002"; Fp = $null },
        @{ Name = "the password it already has"; New = "OldPassword-0001"; Again = "OldPassword-0001"; Fp = $null },
        @{ Name = "a different certificate"; New = "NewPassword-0002"; Again = "NewPassword-0002"; Fp = "00:11:22" }
    )
    foreach ($c in $cases) {
        $w = New-World ("refuse-" + [Guid]::NewGuid().ToString("N").Substring(0, 6))
        $before = Snapshot $w
        $r = Run $w $c.New $c.Again $(if ($c.Fp) { $c.Fp } else { $w.Fp })
        Check "refused: $($c.Name) (exit $($r.Code))" ($r.Code -ne 0 -and $r.Text -match "Nothing was changed")
        Check "refused: $($c.Name) changed no file" ((Compare-Object $before (Snapshot $w)) -eq $null)
    }
    # A wrong old password in local.properties.
    $w = New-World "wrong-old"
    (Get-Content $w.Props) -replace "^CIRAVA_RELEASE_STORE_PASSWORD=.*", "CIRAVA_RELEASE_STORE_PASSWORD=NotThePassword-9" | Set-Content -Encoding ascii $w.Props
    $before = Snapshot $w
    $r = Run $w "NewPassword-0002" "NewPassword-0002" $w.Fp
    Check "refused: local.properties has the wrong old password" ($r.Code -ne 0 -and (Compare-Object $before (Snapshot $w)) -eq $null)

    # ---- the whole good path ----
    $w = New-World "good"
    $r = Run $w "NewPassword-0002" "NewPassword-0002" $w.Fp
    Check "good path exits 0 and says Done" ($r.Code -eq 0 -and $r.Text -match "Done")
    Check "the new password opens the keystore" ((Fingerprint $w.Store "NewPassword-0002") -ne $null)
    Check "the old password no longer does" ((Fingerprint $w.Store "OldPassword-0001") -eq $null)
    Check "the certificate fingerprint is identical" ((Fingerprint $w.Store "NewPassword-0002") -eq $w.Fp)
    Check "the backup keystore equals the new one" ((Get-FileHash $w.Store).Hash -eq (Get-FileHash (Join-Path $w.Backup "upload.jks")).Hash)
    Check "the old keystore is kept as .previous and still opens with the old password" ((Fingerprint "$($w.Store).previous" "OldPassword-0001") -eq $w.Fp)
    $p = Get-Content $w.Props
    Check "local.properties: both password lines changed" (($p -contains "CIRAVA_RELEASE_STORE_PASSWORD=NewPassword-0002") -and ($p -contains "CIRAVA_RELEASE_KEY_PASSWORD=NewPassword-0002"))
    Check "local.properties: every other line kept" (($p -contains "OTHER=kept") -and ($p -contains "CIRAVA_RELEASE_KEY_ALIAS=upload") -and ($p.Count -eq 6))
    $b = Get-Content (Join-Path $w.Backup "release-signing.properties")
    Check "backup settings: lines written with spaces changed" (($b -contains "CIRAVA_RELEASE_STORE_PASSWORD=NewPassword-0002") -and ($b -contains "CIRAVA_RELEASE_KEY_PASSWORD=NewPassword-0002"))
    Check "backup settings: other lines kept" (($b -contains "CIRAVA_RELEASE_STORE_FILE = elsewhere") -and ($b -contains "CIRAVA_RELEASE_KEY_ALIAS = upload"))
    Check "no password is printed" (-not ($r.Text -match "NewPassword-0002|OldPassword-0001"))
    Check "nothing left in TEMP by the script" (@(Get-ChildItem $env:TEMP -Directory -Filter "cirava-key-*").Count -eq 0)
    # Run again on the result: a second change works from the new state.
    $r2 = Run $w "ThirdPassword-003" "ThirdPassword-003" $w.Fp
    Check "a second change from the new state works, same certificate" ($r2.Code -eq 0 -and (Fingerprint $w.Store "ThirdPassword-003") -eq $w.Fp)
    # Leave the good world's settings for the release build that follows.
    Set-Content (Join-Path $root "good-world.txt") "$($w.Store)`n$($w.Fp)"
} finally {
    $realAfter = $real | ForEach-Object { (Get-FileHash $_).Hash }
    Check "the real keystore, its backup and both real settings files are untouched" ((Compare-Object $realBefore $realAfter) -eq $null)
    $results | ForEach-Object { $_ }
    "root=$root"
}
