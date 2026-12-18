# Builds Tortuga-Setup.exe (Windows server) plus Tortuga-Server.apk and Tortuga-Remote.apk at the top of the repo folder.
# Needs: Android Studio's JBR (Java 21, also bundled as the app's runtime), the Android SDK, and Windows' own C# compiler.

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$jbr = 'C:\Program Files\Android\Android Studio\jbr'
$env:JAVA_HOME = $jbr
$build = Join-Path $PSScriptRoot 'build'
$payload = Join-Path $build 'payload'
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'

Write-Host '[1/5] gradle: tests, jars, APKs'
Push-Location $root
& .\gradlew.bat --console=plain -q ':core-sync:test' ':tortuga-server-windows:stage' ':tortuga-server-android:assembleRelease' ':tortuga-client:assembleRelease'
if ($LASTEXITCODE -ne 0) { throw 'gradle failed' }
Pop-Location
Copy-Item "$root\tortuga-server-android\build\outputs\apk\release\tortuga-server-android-release.apk" "$root\Tortuga-Server.apk" -Force
Copy-Item "$root\tortuga-client\build\outputs\apk\release\tortuga-client-release.apk" "$root\Tortuga-Remote.apk" -Force

Write-Host '[2/5] staging payload'
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force $payload | Out-Null
Copy-Item "$root\tortuga-server-windows\build\stage\app" "$payload\app" -Recurse
Copy-Item $jbr "$payload\runtime" -Recurse
Copy-Item "$root\LICENSE" "$payload\LICENSE"

$common = @('/nologo', '/optimize+', '/platform:anycpu', "/win32icon:$PSScriptRoot\tortuga.ico", "/win32manifest:$PSScriptRoot\app.manifest",
  '/r:System.dll', '/r:System.Drawing.dll', '/r:System.Windows.Forms.dll')

Write-Host '[3/5] compiling Tortuga.exe (launcher + watchdog)'
& $csc @common /target:winexe "/out:$payload\Tortuga.exe" "$PSScriptRoot\Launcher.cs"
if ($LASTEXITCODE -ne 0) { throw 'launcher compile failed' }

Write-Host '[4/5] packing payload'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = Join-Path $build 'payload.zip'
[IO.Compression.ZipFile]::CreateFromDirectory($payload, $zip, [IO.Compression.CompressionLevel]::Optimal, $false)

Write-Host '[5/5] compiling Tortuga-Setup.exe'
$out = Join-Path $root 'Tortuga-Setup.exe'
& $csc @common /target:winexe "/out:$out" '/r:System.IO.Compression.dll' '/r:System.IO.Compression.FileSystem.dll' "/resource:$zip,payload.zip" "$PSScriptRoot\Setup.cs"
if ($LASTEXITCODE -ne 0) { throw 'setup compile failed' }
"done: $out ($([math]::Round((Get-Item $out).Length / 1MB, 1)) MB)"
