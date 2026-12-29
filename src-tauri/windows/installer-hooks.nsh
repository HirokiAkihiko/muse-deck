; Muse Deck NSIS installer hooks.
;
; Upgrading over a running copy used to fail with the raw NSIS dialog
; "Error opening file for writing: ...\Muse Deck\wireproxy.exe
; Abort / Retry / Ignore" because the app (or its wireproxy sidecar,
; or the tray icon keeping the app alive) still held the files open.
; Non-technical users should never have to decode that. These hooks
; close Muse Deck first — politely, then forcibly — but only
; processes whose executable lives inside the install folder, so a
; wireproxy belonging to some other app is never touched. If closing
; still fails, the user gets one plain-language Retry/Cancel prompt
; instead of a file path.
;
; The closing logic is a small PowerShell script written to the
; plugins dir at install time (PowerShell ships with Windows 10/11).
; It reads the candidate install folders from an environment
; variable the hook sets, which avoids quoting paths into the script.
; In the FileWrite lines below, $$ is NSIS escaping for a literal $
; in the PowerShell source.

!macro MUSE_DECK_CLOSE_RUNNING
  DetailPrint "Closing Muse Deck if it is running..."
  InitPluginsDir
  FileOpen $0 "$PLUGINSDIR\close-muse-deck.ps1" w
  FileWrite $0 "$$dirs = @($$env:MUSE_DECK_INSTALL_DIRS -split ';' | Where-Object { $$_ } | ForEach-Object { [IO.Path]::GetFullPath($$_).TrimEnd('\') } | Select-Object -Unique)$\r$\n"
  FileWrite $0 "function Get-Targets {$\r$\n"
  FileWrite $0 "  $$found = @()$\r$\n"
  FileWrite $0 "  foreach ($$proc in Get-CimInstance Win32_Process) {$\r$\n"
  FileWrite $0 "    if (-not $$proc.ExecutablePath) { continue }$\r$\n"
  FileWrite $0 "    if ($$proc.Name -ne 'muse-deck.exe' -and $$proc.Name -ne 'wireproxy.exe' -and $$proc.Name -ne 'xray.exe') { continue }$\r$\n"
  FileWrite $0 "    $$path = [IO.Path]::GetFullPath($$proc.ExecutablePath)$\r$\n"
  FileWrite $0 "    foreach ($$dir in $$dirs) {$\r$\n"
  FileWrite $0 "      if ($$path.StartsWith($$dir + '\', [StringComparison]::OrdinalIgnoreCase)) { $$found += $$proc; break }$\r$\n"
  FileWrite $0 "    }$\r$\n"
  FileWrite $0 "  }$\r$\n"
  FileWrite $0 "  return $$found$\r$\n"
  FileWrite $0 "}$\r$\n"
  FileWrite $0 "function Wait-Gone($$seconds) {$\r$\n"
  FileWrite $0 "  $$deadline = (Get-Date).AddSeconds($$seconds)$\r$\n"
  FileWrite $0 "  while ((Get-Date) -lt $$deadline) {$\r$\n"
  FileWrite $0 "    if (-not (Get-Targets)) { return $$true }$\r$\n"
  FileWrite $0 "    Start-Sleep -Milliseconds 250$\r$\n"
  FileWrite $0 "  }$\r$\n"
  FileWrite $0 "  return (-not (Get-Targets))$\r$\n"
  FileWrite $0 "}$\r$\n"
  FileWrite $0 "try {$\r$\n"
  FileWrite $0 "  $$targets = Get-Targets$\r$\n"
  FileWrite $0 "  if (-not $$targets) { exit 0 }$\r$\n"
  FileWrite $0 "  foreach ($$proc in $$targets) {$\r$\n"
  FileWrite $0 "    if ($$proc.Name -eq 'muse-deck.exe') {$\r$\n"
  FileWrite $0 "      try {$\r$\n"
  FileWrite $0 "        $$p = Get-Process -Id $$proc.ProcessId -ErrorAction Stop$\r$\n"
  FileWrite $0 "        if ($$p.MainWindowHandle -ne 0) { [void]$$p.CloseMainWindow() }$\r$\n"
  FileWrite $0 "      } catch { }$\r$\n"
  FileWrite $0 "    }$\r$\n"
  FileWrite $0 "  }$\r$\n"
  FileWrite $0 "  if (Wait-Gone 10) { exit 0 }$\r$\n"
  ; Force-stop only the sidecars. Force-killing muse-deck.exe
  ; kills WebView2 before it flushes session cookies, and the
  ; next launch asks every account to sign in again (field
  ; report after the 0.5.14 update). If the main app is still
  ; alive here it is hiding in the tray (close-to-tray): fail
  ; the hook so the installer asks the user to exit it properly
  ; instead of destroying the sessions it was updating.
  FileWrite $0 "  foreach ($$proc in Get-Targets) {$\r$\n"
  FileWrite $0 "    if ($$proc.Name -ne 'muse-deck.exe') { Stop-Process -Id $$proc.ProcessId -Force -ErrorAction SilentlyContinue }$\r$\n"
  FileWrite $0 "  }$\r$\n"
  FileWrite $0 "  if (Wait-Gone 5) { exit 0 }$\r$\n"
  FileWrite $0 "  exit 1$\r$\n"
  FileWrite $0 "} catch { exit 1 }$\r$\n"
  FileClose $0
  ; The chosen install folder plus the default per-user location, in
  ; case an older copy is running from the default folder while the
  ; user installs this one somewhere else.
  System::Call 'kernel32::SetEnvironmentVariable(t "MUSE_DECK_INSTALL_DIRS", t "$INSTDIR;$LOCALAPPDATA\Muse Deck")i'
  muse_deck_close_retry:
    nsExec::ExecToStack '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$PLUGINSDIR\close-muse-deck.ps1"'
    Pop $1
    Pop $2
    StrCmp $1 "0" muse_deck_close_done
    IfSilent muse_deck_close_silent
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "Tim Drama Muse masih berjalan (mungkin tersembunyi di tray).$\r$\n$\r$\nKeluar dulu dari ikon tray biar sesi login semua akun tersimpan, lalu klik Retry. Jangan uninstall versi lama." IDRETRY muse_deck_close_retry
    Abort "Setup was cancelled because Muse Deck is still running."
  muse_deck_close_silent:
    DetailPrint "Muse Deck is still running and could not be closed."
    Abort "Muse Deck is still running. Close Muse Deck, then run setup again."
  muse_deck_close_done:
!macroend

!macro NSIS_HOOK_PREINSTALL
  !insertmacro MUSE_DECK_CLOSE_RUNNING
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  !insertmacro MUSE_DECK_CLOSE_RUNNING
!macroend
