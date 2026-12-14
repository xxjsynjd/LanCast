!include "MUI2.nsh"
!include "x64.nsh"
!define APP "LanCast"
Name "LanCast ${VER} · OBS 局域网直推（输出插件）"
OutFile "${OUTFILE}"
InstallDir "$LOCALAPPDATA\LanCast"
InstallDirRegKey HKCU "Software\LanCast" ""
RequestExecutionLevel user
SetCompressor /SOLID lzma

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_LANGUAGE "SimpChinese"

Section "LanCast 插件 (lancast.dll)" SEC1
  SetOutPath "$INSTDIR\obs-plugins\64bit"
  File "${DLL}"
  WriteUninstaller "$INSTDIR\uninst.exe"
  WriteRegStr HKCU "Software\LanCast" "" "$INSTDIR"
  DetailPrint "安装位置：$INSTDIR\obs-plugins\64bit"
SectionEnd

Section "卸载信息" SEC2
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\LanCast" "DisplayName" "LanCast OBS 输出插件"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\LanCast" "UninstallString" "$INSTDIR\uninst.exe"
SectionEnd

Section "Uninstall"
  Delete "$INSTDIR\obs-plugins\64bit\lancast.dll"
  Delete "$INSTDIR\uninst.exe"
  RMDir "$INSTDIR\obs-plugins\64bit"
  RMDir "$INSTDIR"
  DeleteRegKey HKCU "Software\LanCast"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\LanCast"
SectionEnd
