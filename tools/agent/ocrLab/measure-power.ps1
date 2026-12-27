# The signed, offline OCR lab APK must already be installed. Does not reset system counters.
param([Parameter(Mandatory=$true)][string]$OutputDirectory)
$ErrorActionPreference = "Stop"
$opkg = "com.supernova.ocrlab"
$lab = (New-Item -ItemType Directory -Path $OutputDirectory -Force).FullName
if (Test-Path "$lab/ocrEnergy.csv") { throw "Use a new output directory." }
function Read-OcrCpuEstimate {
  $pkgText = (adb shell pm list packages -U $opkg) -join ''
  if ($pkgText -notmatch 'uid:(\d+)'){throw 'Missing lab UID'}
  $uid=[int]$Matches[1]
  $u='u0a'+($uid-10000)
  $null=adb shell dumpsys batterystats --sync
  $lines=adb shell dumpsys batterystats --usage --model power-profile
  $line=($lines | Select-String "UID ($u|$uid):" -Context 0,1 | Select-Object -First 1)
  if (!$line){return "unavailable"}
  if($line.Context.PostContext[0] -match ' cpu=([0-9.eE+-]+)'){return $Matches[1]}
  return 'missing'
}

function Run-OcrEnergy([string]$tag,[string]$kind,[int]$n){
 $mode=if($kind -eq 'idle'){'idle'}else{'power'}
 $before=Read-OcrCpuEstimate
 $data=adb shell am instrument -w -e mode $mode -e kind $kind -e count $n com.supernova.ocrlab/.OcrBench
 if (-not ($data -match 'ocr_done')){ throw "test $tag failure"}
 $data | Set-Content "$lab/ocrenergy$tag.log" -Encoding utf8
 Start-Sleep -Seconds 2
 $after=Read-OcrCpuEstimate
 "$tag,$kind,$n,$before,$after" | Tee-Object "$lab/ocrEnergy.csv" -Append
}
"run,kind,n,start,end" | Set-Content "$lab/ocrEnergy.csv" -Encoding utf8
Run-OcrEnergy warmup idle 0
Run-OcrEnergy a region 180
Run-OcrEnergy b full 120
Run-OcrEnergy c full 120
Run-OcrEnergy d region 180
Run-OcrEnergy control idle 0
