$ErrorActionPreference = "Stop"
$proj = "C:\Users\mwl07\.gemini\antigravity\scratch\DspWakeBridge"
$sdk = "C:\Users\mwl07\AppData\Local\Android\Sdk"
$jdk = (Get-ChildItem "$sdk\jdk" -Directory | Select-Object -First 1).FullName
$bt = "$sdk\build-tools\35.0.0"
$androidJar = "$sdk\platforms\android-35\android.jar"
$build = "$proj\build"

Remove-Item -Recurse -Force $build -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path "$build\res_flat","$build\gen","$build\obj","$build\dex" | Out-Null

$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$bt;$env:PATH"

& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$build\res_flat\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& "$bt\aapt2.exe" link -o "$build\unaligned.apk" `
    -I $androidJar `
    --manifest "$proj\AndroidManifest.xml" `
    --java "$build\gen" `
    "$build\res_flat\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

$javaFiles = @(Get-ChildItem -Recurse "$proj\src","$build\gen" -Filter *.java | ForEach-Object { $_.FullName })
& "$jdk\bin\javac.exe" -encoding UTF-8 --release 11 -cp $androidJar -d "$build\obj" @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

$classFiles = @(Get-ChildItem -Recurse "$build\obj" -Filter *.class | ForEach-Object { $_.FullName })
& "$bt\d8.bat" --min-api 31 --lib $androidJar --output "$build\dex" @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# Add classes.dex into unaligned.apk
Copy-Item "$build\dex\classes.dex" "$build\classes.dex"
Push-Location $build
& "$jdk\bin\jar.exe" uf unaligned.apk classes.dex
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "jar uf failed" }

& "$bt\zipalign.exe" -f -p 4 "$build\unaligned.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$ks = "$proj\dspwake.keystore"
if (!(Test-Path $ks)) {
    & "$jdk\bin\keytool.exe" -genkeypair -v -keystore $ks -storepass android -keypass android `
        -alias dspwake -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=DspWakeBridge, OU=Local, O=Local, L=CN, S=CN, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias dspwake --out "$build\DspWakeBridge.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& "$bt\apksigner.bat" verify --verbose "$build\DspWakeBridge.apk" | Select-Object -First 8
Get-Item "$build\DspWakeBridge.apk" | Select-Object FullName,Length
