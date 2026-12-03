param(
    [Parameter(Mandatory)][string]$Standalone,
    [Parameter(Mandatory)][string]$Archive,
    [Parameter(Mandatory)][string]$JavaHome,
    [Parameter(Mandatory)][string]$WorkflowJar,
    [Parameter(Mandatory)][string]$AnalysisJar,
    [Parameter(Mandatory)][string]$Output
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $Standalone).Path
$archiveRoot = (Resolve-Path -LiteralPath $Archive).Path
$workflow = (Resolve-Path -LiteralPath $WorkflowJar).Path
$analysis = (Resolve-Path -LiteralPath $AnalysisJar).Path
$extension = (Resolve-Path -LiteralPath (Join-Path (Split-Path $PSScriptRoot) 'build/libs/qupath-ci-confluence-0.1.0.jar')).Path
$hcs = @(Get-ChildItem -LiteralPath (Join-Path $root 'QuPathExtensions/extensions') -Filter 'qupath-ci-hcs-ome-zarr-*.jar')
if ($hcs.Count -ne 1) { throw 'Expected one installed CI HCS JAR.' }
$python = (Resolve-Path -LiteralPath (Join-Path $root 'PythonEnvs/qupathenv/python.exe')).Path
$previous = $env:QUPATH_FULL_PYTHON
$env:QUPATH_FULL_PYTHON = $python
$app = Join-Path $root 'QuPath-v0.7.0-Windows/app'
$work = (New-Item -ItemType Directory -Force $Output).FullName
$wells = @{}
foreach ($row in @('A','B','C','D')) {
    foreach ($column in @('03','04')) { $wells[$row + $column] = @{ selected = $true; content = 'C2' } }
}
$uri = ([uri]($archiveRoot.TrimEnd('\') + '\')).AbsoluteUri + '#incucyte=2516'
$script = @'
from pathlib import Path
import csv, json, sys

request = Path(sys.argv[1])
payload = json.loads(request.read_text(encoding='utf-8'))
source = payload['sources']['confluence_confluence_wells']
with (request.parent / source['path']).open(encoding='utf-8-sig', newline='') as stream:
    rows = list(csv.DictReader(stream, delimiter=source['delimiter']))
assert len(rows) == 56
assert {int(float(r['hours'])) for r in rows} == {0, 12, 24, 36, 48, 60, 72}
assert all(int(r['measured_fields']) == 9 for r in rows)
print('CI_CONFLUENCE_ANALYSIS_RESULTS_INPUT_OK')
'@
$plan = @{
    version=1
    steps=@(
        @{id='plate';kind='HCS_PLATE';x=0;y=0;settings=@{platePath=$uri;wells=$wells;imageType='OTHER'}},
        @{id='confluence';kind='CONFLUENCE';x=260;y=0;settings=@{method='TEXTURE';channel='Phase contrast';masks=$true}},
        @{id='analysis';kind='ANALYSIS';x=520;y=0;settings=@{scriptName='verify-confluence-times.py';script=$script;annotations=$false;detections=$false;python=$python}},
        @{id='save';kind='SAVE_RESULTS';x=520;y=230;settings=@{tables=$true;plots=$true;images=$true;text=$true}}
    )
    links=@(
        @{source='plate';target='confluence';port='IMAGES'},
        @{source='confluence';target='analysis';port='RESULTS'},
        @{source='confluence';target='save';port='RESULTS'},
        @{source='analysis';target='save';port='RESULTS'}
    )
}
$definition = Join-Path $work 'incucyte-2516.json'
$plan | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $definition -Encoding utf8
$project = Join-Path $work 'project'
$classpath = "$app\*;$extension;$workflow;$analysis;$($hcs[0].FullName)"
$log = Join-Path $work 'workflow.log'
try {
    & (Join-Path $JavaHome 'bin/java.exe') '--enable-native-access=ALL-UNNAMED' '-Djava.awt.headless=true' -cp $classpath qupath.ext.ciworkflow.HeadlessWorkflow $definition $project *> $log
    if ($LASTEXITCODE -ne 0) { Get-Content -LiteralPath $log -Tail 45; exit $LASTEXITCODE }
    $savedProject = Get-Content -LiteralPath (Join-Path $project 'project.qpproj') -Raw | ConvertFrom-Json
    if ($savedProject.images.Count -ne 72 -or @($savedProject.images | Where-Object { !$_.serverBuilder.builderType }).Count) {
        throw 'The saved project must reopen all 72 HCS fields.'
    }
    $report = Get-ChildItem -LiteralPath $project -Filter 'confluence.html' -Recurse | Select-Object -First 1
    if (!$report) { throw 'The workflow did not create its confluence report.' }
    $run = $report.Directory.Parent.FullName
    if (!(Test-Path -LiteralPath (Join-Path $run 'save/results/confluence/tables'))) { throw 'Save Results did not export the confluence tables.' }
    if (!(Test-Path -LiteralPath (Join-Path $run 'save/results/analysis/text.txt'))) { throw 'Save Results did not export the Python analysis text.' }
    $text = Get-Content -LiteralPath (Join-Path $run 'save/results/analysis/text.txt') -Raw
    if (!$text.Contains('CI_CONFLUENCE_ANALYSIS_RESULTS_INPUT_OK')) { throw 'CI Analysis did not receive the confluence tables.' }
    & $python (Join-Path $PSScriptRoot 'compare_incucyte.py') $archiveRoot $report.Directory.FullName (Join-Path $work 'comparison')
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    Write-Output "INCUCYTE_2516_WORKFLOW_ANALYSIS_AND_SAVE_RESULTS_OK $run"
} finally { $env:QUPATH_FULL_PYTHON = $previous }
