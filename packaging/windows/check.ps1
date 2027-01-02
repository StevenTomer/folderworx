# Tries the packages in build\packages on this computer: installs, starts, installs again and removes. Only for a throwaway computer.
$ErrorActionPreference = 'Stop'
if (-not $env:CI) { throw 'This installs and removes FolderWorX. Set CI=1 if that is fine.' }
Set-Location "$PSScriptRoot\..\.."
$root = "$pwd"; $home2 = "$env:ProgramFiles\FolderWorX"; $link = "$env:ProgramData\Microsoft\Windows\Start Menu\Programs\FolderWorX.lnk"
$key = 'HKLM:\Software\Microsoft\Windows\CurrentVersion\Uninstall\FolderWorX'
New-Item -ItemType Directory -Force build\shots, build\native\windows-x64 | Out-Null
function Check($what, $ok) { if (-not $ok) { throw "Failed: $what" }; "ok: $what" }
function Shot($name) {
  Add-Type -AssemblyName System.Windows.Forms, System.Drawing
  $b = [Windows.Forms.Screen]::PrimaryScreen.Bounds; $i = New-Object Drawing.Bitmap $b.Width, $b.Height
  [Drawing.Graphics]::FromImage($i).CopyFromScreen(0, 0, 0, 0, $i.Size); $i.Save("$root\build\shots\$name.png")
}
function Try-Start($exe, $name) {
  $p = Start-Process $exe -PassThru
  for ($n = 0; $n -lt 60 -and -not $p.HasExited -and $p.MainWindowHandle -eq 0; $n++) { Start-Sleep 1; $p.Refresh() }
  Start-Sleep 5; Shot $name; $p.Refresh()
  Check "$name runs and has a window: '$($p.MainWindowTitle)'" (-not $p.HasExited -and $p.MainWindowHandle -ne 0) | Out-Host
  $p
}
function Setup { $p = Start-Process (Get-Item build\packages\*-setup.exe).FullName '/S' -PassThru -Wait; $p.ExitCode }
function Rules { @(Get-NetFirewallRule -DisplayName FolderWorX -ErrorAction SilentlyContinue) }

Check 'installs' ((Setup) -eq 0)
Check 'program' (Test-Path "$home2\FolderWorX.exe")
Check 'start menu' (Test-Path $link)
Check 'listed among the programs' ((Get-ItemProperty $key).DisplayVersion -eq ((Get-Content gradle.properties) -match '^folderworx.version=' -replace '.*=')[0])
$r = @(Rules)
"firewall rules: $($r.Count)"
Check 'one firewall rule' ($r.Count -eq 1)
Check 'for this program' (($r | Get-NetFirewallApplicationFilter).Program -eq "$home2\FolderWorX.exe")
Check 'for the own network only' (($r | Get-NetFirewallAddressFilter).RemoteAddress -eq 'LocalSubnet')
$p = Try-Start "$home2\FolderWorX.exe" 'installed'
Check 'does not install over a running one' ((Setup) -ne 0)
Check 'which goes on' (-not $p.HasExited -and (Test-Path "$home2\app\options.txt"))
Stop-Process $p -Force; $p.WaitForExit(); Start-Sleep 2
Set-Content "$home2\app\left-over.jar" x
Check 'installs over itself' ((Setup) -eq 0)
Check 'without leaving old parts' (-not (Test-Path "$home2\app\left-over.jar"))
Check 'still one firewall rule' (@(Rules).Count -eq 1)
Set-Content "$home2\mine.txt" x
Start-Process "$home2\uninstall.exe" '/S' -Wait
for ($n = 0; $n -lt 60 -and (Test-Path "$home2\uninstall.exe"); $n++) { Start-Sleep 1 }
Check 'removes the program' (-not (Test-Path "$home2\FolderWorX.exe") -and -not (Test-Path "$home2\app") -and -not (Test-Path "$home2\runtime"))
Check 'but nothing else' (Test-Path "$home2\mine.txt")
Check 'and its traces' (-not (Test-Path $link) -and -not (Test-Path $key) -and @(Rules).Count -eq 0)
Remove-Item -Recurse $home2

Expand-Archive (Get-Item build\packages\*-x64.zip) build\portable
$dir = (Get-Item build\portable\*).FullName
$p = Try-Start "$dir\FolderWorX.exe" 'portable'
Stop-Process $p -Force; $p.WaitForExit()
Copy-Item "$dir\app\resources\archive.dll" build\native\windows-x64\
