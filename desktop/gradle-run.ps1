# Runs Gradle in a project folder with the Android Studio JDK and saves the output to a log file.
# Usage: .\gradle-run.ps1 -Project <folder> -Log <file> <tasks...>
param(
    [Parameter(Mandatory = $true)][string]$Project,
    [Parameter(Mandatory = $true)][string]$Log,
    [Parameter(ValueFromRemainingArguments = $true)][string[]]$Tasks
)
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
Set-Location $Project
& .\gradlew.bat @Tasks --console=plain 2>&1 | Tee-Object -FilePath $Log
"EXIT CODE: $LASTEXITCODE" | Tee-Object -FilePath $Log -Append
