Unicode true
!include "LogicLib.nsh"
!include "x64.nsh"
Name "SPARK"
Icon "${APP_ICON}"
UninstallIcon "${APP_ICON}"
OutFile "${OUTPUT}"
InstallDir "$LOCALAPPDATA\Programs\SPARK"
RequestExecutionLevel user
SetCompressor /SOLID lzma
Page instfiles
UninstPage uninstConfirm
UninstPage instfiles

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "SPARK requires 64-bit Windows."
    Abort
  ${EndIf}
  SetShellVarContext current
  SetRegView 64
  IfFileExists "$INSTDIR\SPARK.exe" 0 +3
    MessageBox MB_ICONSTOP "Uninstall the existing SPARK installation first. Your profile is kept."
    Abort
FunctionEnd

Section "SPARK"
  SetOutPath "$INSTDIR"
  File /r "${BUNDLE}/*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\SPARK.lnk" "$INSTDIR\SPARK.exe"
  CreateShortCut "$DESKTOP\SPARK.lnk" "$INSTDIR\SPARK.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK" "DisplayName" "SPARK"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK" "DisplayIcon" "$INSTDIR\SPARK.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK" "Publisher" "SPARK P2P"
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK" "NoModify" 1
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK" "NoRepair" 1
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  SetRegView 64
  Delete "$SMPROGRAMS\SPARK.lnk"
  Delete "$DESKTOP\SPARK.lnk"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SPARK"
  Delete "$INSTDIR\SPARK.exe"
  Delete "$INSTDIR\SPARK.jar"
  RMDir /r "$INSTDIR\runtime"
  RMDir /r "$INSTDIR\gtk"
  RMDir /r "$INSTDIR\notices"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
