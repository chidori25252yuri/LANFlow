$ErrorActionPreference = "Stop"

$Root = "D:\LANFlow"
$Tools = "D:\LLSIF-HD-Remaster\tools"
$GoExe = "$Tools\go\bin\go.exe"
$JavaHome = "$Tools\jdk17"
$Javac = "$JavaHome\bin\javac.exe"
$Keytool = "$JavaHome\bin\keytool.exe"
$SdkRoot = "$Tools\android-sdk"
$BuildTools = "$SdkRoot\build-tools\35.0.0"
$AndroidJar = "$SdkRoot\platforms\android-35\android.jar"

$env:JAVA_HOME = $JavaHome
$env:PATH = "$JavaHome\bin;$env:PATH"
$env:GOCACHE = "$Root\.gocache"

Write-Host "[1/3] Syncing shared UI assets..." -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path "$Root\desktop\ui_dist", "$Root\android\app\src\main\assets", "$Root\dist" | Out-Null
if (Test-Path "$Root\android\app\src\main\assets\ui") { Remove-Item -Recurse -Force "$Root\android\app\src\main\assets\ui" }
Copy-Item "$Root\ui\*" "$Root\desktop\ui_dist\" -Force
Copy-Item "$Root\ui\*" "$Root\android\app\src\main\assets\" -Force

Write-Host "[2/3] Building Desktop (Windows + Linux)..." -ForegroundColor Cyan
Push-Location "$Root\desktop"
$env:CGO_ENABLED = "0"
$env:GOOS = "windows"; $env:GOARCH = "amd64"
& $GoExe build -ldflags="-s -w -H=windowsgui" -o "$Root\dist\LANFlow-windows.exe" .
if ($LASTEXITCODE -ne 0) { throw "Windows build failed" }

$env:GOOS = "linux"; $env:GOARCH = "amd64"
& $GoExe build -ldflags="-s -w" -o "$Root\dist\LANFlow-linux" .
if ($LASTEXITCODE -ne 0) { throw "Linux build failed" }
Pop-Location

Write-Host "[3/3] Building Android APK..." -ForegroundColor Cyan
$AndroidRoot = "$Root\android"
$SrcMain = "$AndroidRoot\app\src\main"
$BuildDir = "$AndroidRoot\build"
if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
New-Item -ItemType Directory -Force -Path "$BuildDir\res_compiled", "$BuildDir\gen", "$BuildDir\classes", "$BuildDir\dex" | Out-Null

# Compile resources with aapt2
& "$BuildTools\aapt2.exe" compile --dir "$SrcMain\res" -o "$BuildDir\res_compiled\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

# Link resources + manifest + assets -> base APK + R.java
& "$BuildTools\aapt2.exe" link `
    -I $AndroidJar `
    --manifest "$SrcMain\AndroidManifest.xml" `
    -A "$SrcMain\assets" `
    --java "$BuildDir\gen" `
    -o "$BuildDir\unaligned.apk" `
    "$BuildDir\res_compiled\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# Compile Java sources (target Java 11 bytecode for Android 8-15 compatibility)
$JavaFiles = @(Get-ChildItem -Recurse -Filter "*.java" "$SrcMain\java", "$BuildDir\gen" | Select-Object -ExpandProperty FullName)
& $Javac --release 11 -encoding UTF-8 -classpath $AndroidJar -d "$BuildDir\classes" $JavaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# DEX with d8
$ClassFiles = @(Get-ChildItem -Recurse -Filter "*.class" "$BuildDir\classes" | Select-Object -ExpandProperty FullName)
& "$BuildTools\d8.bat" --min-api 26 --lib $AndroidJar --output "$BuildDir\dex" $ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# Add classes.dex into unaligned.apk
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$BuildDir\unaligned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $dexFiles = Get-ChildItem -Filter "classes*.dex" "$BuildDir\dex"
    foreach ($df in $dexFiles) {
        $entry = $zip.GetEntry($df.Name)
        if ($entry) { $entry.Delete() }
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $df.FullName, $df.Name, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally {
    $zip.Dispose()
}

# Zipalign
& "$BuildTools\zipalign.exe" -f -p 4 "$BuildDir\unaligned.apk" "$BuildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# Persistent signing keystore so future builds upgrade cleanly without uninstalling
$Keystore = "$AndroidRoot\lanflow.keystore"
if (-not (Test-Path $Keystore)) {
    & $Keytool -genkeypair -v -keystore $Keystore -alias lanflow `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass lanflow123 -keypass lanflow123 `
        -dname "CN=LANFlow, OU=Home, O=LANFlow, L=Home, ST=Home, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

# Sign APK (v2 + v3, clean single .apk without .idsig sidecar)
$FinalApk = "$Root\dist\LANFlow-android.apk"
if (Test-Path "$FinalApk.idsig") { Remove-Item -Force "$FinalApk.idsig" }
& "$BuildTools\apksigner.bat" sign `
    --v4-signing-enabled false `
    --ks $Keystore --ks-key-alias lanflow `
    --ks-pass pass:lanflow123 --key-pass pass:lanflow123 `
    --out $FinalApk "$BuildDir\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

# Verify signature
$verifyOut = & "$BuildTools\apksigner.bat" verify --verbose $FinalApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }
$verifyOut | Select-Object -First 6

Write-Host "`nBuild succeeded! Artifacts:" -ForegroundColor Green
Get-ChildItem "$Root\dist" | Select-Object Name, @{N='SizeKB';E={[math]::Round($_.Length/1KB,1)}}
