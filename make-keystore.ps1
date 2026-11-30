# Creates the release signing keystore once, using a randomly generated
# password stored in keystore.properties next to this script.
param(
    [string]$Alias = "localprint"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Definition
$ks   = Join-Path $root "localprint.jks"
$props = Join-Path $root "keystore.properties"
$keytool = "C:\Users\Administrator\.jdks\jbr-17.0.14\bin\keytool.exe"

if (Test-Path $ks) {
    Write-Host "keystore already exists: $ks"
    exit 0
}

# Random 32-char password (letters + digits), never printed.
$bytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
$alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
$pwd = -join ($bytes | ForEach-Object { $alphabet[$_ % $alphabet.Length] })

$pwdFile = Join-Path $root ".pwd.tmp"
Set-Content -Path $pwdFile -Value $pwd -NoNewline -Encoding ascii

& $keytool -genkeypair -v -keystore $ks -storetype PKCS12 -alias $Alias `
    -keyalg RSA -keysize 2048 -validity 10950 `
    "-storepass:file" $pwdFile "-keypass:file" $pwdFile `
    -dname "CN=LocalPrint, OU=Personal, O=LocalPrint, L=Shanghai, ST=Shanghai, C=CN"

if ($LASTEXITCODE -ne 0) { Remove-Item $pwdFile -Force; throw "keytool failed" }

@"
storeFile=localprint.jks
storePassword=$pwd
keyAlias=$Alias
keyPassword=$pwd
"@ | Set-Content -Path $props -Encoding ascii

Remove-Item $pwdFile -Force
Write-Host "created $ks and $props"
