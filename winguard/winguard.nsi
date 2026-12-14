; LanCast Windows 守护安装包（NSIS）
Unicode true
!include "MUI2.nsh"

!define APPNAME "LanCast Windows 守护"
!define REGKEY  "Software\LanCast\WinGuard"

Name "${APPNAME}"
OutFile "${OUTFILE}"
InstallDir "$PROGRAMFILES64\LanCast"
InstallDirRegKey HKLM "${REGKEY}" "InstallDir"
RequestExecutionLevel admin
SetCompressor /SOLID lzma

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"
!insertmacro MUI_LANGUAGE "English"

Section "LanCast 守护服务（含 Windows Hello 验证）" SecMain
  SetOutPath "$INSTDIR"
  File "..\dist\winguard.exe"
  WriteRegStr HKLM "${REGKEY}" "InstallDir" "$INSTDIR"
  WriteUninstaller "$INSTDIR\uninstall-winguard.exe"

  DetailPrint "正在注册系统服务（LanCastWinGuard）..."
  ExecWait '"$INSTDIR\winguard.exe" --install' $0
  DetailPrint "服务安装返回码：$0"

  ReadEnvStr $1 "PROGRAMDATA"
  CreateDirectory "$SMPROGRAMS\LanCast"
  CreateShortCut "$SMPROGRAMS\LanCast\查看守护日志.lnk" "$WINDIR\notepad.exe" "$1\LanCast\winguard.log"
  CreateShortCut "$SMPROGRAMS\LanCast\卸载守护.lnk" "$INSTDIR\uninstall-winguard.exe"
SectionEnd

Section "Uninstall"
  DetailPrint "正在停止并删除服务..."
  ExecWait '"$INSTDIR\winguard.exe" --uninstall'
  Delete "$INSTDIR\winguard.exe"
  Delete "$INSTDIR\uninstall-winguard.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKLM "${REGKEY}"
  Delete "$SMPROGRAMS\LanCast\查看守护日志.lnk"
  Delete "$SMPROGRAMS\LanCast\卸载守护.lnk"
  RMDir "$SMPROGRAMS\LanCast"
SectionEnd
