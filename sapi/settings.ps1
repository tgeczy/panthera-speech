param([switch]$RegisterVoices,[switch]$RegisterServer,[switch]$UnregisterVoices,[string]$GenerationList,[string]$DataRoot,
      [switch]$MigrateData,[string]$MigrateFrom,[switch]$ShowMigrationPlan,[string]$MirrorSettings)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$stage = Split-Path -Parent $MyInvocation.MyCommand.Path
$settingsScript = $PSCommandPath
$clsid = '{C1F7FC55-3512-4F5D-A6EB-F53220BE4693}'
$Generations = @($GenerationList -split ',' | Where-Object { $_ })

# Where the MacinTalk data lives.  In order: the folder the user chose
# (remembered in HKCU, and passed explicitly through the elevated
# re-invocation, whose HKCU may not be this user's); the folder set for the
# *machine* (HKLM, which is the only one of the two a service account can
# read); NVDA's own shared macintalk folder, so an NVDA user registers SAPI
# voices from the data they already extracted rather than extracting
# everything twice; and a standalone default under %ProgramData%, falling
# back to the per-user folder earlier versions used.
#
# Explicit choices outrank defaults and this user outranks the machine --
# the same ranking `pantheratrees.sapi_roots` encodes on the NVDA side, and
# the two have to agree or a person's data is found by one and not the other.
$dataPrefKey = 'HKCU:\Software\Panthera SAPI'
$machinePrefPath = 'Software\Panthera SAPI'
#: Which hive the machine-wide key is opened from; the settings test points
#: it at HKCU so the elevated path can be exercised without touching HKLM.
$machineHive = 'LocalMachine'

#: %ProgramData%, named rather than hard-coded because a Windows install is
#: not obliged to put it on C:.
# **One name, `macintalk`, everywhere.**
#
# The `-data` suffix distinguished the standalone folder from NVDA's, and
# there was never anything to distinguish: the per-user folder and the one
# inside NVDA's configuration directory are different paths already.  All the
# suffix bought was a second name to learn and a near miss to trip over --
# which it duly did, twice in one night.  Folders already called
# `macintalk-data` keep working and are searched first-class; only what a
# fresh install *creates* changes.
function Get-CommonRoot {
    $common = if ($env:ProgramData) { $env:ProgramData } else { $env:ALLUSERSPROFILE }
    if ($common) { Join-Path $common 'macintalk' } else { $null }
}
function Get-CommonRootLegacy {
    $common = if ($env:ProgramData) { $env:ProgramData } else { $env:ALLUSERSPROFILE }
    if ($common) { Join-Path $common 'macintalk-data' } else { $null }
}

# The machine-wide DataPath, read from and written to **both registry views**.
#
# `HKLM\Software` is redirected under WOW64 and `HKCU\Software` is not, so
# this is a trap that arrives with the machine-wide key and did not exist
# before it: a 64-bit PowerShell writing through `Set-ItemProperty` lands in
# the 64-bit view alone, where 32-bit NVDA and the 32-bit engine DLL -- both
# of which read `Wow6432Node` -- will never see it.  The whole feature would
# ship dead and every test would still pass.  `Add-VoiceTokens` already
# writes tokens through both views for exactly this reason; this is the same
# dance for the same reason.
function Get-MachineDataPath {
    foreach ($view in 'Registry64','Registry32') {
        try {
            $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine',$view)
            $key = $base.OpenSubKey($machinePrefPath)
            if ($key) {
                $value = $key.GetValue('DataPath'); $key.Dispose(); $base.Dispose()
                if ($value) { return [string]$value }
            } else { $base.Dispose() }
        } catch {}
    }
    return $null
}
function Set-MachineDataPath([string]$path) {
    foreach ($view in 'Registry32','Registry64') {
        $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine',$view)
        $key = $base.CreateSubKey($machinePrefPath)
        $key.SetValue('DataPath',$path,'String')
        $key.Dispose(); $base.Dispose()
    }
}

#: The settings the engine DLL reads and the type it reads each as, in one
#: place so the file writer below cannot drift from the checkboxes above it.
#: The DLL's lookup is typed -- setting_dword or setting_string -- and a
#: value of the other type is passed over wherever it sits, so nothing here
#: moves or mirrors one.  Tool state -- which generations were declined,
#: whether the migration was declined, the data folder -- is deliberately not
#: here: it is this person's business, means nothing to another account,
#: and stays in HKCU.
$SettingKinds = [ordered]@{ AcceptCommands = 'DWord'; Phrasing = 'String'; ExpandAbbreviations = 'DWord'
                            RateBoost = 'DWord'; Inflection = 'DWord'; NumberStyle = 'String'; Diagnostics = 'DWord' }
$SettingNames = @($SettingKinds.Keys)

# **The engine's settings live in two files now, and the registry is what
# they fall back to.**
#
# The DLL reads, one typed value at a time: this user's file, the machine's,
# HKCU, HKLM, then its default.  This user's file is under %APPDATA%, where
# a choice belongs to the person who made it.  The machine's is under
# %ProgramData%, which every account can read and -- once the installer or
# an elevated trip has granted it -- any standard account can write, so the
# copy the Windows sign-in screen speaks with is the one its owner saved
# last, not whatever an elevated trip mirrored months ago.  Every save
# writes both; the elevated `-MirrorSettings` trip stays for the machine
# that was upgraded from a build whose installer never created the folder.
#
# Flat TOML, so the DLL's reader fits in one file and the writer fits here:
# `Name = 1`, `Name = "word"`, `# comments`; a number is what the DLL reads
# as a DWORD and a quoted word is what it reads as a string, and the split
# is made by the value's type on this side exactly as it was for the
# registry.  Keys are the registry's own names, so nothing maps them.
#
# The two paths honour the same environment overrides the DLL does, so a
# test can point both at scratch files; the settings test sets the
# variables directly.
function Get-SettingsFilePath([string]$override, [string]$base) {
    if ($override) { return $override }
    if ($base) { return (Join-Path $base 'Panthera SAPI\settings.toml') }
    return $null
}
$userSettingsFile = Get-SettingsFilePath $env:PANTHERA_SAPI_SETTINGS_USER $env:APPDATA
$machineSettingsFile = Get-SettingsFilePath $env:PANTHERA_SAPI_SETTINGS_MACHINE $(if ($env:ProgramData) { $env:ProgramData } else { $env:ALLUSERSPROFILE })

