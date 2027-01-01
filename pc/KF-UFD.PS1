# KeyFerry U盘脚本（方案 U）—— 轮询 KEYFERRY 盘的 KF.txt，原始扇区读（绕过 Windows FAT 缓存）。
# 解析 {特殊键} 令牌：文本段 → 剪贴板 + Ctrl+V；特殊键段 → SendKeys 直发。
# 兼容 Win7+：盘符优先用 WMI Win32_LogicalDisk（Get-Volume 需要 Win8+）。
#
# 用法：双击 KF-UFD.BAT（需 -STA：剪贴板/SendKeys 要单线程单元）
# 🔴 粘贴目标是**当前前台焦点**窗口 —— 发送前先点好目标输入框。
Add-Type -AssemblyName System.Windows.Forms

$last = ''

function Get-KeyferryLetter {
    try {
        $d = Get-WmiObject Win32_LogicalDisk -ErrorAction SilentlyContinue |
            Where-Object { $_.VolumeName -eq 'KEYFERRY' } | Select-Object -First 1
        if ($d -and $d.DeviceID) { return ([string]$d.DeviceID).Substring(0, 1) }
    } catch {}
    try {
        $v = Get-Volume -ErrorAction SilentlyContinue |
            Where-Object { $_.FileSystemLabel -eq 'KEYFERRY' } | Select-Object -First 1
        if ($v -and $v.DriveLetter) { return [string]$v.DriveLetter }
    } catch {}
    return $null
}

function Read-Raw([string]$letter, [long]$off, [int]$len) {
    $path = '\\.\' + $letter + ':'
    $fs = [System.IO.File]::Open($path, [System.IO.FileMode]::Open,
        [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
    try {
        $fs.Seek($off, [System.IO.SeekOrigin]::Begin) | Out-Null
        $buf = New-Object byte[] $len
        $n = $fs.Read($buf, 0, $len)
        if ($n -le 0) { return ,@() }
        return ,($buf[0..($n - 1)])
    } finally { $fs.Close() }
}

# 把 {Ctrl+A} / {Enter} / {F5} 这类令牌转成 SendKeys 语法；不认识返回 $null（按普通文字处理）。
function ConvertTo-SendKeys([string]$name) {
    if ([string]::IsNullOrWhiteSpace($name)) { return $null }
    $parts = @($name.Split('+'))
    foreach ($p in $parts) { if ([string]::IsNullOrWhiteSpace($p)) { return $null } }
    $key = $parts[$parts.Count - 1]
    $allowed = @('Ctrl', 'Shift', 'Alt', 'Win')
    $prefix = ''
    for ($k = 0; $k -lt $parts.Count - 1; $k++) {
        $m = $parts[$k]
        if ($allowed -notcontains $m) { return $null }
        if ($m -eq 'Ctrl') { $prefix += '^' }
        elseif ($m -eq 'Shift') { $prefix += '+' }
        elseif ($m -eq 'Alt') { $prefix += '%' }
        else { return $null }   # SendKeys 无法表达 Win 键，交回普通文字
    }
    $named = @{
        'Tab' = '{TAB}'; 'Enter' = '{ENTER}'; 'Esc' = '{ESC}'
        'Backspace' = '{BACKSPACE}'; 'Delete' = '{DELETE}'; 'Space' = ' '
    }
    for ($n = 1; $n -le 12; $n++) { $named["F$n"] = "{F$n}" }
    $keySk = $null
    if ($named.ContainsKey($key)) { $keySk = $named[$key] }
    elseif ($key -match '^[A-Za-z]$') { $keySk = $key.ToLower() }
    elseif ($key -match '^[0-9]$') { $keySk = $key }
    else { return $null }
    return ($prefix + $keySk)
}

function Paste-Text([string]$text) {
    [System.Windows.Forms.Clipboard]::SetText($text)
    Start-Sleep -Milliseconds 120
    [System.Windows.Forms.SendKeys]::SendWait('^v')
    Start-Sleep -Milliseconds 150
}

# 文本段粘贴、特殊键段直发（与固件「脚本串口」的拆分规则一致）。
function Send-WithTokens([string]$text) {
    $buf = New-Object System.Text.StringBuilder
    $i = 0
    while ($i -lt $text.Length) {
        if ($text[$i] -eq '{') {
            $close = $text.IndexOf('}', $i + 1)
            if ($close -gt $i -and ($close - $i) -le 26) {
                $name = $text.Substring($i + 1, $close - $i - 1)
                $sk = ConvertTo-SendKeys $name
                if ($null -ne $sk) {
                    if ($buf.Length -gt 0) { Paste-Text $buf.ToString(); [void]$buf.Clear() }
                    [System.Windows.Forms.SendKeys]::SendWait($sk)
                    Start-Sleep -Milliseconds 120
                    $i = $close + 1
                    continue
                }
            }
        }
        [void]$buf.Append($text[$i])
        $i++
    }
    if ($buf.Length -gt 0) { Paste-Text $buf.ToString() }
}

Write-Host 'KeyFerry U盘监听启动（等待 KEYFERRY 盘 / KF.txt 变化）…'
while ($true) {
    $letter = Get-KeyferryLetter
    if ($letter) {
        try {
            # 根目录 LBA3=1536；第 2 项（KF.txt）在 +32，size 字段在 +28（小端 u32）
            $root = Read-Raw $letter 1536 1024
            if ($root.Count -ge 64) {
                $size = [System.BitConverter]::ToUInt32([byte[]]$root, 32 + 28)
                if ($size -gt 0 -and $size -le 60000) {
                    # 数据区从 LBA5=2560 起，文件从簇2 起连续排列
                    $data = Read-Raw $letter 2560 ([int]$size)
                    if ($data.Count -gt 0) {
                        $text = [System.Text.Encoding]::UTF8.GetString([byte[]]$data)
                        $text = $text.TrimStart([char]0xFEFF)
                        if ($text.Length -gt 0 -and $text -ne $last) {
                            Send-WithTokens $text
                            $last = $text
                        }
                    }
                }
            }
        } catch {}
    } else {
        $last = ''   # 盘拔除后重置，重插再贴
    }
    Start-Sleep -Milliseconds 500
}
