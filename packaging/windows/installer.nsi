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
  StrCpy $INSTDIR "$LOCALAPPDATA\Programs\Sencentra"
  IfFileExists "$INSTDIR\*.*" 0 +3
    MessageBox MB_ICONSTOP "The installation directory already exists. Uninstall Sencentra or inspect the directory first. Your profile is kept."
    Abort
FunctionEnd

Section "Sencentra"
  SetOutPath "$INSTDIR"
  ClearErrors
  File /r "${BUNDLE}/*"
  IfErrors failed
  SetOutPath "$INSTDIR\gtk\bin"
  System::Call 'kernel32::SetEnvironmentVariableW(w "PATH", w "$INSTDIR\gtk\bin;$SYSDIR;$WINDIR") i.r0'
  StrCmp $0 0 failed
  System::Call 'kernel32::SetEnvironmentVariableW(w "GDK_PIXBUF_MODULEDIR", w "$INSTDIR\gtk\lib\gdk-pixbuf-2.0\2.10.0\loaders") i.r0'
  StrCmp $0 0 failed
  System::Call 'kernel32::SetEnvironmentVariableW(w "GDK_PIXBUF_MODULE_FILE", w "$INSTDIR\gtk\loaders.cache") i.r0'
  StrCmp $0 0 failed
  nsExec::ExecToLog /TIMEOUT=120000 '"$INSTDIR\gtk\bin\glib-compile-schemas.exe" --strict "$INSTDIR\gtk\share\glib-2.0\schemas"'
  Pop $0
  StrCmp $0 "0" 0 failed
  IfFileExists "$INSTDIR\gtk\share\glib-2.0\schemas\gschemas.compiled" 0 failed
  nsExec::ExecToLog /TIMEOUT=120000 '"$INSTDIR\gtk\bin\update-mime-database.exe" "$INSTDIR\gtk\share\mime"'
  Pop $0
  StrCmp $0 "0" 0 failed
  IfFileExists "$INSTDIR\gtk\share\mime\mime.cache" 0 failed
  nsExec::ExecToLog /TIMEOUT=120000 '"$INSTDIR\gtk\bin\gdk-pixbuf-query-loaders.exe" --update-cache'
  Pop $0
  StrCmp $0 "0" 0 failed
  IfFileExists "$INSTDIR\gtk\loaders.cache" 0 failed
  Delete "$INSTDIR\gtk\bin\glib-compile-schemas.exe"
  Delete "$INSTDIR\gtk\bin\update-mime-database.exe"
  Delete "$INSTDIR\gtk\bin\gdk-pixbuf-query-loaders.exe"
  SetOutPath "$INSTDIR"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\Sencentra.lnk" "$INSTDIR\Sencentra.exe"
  CreateShortCut "$DESKTOP\Sencentra.lnk" "$INSTDIR\Sencentra.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "DisplayName" "Sencentra"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "DisplayIcon" "$INSTDIR\Sencentra.exe"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "Publisher" "Sencentra"
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "NoModify" 1
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\Sencentra" "NoRepair" 1
  Goto done
failed:
  SetOutPath "$TEMP"
  Delete "$INSTDIR\Sencentra.exe"
  Delete "$INSTDIR\Sencentra.jar"
  RMDir /r "$INSTDIR\runtime"
  RMDir /r "$INSTDIR\gtk"
  RMDir /r "$INSTDIR\notices"
  RMDir "$INSTDIR"
  SetErrorLevel 1
  Abort "GTK setup failed. See the installation details."
done:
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