# The lines of one file, or $null when it is there and cannot be read.
#
# **Shared with anyone, and tried more than once** (panthera-speech#58).  The
# plain read refuses a file some other program has open for writing, however
# freely that program shares it -- an editor, a sync or backup tool -- and a
# failed read used to count as an empty file: the next save then wrote back
# the one setting it was changing and nothing else.  The replace that follows
# a read does not mind such a program at all, so the loss was certain, not a
# matter of timing.  Asking to share with readers, writers and a rename is
# what lets the read through; a file that still cannot be read answers $null,
# and nothing is written over it.
function Read-SettingsLines([string]$path) {
    for ($try = 0; $try -lt 4; $try++) {
        if ($try) { Start-Sleep -Milliseconds 40 }
        $stream = $null
        try {
            $stream = New-Object IO.FileStream($path,[IO.FileMode]::Open,[IO.FileAccess]::Read,
                                               ([IO.FileShare]'ReadWrite,Delete'))
            $reader = New-Object IO.StreamReader($stream,[Text.Encoding]::UTF8)
            $lines = New-Object Collections.ArrayList
            while ($null -ne ($line = $reader.ReadLine())) { [void]$lines.Add($line) }
            return ,$lines
        } catch [IO.FileNotFoundException] { return ,(New-Object Collections.ArrayList)
        } catch [IO.DirectoryNotFoundException] { return ,(New-Object Collections.ArrayList)
        } catch { } finally { if ($stream) { $stream.Dispose() } }
    }
    return $null
}
# One file as a list of @{Name;Value} in the file's own order, a Value being
# [int] or [string].  A line that does not parse is left out, which is the
# DLL's rule too: a hand edit that breaks one line cannot take a setting
# with it.  `true`/`false` read as 1/0 as a courtesy; nothing here writes them.
# $null, and not an empty list, for a file that is there and cannot be read:
# whoever means to write it back must not.
function Read-SettingsFile([string]$path) {
    $table = New-Object Collections.ArrayList
    if (!$path -or !(Test-Path -LiteralPath $path)) { return ,$table }
    $lines = Read-SettingsLines $path
    if ($null -eq $lines) { return $null }
    foreach ($raw in $lines) {
        $line = $raw.Trim()
        if (!$line -or $line[0] -eq '#') { continue }
        $eq = $line.IndexOf('=')
        if ($eq -lt 0) { continue }
        $name = $line.Substring(0,$eq).Trim()
        $rest = $line.Substring($eq+1).Trim()
        if ($name -notmatch '^[A-Za-z0-9_-]+$' -or !$rest) { continue }
        if ($rest[0] -eq '"') {
            $text = New-Object Text.StringBuilder; $closed = $false; $i = 1
            while ($i -lt $rest.Length) {
                $c = $rest[$i]
                if ($c -eq '\' -and $i + 1 -lt $rest.Length) { [void]$text.Append($rest[$i+1]); $i += 2; continue }
                if ($c -eq '"') { $closed = $true; break }
                [void]$text.Append($c); $i++
            }
            if (!$closed) { continue }
            $value = $text.ToString()
            if ($value.Length -gt 63) { $value = $value.Substring(0,63) }
            [void]$table.Add(@{ Name = $name; Value = [string]$value })
        } else {
            $hash = $rest.IndexOf('#')
            if ($hash -ge 0) { $rest = $rest.Substring(0,$hash).Trim() }
            if ($rest -eq 'true') { [void]$table.Add(@{ Name = $name; Value = [int]1 }) }
            elseif ($rest -eq 'false') { [void]$table.Add(@{ Name = $name; Value = [int]0 }) }
            elseif ($rest -match '^[+-]?\d{1,10}$') {
                $n = [long]$rest
                if ($n -ge -2147483648 -and $n -le 2147483647) { [void]$table.Add(@{ Name = $name; Value = [int]$n }) }
            }
        }
    }
    return ,$table
}
# Whole, then swapped in over the old one, because the engine may be reading
# it in another process at that very moment.  -> $true when it is on disk.
function Write-SettingsFile([string]$path, $table) {
    if (!$path) { return $false }
    $text = New-Object Text.StringBuilder
    [void]$text.Append("# Panthera SAPI settings.  Written by the settings program; safe to edit by hand.`r`n")
    [void]$text.Append("# Numbers stay numbers and words stay in quotes; a line that does not parse is ignored.`r`n")
    foreach ($entry in $table) {
        $shown = if ($entry.Value -is [string]) { '"' + ($entry.Value -replace '(["\\])','\$1') + '"' }
                 else { [string][int]$entry.Value }
        [void]$text.Append(('{0} = {1}' -f $entry.Name,$shown)).Append("`r`n")
    }
    try {
        $folder = Split-Path -Parent $path
        if ($folder -and !(Test-Path -LiteralPath $folder)) { New-Item -ItemType Directory -Path $folder -Force | Out-Null }
        $tmp = $path + '.tmp'
        [IO.File]::WriteAllText($tmp,$text.ToString(),(New-Object Text.UTF8Encoding($false)))
        # [NullString] and not $null: PowerShell hands a [string] parameter
        # "" for $null, and an empty backup name is "not of a legal form".
        if (Test-Path -LiteralPath $path) { [IO.File]::Replace($tmp,$path,[NullString]::Value) }
        else { [IO.File]::Move($tmp,$path) }
        return $true
    } catch {
        Remove-Item -LiteralPath ($path + '.tmp') -Force -ErrorAction SilentlyContinue
        return $false
    }
}
# $table with $name set to $value: in place where the name already stands,
# any repeat of it dropped, at the end when it is new.
function Set-TableValue($table, [string]$name, $value) {
    $kept = New-Object Collections.ArrayList; $placed = $false
    foreach ($entry in $table) {
        if ($entry.Name -eq $name) {
            if (!$placed) { [void]$kept.Add(@{ Name = $name; Value = $value }); $placed = $true }
        } else { [void]$kept.Add($entry) }
    }
    if (!$placed) { [void]$kept.Add(@{ Name = $name; Value = $value }) }
    return ,$kept
}
# One key in one file, everything else in it left as it was.
function Set-SettingsFileValue([string]$path, [string]$name, $value) {
    if (!$path) { return $false }
    $table = Read-SettingsFile $path
    if ($null -eq $table) { return $false }          # unreadable: see Read-SettingsLines
    return (Write-SettingsFile $path (Set-TableValue $table $name $value))
}
# The last line naming $name in $path when it is of $kind ('DWord' or
# 'String', or $null for either), else $null -- the DLL's typed lookup.
function Get-SettingsFileValue([string]$path, [string]$name, [string]$kind) {
    $found = $null
    foreach ($entry in (Read-SettingsFile $path)) {
        if ($entry.Name -ne $name) { continue }
        $isString = $entry.Value -is [string]
        if ($kind -eq 'String' -and !$isString) { continue }
        if ($kind -eq 'DWord' -and $isString) { continue }
        $found = $entry.Value
    }
    return $found
}

# The machine-wide folder, writable by every standard account.  Done on the
# elevated trips this tool already makes, which is what repairs a machine
# upgraded from a build whose installer never created the folder; a fresh
# install grants the same from installer.iss.  Users get modify and not full
# control: the file is what SYSTEM reads at the sign-in screen, and its
# permissions are not something a standard account should be able to change.
function Grant-SettingsFolder {
    if (!$machineSettingsFile) { return }
    $folder = Split-Path -Parent $machineSettingsFile
    try {
        if (!(Test-Path -LiteralPath $folder)) { New-Item -ItemType Directory -Path $folder -Force | Out-Null }
        & "$env:SystemRoot\System32\icacls.exe" $folder /grant '*S-1-5-32-545:(OI)(CI)M' /Q | Out-Null
    } catch {}
}
# This person's settings, arrived as an argument, into the machine's file --
# and whatever HKLM still held from before the files, seeded into it first
# and then removed, so a deleted file means the defaults rather than a mirror
# from months ago coming back.  The values travel as an argument rather than
# being re-read on the other side: the elevated process's own files belong
# to whichever account answered the prompt, which need not be this one.
# Same reason -DataRoot has always been passed rather than resolved twice.
function Set-MachineSettings([string]$pairs) {
    if (!$machineSettingsFile) { return }
    $table = Read-SettingsFile $machineSettingsFile
    if ($null -eq $table) { return }                 # unreadable: see Read-SettingsLines
    $present = @{}; foreach ($entry in $table) { $present[$entry.Name] = $true }
    foreach ($view in 'Registry64','Registry32') {
        try {
            $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey($machineHive,$view)
            $key = $base.OpenSubKey($machinePrefPath)
            if ($key) {
                foreach ($name in $SettingNames) {
                    if ($present[$name] -or $name -notin $key.GetValueNames()) { continue }
                    if ($key.GetValueKind($name).ToString() -ne $SettingKinds[$name]) { continue }
                    $value = if ($SettingKinds[$name] -eq 'DWord') { [int]$key.GetValue($name) } else { [string]$key.GetValue($name) }
                    [void]$table.Add(@{ Name = $name; Value = $value }); $present[$name] = $true
                }
                $key.Dispose()
            }
            $base.Dispose()
        } catch {}
    }
    foreach ($pair in @($pairs -split ';' | Where-Object { $_ })) {
        $name,$value = $pair -split '=',2
        if ($name -notin $SettingNames) { continue }
        if ($SettingKinds[$name] -eq 'DWord') {
            if ($value -notmatch '^\d{1,9}$') { continue }
            $typed = [int]$value
        } else { $typed = [string]$value }
        $table = Set-TableValue $table $name $typed
    }
    if (!(Write-SettingsFile $machineSettingsFile $table)) { return }
    foreach ($view in 'Registry32','Registry64') {
        try {
            $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey($machineHive,$view)
            $key = $base.OpenSubKey($machinePrefPath,$true)
            if ($key) { foreach ($name in $SettingNames) { $key.DeleteValue($name,$false) }; $key.Dispose() }
            $base.Dispose()
        } catch {}
    }
}

# Does anything under this root look like speech data?
#
# Generation-agnostic on purpose: it runs before $GenerationTable exists, and
# what it is really asking is "would anything here ever speak".
function Test-AnyVoicesUnder([string]$root) {
    if (!$root -or !(Test-Path -LiteralPath $root)) { return $false }
    $glob = Join-Path $root '*\Speech\Voices\*.SpeechVoice'
    return @(Get-ChildItem -Path $glob -Directory -ErrorAction SilentlyContinue).Count -gt 0
}

# --- the elevated trip ---------------------------------------------------
# One argument for a Windows command line, quoted by the rules the program at
# the other end parses it with (panthera-speech#35).  A backslash is literal
# except in front of a quote, so "E:\" -- the drive root a folder picker
# returns -- escaped its own closing quote: the elevated script was handed
# `DataRoot = E:" -MirrorSettings ...`, found no voices there, removed every
# token, registered none and said it had worked.  Backslashes in front of a
# quote, and at the very end, are doubled; a quote inside is escaped.
function ConvertTo-Argument([string]$Value) {
    $Value = [regex]::Replace($Value, '(\\*)"', '$1$1\"')
    $Value = [regex]::Replace($Value, '(\\+)$', '$1$1')
    '"' + $Value + '"'
}

# -> the command line for an elevated run of this script.  `Rest` is what
# follows `-File <script>`; values in it go through ConvertTo-Argument.
function Format-ElevatedArguments([string]$Script, [string[]]$Rest) {
    '-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -STA -File ' +
        (ConvertTo-Argument $Script) + ' ' + ($Rest -join ' ')
}

# -> the elevated run's exit code, or $null when it never ran
# (panthera-speech#36).  **Saying No at the UAC prompt is not a success.**
# `-Verb RunAs` reports it as a non-terminating error and no process, and
# `$null.ExitCode` is falsy -- so Unregister said the voices were gone and
# marked them declined for good, and Data location said they were registered
# from a folder the tokens did not name.  Every caller decides what "it did
# not run" means for it; none may read it as 0.
function Invoke-Elevated([string]$Arguments) {
    try {
        $process = Start-Process powershell.exe -Verb RunAs -Wait -PassThru -ArgumentList $Arguments -ErrorAction Stop
    } catch {
        return $null
    }
    if (!$process) { return $null }
    $process.ExitCode
}

# -> $true on ARM64 Windows, whatever this PowerShell is emulating.  The
# system's own PROCESSOR_ARCHITECTURE, which emulation does not rewrite.
function Test-Arm64 {
    try {
        (Get-ItemProperty -LiteralPath 'HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager\Environment' `
                          -Name PROCESSOR_ARCHITECTURE -ErrorAction Stop).PROCESSOR_ARCHITECTURE -eq 'ARM64'
    } catch { $false }
}

# -> one @{ Exe; Dll; Required } per engine DLL this machine registers, in
# order (panthera-speech#37).  On 64-bit Windows: the x86 DLL through
# SysWOW64's regsvr32 and the x64 one through the native one -- Sysnative
# from a 32-bit PowerShell, where System32 is redirected to SysWOW64.  On
# 32-bit Windows there is no SysWOW64 and no x64 DLL, so the x86 DLL goes
# through System32.  Calling SysWOW64 there threw, the script carried on, and
# every voice was listed in every program and failed to create.
#
# **Only the DLLs that are installed.**  The installer decides that by its
# own rule, not by the OS's bitness: ARM64 Windows 10 installs in 32-bit mode
# and gets no x64 DLL, and registering one that is not there failed every
# registration on it.  And on ARM64 the x64 DLL is not Required: whether the
# native ARM64 regsvr32 can register an x64 DLL is not known, and before #37
# its failure was never seen at all -- so there it is tried, and a failure is
# said, not fatal.  The x86 DLL, which every machine has, is always Required.
function Get-ComServers([bool]$Os64 = [Environment]::Is64BitOperatingSystem,
                        [bool]$Process64 = [Environment]::Is64BitProcess,
                        [string]$Root = $env:SystemRoot, [string]$Stage = $stage,
                        [bool]$Arm64 = (Test-Arm64)) {
    $x86 = Join-Path $Stage 'x86\panthera_sapi.dll'
    if (!$Os64) {
        $all = @(@{ Exe = Join-Path $Root 'System32\regsvr32.exe'; Dll = $x86; Required = $true })
    } else {
        $native = if ($Process64) { 'System32' } else { 'Sysnative' }
        $all = @(@{ Exe = Join-Path $Root 'SysWOW64\regsvr32.exe'; Dll = $x86; Required = $true },
                 @{ Exe = Join-Path $Root ($native + '\regsvr32.exe'); Dll = Join-Path $Stage 'x64\panthera_sapi.dll'; Required = !$Arm64 })
    }
    # A Required DLL stays listed even when missing, so a damaged install fails
    # loudly; only an optional one the installer did not put down is left out.
    @($all | Where-Object { $_.Required -or (Test-Path -LiteralPath $_.Dll -PathType Leaf) })
}

# -> regsvr32's exit code, once it has finished (panthera-speech#37).
# regsvr32 is a GUI program, so `& regsvr32.exe` returned at once and
# $LASTEXITCODE stayed empty: a failure was never seen, and at uninstall Inno
# could delete the folder before the unregistration had run.  A regsvr32
# that will not start at all is a failure too.
function Invoke-Regsvr32([string]$Exe, [string]$Dll, [switch]$Unregister) {
    $arguments = '/s ' + $(if ($Unregister) { '/u ' } else { '' }) + (ConvertTo-Argument $Dll)
    try {
        $process = Start-Process -FilePath $Exe -ArgumentList $arguments -Wait -PassThru -WindowStyle Hidden -ErrorAction Stop
    } catch {
        return 2
    }
    if (!$process) { return 2 }
    $process.ExitCode
}

# A message box, behind a name the settings test can replace.
function Show-Message([string]$Text, [string]$Icon = 'None') {
    [Windows.Forms.MessageBox]::Show($form, $Text, 'Panthera SAPI', 'OK', $Icon) | Out-Null
}

# **The places speech data is kept, best first -- and a folder with voices in
# it beats a folder that merely exists.**
#
# Two passes over one list, which is the whole point.  An emptied folder still
# stands: Tomi had NVDA's `macintalk` holding nothing but a README and a
# do-not-ask marker left by a declined prompt, and his real data sitting in
# bare `%APPDATA%\macintalk` -- so a first-match-that-exists search picked the
# empty one, reported no speech data, and told him none had been found in any
# of the usual places while it was sitting in one of them.
#
# So: anything with voices in it, in order of preference; then anything that
# exists at all, so an empty chosen folder is still what the messages name;
# then the default for a machine with nothing yet.
function Resolve-DataRoot {
    if ($DataRoot) { return $DataRoot }
    $candidates = @()
    try {
        $saved = (Get-ItemProperty -Path $dataPrefKey -Name DataPath -ErrorAction Stop).DataPath
        if ($saved) { $candidates += $saved }
    } catch {}
    $machine = Get-MachineDataPath
    if ($machine) { $candidates += $machine }
    if ($env:APPDATA) { $candidates += (Join-Path $env:APPDATA 'nvda\macintalk') }
    #: NVDA's folder name, machine-wide -- `%ProgramData%\macintalk` rather
    #: than `macintalk-data`, which the add-on now looks in as well.
    $commonNvda = Get-CommonRoot
    if ($commonNvda) { $candidates += $commonNvda }
    $perUser = $null
    if ($env:APPDATA) {
        #: Bare `%APPDATA%\macintalk`: no `nvda`, no `-data`.  A real
        #: arrangement, kept beside a SAPI install rather than inside NVDA's
        #: folder, and the one place neither side used to look.
        $perUser = Join-Path $env:APPDATA 'macintalk'
        $candidates += $perUser
        $candidates += (Join-Path $env:APPDATA 'macintalk-data')
    }
    $common = Get-CommonRootLegacy
    if ($common) { $candidates += $common }

    foreach ($c in $candidates) { if (Test-AnyVoicesUnder $c) { return $c } }
    foreach ($c in $candidates) { if (Test-Path -LiteralPath $c) { return $c } }

    # Nothing anywhere, so this is a fresh install choosing where to put
    # things -- and it chooses the *per-user* folder, not %ProgramData%.  A
    # standard user can create a folder there without elevation, which is
    # exactly what makes it the wrong place to extract to: it would inherit
    # `BUILTIN\Users:(CI)(WD,AD,WEA,WA)`, and this host maps and executes the
    # Mach-O in that tree, as SYSTEM, on the sign-in screen.  The machine-wide
    # folder is reached through the migration button instead, which is
    # elevated and locks the ACL on arrival.
    if ($perUser) { return $perUser }
    $fresh = Get-CommonRoot
    if ($fresh) { return $fresh }
    $null
}
$data = Resolve-DataRoot

# One row per generation, in one place, so a generation cannot be present in
# the extractor and missing from the list next to it.  Folder is what
# extract.py writes: the generation key, title-cased -- which is why Snow
# Leopard's folder is 'Snowleopard'.
$GenerationTable = @(
    [pscustomobject]@{ Folder='Tiger';       Label='Tiger';        Item='Tiger - Mac OS X 10.4' }
    [pscustomobject]@{ Folder='Leopard';     Label='Leopard';      Item='Leopard - Mac OS X 10.5' }
    [pscustomobject]@{ Folder='Snowleopard'; Label='Snow Leopard'; Item='Snow Leopard - Mac OS X 10.6' }
    [pscustomobject]@{ Folder='Lion';        Label='Lion';         Item='Lion - Mac OS X 10.7' }
)

# No folders are created here on purpose: the resolved root may be NVDA's
# own macintalk tree, and this tool is a reader of that arrangement, not a
# decorator of it.  The root is created where something is actually written
# -- extraction -- and nowhere else.

function Get-Voices {
    $rows = @()
    foreach ($generation in $GenerationTable) {
        $folder = Join-Path $data "$($generation.Folder)\Speech\Voices"
        if (Test-Path -LiteralPath $folder) {
            Get-ChildItem -LiteralPath $folder -Directory -Filter '*.SpeechVoice' | Sort-Object Name | ForEach-Object {
                $voiceName = $_.Name.Substring(0, $_.Name.Length - '.SpeechVoice'.Length)
                $rows += [pscustomobject]@{ Generation=$generation.Folder; Label=$generation.Label; Voice=$voiceName }
            }
        }
    }
    $rows
}

# --- moving the data somewhere every account can read ---------------------
# The SAPI data moves to %ProgramData%; NVDA's does not.  That looks
# inconsistent and is not: a portable NVDA copy carries its own configuration
# folder with it, so data kept inside that folder travels and data outside it
# is silently lost -- while SAPI has no portable copy to protect and every
# account on the machine needs to read one copy.  The NVDA driver *adds*
# %ProgramData% to the places it looks rather than moving anything.
#
# Exactly one arrangement is moved: the standalone per-user default,
# %APPDATA%\macintalk-data.  A folder somebody chose by hand is their choice
# and stays where they put it, and NVDA's macintalk folder is moved by
# nothing, ever -- taking it out of NVDA's configuration directory is exactly
# what breaks speech on the sign-in screen, where NVDA reads a copy of that
# directory and nothing else.
function Get-ComparablePath([string]$path) {
    if (!$path) { return '' }
    try { return ([System.IO.Path]::GetFullPath($path)).TrimEnd('\').ToLowerInvariant() }
    catch { return $path.TrimEnd('\').ToLowerInvariant() }
}
function Test-SamePath([string]$a, [string]$b) {
    $x = Get-ComparablePath $a
    return ($x -ne '' -and $x -eq (Get-ComparablePath $b))
}

function Get-MigrationPlan {
    $common = Get-CommonRoot
    $plan = [pscustomobject]@{ Action='none'; Reason=''; From=$data; To=$common }
    if (!$common) {
        $plan.Reason = 'this machine has no ProgramData folder'; return $plan
    }
    if ((Test-SamePath $data $common) -or (Test-SamePath $data (Get-CommonRootLegacy))) {
        $plan.Action='done'; $plan.Reason='the data is already in the machine-wide folder'; return $plan
    }
    # **Is there anything to move, before deciding whether we would move it.**
    #
    # This ran last, after the folder had been classified by its path, so an
    # empty NVDA folder -- one holding nothing but the README and do-not-ask
    # marker left behind by a declined prompt -- was told at length why NVDA's
    # data is never moved.  True, and beside the point: there was no data.
    if (!(Test-Path -LiteralPath $data) -or !(@(Get-Voices).Count)) {
        $plan.Reason = if (Test-Path -LiteralPath $data) {
            'there is no speech data in {0}' -f $data
        } else { 'the speech data folder is not there: {0}' -f $data }
        return $plan
    }
    if ($env:APPDATA) {
        if (Test-SamePath $data (Join-Path $env:APPDATA 'nvda\macintalk')) {
            $plan.Action='nvda'
            $plan.Reason='the data belongs to NVDA and moving it would break speech on the sign-in screen'
            return $plan
        }
        # Both per-user spellings are movable: `macintalk-data`, which the
        # installer picks, and bare `macintalk`, which people keep beside a
        # SAPI install.  Neither is NVDA's and neither is a folder somebody
        # browsed to -- a folder they browsed to stays where they put it.
        $perUserRoots = @((Join-Path $env:APPDATA 'macintalk-data'),
                          (Join-Path $env:APPDATA 'macintalk'))
        if (!(@($perUserRoots | Where-Object { Test-SamePath $data $_ }).Count)) {
            $plan.Action='chosen'; $plan.Reason='this folder was chosen deliberately'; return $plan
        }
    } else {
        $plan.Action='chosen'; $plan.Reason='this folder was chosen deliberately'; return $plan
    }
    if (!(Test-Path -LiteralPath $data) -or !(@(Get-Voices).Count)) {
        $plan.Reason='there is no voice data to move'; return $plan
    }
    $plan.Action='migrate'; $plan.Reason='the data is in a folder only this account can read'
    $plan
}

function Remove-VoiceTokens([string[]]$SelectedGenerations) {
    foreach ($hive in 'CurrentUser','LocalMachine') {
        foreach ($view in 'Registry32','Registry64') {
            $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey($hive,$view)
            $root = $base.CreateSubKey('Software\Microsoft\Speech\Voices\Tokens')
            @($root.GetSubKeyNames()) | Where-Object {
                $name=$_
                @($SelectedGenerations | Where-Object { $name -like "Panthera_$($_)_*" }).Count -gt 0
            } | ForEach-Object { $root.DeleteSubKeyTree($_,$false) }
            $root.Dispose(); $base.Dispose()
        }
    }
}

function Add-VoiceTokens([string[]]$SelectedGenerations) {
    Remove-VoiceTokens $SelectedGenerations
    $voices = @(Get-Voices | Where-Object { $_.Generation -in $SelectedGenerations })
    foreach ($view in 'Registry32','Registry64') {
        $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine',$view)
        $root = $base.CreateSubKey('Software\Microsoft\Speech\Voices\Tokens')
        foreach ($voice in $voices) {
            $name = 'Panthera_{0}_{1}' -f $voice.Generation,($voice.Voice -replace ' ','_')
            # Some SAPI clients key their voice list by Attributes\Name (or by
            # the convenient VoiceName value) instead of by the token ID.  A
            # bare "Alex" therefore made Tiger, Leopard, Snow Leopard and Lion
            # look like one voice even though their token keys were distinct.
            # Keep the engine's bundle name separately and make every value an
            # application might use as an identity generation-qualified.
            $displayName = '{0} ({1})' -f $voice.Voice,$voice.Label
            $key = $root.CreateSubKey($name)
            $key.SetValue('',$displayName)
            $key.SetValue('CLSID',$clsid); $key.SetValue('VoiceName',$displayName)
            $key.SetValue('EngineVoiceName',$voice.Voice)
            $key.SetValue('Generation',$voice.Generation); $key.SetValue('DataPath',$data)
            $attributes = $key.CreateSubKey('Attributes')
            $attributes.SetValue('Name',$displayName); $attributes.SetValue('Vendor','Panthera Speech')
            $attributes.SetValue('Version',$voice.Label)
            $attributes.SetValue('Language','409'); $attributes.SetValue('Gender','Neutral')
            $attributes.Dispose(); $key.Dispose()
        }
        $root.Dispose(); $base.Dispose()
    }
    $voices.Count
}

# The DataPath one registered Panthera token carries, or $null.  They all
# carry the same one, written at registration, so the first is the answer.
function Get-TokenDataPath {
    foreach ($view in 'Registry32','Registry64') {
        try {
            $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine',$view)
            $root = $base.OpenSubKey('Software\Microsoft\Speech\Voices\Tokens')
            if ($root) {
                foreach ($name in @($root.GetSubKeyNames())) {
                    if ($name -notlike 'Panthera_*') { continue }
                    $key = $root.OpenSubKey($name)
                    if ($key) {
                        $value = $key.GetValue('DataPath'); $key.Dispose()
                        if ($value) {
                            $root.Dispose(); $base.Dispose(); return [string]$value
                        }
                    }
                }
                $root.Dispose()
            }
            $base.Dispose()
        } catch {}
    }
    return $null
}

function Test-AnyPantheraTokens {
    foreach ($view in 'Registry32','Registry64') {
        $base=[Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine',$view)
        $root=$base.OpenSubKey('Software\Microsoft\Speech\Voices\Tokens')
        if ($root -and @($root.GetSubKeyNames() | Where-Object { $_ -like 'Panthera_*' }).Count) {
            $root.Dispose();$base.Dispose();return $true
        }
        if($root){$root.Dispose()};$base.Dispose()
    }
    return $false
}

if ($ShowMigrationPlan) {
    # What the migration offer would decide, without deciding it.  The move
    # itself needs elevation, a machine with data on it and a registry to
    # write; the classification needs none of those, so it is the part a test
    # can hold still.  Pass -DataRoot to pin the resolved root.
    $plan = Get-MigrationPlan
    Write-Output ('plan: {0}' -f $plan.Action)
    Write-Output ('from: {0}' -f $plan.From)
    Write-Output ('to: {0}' -f $plan.To)
    Write-Output ('reason: {0}' -f $plan.Reason)
    exit 0
}

if ($MigrateData) {
    # Elevated, and told both ends explicitly: -MigrateFrom is the folder
    # being emptied and -DataRoot is where it lands, which also makes $data
    # the destination so Add-VoiceTokens registers against the new root
    # unchanged.  Neither may be read from this process's own HKCU or
    # %APPDATA%, which belong to whichever account answered the elevation
    # prompt and need not be the account whose data this is.
    if (!$MigrateFrom -or !$DataRoot) { Write-Error 'Both -MigrateFrom and -DataRoot are required.'; exit 2 }
    if (!(Test-Path -LiteralPath $MigrateFrom)) { Write-Error 'The folder to move is not there.'; exit 3 }
    try {
        New-Item -ItemType Directory -Force -Path $DataRoot -ErrorAction Stop | Out-Null
        # One generation at a time rather than the folder whole, so a run
        # that stopped halfway -- a locked voice bank, a full disk -- is
        # finished by running it again instead of refused.
        #
        # **And only the generations that are ours.**  The shared macintalk
        # folder holds outSPOKEN's engines beside these, under `outspoken`,
        # and a mover that swept every child along would relocate another
        # add-on's data to a place its released versions do not look --
        # voices registered, listed, and silent, in somebody else's product.
        # So the loop takes Tiger, Leopard, Snowleopard and Lion by name and
        # leaves everything else standing where its owner put it; outSPOKEN's
        # own tool moves its subtree the same way, the same week.
        $ours = @($GenerationTable.Folder)
        foreach ($child in @(Get-ChildItem -LiteralPath $MigrateFrom -Force)) {
            $mine = $false
            foreach ($name in $ours) {
                if ($child.Name -ieq $name) { $mine = $true; break }
            }
            if (-not $mine) { continue }
            $target = Join-Path $DataRoot $child.Name
            if (Test-Path -LiteralPath $target) { continue }
            Move-Item -LiteralPath $child.FullName -Destination $target -ErrorAction Stop
        }
    } catch {
        # A resident panthera_host.exe holds voice banks open, and on the same
        # volume a move is a rename: it fails whole rather than half-moving.
        Write-Error ('Could not move the speech data: {0}' -f $_.Exception.Message)
        exit 4
    }
    # **Readable by everybody, writable by nobody but an administrator.**
    #
    # A same-volume move carries the source's security descriptor with it, so
    # data moved out of a profile arrives in ProgramData still readable by
    # that one account alone -- machine-wide in name and not in fact, and a
    # single-account machine cannot tell the difference, because SYSTEM reads
    # it either way.
    #
    # `icacls /reset` is the wrong repair.  What ProgramData grants by
    # inheritance is `BUILTIN\Users:(CI)(WD,AD,WEA,WA)`: every standard
    # account may create files and folders anywhere beneath it.  This tree is
    # not documents.  The host *maps and executes* the Mach-O inside it, and
    # NVDA reads this same root as SYSTEM on the sign-in screen -- so a folder
    # any user can write to is a local privilege escalation needing no unsafe
    # parsing at all: plant a generation folder, wait for the lock screen.
    #
    # Inheritance is cut and the three rights granted outright, by SID rather
    # than by name, because `BUILTIN\Users` is localised and this has to hold
    # on a Windows that does not speak English.
    #
    # **On the root alone, then everything under it inherits.**  The grants
    # used to go down the tree with `/T`, and on a FILE that left an empty
    # ACL: `/inheritance:r` took the inherited entries away, and a grant
    # carrying `(OI)(CI)` takes nothing on a file.  Every moved voice bank was
    # then unreadable by everybody -- SYSTEM and the Administrators included
    # -- and the moved voices went silent.  Found in ssi263-speech's port of
    # this move, whose SAPI test spoke from the moved folder; confirmed here
    # with this exact command on a scratch folder.  `/reset` on each child is
    # the right repair BELOW the root: it makes the child inherit the root's
    # three entries and nothing of ProgramData's.
    #
    # Past this line the data has moved, so a failure here is a different
    # failure and has its own exit code: "it did not move" and "it moved but
    # the registry did not follow" need different things said to the person,
    # and telling them nothing changed when 1.6 GB just did is the one answer
    # that sends them looking in the wrong place.
    try {
        & "$env:SystemRoot\System32\icacls.exe" $DataRoot /inheritance:r `
            /grant:r '*S-1-5-18:(OI)(CI)F' `
            /grant:r '*S-1-5-32-544:(OI)(CI)F' `
            /grant:r '*S-1-5-32-545:(OI)(CI)RX' /C /Q | Out-Null
        if ($LASTEXITCODE) { throw "icacls could not set the permissions of $DataRoot" }
        foreach ($child in @(Get-ChildItem -LiteralPath $DataRoot -Force)) {
            & "$env:SystemRoot\System32\icacls.exe" $child.FullName /reset /T /C /Q | Out-Null
        }
        Set-MachineDataPath $DataRoot
        Grant-SettingsFolder
        Set-MachineSettings $MirrorSettings
        # Every registered token carries the old DataPath.  Follow the data,
        # all four lineages, the same way a deliberate folder change does.
        if (Test-AnyPantheraTokens) { Add-VoiceTokens @($GenerationTable.Folder) | Out-Null }
    } catch {
        Write-Error ('The data moved to {0}, but registering it there failed: {1}' -f $DataRoot,$_.Exception.Message)
        exit 5
    }
    if (!(@(Get-ChildItem -LiteralPath $MigrateFrom -Force)).Count) {
        Remove-Item -LiteralPath $MigrateFrom -Force -ErrorAction SilentlyContinue
    }
    exit 0
}

if ($RegisterVoices -or $RegisterServer) {
    # Registering from a folder that is not there removes every selected
    # voice and adds none.  Never on a path that arrived broken (#35).  Inside
    # this block, not beside it: the installer test finds the dispatch as the
    # one top-level `if` that names $RegisterVoices.
    if ($RegisterVoices -and $DataRoot -and !(Test-Path -LiteralPath $DataRoot -PathType Container)) {
        [Console]::Error.WriteLine(('Not registering: the data folder {0} does not exist.' -f $DataRoot))
        exit 3
    }
    $servers = @(Get-ComServers)
    if (!$servers.Count) {
        [Console]::Error.WriteLine('Not registering: no engine DLL beside this script.')
        exit 4
    }
    foreach ($server in $servers) {
        $code = Invoke-Regsvr32 $server.Exe $server.Dll
        if ($code -and $server.Required) { exit $code }
        if ($code) { [Console]::Error.WriteLine(('{0} could not be registered (regsvr32 {1}); carrying on without it.' -f $server.Dll,$code)) }
    }
    # Registration is the elevated trip everybody makes, so it is where the
    # machine-wide folder gets its permissions and its copy of the settings.
    Grant-SettingsFolder
    Set-MachineSettings $MirrorSettings
    # An installer upgrade refreshes COM registration without changing which
    # voices are registered. An empty voice list can be a deliberate choice.
    if ($RegisterVoices) { Add-VoiceTokens $Generations | Out-Null }
    exit 0
}
if ($UnregisterVoices) {
    Remove-VoiceTokens $Generations
    if (!(Test-AnyPantheraTokens)) {
        foreach ($server in @(Get-ComServers)) {
            Invoke-Regsvr32 $server.Exe $server.Dll -Unregister | Out-Null
        }
    }
    exit 0
}

$form = New-Object Windows.Forms.Form
$form.Text = 'Panthera SAPI settings'; $form.Size = New-Object Drawing.Size(720,560)
$form.StartPosition = 'CenterScreen'; $form.AutoScaleMode = 'Dpi'
$label = New-Object Windows.Forms.Label
$label.Text = 'Mac OS X speech voices:'; $label.AutoSize = $true; $label.Location = New-Object Drawing.Point(12,14)
$list = New-Object Windows.Forms.CheckedListBox
$list.Name = 'speechEngineList'; $list.AccessibleName = 'Mac OS X speech engines'
$list.AccessibleDescription = 'Tiger, Leopard, Snow Leopard, and Lion speech data installation status'
$list.CheckOnClick = $true
$list.Location = New-Object Drawing.Point(12,38); $list.Size = New-Object Drawing.Size(680,200)
$status = New-Object Windows.Forms.Label
$status.Name = 'speechDataStatus'; $status.AccessibleName = 'Speech data status'
$status.Location = New-Object Drawing.Point(12,244); $status.Size = New-Object Drawing.Size(680,20)
# A real ProgressBar rather than text alone, because screen readers announce
# progress bar changes on their own -- NVDA's background beeps included --
# and a long extraction with a silent, frozen window is indistinguishable
# from a hang, which is exactly how it was reported.
$progress = New-Object Windows.Forms.ProgressBar
$progress.Name = 'extractionProgress'; $progress.AccessibleName = 'Extraction progress'
$progress.Location = New-Object Drawing.Point(12,266); $progress.Size = New-Object Drawing.Size(680,16)
$progress.Minimum = 0; $progress.Maximum = 100; $progress.Visible = $false

# The two NVDA driver settings SAPI users were living without.  Read by the
# engine DLL on every utterance, replacing the resident host when needed. A
# change takes effect on the next thing spoken, in every SAPI application at
# once.  Commands default OFF for the same reason NVDA's checkbox does: the
# engine really parses [[...]], and measured, [[Main Page]] in a wiki article
# is not mispronounced but *eaten*.
$acceptCommands = New-Object Windows.Forms.CheckBox
$acceptCommands.Text = 'Accept e&mbedded speech commands in text'
$acceptCommands.AccessibleName = 'Accept embedded speech commands in text'
$acceptCommands.Location = New-Object Drawing.Point(12,290); $acceptCommands.AutoSize = $true
$pausesLabel = New-Object Windows.Forms.Label
$pausesLabel.Text = '&Pauses:'; $pausesLabel.AutoSize = $true
$pausesLabel.Location = New-Object Drawing.Point(420,294)
$pauses = New-Object Windows.Forms.ComboBox
$pauses.DropDownStyle = 'DropDownList'; $pauses.AccessibleName = 'Pauses'
# One setting, four generations, and it does not reach all of them: the phrase
# threshold is an engine tunable parameter, and tunable parameters arrived in
# MacinTalk 3.4.  Tiger's engine is 3.3, where measured, all five positions
# render byte-identical audio on every text tried.  It is not hidden, because
# this setting is global here rather than per generation and most people who
# have Tiger have a later one as well -- the Tiger driver in the NVDA add-on,
# which *is* per generation, does not offer it at all.
$pauses.AccessibleDescription =
  'Has no effect on Tiger voices: MacinTalk 3.3 has no tunable parameters.'
$pauses.Location = New-Object Drawing.Point(482,290); $pauses.Size = New-Object Drawing.Size(210,24)
$pausesValues = @('fewest','fewer','more','most','leopard')
foreach ($item in 'Fewest pauses','Fewer pauses','More pauses','Most pauses','Engine default') { [void]$pauses.Items.Add($item) }

# The rest of the NVDA driver's engine settings, ported.  Not ported, with
# reasons: sentence joining and the announcement gap are driver-architecture
# (SAPI applications control their own chunking), and the stress respelling
# assumes NVDA's symbol dictionary already turned ":" into the word "colon",
# which SAPI input never has.
$expandAbbrev = New-Object Windows.Forms.CheckBox
$expandAbbrev.Text = 'E&xpand abbreviations (Dr, kg)'
$expandAbbrev.AccessibleName = 'Expand abbreviations'
$expandAbbrev.Location = New-Object Drawing.Point(12,318); $expandAbbrev.AutoSize = $true
$rateBoost = New-Object Windows.Forms.CheckBox
$rateBoost.Text = 'Rate &boost'
$rateBoost.AccessibleName = 'Rate boost'
$rateBoost.Location = New-Object Drawing.Point(250,318); $rateBoost.AutoSize = $true
$inflLabel = New-Object Windows.Forms.Label
$inflLabel.Text = '&Inflection:'; $inflLabel.AutoSize = $true
$inflLabel.Location = New-Object Drawing.Point(360,320)
$inflection = New-Object Windows.Forms.NumericUpDown
$inflection.Minimum = 0; $inflection.Maximum = 100
$inflection.AccessibleName = 'Inflection'
$inflection.Location = New-Object Drawing.Point(432,318); $inflection.Size = New-Object Drawing.Size(56,24)
$numLabel = New-Object Windows.Forms.Label
$numLabel.Text = 'Long &numbers:'; $numLabel.AutoSize = $true
$numLabel.Location = New-Object Drawing.Point(500,320)
$numberStyle = New-Object Windows.Forms.ComboBox
$numberStyle.DropDownStyle = 'DropDownList'; $numberStyle.AccessibleName = 'Long numbers'
$numberStyle.Location = New-Object Drawing.Point(592,318); $numberStyle.Size = New-Object Drawing.Size(100,24)
$numberValues = @('fix','off','words')
foreach ($item in 'Fixed','Engine','Words') { [void]$numberStyle.Items.Add($item) }

# Diagnostics: off, and off means no file is created at all.  A checkbox
# rather than a registry value because the people most likely to be asked for
# a log are the least likely to want to be talked through regedit.  It offers
# level 1 only -- the measurements, which are what actually settle bugs.
# Level 2 adds the spoken text and stays a deliberate registry edit, because a
# transcript of everything the machine says should take more than one click.
$diagnostics = New-Object Windows.Forms.CheckBox
$diagnostics.Text = 'Write a dia&gnostic log'
$diagnostics.AccessibleName = 'Write a diagnostic log'
$diagnostics.AccessibleDescription = 'Off by default. Records what the engine did, not what was spoken, to a file in the temp folder of whoever is speaking, on every account of this machine and at the sign-in screen. Turn it on only if a bug report asks for it, and off again afterwards.'
$diagnostics.Location = New-Object Drawing.Point(340,362); $diagnostics.AutoSize = $true

# An engine setting goes to the files, this person's and the machine's; the
# machine write fails quietly on a machine no elevated trip has granted the
# folder on yet, and the next such trip carries the value across.  Tool
# state -- the chosen folder, declined generations -- stays in HKCU.
function Save-Setting([string]$name, $value) {
    if ($name -in $SettingNames) {
        Set-SettingsFileValue $userSettingsFile $name $value | Out-Null
        Set-SettingsFileValue $machineSettingsFile $name $value | Out-Null
        return
    }
    # Registry New-Item -Force clears an existing key, including its values.
    if (!(Test-Path -LiteralPath $dataPrefKey)) {
        New-Item -Path $dataPrefKey -Force | Out-Null
    }
    $kind = if ($value -is [string]) { 'String' } else { 'DWord' }
    New-ItemProperty -Path $dataPrefKey -Name $name -Value $value -PropertyType $kind -Force | Out-Null
}
# This person's own choice and nothing inherited: the file for an engine
# setting, HKCU for tool state.
function Load-Setting([string]$name, $default) {
    if ($name -in $SettingNames) {
        $value = Get-SettingsFileValue $userSettingsFile $name $SettingKinds[$name]
        if ($null -ne $value) { return $value } else { return $default }
    }
    try { (Get-ItemProperty -Path $dataPrefKey -Name $name -ErrorAction Stop).$name }
    catch { $default }
}
function Load-EngineSetting([string]$name, $default) {
    # Match the DLL's per-value, typed lookup: this user's file, the
    # machine's, HKCU, HKLM.  Tool state and explicit choices to mirror
    # still use Load-Setting.
    $kind = if ($default -is [string]) { 'String' } else { 'DWord' }
    foreach ($file in $userSettingsFile,$machineSettingsFile) {
        $value = Get-SettingsFileValue $file $name $kind
        if ($null -ne $value) { return $value }
    }
    foreach ($path in $dataPrefKey,('HKLM:\' + $machinePrefPath)) {
        $key = $null
        try {
            $key = Get-Item -LiteralPath $path -ErrorAction Stop
            if ($key.GetValueKind($name).ToString() -eq $kind) {
                return $key.GetValue($name)
            }
        } catch {} finally { if ($key) { $key.Dispose() } }
    }
    return $default
}
# This person's settings, packed for the elevated process to write into the
# machine's file.  Only the ones actually set travel: a value nobody chose
# has no business becoming the default every other account on the machine
# inherits.
function Get-SettingsArgument {
    $pairs = @()
    foreach ($name in $SettingNames) {
        $value = Load-Setting $name $null
        if ($null -ne $value) { $pairs += ('{0}={1}' -f $name,$value) }
    }
    $pairs -join ';'
}
# Once, quietly: the values this person's HKCU held before the files move
# into their file and leave the registry.  Only the engine settings, and
# only ones of the type the DLL reads -- a wrong-typed value was never read
# by anything and is left where it was.  A value the file already has is not
# overridden: the file is what they have been hearing since it appeared.
# The key itself stays; DataPath and the tool's own state live in it, and
# the installer removes it with the product.  HKLM is not touched from here
# -- that needs elevation, and the next elevated trip does it.
#
# Interactive runs only: on the -RegisterVoices and -MigrateData trips, HKCU
# and %APPDATA% belong to whoever answered the elevation prompt.
function Move-SettingsOutOfRegistry {
    if (!$userSettingsFile) { return }
    $key = $null
    try { $key = Get-Item -LiteralPath $dataPrefKey -ErrorAction Stop } catch { return }
    try {
        $held = @($key.GetValueNames())
        $table = Read-SettingsFile $userSettingsFile
        if ($null -eq $table) { return }             # unreadable: the registry keeps them for next time
        $present = @{}; foreach ($entry in $table) { $present[$entry.Name] = $true }
        $moved = @()
        foreach ($name in $SettingNames) {
            if ($name -notin $held) { continue }
            if ($key.GetValueKind($name).ToString() -ne $SettingKinds[$name]) { continue }
            $value = if ($SettingKinds[$name] -eq 'DWord') { [int]$key.GetValue($name) } else { [string]$key.GetValue($name) }
            if (!$present[$name]) { [void]$table.Add(@{ Name = $name; Value = $value }); $present[$name] = $true }
            $moved += $name
        }
    } finally { $key.Dispose() }
    if (!$moved.Count) { return }
    if (!(Write-SettingsFile $userSettingsFile $table)) { return }
    foreach ($name in $moved) { Remove-ItemProperty -Path $dataPrefKey -Name $name -ErrorAction SilentlyContinue }
}
Move-SettingsOutOfRegistry
$acceptCommands.Checked = [bool](Load-EngineSetting 'AcceptCommands' 0)
$pauses.SelectedIndex = [Math]::Max(0, $pausesValues.IndexOf([string](Load-EngineSetting 'Phrasing' 'fewest')))
$expandAbbrev.Checked = [bool](Load-EngineSetting 'ExpandAbbreviations' 1)
$rateBoost.Checked = [bool](Load-EngineSetting 'RateBoost' 0)
$inflection.Value = [Math]::Max(0, [Math]::Min(100, [int](Load-EngineSetting 'Inflection' 50)))
$numberStyle.SelectedIndex = [Math]::Max(0, $numberValues.IndexOf([string](Load-EngineSetting 'NumberStyle' 'fix')))
$diagnostics.Checked = [bool](Load-EngineSetting 'Diagnostics' 0)
$acceptCommands.Add_CheckedChanged({ Save-Setting 'AcceptCommands' ([int]$acceptCommands.Checked) })
$pauses.Add_SelectedIndexChanged({ if ($pauses.SelectedIndex -ge 0) { Save-Setting 'Phrasing' $pausesValues[$pauses.SelectedIndex] } })
$expandAbbrev.Add_CheckedChanged({ Save-Setting 'ExpandAbbreviations' ([int]$expandAbbrev.Checked) })
$rateBoost.Add_CheckedChanged({ Save-Setting 'RateBoost' ([int]$rateBoost.Checked) })
$diagnostics.Add_CheckedChanged({ Save-Setting 'Diagnostics' ([int]$diagnostics.Checked) })
$inflection.Add_ValueChanged({ Save-Setting 'Inflection' ([int]$inflection.Value) })
$numberStyle.Add_SelectedIndexChanged({ if ($numberStyle.SelectedIndex -ge 0) { Save-Setting 'NumberStyle' $numberValues[$numberStyle.SelectedIndex] } })

# **Logging that reaches every account is said out loud.**  The machine file
# is what every other account and the sign-in screen read, so a Diagnostics
# value in it means their sessions are being logged too -- each to its own
# temp folder, which this person cannot read, but logged: what the engine
# did for them, and at the transcript level the words themselves, which at
# the sign-in screen include user names.  Fair is saying so every time the
# program opens while it is on, and offering the way out in the same
# breath.  Off is the default answer; whoever needs the log for a report
# says no on purpose.  The question goes through a scriptblock so the test
# can answer it without a dialog.
$AskYesNo = { param([string]$text, [string]$title)
    [Windows.Forms.MessageBox]::Show($form, $text, $title, 'YesNo', 'Warning', 'Button1') -eq 'Yes' }
function Confirm-SharedLogging {
    $level = Get-SettingsFileValue $machineSettingsFile 'Diagnostics' 'DWord'
    if (!$level -or $level -le 0) { return 'quiet' }
    $text = "Panthera's diagnostic log is turned on for everyone who uses this machine, not only for you.`r`n`r`n" +
            "Panthera speaks for every account here, including the Windows sign-in screen, and while the log is on it " +
            "records what the engine did for each of them, and at the transcript level the words themselves, which at " +
            "the sign-in screen include user names.`r`n`r`nTurn the log off?"
    if (& $AskYesNo $text 'Panthera SAPI') {
        $diagnostics.Checked = $false
        Save-Setting 'Diagnostics' 0
        return 'off'
    }
    return 'kept'
}

function Refresh-Voices {
    # **"Not installed" and "data not found" are different things to be, and
    # the list is where a screen reader meets them.**
    #
    # The list item is what focus lands on, so it is the status most people
    # will ever hear -- the label below it has to be navigated to.  Saying
    # "not installed" for a generation whose voices are registered and whose
    # data has gone missing sends somebody off to install what they already
    # have.  The registered tokens tell the two apart: a generation with
    # tokens and no data lost something, one with neither is simply not
    # installed.
    #
    # Rebuilt between BeginUpdate and EndUpdate so the control is not read
    # halfway through being emptied and refilled, which is the likeliest
    # explanation for the one time Tomi heard checkboxes with no status
    # beside them at all.
    $registeredGenerations = @(Get-RegisteredGenerations)
    $list.BeginUpdate()
    $list.Items.Clear(); $voices = @(Get-Voices)
    foreach ($generation in $GenerationTable) {
        $count = @($voices | Where-Object Generation -eq $generation.Folder).Count
        # Said out loud, so "1 voices" is not good enough.
        $state = if ($count) { '{0} voice{1}' -f $count,$(if ($count -eq 1) { '' } else { 's' }) }
                 elseif ($generation.Folder -in $registeredGenerations) { 'data not found' }
                 else { 'not installed' }
        [void]$list.Items.Add(('{0} - {1}' -f $generation.Item,$state),$false)
    }
    $list.EndUpdate()
    if ($list.Items.Count) { $list.SelectedIndex = 0 }
    # "0 voice(s) found in ..." is a true sentence that reads like a
    # working program.  Nothing found is the one state worth naming.
    $status.Text = if ($voices.Count) {
        '{0} voice{1} found in {2}' -f $voices.Count,$(if ($voices.Count -eq 1) { '' } else { 's' }),$data
    } elseif (Test-Path -LiteralPath $data) {
        'No speech data found in {0}' -f $data
    } else {
        'Speech data folder is missing: {0}' -f $data
    }
}

# --- new data offers itself ----------------------------------------------
# The Register button being a manual step was confusing people: voice data
# extracted or pasted into the folder just sat there, silent, until somebody
# guessed.  On startup and after every extraction, any generation with data
# present and no token registered gets one yes/no offer -- and a "no" is
# remembered per generation, so declining once (or unregistering
# deliberately) is never nagged about.  Registering a generation clears its
# mark, whichever button or offer did it.
function Get-RegisteredGenerations {
    $found = @()
    foreach ($view in 'Registry32','Registry64') {
        $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine',$view)
        $root = $base.OpenSubKey('Software\Microsoft\Speech\Voices\Tokens')
        if ($root) {
            foreach ($name in @($root.GetSubKeyNames())) {
                if ($name -like 'Panthera_*') { $found += ($name -split '_')[1] }
            }
            $root.Dispose()
        }
        $base.Dispose()
    }
    @($found | Sort-Object -Unique)
}
function Get-DeclinedGenerations {
    @(([string](Load-Setting 'DeclinedGenerations' '')) -split ',' | Where-Object { $_ })
}
function Set-DeclinedGenerations([string[]]$generations) {
    Save-Setting 'DeclinedGenerations' (@($generations | Sort-Object -Unique) -join ',')
}
function Offer-NewData {
    $present = @(Get-Voices | ForEach-Object Generation | Sort-Object -Unique)
    $registered = Get-RegisteredGenerations
    $declined = Get-DeclinedGenerations
    $pending = @($present | Where-Object { $_ -notin $registered -and $_ -notin $declined })
    if (!$pending.Count) { return }
    $labels = @($GenerationTable | Where-Object { $_.Folder -in $pending } | ForEach-Object Label) -join ', '
    $answer = [Windows.Forms.MessageBox]::Show($form,
        ("Voice data for {0} is installed but not registered with SAPI.`n`nRegister it now? (Choosing No will not ask again for these engines; the Register button always works.)" -f $labels),
        'Panthera SAPI','YesNo','Question')
    if ($answer -eq 'Yes') {
        $code = Invoke-Elevated (Format-ElevatedArguments $settingsScript @('-RegisterVoices','-GenerationList',($pending -join ','),
                                 '-DataRoot',(ConvertTo-Argument $data),'-MirrorSettings',(ConvertTo-Argument (Get-SettingsArgument))))
        if ($null -eq $code) {
            # They backed out of the prompt; that is not "no", so the offer
            # comes round again.
        } elseif ($code) {
            Show-Message 'Registration failed. Use Register to try again.' 'Error'
        } else {
            Set-DeclinedGenerations @(Get-DeclinedGenerations | Where-Object { $_ -notin $pending })
            Refresh-Voices
        }
    } else {
        Set-DeclinedGenerations (@(Get-DeclinedGenerations) + $pending)
    }
}

# **Moving the data is a button, not something that happens to you.**
#
# It was a one-time offer at start-up.  It is not any more, because the case
# for it is weaker than it looked: `%APPDATA%\macintalk` is read perfectly
# well from the sign-in screen -- Tomi's Rog proved it, SAPI speaking there
# from his own profile -- since NVDA runs as SYSTEM there and SYSTEM can read
# any profile on the machine.  So the machine-wide folder buys one copy shared
# between accounts, which is worth offering and not worth interrupting anybody
# to ask about.
#
# A press is consent, so nothing is remembered and nothing is declined; and
# because somebody pressed it deliberately, every answer other than "yes, and
# here is what will move" owes them a reason.
function Invoke-Migration {
    $plan = Get-MigrationPlan
    if ($plan.Action -ne 'migrate') {
        $why = switch ($plan.Action) {
            'done'   { 'The speech data is already in {0}, where every account on this machine can read it.' -f $plan.To }
            'nvda'   { "This data belongs to NVDA, in its own configuration folder.`n`nIt is not moved from there, because NVDA copies that folder to the Windows sign-in screen and carries it into a portable copy -- moving it out is what breaks both. NVDA reads it as the SYSTEM account on the sign-in screen already, so it is not shut out of anything by staying." }
            'chosen' { "The speech data is in a folder you chose:`n`n{0}`n`nThat is left where you put it. Use Data location to point the voices somewhere else." -f $plan.From }
            default  { 'There is no speech data to move: {0}' -f $plan.Reason }
        }
        [Windows.Forms.MessageBox]::Show($form,$why,'Panthera SAPI','OK','Information') | Out-Null
        return
    }
    $message = "Your MacinTalk speech data is in a folder only your Windows account can read:`n`n{0}`n`nMoving it to`n`n{1}`n`nlets every account on this machine use the voices, and leaves one copy instead of one per person. Nothing is re-extracted and the voices stay registered. Only the Tiger, Leopard, Snow Leopard and Lion folders move." -f $plan.From,$plan.To
    # **The other add-on's data is not ours to move, and saying so beats
    # being quietly careful.**  outSPOKEN keeps its engines under `outspoken`
    # in the same shared folder, and its released versions look for them in
    # per-user places only -- swept along, they would be registered, listed,
    # and silent in somebody else's product.  The mover already takes our
    # four generations by name; this line tells the person their other
    # voices were considered rather than forgotten.
    if (Test-Path -LiteralPath (Join-Path $plan.From 'outspoken')) {
        $message += "`n`nYour outSPOKEN engines stay where they are - outSPOKEN's own settings tool is the place to move those."
    }
    $answer = [Windows.Forms.MessageBox]::Show($form,
        ($message + "`n`nMove it now? (This needs administrator permission.)"),
        'Panthera SAPI','YesNo','Question')
    if ($answer -ne 'Yes') { return }
    $arguments = Format-ElevatedArguments $settingsScript @('-MigrateData','-MigrateFrom',(ConvertTo-Argument $plan.From),
                     '-DataRoot',(ConvertTo-Argument $plan.To),'-MirrorSettings',(ConvertTo-Argument (Get-SettingsArgument)))
    # **A cancelled elevation prompt is not a failure and not a success.**
    # `-Verb RunAs` writes a *non-terminating* error when somebody says no, so
    # without -ErrorAction Stop $process stays $null, `$null.ExitCode` is
    # neither 5 nor truthy, and the whole thing falls into the success branch:
    # HKCU repointed at an empty folder and a message saying the data now
    # lives there, with 1.6 GB still where it was.  Returning without
    # remembering a decline is right -- they did not decline, they backed out
    # of the prompt, and the offer should come round again.
    try {
        $process = Start-Process powershell.exe -Verb RunAs -Wait -PassThru -ArgumentList $arguments -ErrorAction Stop
    } catch {
        return
    }
    if (!$process) { return }
    if ($process.ExitCode -eq 5) {
        # The folder moved and the registry did not follow, so the voices are
        # registered against a folder that is now empty.  Choose data folder
        # pointed at the new place re-registers them, which is the one action
        # that fixes it -- so say that, rather than "it failed".
        $script:data = $plan.To
        [Windows.Forms.MessageBox]::Show($form,
            ('The speech data was moved to {0}, but the voices could not be registered from there. Use Choose data folder, pick that folder, and the voices will be registered again.' -f $plan.To),
            'Panthera SAPI','OK','Warning') | Out-Null
        Refresh-Voices
        return
    }
    if ($process.ExitCode) {
        [Windows.Forms.MessageBox]::Show($form,
            ('The speech data could not be moved, and nothing was changed. Anything using a Panthera voice right now will be holding the files open -- close it and try again.'),
            'Panthera SAPI','OK','Error') | Out-Null
        return
    }
    $script:data = $plan.To
    # A remembered per-user folder now names a folder that is not there.  It
    # is only rewritten if it was set at all, so nobody acquires an explicit
    # choice they never made.
    try {
        $saved = (Get-ItemProperty -Path $dataPrefKey -Name DataPath -ErrorAction Stop).DataPath
        if ($saved) { Set-ItemProperty -Path $dataPrefKey -Name DataPath -Value $plan.To }
    } catch {}
    Refresh-Voices
    [Windows.Forms.MessageBox]::Show($form,
        ('The speech data now lives in {0}, where every account on this machine can read it.' -f $plan.To),
        'Panthera SAPI') | Out-Null
}

# **The voices point at a folder that is not there any more.**
#
# Each of the 96 tokens carries a DataPath written once, at registration.  The
# add-on searches for its data on every start; these do not.  So moving the
# folder by hand -- which is a reasonable thing to do, and which the add-on
# now follows -- leaves every token naming the old place, and the failure is
# the quietest one this project has: SAPI finds the voices, lists them, hands
# text to the engine, and the engine renders nothing.  Measured on Tomi's Rog
# from the sign-in screen: 24 utterances, every one returning its bookmark in
# 21-23 ms flat, no matter how long the words were.  Working voices on the
# same screen took 216 to 2164 ms.  A constant is not slow rendering, it is
# no rendering, and nothing in any log said so.
#
# Does a root actually hold voices?  **Not "is the folder there".**
#
# Moving the *contents* out leaves the folder standing, and an empty folder
# passed every existence check this warning was built on: `Test-Path` said
# yes, so the tokens looked healthy, and `Resolve-DataRoot` returned the same
# empty folder, so the tokens and the resolved root even agreed with each
# other.  Two separate guards, both satisfied, and the tool said nothing while
# every voice on the machine was mute.  What makes a root good is that there
# are voices in it, and that is the only thing worth asking.
function Test-GenerationHasVoices([string]$root, [string]$generation) {
    if (!$root) { return $false }
    $folder = Join-Path $root "$generation\Speech\Voices"
    if (!(Test-Path -LiteralPath $folder)) { return $false }
    return @(Get-ChildItem -LiteralPath $folder -Directory -Filter '*.SpeechVoice' `
             -ErrorAction SilentlyContinue).Count -gt 0
}

function Test-RootHasVoices([string]$root) {
    if (!$root -or !(Test-Path -LiteralPath $root)) { return $false }
    foreach ($generation in $GenerationTable) {
        if (Test-GenerationHasVoices $root $generation.Folder) { return $true }
    }
    return $false
}

# **Per generation, because "not installed" is a normal thing to be.**
#
# Plenty of people have Tiger and Leopard and nothing else, on purpose: they
# own two discs.  A tool that saw four generations without data and concluded
# somebody had moved the folder would be wrong about them every single time it
# opened, and would nag them about engines they have never had and declined
# being asked about.
#
# The registered voice tokens are what tell the two apart, and they are a
# better witness than any marker file: **a token exists only because this data
# was once there and somebody registered it.**  So a generation with tokens
# and no data has lost something, and a generation with neither simply is not
# installed -- which is what the list already says, correctly, and nothing to
# warn about.  Somebody who declined a prompt never registered anything, so
# they are never asked again by this.
# **A voice that cannot speak should not stay in everybody's list.**
#
# Tomi's: "you said no, it's not like they'll work, so we are unregging it."
# Right, and worth asking rather than doing, because removing them is a
# registry write that needs elevation and because somebody may be about to
# plug in the drive their data is on.  So it is a second question with a
# plain answer, not a silent consequence of the first one.
#
# Deliberately does *not* mark the generations declined: the mark exists to
# stop the tool nagging about data somebody has chosen not to install, and
# these are voices that worked yesterday.  When the data comes back,
# Offer-NewData should notice and offer to register them again -- which is
# exactly what somebody in this situation wants.
function Offer-Unregister([string[]]$generations, [string]$labels) {
    $answer = [Windows.Forms.MessageBox]::Show($form,
        ("Remove these voices for now?`n`n{0}`n`nThey will keep appearing in every program's voice list and saying nothing until their speech data is back. Removing them takes them out of those lists, and you can register them again from this window the moment the data is there.`n`nThis needs administrator permission." -f $labels),
        'Panthera SAPI','YesNo','Question')
    if ($answer -ne 'Yes') { return }
    $code = Invoke-Elevated (Format-ElevatedArguments $settingsScript @('-UnregisterVoices','-GenerationList',($generations -join ','),
                             '-DataRoot',(ConvertTo-Argument $data)))
    if ($null -eq $code) { return }
    if ($code) {
        [Windows.Forms.MessageBox]::Show($form,'Those voices could not be removed. Use Unregister to try again.','Panthera SAPI','OK','Error') | Out-Null
        return
    }
    Refresh-Voices
    [Windows.Forms.MessageBox]::Show($form,
        'Those voices are no longer offered to your programs. Register them again once their speech data is back.',
        'Panthera SAPI') | Out-Null
}

function Offer-Rebind {
    $registered = Get-TokenDataPath
    if (!$registered) { return }
    $haveTokens = @(Get-RegisteredGenerations)
    if (!$haveTokens.Count) { return }
    $stale = @($haveTokens | Where-Object {
        !(Test-GenerationHasVoices $registered $_) })
    if (!$stale.Count) { return }
    $labels = (@($GenerationTable | Where-Object { $_.Folder -in $stale } |
                 ForEach-Object Label) -join ', ')
    if (!$labels) { $labels = $stale -join ', ' }
    # Recoverable when the *same* generations turn up wherever the data
    # resolves to now.  Anything else and there is nothing to offer but a look
    # around.
    $found = @(Get-Voices | ForEach-Object Generation | Sort-Object -Unique)
    $recoverable = @($stale | Where-Object { $_ -in $found })
    # **Nothing found anywhere is the loud case, not the quiet one.**
    #
    # Tomi moved his folder to C:\git for a laugh and the tool said nothing,
    # twice over: first because the guard was written as "only speak up if I
    # can offer a fix", and then -- with that fixed -- because the emptied
    # folder was still standing and satisfied every "is it there" test in the
    # function.  The case with no fix to offer is the one where somebody most
    # needs telling.
    if (!$recoverable.Count -or (Test-SamePath $registered $data)) {
        $answer = [Windows.Forms.MessageBox]::Show($form,
            ("These voices are registered but their speech data is not where they expect it:`n`n{0}`n`nExpected in: {1}`n`nNone was found in any of the usual places either, so those voices will appear in your programs and say nothing at all.`n`nFind the folder now?" -f $labels,$registered),
            'Panthera SAPI','YesNo','Warning')
        if ($answer -eq 'Yes') { Invoke-ChooseRoot $false }
        else { Offer-Unregister $stale $labels }
        return
    }
    $answer = [Windows.Forms.MessageBox]::Show($form,
        ("These voices are registered but their speech data is not where they expect it:`n`n{0}`n`nExpected in: {1}`nFound in: {2}`n`nRegister them from the folder the data is actually in? Until this is done they will appear in every program's voice list and say nothing at all." -f $labels,$registered,$data),
        'Panthera SAPI','YesNo','Warning')
    if ($answer -ne 'Yes') { Offer-Unregister $stale $labels; return }
    $all = @($GenerationTable.Folder) -join ','
    $code = Invoke-Elevated (Format-ElevatedArguments $settingsScript @('-RegisterVoices','-GenerationList',$all,
                             '-DataRoot',(ConvertTo-Argument $data),'-MirrorSettings',(ConvertTo-Argument (Get-SettingsArgument))))
    if ($null -eq $code) { return }
    if ($code) {
        [Windows.Forms.MessageBox]::Show($form,'The voices could not be registered from that folder. Use Register to try again.','Panthera SAPI','OK','Error') | Out-Null
        return
    }
    Refresh-Voices
    [Windows.Forms.MessageBox]::Show($form,
        ('The voices are registered from {0} and will speak again.' -f $data),
        'Panthera SAPI') | Out-Null
}

# --- extraction, off the UI thread --------------------------------------
# The extractor prints "NN% message" lines as it works; running it inline
# froze the window for the whole image and read as a hang.  It runs as a
# child process now, with a timer reading its output to drive the progress
# bar and the status label, and the window stays alive throughout.
$script:extractProc = $null
$script:extractLog = $null
$script:extractImage = $null
$extractTimer = New-Object Windows.Forms.Timer
$extractTimer.Interval = 250

function Read-ExtractTail {
    try {
        $fs = [System.IO.File]::Open($script:extractLog, 'Open', 'Read', 'ReadWrite')
        try { $text = (New-Object System.IO.StreamReader($fs)).ReadToEnd() }
        finally { $fs.Dispose() }
        $lines = @($text -split "`r?`n" | Where-Object { $_ })
        if ($lines.Count) { $lines[-1] } else { $null }
    } catch { $null }
}

function Set-Busy([bool]$busy) {
    foreach ($control in @($extract,$register,$unregister,$chooseRoot)) { $control.Enabled = -not $busy }
    $progress.Visible = $busy
    if (-not $busy) { $progress.Value = 0 }
}

function Start-Extraction([string]$image, [bool]$replace) {
    $script:extractImage = $image
    $script:extractLog = [System.IO.Path]::GetTempFileName()
    New-Item -ItemType Directory -Force $data | Out-Null
    # -u for unbuffered stdout, so a progress line exists the moment the
    # extractor prints it rather than when a block fills.
    $argstr = '-u "{0}" "{1}" "{2}"' -f (Join-Path $stage 'extract.py'), $image, $data
    if ($replace) { $argstr += ' --replace' }
    # The installer ships an embeddable Python next to this script, so
    # extraction owes nothing to what is or is not on PATH; PATH python
    # stays as the fallback for a development stage without the bundle.
    $bundled = Join-Path $stage 'python\python.exe'
    $interpreter = if (Test-Path -LiteralPath $bundled) { $bundled } else { 'python' }
    try {
        $script:extractProc = Start-Process $interpreter -ArgumentList $argstr -RedirectStandardOutput $script:extractLog -WindowStyle Hidden -PassThru
        # Touching Handle while the process lives is what lets ExitCode be
        # read after it dies; without this every extraction reports failure.
        $null = $script:extractProc.Handle
    } catch {
        [Windows.Forms.MessageBox]::Show($form,'Python was not found. Extraction needs Python on PATH.','Panthera SAPI','OK','Error') | Out-Null
        return
    }
    Set-Busy $true
    $status.Text = 'Extracting speech data...'
    $extractTimer.Start()
}

$extractTimer.Add_Tick({
    $line = Read-ExtractTail
    if ($line -match '^(\d+)% (.*)$') {
        $progress.Value = [Math]::Min(100, [int]$matches[1])
        $status.Text = 'Extracting: {0}% - {1}' -f $progress.Value, $matches[2]
    }
    if ($script:extractProc -and $script:extractProc.HasExited) {
        $extractTimer.Stop()
        $code = $script:extractProc.ExitCode
        $script:extractProc = $null
        Set-Busy $false
        if ($code -eq 0) {
            $status.Text = 'Extraction finished.'
            Refresh-Voices
            [Windows.Forms.MessageBox]::Show($form,'Extraction finished.','Panthera SAPI') | Out-Null
            Offer-NewData
        } elseif ($code -eq 3) {
            # The extractor refused an occupied folder; replacing is a
            # decision, and it is the person's.
            $target = (Read-ExtractTail) -replace '^EXISTS ',''
            $status.Text = 'That speech data is already installed.'
            $answer = [Windows.Forms.MessageBox]::Show($form,
                ("This image's speech data is already installed at:`n{0}`n`nReplace it? The existing folder will be removed first." -f $target),
                'Panthera SAPI','YesNo','Question')
            if ($answer -eq 'Yes') { Start-Extraction $script:extractImage $true }
        } else {
            $status.Text = 'Extraction failed.'
            [Windows.Forms.MessageBox]::Show($form,'Extraction failed.','Panthera SAPI','OK','Error') | Out-Null
        }
    }
})

$selectAll = New-Object Windows.Forms.Button; $selectAll.Text = '&Select all'; $selectAll.Location = New-Object Drawing.Point(12,360); $selectAll.AutoSize=$true
$deselectAll = New-Object Windows.Forms.Button; $deselectAll.Text = '&Deselect all'; $deselectAll.Location = New-Object Drawing.Point(110,360); $deselectAll.AutoSize=$true
$chooseRoot = New-Object Windows.Forms.Button; $chooseRoot.Text = 'Data &location...'; $chooseRoot.Location = New-Object Drawing.Point(220,360); $chooseRoot.AutoSize=$true
$open = New-Object Windows.Forms.Button; $open.Text = '&Open data folder'; $open.Location = New-Object Drawing.Point(12,405); $open.AutoSize=$true
$extract = New-Object Windows.Forms.Button; $extract.Text = '&Extract from disc image...'; $extract.Location = New-Object Drawing.Point(145,405); $extract.AutoSize=$true
$register = New-Object Windows.Forms.Button; $register.Text = '&Register'; $register.Location = New-Object Drawing.Point(290,405); $register.AutoSize=$true
$unregister = New-Object Windows.Forms.Button; $unregister.Text = '&Unregister'; $unregister.Location = New-Object Drawing.Point(390,405); $unregister.AutoSize=$true
$migrate = New-Object Windows.Forms.Button
$migrate.Text = 'Move voices for &all users...'
$migrate.AccessibleName = 'Move voices for all users'
$migrate.AccessibleDescription = 'Move the speech data to a folder every Windows account on this machine can read'
$migrate.Location = New-Object Drawing.Point(12,440); $migrate.AutoSize = $true
$migrate.Add_Click({ Invoke-Migration })

# **Check for updates, the way the NVDA add-on's button does it**: fetch the
# installer itself and run it, rather than sending somebody to a web page to
# find the right file among a release's assets.  The installer's own UI --
# and its UAC prompt -- are still the things that ask.  Pressing the button
# is the consent to look; nothing here runs on its own.
$updates = New-Object Windows.Forms.Button
$updates.Text = 'Chec&k for SAPI updates...'
$updates.AccessibleName = 'Check for SAPI updates'
$updates.Location = New-Object Drawing.Point(200,440); $updates.AutoSize = $true

#: What is installed, from the uninstall key this program's own installer
#: writes -- both registry views, since the key follows the installer's
#: bitness and this tool should not have to care which it was.
function Get-InstalledSapiVersion {
    foreach ($path in @(
        'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{8E1B0A4C-5A0D-4F2E-9C1B-7D64A2153F90}_is1',
        'HKLM:\SOFTWARE\Wow6432Node\Microsoft\Windows\CurrentVersion\Uninstall\{8E1B0A4C-5A0D-4F2E-9C1B-7D64A2153F90}_is1')) {
        try {
            $v = (Get-ItemProperty -Path $path -Name DisplayVersion -ErrorAction Stop).DisplayVersion
            if ($v) { return $v }
        } catch {}
    }
    $null
}

function Compare-Versions([string]$a, [string]$b) {
    # -> 1 when $a is newer, -1 when older, 0 when the same; digits only, so
    # a tag prefix or suffix never makes a version look newer.
    $pa = @(); $pb = @()
    if ($a -match '(\d+(?:\.\d+)*)') { $pa = @($matches[1] -split '\.') }
    if ($b -match '(\d+(?:\.\d+)*)') { $pb = @($matches[1] -split '\.') }
    if ((-not $pa.Length) -or (-not $pb.Length)) { return 0 }
    $width = [Math]::Max($pa.Length, $pb.Length)
    for ($i = 0; $i -lt $width; $i++) {
        $x = 0; $y = 0
        if ($i -lt $pa.Length) { $x = [int]$pa[$i] }
        if ($i -lt $pb.Length) { $y = [int]$pb[$i] }
        if ($x -gt $y) { return 1 }
        if ($x -lt $y) { return -1 }
    }
    0
}

$updates.Add_Click({
    $status.Text = 'Checking for updates...'
    $form.Refresh()
    # GitHub is TLS 1.2 or nothing; older .NET defaults to less.  Additive,
    # and forgiven where the enum does not exist -- the check then fails
    # with words rather than silence.
    try { [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor 3072 } catch {}
    # **The version comes from the installer's own filename, not from the release
    # tag, and the recent releases are walked rather than just the latest one.**
    #
    # Only one release can be GitHub's "latest", and a release carries assets for
    # things that do not move together -- this installer, the add-on, the APK, the
    # Linux tarballs.  Reading the tag meant a release whose tag was newer than its
    # installer announced an update that was not there: run it and the same version
    # installs again, and it is offered again next time, because what is installed
    # never catches up with a tag.  The repository already had that shape -- the
    # 3.0.2 release carries `panthera-sapi-3.0.0-setup.exe`.  The old answer was to
    # leave an Android-only release unmarked, which left the newest release
    # findable only by knowing it was there.
    #
    # So `panthera-sapi-3.3.0-setup.exe` says 3.3.0 wherever it hangs, and the
    # newest such installer across the releases wins.  The `-r2` a re-cut installer
    # carries is matched and ignored: it is the same version, so it is not offered
    # as an upgrade, exactly as before.
    $newest = $null; $asset = $null; $problem = $null
    try {
        $wc = New-Object Net.WebClient
        $wc.Headers['User-Agent'] = 'panthera-sapi-settings'
        $json = $wc.DownloadString('https://api.github.com/repos/tgeczy/panthera-speech/releases?per_page=20')
        # Assigned before the loop on purpose.  PowerShell 5.1's ConvertFrom-Json
        # hands a JSON array down the pipeline as ONE object, so
        # `foreach ($r in @($json | ConvertFrom-Json))` runs once with $r set to the
        # whole array -- and `$r.draft` is then an array of booleans, which is
        # truthy, so every release was skipped and no installer was ever found.
        # Assigning first collects it as a real array that foreach enumerates.
        $releases = $json | ConvertFrom-Json
        foreach ($release in $releases) {
            # A draft under test must never advertise itself to everybody.
            if ($release.draft -or $release.prerelease) { continue }
            foreach ($a in @($release.assets)) {
                if ($a.name -notmatch '^panthera-sapi-\d[\d.]*(-r\d+)?-setup\.exe$') { continue }
                $found = [regex]::Match($a.name, '\d+(\.\d+)*')
                if (-not $found.Success) { continue }
                if (-not $newest -or (Compare-Versions $found.Value $newest) -gt 0) {
                    $newest = $found.Value; $asset = $a.browser_download_url
                }
                break
            }
        }
    } catch { $problem = $_.Exception.Message }
    $status.Text = ''
    if ($problem -or -not $newest) {
        if (-not $problem) { $problem = 'no release offers an installer to update to' }
        [Windows.Forms.MessageBox]::Show($form,("Could not check for updates:`n`n{0}" -f $problem),'Panthera SAPI','OK','Warning') | Out-Null
        return
    }
    $installed = Get-InstalledSapiVersion
    if (-not $installed) {
        # Running from a development staging rather than an install; the
        # honest answer is the version we cannot compare against.
        [Windows.Forms.MessageBox]::Show($form,("The newest release is {0}. No installed copy was found to compare against." -f $newest),'Panthera SAPI','OK','Information') | Out-Null
        return
    }
    if ((Compare-Versions $newest $installed) -le 0) {
        [Windows.Forms.MessageBox]::Show($form,("You have the newest version, {0}." -f $installed),'Panthera SAPI','OK','Information') | Out-Null
        return
    }
    if (-not $asset) {
        [Windows.Forms.MessageBox]::Show($form,("A newer version exists ({0}), but its installer could not be found on the release. Visit the releases page to download it." -f $newest),'Panthera SAPI','OK','Warning') | Out-Null
        return
    }
    $answer = [Windows.Forms.MessageBox]::Show($form,("A newer version is available: {0}. You have {1}.`n`nDownload and run the installer now? It will ask before changing anything." -f $newest,$installed),'Panthera SAPI','YesNo','Question')
    if ($answer -ne 'Yes') { return }
    $file = Join-Path $env:TEMP (($asset -split '/')[-1])
    $status.Text = 'Downloading the update...'
    $form.Refresh()
    try {
        # The old file goes first, so a half-written download from a failed
        # attempt is never the thing that runs.
        if (Test-Path -LiteralPath $file) { Remove-Item -LiteralPath $file -Force }
        $wc = New-Object Net.WebClient
        $wc.Headers['User-Agent'] = 'panthera-sapi-settings'
        $wc.DownloadFile($asset, $file)
    } catch {
        $status.Text = ''
        [Windows.Forms.MessageBox]::Show($form,("The update could not be downloaded:`n`n{0}" -f $_.Exception.Message),'Panthera SAPI','OK','Warning') | Out-Null
        return
    }
    $status.Text = ''
    try { Start-Process -FilePath $file } catch {
        [Windows.Forms.MessageBox]::Show($form,("The update was downloaded but could not be started. It is saved at:`n`n{0}" -f $file),'Panthera SAPI','OK','Warning') | Out-Null
    }
})
$close = New-Object Windows.Forms.Button; $close.Text = '&Close'; $close.Location = New-Object Drawing.Point(505,405); $close.AutoSize=$true

$selectAll.Add_Click({ for($i=0;$i -lt $list.Items.Count;$i++){$list.SetItemChecked($i,$true)} })
$deselectAll.Add_Click({ for($i=0;$i -lt $list.Items.Count;$i++){$list.SetItemChecked($i,$false)} })

# Browsing to the data folder, from the button or from the start-up
# warning.  `$explain` is false when the caller has already said what is
# wrong, so nobody is told twice in two dialogs.
function Invoke-ChooseRoot([bool]$explain = $true) {
    # **Say what is wrong before asking them to fix it.**
    #
    # This is the third door into the same failure: a data folder that has
    # been moved, deleted, or written into the registry by hand and never
    # created.  The other two -- the voices going silent, and the tool's own
    # start-up warning -- are downstream of it.  Somebody who opens this
    # button because their voices stopped working deserves to be told the
    # folder is gone rather than shown a browser opened at nowhere in
    # particular, which is what happened before: `Test-Path` failed, the
    # dialog quietly did not preselect, and nothing said why.
    if ($explain -and !(Test-Path -LiteralPath $data)) {
        [Windows.Forms.MessageBox]::Show($form,
            ("Your speech data folder is not there:`n`n{0}`n`nIf you moved it, choose where it is now and the voices will be registered from that folder." -f $data),
            'Panthera SAPI','OK','Warning') | Out-Null
    } elseif ($explain -and !(@(Get-Voices).Count)) {
        [Windows.Forms.MessageBox]::Show($form,
            ("There is no speech data in:`n`n{0}`n`nThe generation folders (Tiger, Leopard, Snowleopard, Lion) go inside it. Choose another folder, or close this and use Extract from disc image." -f $data),
            'Panthera SAPI','OK','Information') | Out-Null
    }
    $browser = New-Object Windows.Forms.FolderBrowserDialog
    $browser.Description = 'Choose the folder that holds the MacinTalk speech data (the generation folders live inside it).'
    if (Test-Path -LiteralPath $data) { $browser.SelectedPath = $data }
    if ($browser.ShowDialog($form) -eq 'OK') {
        $script:data = $browser.SelectedPath
        # Remembered per user, so the choice survives the next launch; the
        # elevated register call gets it as an argument instead, because the
        # elevated HKCU may belong to a different account.
        Save-Setting 'DataPath' $script:data
        Refresh-Voices
        if (Test-AnyPantheraTokens) {
            # Every registered voice token carries the old DataPath, so a
            # deliberate folder change would leave them all pointing at the
            # folder that was just left behind.  Follow the data: re-register
            # every lineage against the new root.  All four are passed on
            # purpose -- Add-VoiceTokens removes each selected generation's
            # old tokens before adding what it finds, so a lineage with no
            # data here comes off the list instead of lingering mute.
            # Guarded on tokens existing at all, so browsing folders never
            # costs anyone an elevation prompt they did not earn.
            $all = @($GenerationTable.Folder) -join ','
            $code = Invoke-Elevated (Format-ElevatedArguments $settingsScript @('-RegisterVoices','-GenerationList',$all,
                                     '-DataRoot',(ConvertTo-Argument $script:data),'-MirrorSettings',(ConvertTo-Argument (Get-SettingsArgument))))
            if ($null -eq $code) { Show-Message 'The folder was remembered, but the voices were not re-registered from it, because administrator permission was not given. Use Register to do it.' 'Warning' }
            elseif ($code) { Show-Message 'The folder was remembered, but re-registering the voices from it failed. Use Register to try again.' 'Error' }
            else { Show-Message 'Voices are now registered from the new folder.' }
            Refresh-Voices
        }
    }
}
$chooseRoot.Add_Click({ Invoke-ChooseRoot $true })

$open.Add_Click({ New-Item -ItemType Directory -Force $data | Out-Null; Invoke-Item -LiteralPath $data })
$extract.Add_Click({
    $picker = New-Object Windows.Forms.OpenFileDialog; $picker.Title='Choose a Mac OS X install disc image'; $picker.Filter='Disc images|*.iso;*.dmg;*.cdr|All files|*.*'
    if ($picker.ShowDialog($form) -eq 'OK') {
        Start-Extraction $picker.FileName $false
    }
})
$register.Add_Click({
    $selected=@(); for($i=0;$i -lt $GenerationTable.Count;$i++){if($list.GetItemChecked($i)){$selected+=$GenerationTable[$i].Folder}}
    if(!$selected.Count){[Windows.Forms.MessageBox]::Show($form,'Check at least one engine.','Panthera SAPI');return}
    # **Register what, exactly?**  A generation with no speech data has no
    # voices to register, and this used to elevate anyway, register nothing,
    # and report that Panthera voices had been registered.  The only honest
    # thing about it was the list afterwards, which still said not installed.
    #
    # Checked here rather than in the elevated half so that a pointless
    # registration costs no UAC prompt at all.
    $present = @(Get-Voices | ForEach-Object Generation | Sort-Object -Unique)
    $withData = @($selected | Where-Object { $_ -in $present })
    $without = @($selected | Where-Object { $_ -notin $present })
    $labelsFor = { param($keys) (@($GenerationTable |
        Where-Object { $_.Folder -in $keys } | ForEach-Object Label) -join ', ') }
    if (!$withData.Count) {
        [Windows.Forms.MessageBox]::Show($form,
            ("There is no speech data for:`n`n{0}`n`nNothing was registered. Use Extract from disc image to install it, or Data location if it is somewhere this tool has not looked." -f (& $labelsFor $selected)),
            'Panthera SAPI','OK','Information') | Out-Null
        return
    }
    # Everything checked still goes across: Add-VoiceTokens clears each
    # selected generation's old tokens before adding what it finds, so a
    # lineage with no data here comes off the list rather than lingering mute.
    $code = Invoke-Elevated (Format-ElevatedArguments $settingsScript @('-RegisterVoices','-GenerationList',($selected -join ','),
                             '-DataRoot',(ConvertTo-Argument $data),'-MirrorSettings',(ConvertTo-Argument (Get-SettingsArgument))))
    if ($null -eq $code) { Show-Message 'Nothing was registered: administrator permission was not given.' 'Warning' }
    elseif ($code) { Show-Message 'Registration failed.' 'Error' } else {
        # A deliberate registration lifts the never-ask-again mark.
        Set-DeclinedGenerations @(Get-DeclinedGenerations | Where-Object { $_ -notin $selected })
        $count = @(Get-Voices | Where-Object { $_.Generation -in $withData }).Count
        $said = '{0} voice{1} registered for 32-bit and 64-bit SAPI: {2}.' -f `
                $count,$(if ($count -eq 1) { '' } else { 's' }),(& $labelsFor $withData)
        if ($without.Count) {
            $said += "`n`nNothing was registered for {0}, because there is no speech data for it." -f (& $labelsFor $without)
        }
        [Windows.Forms.MessageBox]::Show($form,$said,'Panthera SAPI') | Out-Null
        Refresh-Voices
    }
})
$unregister.Add_Click({
    $selected=@(); for($i=0;$i -lt $GenerationTable.Count;$i++){if($list.GetItemChecked($i)){$selected+=$GenerationTable[$i].Folder}}
    if(!$selected.Count){[Windows.Forms.MessageBox]::Show($form,'Check at least one engine.','Panthera SAPI');return}
    $code = Invoke-Elevated (Format-ElevatedArguments $settingsScript @('-UnregisterVoices','-GenerationList',($selected -join ','),
                             '-DataRoot',(ConvertTo-Argument $data)))
    if ($null -eq $code) { Show-Message 'Nothing was unregistered: administrator permission was not given.' 'Warning' }
    elseif ($code) { Show-Message 'Unregistration failed.' 'Error' } else {
        # Unregistering is the person saying no: mark it, so the startup
        # offer never asks to re-register what was just removed.
        Set-DeclinedGenerations (@(Get-DeclinedGenerations) + $selected)
        Show-Message 'Panthera voices were unregistered.'
    }
})
$close.Add_Click({$form.Close()})
$form.AcceptButton=$register; $form.CancelButton=$close
$form.Controls.AddRange(@($label,$list,$status,$progress,$acceptCommands,$pausesLabel,$pauses,$expandAbbrev,$rateBoost,$inflLabel,$inflection,$numLabel,$numberStyle,$selectAll,$deselectAll,$chooseRoot,$migrate,$updates,$diagnostics,$open,$extract,$register,$unregister,$close))
$form.Add_FormClosing({
    if ($script:extractProc -and -not $script:extractProc.HasExited) {
        try { $script:extractProc.Kill() } catch {}
    }
})
# Migration first, registration second: moving the data re-registers the
# tokens against the new root on its way out, so asking about registration
# before the move would ask about a folder that is about to be left behind.
Refresh-Voices; $form.Add_Shown({$list.Focus(); Confirm-SharedLogging | Out-Null; Offer-Rebind; Offer-NewData}); [void]$form.ShowDialog()
