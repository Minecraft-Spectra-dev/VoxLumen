param(
    [Parameter(Mandatory=$true)][string]$Sdk,
    [Parameter(Mandatory=$true)][string]$VulkanInclude,
    [string]$OutputDirectory=(Join-Path $PSScriptRoot '..\build\generated\ngx')
)
$ErrorActionPreference='Stop'
$Sdk=(Resolve-Path -LiteralPath $Sdk).Path
$VulkanInclude=(Resolve-Path -LiteralPath $VulkanInclude).Path
# The NGX engine version follows the source release, including its prerelease stage.
$metadata=Join-Path $PSScriptRoot '../src/main/resources/fabric.mod.json'
$version=(Get-Content -LiteralPath $metadata -Raw -Encoding utf8 | ConvertFrom-Json).version
if ($version -cnotmatch '^[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)\.[1-9][0-9]*)?$') {
    throw "Invalid source version '$version' in fabric.mod.json."
}
$runtime=Join-Path $Sdk 'lib\Windows_x86_64\rel\nvngx_dlss.dll'
$lib=Join-Path $Sdk 'lib\Windows_x86_64\x64\nvsdk_ngx_s.lib'
if ((Get-FileHash -LiteralPath $runtime).Hash -ne 'D00B5B0AB29C3CA101B70C3A5ECB3A01B7EF33766A3383A28A18623083E6123E' -or
    (Get-FileHash -LiteralPath $lib).Hash -ne '7B9A5239C1145AF5F645AB472AA066F9EA79DB36AC819562312AAE69D65F3765') {
    throw 'Expected NVIDIA DLSS SDK commit 9981c6350dc58c0ce21f024fd65e31e851c31689 for Windows x64.'
}
if (!(Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    $vs=& 'C:\Program Files (x86)\Microsoft Visual Studio\Installer\vswhere.exe' -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    Import-Module (Join-Path $vs 'Common7\Tools\Microsoft.VisualStudio.DevShell.dll')
    Enter-VsDevShell -VsInstallPath $vs -SkipAutomaticLocation -DevCmdArguments '-arch=x64 -host_arch=x64' | Out-Null
}
$out=New-Item -ItemType Directory -Path (Join-Path $OutputDirectory 'voxlumen\win64') -Force
$obj=New-Item -ItemType Directory -Path (Join-Path $OutputDirectory '..\obj') -Force
Push-Location $obj.FullName
try {
    & cl.exe /nologo /std:c++17 /O2 /EHsc /MT /LD /utf-8 /guard:cf "/DVOXLUMEN_VERSION=`"$version`"" "/I$Sdk\include" "/I$VulkanInclude" "/I$env:JAVA_HOME\include" "/I$env:JAVA_HOME\include\win32" (Join-Path $PSScriptRoot 'ngx.cpp') $lib /link /DYNAMICBASE /NXCOMPAT /guard:cf /Brepro "/OUT:$($out.FullName)\voxlumen_ngx.dll" /IMPLIB:voxlumen_ngx.lib advapi32.lib user32.lib shell32.lib ole32.lib version.lib crypt32.lib wintrust.lib
    if($LASTEXITCODE -ne 0){ throw 'NGX bridge build failed' }
    (Get-FileHash -LiteralPath (Join-Path $out.FullName 'voxlumen_ngx.dll')).Hash.ToLowerInvariant() | Set-Content -Encoding ascii -LiteralPath (Join-Path $out.FullName 'bridge.sha256')
    Copy-Item -LiteralPath $runtime -Destination $out.FullName -Force
    Copy-Item -LiteralPath (Join-Path $Sdk 'LICENSE.txt') -Destination (Join-Path $out.FullName 'NVIDIA-RTX-SDK-LICENSE.txt') -Force
    Get-ChildItem -LiteralPath $out.FullName | Select-Object Name,Length
} finally { Pop-Location }
