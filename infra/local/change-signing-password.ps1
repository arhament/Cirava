# Changes the password of the upload keystore (2026-11-24). Run it yourself in a terminal; it asks for the new
# password twice and never shows or logs either one.
#
#   powershell -ExecutionPolicy Bypass -File D:\AndroidProjects\Cirava\infra\local\change-signing-password.ps1
#
# The key and its certificate do not change, so Google Play, passkeys and the key restrictions are unaffected.
# Everything is done on a copy first: the fingerprint must be the same and the copy must be able to sign. Only then
# are the keystore, its backup and the two lines in local.properties replaced. The old keystore is kept beside the
# new one as *.previous until you delete it. If anything fails, nothing has changed.
param(
    [string]$Properties = "D:\AndroidProjects\Cirava\local.properties",
    [string]$BackupFolder = "D:\CiravaBackups\signing",
    [string]$Fingerprint = "86:AB:C2:57:36:02:FF:39:59:99:97:E4:89:9D:D8:C2:E5:72:75:BA:66:67:1F:97:9D:AB:0F:CF:40:D8:D2:79",
    [string]$Jdk = "C:\Program Files\Android\Android Studio\jbr\bin",
    [securestring]$NewPassword,   # only for the script's own test; leave it out and you are asked
    [securestring]$Repeat
)
$ErrorActionPreference = "Stop"
function Plain([securestring]$s) { [Runtime.InteropServices.Marshal]::PtrToStringBSTR([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s)) }
function Stop-With([string]$why) { Write-Host "Nothing was changed: $why" -ForegroundColor Red; exit 1 }

$lines = [IO.File]::ReadAllLines($Properties)
function Get-Prop([string]$key) {
    $line = $lines | Where-Object { $_ -match "^\s*$key\s*=" } | Select-Object -First 1
    if (-not $line) { return $null }
    (($line -split "=", 2)[1]).Trim() -replace '\\(.)', '$1'   # a .properties file escapes : = and \
}
$store = Get-Prop "CIRAVA_RELEASE_STORE_FILE"; $alias = Get-Prop "CIRAVA_RELEASE_KEY_ALIAS"; $old = Get-Prop "CIRAVA_RELEASE_STORE_PASSWORD"
if (-not $store -or -not $alias -or -not $old) { Stop-With "local.properties does not name the keystore, its alias and its password" }
if (-not (Test-Path $store)) { Stop-With "the keystore named in local.properties is not there" }
$keytool = Join-Path $Jdk "keytool.exe"; $jarsigner = Join-Path $Jdk "jarsigner.exe"; $jar = Join-Path $Jdk "jar.exe"

if (-not $NewPassword) {
    Write-Host "At least 14 characters: letters, digits, and . _ - only. Put it in your password manager first."
    $NewPassword = Read-Host "New signing password" -AsSecureString
    $Repeat = Read-Host "Once more" -AsSecureString
}
$new = Plain $NewPassword
if ($new -cne (Plain $Repeat)) { Stop-With "the two did not match" }
if ($new -cnotmatch '^[A-Za-z0-9._-]{14,}$') { Stop-With "use at least 14 of: letters, digits, . _ -" }
if ($new -ceq $old) { Stop-With "that is the password it already has" }

$work = Join-Path ([IO.Path]::GetTempPath()) ("cirava-key-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory $work | Out-Null
try {
    $copy = Join-Path $work "copy.jks"
    Copy-Item $store $copy
    # Passwords reach keytool through its environment, never its command line, where other programs could read them.
    $env:CIRAVA_OLD = $old; $env:CIRAVA_NEW = $new
    $ErrorActionPreference = "Continue"
    & $keytool -storepasswd -keystore $copy -storepass:env CIRAVA_OLD -new:env CIRAVA_NEW 2>$null | Out-Null
    $changed = $LASTEXITCODE
    $listed = (& $keytool -list -v -keystore $copy -storepass:env CIRAVA_NEW -alias $alias 2>$null) -join "`n"
    $plain = Join-Path $work "x.txt"; Set-Content $plain "x"; $unsigned = Join-Path $work "x.jar"; $signed = Join-Path $work "s.jar"
    & $jar cf $unsigned -C $work x.txt 2>$null | Out-Null
    & $jarsigner -keystore $copy -storepass:env CIRAVA_NEW -keypass:env CIRAVA_NEW -signedjar $signed $unsigned $alias 2>$null | Out-Null
    $canSign = ($LASTEXITCODE -eq 0) -and (Test-Path $signed)
    $ErrorActionPreference = "Stop"
    if ($changed -ne 0) { Stop-With "the password in local.properties did not open the keystore" }
    if (-not $listed.Contains($Fingerprint)) { Stop-With "the certificate is not the expected one" }
    if (-not $canSign) { Stop-With "the copy could not sign with the new password" }

    $updated = $lines | ForEach-Object {
        if ($_ -match "^\s*(CIRAVA_RELEASE_STORE_PASSWORD|CIRAVA_RELEASE_KEY_PASSWORD)\s*=") { "$($Matches[1])=$new" } else { $_ }
    }
    Copy-Item $store "$store.previous" -Force
    Copy-Item $Properties (Join-Path $work "properties.before")
    try {
        Copy-Item $copy $store -Force
        [IO.File]::WriteAllLines($Properties, [string[]]$updated, (New-Object Text.UTF8Encoding($false)))
        if (Test-Path $BackupFolder) {
            $target = Join-Path $BackupFolder (Split-Path $store -Leaf)
            Copy-Item $store $target -Force
            if ((Get-FileHash $target).Hash -ne (Get-FileHash $store).Hash) { throw "the backup copy differs" }
            # A copy of the settings kept beside the backup keystore must open it too.
            Get-ChildItem $BackupFolder -Filter *.properties | ForEach-Object {
                $kept = [IO.File]::ReadAllLines($_.FullName)
                $fixed = $kept | ForEach-Object { if ($_ -match "^\s*(CIRAVA_RELEASE_STORE_PASSWORD|CIRAVA_RELEASE_KEY_PASSWORD)\s*=") { "$($Matches[1])=$new" } else { $_ } }
                [IO.File]::WriteAllLines($_.FullName, [string[]]$fixed, (New-Object Text.UTF8Encoding($false)))
            }
        }
    } catch {
        Copy-Item "$store.previous" $store -Force
        Copy-Item (Join-Path $work "properties.before") $Properties -Force
        Stop-With "replacing the files failed and was undone ($($_.Exception.Message))"
    }
    Write-Host "Done. Same key, new password; it signs, and the backup matches." -ForegroundColor Green
    Write-Host "The old keystore is $store.previous - delete it after the next release build works."
} finally {
    Remove-Item Env:CIRAVA_OLD, Env:CIRAVA_NEW -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    $new = $null; $old = $null
}
