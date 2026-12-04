Unicode true
!include "LogicLib.nsh"
!include "x64.nsh"
Name "Sencentra"
Icon "${APP_ICON}"
UninstallIcon "${APP_ICON}"
OutFile "${OUTPUT}"
InstallDir "$LOCALAPPDATA\Programs\Sencentra"
RequestExecutionLevel user
SetCompressor /SOLID lzma
Page instfiles
UninstPage uninstConfirm
UninstPage instfiles

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "Sencentra requires 64-bit Windows."
    Abort
  ${EndIf}
  SetShellVarContext current
  SetRegView 64
  IfFileExists "$INSTDIR\Sencentra.exe" 0 +3
    MessageBox MB_ICONSTOP "Uninstall the existing Sencentra installation first. Your profile is kept."
    Abort
FunctionEnd

Section "Sencentra"
  SetOutPath "$INSTDIR"
  File /r "${BUNDLE}/*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\Sencentra.lnk" "$INSTDIR\Sencentra.exe"
  CreateShortCut "$DESKTOP\Sencentra.lnk" "$INSTDIR\Sencentra.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "DisplayName" "Sencentra"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "DisplayIcon" "$INSTDIR\Sencentra.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "Publisher" "Sencentra"
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "NoModify" 1
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "NoRepair" 1
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  SetRegView 64
  Delete "$SMPROGRAMS\Sencentra.lnk"
  Delete "$DESKTOP\Sencentra.lnk"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra"
  Delete "$INSTDIR\Sencentra.exe"
  Delete "$INSTDIR\Sencentra.jar"
  RMDir /r "$INSTDIR\runtime"
  RMDir /r "$INSTDIR\gtk"
  RMDir /r "$INSTDIR\notices"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
