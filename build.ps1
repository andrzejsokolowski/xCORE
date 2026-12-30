param(
    [string]$Game = 'C:\Program Files (x86)\Fractal Softworks\Starsector',
    [string]$Jdk = 'C:\Program Files\Java\jdk-17',
    [switch]$Test,
    [switch]$Package
)
$ErrorActionPreference = 'Stop'
$meta = Get-Content -Raw "$PSScriptRoot\mod_info.json" | ConvertFrom-Json
$core = "$Game\starsector-core\*"
$asm = "$PSScriptRoot\agent\lib\asm-9.1.jar;$PSScriptRoot\agent\lib\asm-tree-9.1.jar"
$work = "$PSScriptRoot\build\$(New-Guid)"
New-Item -ItemType Directory -Path $work | Out-Null

function Build([string]$Part, [string]$Classpath, [string]$Jar, [string]$Manifest) {
    $files = Get-ChildItem "$PSScriptRoot\src\$Part" -Recurse -Filter *.java
    & "$Jdk\bin\javac.exe" --release 17 -encoding UTF-8 -proc:none -classpath $Classpath -d "$work\$Part" $files.FullName
    if ($LASTEXITCODE) { throw "Compilation of $Part failed" }
    $target = Join-Path $PSScriptRoot $Jar
    New-Item -Type Directory -Force (Split-Path $target) | Out-Null
    if ($Manifest) {
        $Manifest | Set-Content -LiteralPath "$work\manifest.txt" -Encoding ascii
        & "$Jdk\bin\jar.exe" --create --file $target --manifest "$work\manifest.txt" -C "$work\$Part" .
    } else { & "$Jdk\bin\jar.exe" --create --file $target -C "$work\$Part" . }
    if ($LASTEXITCODE) { throw "JAR creation of $Part failed" }
}
Build plugin $core $meta.jars[0]
Build agent $core 'agent\xCORE-agent.jar' "Agent-Class: xcore.agent.Agent`nCan-Retransform-Classes: true"
Build patcher $asm 'agent\lib\patcher.jar'

if ($Test -or $Package) {
    $agent = "$PSScriptRoot\agent\xCORE-agent.jar"
    $tests = Get-ChildItem "$PSScriptRoot\tests" -Recurse -Filter *.java
    & "$Jdk\bin\javac.exe" --release 17 -proc:none -encoding UTF-8 -classpath "$agent;$core" -d "$work\tests" $tests.FullName
    if ($LASTEXITCODE) { throw 'Test compilation failed' }
    foreach ($testName in 'TunerTest','NearbySetTest','PatchTest','SharedDataTest') {
        # The game's obfuscated classes only load without bytecode verification, which is how the game starts too.
        & "$Jdk\bin\java.exe" -ea '-XX:+UnlockDiagnosticVMOptions' '-XX:-BytecodeVerificationLocal' '-XX:-BytecodeVerificationRemote' '-Djava.awt.headless=true' "-Djava.library.path=$Game\starsector-core\native\windows" -classpath "$work\tests;$agent;$core" "xcore.agent.$testName" $agent
        if ($LASTEXITCODE) { throw "$testName failed" }
    }
}
if ($Package) {
    # The ZIP carries its complete source, including the build script, as the AGPL requires.
    $stage = "$work\xCORE"
    New-Item -ItemType Directory -Path $stage | Out-Null
    foreach ($name in 'mod_info.json','README.md','LICENSE','NOTICE.md','CONTRIBUTING.md','CONTRIBUTOR-AGREEMENT.md','CONTRIBUTORS.md','build.ps1','docs','src','tests','data','agent','jars') {
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot $name) -Destination $stage -Recurse
    }
    New-Item -Type Directory -Force "$PSScriptRoot\release" | Out-Null
    $zip = "$PSScriptRoot\release\xCORE-$($meta.version).zip"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip }
    [IO.Compression.ZipFile]::CreateFromDirectory($stage, $zip, [IO.Compression.CompressionLevel]::Optimal, $true)
    $archive = [IO.Compression.ZipFile]::OpenRead($zip)
    try {
        foreach ($file in 'mod_info.json','LICENSE','NOTICE.md','data/config/settings.json','agent/xCORE-agent.jar','agent/lib/patcher.jar','agent/lib/asm-9.1.jar','agent/lib/asm-tree-9.1.jar','agent/lib/ASM-LICENSE.txt',$meta.jars[0]) {
            if (!$archive.GetEntry("xCORE/$file")) { throw "Missing $file" }
        }
        $count = $archive.Entries.Count
    } finally { $archive.Dispose() }
    if ($count -ne (Get-ChildItem -LiteralPath $stage -File -Recurse).Count) { throw 'Unexpected package contents' }
    $digest = (Get-FileHash -LiteralPath $zip).Hash.ToLowerInvariant()
    "$digest  $([IO.Path]::GetFileName($zip))`n" | Set-Content -LiteralPath "$zip.sha256" -Encoding ascii -NoNewline
    Write-Output "Verified $count files. SHA-256 $digest"
    Write-Output $zip
}
