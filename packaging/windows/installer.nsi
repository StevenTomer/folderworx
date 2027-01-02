; Installs for everyone on the computer, as the rule for the firewall needs an administrator anyway.
Unicode true
SetCompressor /SOLID lzma
ManifestDPIAware true
!include MUI2.nsh
!include x64.nsh
!include WinVer.nsh
Name "FolderWorX"
OutFile "${OUT}"
InstallDir "$PROGRAMFILES64\FolderWorX"
InstallDirRegKey HKLM "Software\FolderWorX" "Folder"
RequestExecutionLevel admin
BrandingText "FolderWorX ${VERSION}"
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "FolderWorX"
VIAddVersionKey "FileDescription" "FolderWorX Setup"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "GPL-3.0"
!define MUI_ICON "${STAGE}\share\folderworx.ico"
!define MUI_UNICON "${STAGE}\share\folderworx.ico"
!define MUI_FINISHPAGE_RUN "$WINDIR\explorer.exe"
!define MUI_FINISHPAGE_RUN_PARAMETERS "$\"$INSTDIR\FolderWorX.exe$\""
!define MUI_FINISHPAGE_RUN_TEXT "Start FolderWorX"
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"
!define UNINST "Software\Microsoft\Windows\CurrentVersion\Uninstall\FolderWorX"

!macro closed un
Function ${un}mustBeClosed
  again:
  IfFileExists "$INSTDIR\FolderWorX.exe" 0 done
  ClearErrors
  FileOpen $0 "$INSTDIR\FolderWorX.exe" a
  IfErrors 0 free
    IfSilent 0 +2
      Abort
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "FolderWorX is still running. Close it, also in the corner next to the clock, and try again." IDRETRY again
    Abort
  free:
  FileClose $0
  done:
FunctionEnd
!macroend
!insertmacro closed ""
!insertmacro closed "un."

Function .onInit
  ${IfNot} ${RunningX64}
  ${OrIfNot} ${AtLeastWin10}
    MessageBox MB_ICONSTOP "FolderWorX needs 64-bit Windows 10 or 11." /SD IDOK
    Abort
  ${EndIf}
  SetRegView 64
FunctionEnd
Function un.onInit
  SetRegView 64
FunctionEnd

Section
  Call mustBeClosed
  SetShellVarContext all
  ; Only what an earlier version put there.
  RMDir /r "$INSTDIR\app"
  RMDir /r "$INSTDIR\runtime"
  RMDir /r "$INSTDIR\share"
  SetOutPath "$INSTDIR"
  File /r "${STAGE}\*.*"
  WriteUninstaller "$INSTDIR\uninstall.exe"
  SetOutPath "$PROFILE"
  CreateShortCut "$SMPROGRAMS\FolderWorX.lnk" "$INSTDIR\FolderWorX.exe" "" "$INSTDIR\FolderWorX.exe" 0 SW_SHOWNORMAL "" "Find, open and copy files"
  WriteRegStr HKLM "Software\FolderWorX" "Folder" "$INSTDIR"
  WriteRegStr HKLM "${UNINST}" "DisplayName" "FolderWorX"
  WriteRegStr HKLM "${UNINST}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKLM "${UNINST}" "DisplayIcon" "$INSTDIR\FolderWorX.exe"
  WriteRegStr HKLM "${UNINST}" "Publisher" "FolderWorX"
  WriteRegStr HKLM "${UNINST}" "URLInfoAbout" "https://github.com/StevenTomer/folderworx"
  WriteRegStr HKLM "${UNINST}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKLM "${UNINST}" "UninstallString" '"$INSTDIR\uninstall.exe"'
  WriteRegStr HKLM "${UNINST}" "QuietUninstallString" '"$INSTDIR\uninstall.exe" /S'
  WriteRegDWORD HKLM "${UNINST}" "NoModify" 1
  WriteRegDWORD HKLM "${UNINST}" "NoRepair" 1
  WriteRegDWORD HKLM "${UNINST}" "EstimatedSize" ${SIZE}
  ; So that your own devices on the same network can connect. Nothing comes in from the internet.
  nsExec::Exec 'netsh advfirewall firewall delete rule name="FolderWorX"'
  Pop $0
  nsExec::Exec 'netsh advfirewall firewall add rule name="FolderWorX" dir=in action=allow program="$INSTDIR\FolderWorX.exe" remoteip=localsubnet profile=any enable=yes'
  Pop $0
SectionEnd

Section "Uninstall"
  Call un.mustBeClosed
  SetShellVarContext all
  nsExec::Exec 'netsh advfirewall firewall delete rule name="FolderWorX" program="$INSTDIR\FolderWorX.exe"'
  Pop $0
  Delete "$SMPROGRAMS\FolderWorX.lnk"
  RMDir /r "$INSTDIR\app"
  RMDir /r "$INSTDIR\runtime"
  RMDir /r "$INSTDIR\share"
  Delete "$INSTDIR\FolderWorX.exe"
  Delete "$INSTDIR\README.txt"
  Delete "$INSTDIR\uninstall.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKLM "${UNINST}"
  DeleteRegKey HKLM "Software\FolderWorX"
SectionEnd
