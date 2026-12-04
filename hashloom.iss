; ==============================================================================
; Hashloom Stage 5-3 - Inno Setup Script (hashloom.iss)
; Packages Stage 5-2 standalone Windows app-image into a single setup.exe
;
; Requirements & Exclusions (PRD.md / AC.md):
;   - Single installer executable: setup.exe (DiskSpanning=no)
;   - Default install directory: C:\Program Files\Hashloom (user-changeable)
;   - Per-machine admin install (PrivilegesRequired=admin, no scope prompt)
;   - Start Menu shortcut named "Hashloom" with dedicated hashloom.ico
;   - Standard Windows "Settings >> Apps" uninstall (removes app files &
;     Start Menu shortcut; preserves user original images and
;     %LOCALAPPDATA%\Hashloom personal index/config data)
;   - Exclusions: NO desktop shortcut, NO install scope prompt, NO auto-update
; ==============================================================================

#ifndef AppName
  #define AppName "Hashloom"
#endif

#ifndef AppVersion
  #define AppVersion "1.0.1"
#endif

#ifndef AppPublisher
  #define AppPublisher "Hashloom"
#endif

#ifndef AppExeName
  #define AppExeName "Hashloom.exe"
#endif

#ifndef AppImageDir
  #define AppImageDir "target\app-image\Hashloom"
#endif

#ifndef OutputDir
  #define OutputDir "target\installer"
#endif

[Setup]
; Stable unique GUID identifying Hashloom in Windows Apps & Features
AppId={{8F3B6D2E-4C1A-4E9B-A7D5-2E6F9B1C3A40}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppPublisher}
VersionInfoVersion={#AppVersion}.0
VersionInfoProductName={#AppName}
VersionInfoDescription={#AppName}

; Target Windows 10+ 64-bit; install into 64-bit C:\Program Files\Hashloom
MinVersion=10.0
#if VER >= 0x06030000
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
#else
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
#endif

; Per-machine admin installation; intentionally omit PrivilegesRequiredOverridesAllowed
; so Windows UAC elevates directly without showing an install-scope prompt dialog
PrivilegesRequired=admin

; Default install directory C:\Program Files\Hashloom, user can manually change it
DefaultDirName={commonpf}\{#AppName}
DisableDirPage=no
UsePreviousAppDir=yes

; Automatically create Start Menu shortcut without prompting for a program group
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes

; Standard Windows "Settings >> Apps" uninstall registration
Uninstallable=yes
CreateUninstallRegKey=yes
UninstallDisplayName={#AppName}
UninstallDisplayIcon={app}\icons\hashloom.ico

; Gracefully prompt to close running Hashloom.exe during upgrade/uninstall
CloseApplications=yes
CloseApplicationsFilter=*.exe,*.dll
RestartApplications=no

; Single setup.exe output (no disk spanning)
SourceDir=.
OutputDir={#OutputDir}
OutputBaseFilename=setup
DiskSpanning=no
SetupIconFile={#AppImageDir}\icons\hashloom.ico

; Fast LZMA2 non-solid compression suited for large FP16 ONNX model payloads (~877 MB)
Compression=lzma2/fast
SolidCompression=no

; Modern wizard appearance
WizardStyle=modern
DisableWelcomePage=no
DisableReadyPage=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Files]
; Bundle the complete Stage 5-2 app-image (Hashloom.exe, app/, runtime/, models/, icons/)
; and project/third-party license files into {app}.
; Note: No [UninstallDelete] is declared for %LOCALAPPDATA%\Hashloom or any user folders,
; ensuring uninstall strictly removes only installed program files and never deletes
; user original images or personal SQLite/config data.
Source: "{#AppImageDir}\*"; DestDir: "{app}"; Excludes: "LICENSE.txt,THIRD-PARTY-LICENSES.txt"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "LICENSE.txt"; DestDir: "{app}"; Flags: ignoreversion
Source: "THIRD-PARTY-LICENSES.txt"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
; Automatically create Start Menu shortcut named "Hashloom" with dedicated Icon
; Exclusion enforced: No {autodesktop} / {commondesktop} shortcut is created.
Name: "{commonprograms}\{#AppName}"; Filename: "{app}\{#AppExeName}"; WorkingDir: "{app}"; IconFilename: "{app}\icons\hashloom.ico"; Comment: "Hashloom"

[Run]
; Optional post-install launch as the original non-elevated user so %LOCALAPPDATA%\Hashloom
; resolves to the interactive user's profile rather than an elevated admin profile
Filename: "{app}\{#AppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(AppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent runasoriginaluser
