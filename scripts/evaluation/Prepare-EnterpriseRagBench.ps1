[CmdletBinding()]
param(
    [string]$QuestionsPath,
    [string]$CorpusArchive,
    [string]$SelectionPath,
    [string]$OutputDirectory,
    [int]$DistractorCount = 500,
    [switch]$DownloadCorpus,
    [string]$OwnerUserId = "benchmark-owner",
    [string]$EvaluationUserId = "benchmark-user",
    [string]$RestrictedUserId = "benchmark-restricted"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$scriptDirectory = Split-Path -Parent $MyInvocation.MyCommand.Path
$repositoryRoot = [System.IO.Path]::GetFullPath(
    (Join-Path $scriptDirectory "..\.."))

if ([string]::IsNullOrWhiteSpace($SelectionPath)) {
    $SelectionPath = Join-Path $repositoryRoot `
        "docs\evaluation\enterprise-rag-50.selection.json"
}
if ([string]::IsNullOrWhiteSpace($OutputDirectory)) {
    $OutputDirectory = Join-Path $repositoryRoot `
        "benchmark-data\enterprise-rag-50"
}

$SelectionPath = [System.IO.Path]::GetFullPath($SelectionPath)
$OutputDirectory = [System.IO.Path]::GetFullPath($OutputDirectory)
if (-not (Test-Path -LiteralPath $SelectionPath -PathType Leaf)) {
    throw "Selection file does not exist: $SelectionPath"
}
if ($DistractorCount -lt 0) {
    throw "DistractorCount cannot be negative."
}

function Write-Utf8File {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Content
    )
    $parent = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent -Force | Out-Null
    }
    $utf8WithoutBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $Content, $utf8WithoutBom)
}

function Get-Sha256Hex {
    param([Parameter(Mandatory = $true)][string]$Value)
    $sha256 = [System.Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($Value)
        return [System.BitConverter]::ToString(
            $sha256.ComputeHash($bytes)).Replace('-', '').ToLowerInvariant()
    }
    finally {
        $sha256.Dispose()
    }
}

function Get-AnswerKeywords {
    param([Parameter(Mandatory = $true)]$Question)

    $answer = [string]$Question.gold_answer
    if ([string]::IsNullOrWhiteSpace($answer)) {
        return @()
    }

    $values = New-Object System.Collections.Generic.List[string]
    $patterns = @(
        @{
            expression = '`([^`]{2,80})`'
            options = [System.Text.RegularExpressions.RegexOptions]::None
            group = 1
        },
        @{
            expression = '\b\d+(?:\.\d+)?\s*(?:MiB|GiB|MB|GB|KB|ms|seconds?|minutes?|hours?|days?|%|x)\b'
            options = [System.Text.RegularExpressions.RegexOptions]::IgnoreCase
            group = 0
        },
        @{
            expression = '\b[A-Za-z][A-Za-z0-9]*(?:[._/-][A-Za-z0-9]+)+\b'
            options = [System.Text.RegularExpressions.RegexOptions]::None
            group = 0
        },
        @{
            expression = '\b(?:[A-Z]{2,}[A-Za-z0-9-]*|[A-Z][a-z]+[A-Z][A-Za-z0-9-]*|[A-Z][a-z]{2,})(?:\s+(?:[A-Z]{2,}[A-Za-z0-9-]*|[A-Z][a-z]+[A-Z][A-Za-z0-9-]*|[A-Z][a-z]{2,})){0,2}\b'
            options = [System.Text.RegularExpressions.RegexOptions]::None
            group = 0
        },
        @{
            expression = '\b\d+(?:\.\d+)?\b'
            options = [System.Text.RegularExpressions.RegexOptions]::None
            group = 0
        }
    )
    foreach ($pattern in $patterns) {
        foreach ($match in [regex]::Matches(
                $answer, [string]$pattern.expression, $pattern.options)) {
            $value = $match.Groups[[int]$pattern.group].Value.Trim(
                '`', ' ', '.', ',', ';', ':', '(', ')')
            $value = $value -replace '^(?:The|This|That)\s+', ''
            if ($value.Length -ge 2 -and
                    -not $values.Contains($value) -and
                    $value -notmatch '^(The|And|For|With|From|Redwood|This|That|First|Second|Third|They|It)$') {
                $values.Add($value)
            }
            if ($values.Count -ge 8) {
                return @($values)
            }
        }
    }
    return @($values)
}

function Get-SourceType {
    param([Parameter(Mandatory = $true)][string]$EntryPath)
    $knownSources = @(
        "slack", "gmail", "linear", "google_drive", "hubspot",
        "fireflies", "github", "jira", "confluence")
    $normalized = $EntryPath.Replace('\', '/').ToLowerInvariant()
    foreach ($source in $knownSources) {
        if ($normalized -match "(^|/)$([regex]::Escape($source))(/|$)") {
            return $source
        }
    }
    return "unknown"
}

function Expand-ZipEntry {
    param(
        [Parameter(Mandatory = $true)]$Entry,
        [Parameter(Mandatory = $true)][string]$Destination
    )
    $inputStream = $null
    $outputStream = $null
    try {
        $inputStream = $Entry.Open()
        $outputStream = [System.IO.File]::Create($Destination)
        $inputStream.CopyTo($outputStream)
    }
    finally {
        if ($null -ne $outputStream) {
            $outputStream.Dispose()
        }
        if ($null -ne $inputStream) {
            $inputStream.Dispose()
        }
    }
}

$selection = Get-Content -LiteralPath $SelectionPath -Raw |
    ConvertFrom-Json
New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null

$questionsUrl = [string]$selection.source.questionsUrl
$corpusUrl = [string]$selection.source.corpusUrl
if ([string]::IsNullOrWhiteSpace($QuestionsPath)) {
    $QuestionsPath = Join-Path $OutputDirectory "questions.jsonl"
    if (-not (Test-Path -LiteralPath $QuestionsPath -PathType Leaf)) {
        Write-Host "Downloading official questions..."
        Invoke-WebRequest -Uri $questionsUrl -OutFile $QuestionsPath
    }
}
$QuestionsPath = [System.IO.Path]::GetFullPath($QuestionsPath)
if (-not (Test-Path -LiteralPath $QuestionsPath -PathType Leaf)) {
    throw "Questions file does not exist: $QuestionsPath"
}

$questionsById = @{}
$allQuestions = New-Object System.Collections.Generic.List[object]
foreach ($line in [System.IO.File]::ReadLines($QuestionsPath)) {
    if (-not [string]::IsNullOrWhiteSpace($line)) {
        $question = $line | ConvertFrom-Json
        $questionsById[[string]$question.question_id] = $question
        $allQuestions.Add($question)
    }
}

$samplingMethodProperty =
    $selection.PSObject.Properties["samplingMethod"]
if ($null -ne $samplingMethodProperty) {
    foreach ($bucket in @($selection.buckets)) {
        $sourceQuestionType = [string]$bucket.sourceQuestionType
        $selectedIds = @($bucket.questionIds | ForEach-Object {
            [string]$_
        })
        $rankedIds = @($allQuestions |
            Where-Object {
                [string]$_.question_type -eq $sourceQuestionType
            } |
            ForEach-Object {
                [pscustomobject]@{
                    id = [string]$_.question_id
                    rank = Get-Sha256Hex -Value (
                        "$([int]$selection.seed)|$sourceQuestionType|$($_.question_id)")
                }
            } |
            Sort-Object rank |
            Select-Object -First $selectedIds.Count |
            ForEach-Object { $_.id })
        if (($selectedIds -join ",") -ne ($rankedIds -join ",")) {
            throw "Bucket $sourceQuestionType does not match the declared deterministic sampling method."
        }
    }
}

$selectedCases = New-Object System.Collections.Generic.List[object]
$selectedQuestionIds = New-Object System.Collections.Generic.List[string]
foreach ($bucket in @($selection.buckets)) {
    foreach ($questionId in @($bucket.questionIds)) {
        $questionId = [string]$questionId
        if (-not $questionsById.ContainsKey($questionId)) {
            throw "Question $questionId is missing from $QuestionsPath"
        }
        if ($selectedQuestionIds.Contains($questionId)) {
            throw "Question $questionId is selected more than once."
        }
        $question = $questionsById[$questionId]
        if ([string]$question.question_type -ne
                [string]$bucket.sourceQuestionType) {
            throw "Question type mismatch for $questionId."
        }
        $selectedQuestionIds.Add($questionId)
        $selectedCases.Add([ordered]@{
            id = $questionId
            category = [string]$bucket.category
            sourceQuestionType = [string]$question.question_type
            sourceTypes = @($question.source_types)
            query = [string]$question.question
            expectedDocumentIds = @($question.expected_doc_ids)
            goldAnswer = [string]$question.gold_answer
            answerFacts = @($question.answer_facts)
            expectedAnswerKeywords = @(Get-AnswerKeywords -Question $question)
        })
    }
}

$expectedPublicCases = if ($null -ne
        $selection.PSObject.Properties["expectedPublicCases"]) {
    [int]$selection.expectedPublicCases
}
else {
    $selectedCases.Count
}
$expectedAccessIsolationCases = if ($null -ne
        $selection.PSObject.Properties["expectedAccessIsolationCases"]) {
    [int]$selection.expectedAccessIsolationCases
}
else {
    @($selection.accessIsolation).Count
}
if ($selectedCases.Count -ne $expectedPublicCases) {
    throw "The selection must contain $expectedPublicCases public benchmark cases; found $($selectedCases.Count)."
}
if (@($selection.accessIsolation).Count -ne
        $expectedAccessIsolationCases) {
    throw "The selection must contain $expectedAccessIsolationCases access-isolation cases."
}

$selectionDirectory = Split-Path -Parent $SelectionPath
$goldDocumentManifestPath = if ($null -ne
        $selection.PSObject.Properties["goldDocumentManifest"]) {
    Join-Path $selectionDirectory ([string]$selection.goldDocumentManifest)
}
else {
    $null
}
$selectedGoldIds = @($selectedCases.expectedDocumentIds |
    Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_) } |
    Sort-Object -Unique)
if (-not [string]::IsNullOrWhiteSpace($goldDocumentManifestPath) -and
        (Test-Path -LiteralPath $goldDocumentManifestPath -PathType Leaf)) {
    $goldDocumentManifest = Get-Content `
        -LiteralPath $goldDocumentManifestPath -Raw | ConvertFrom-Json
    $manifestGoldIds = @($goldDocumentManifest.documentIds |
        Sort-Object -Unique)
    if (($selectedGoldIds -join ",") -ne ($manifestGoldIds -join ",")) {
        throw "Selected questions no longer match the tracked gold-document manifest."
    }
}

$selectedJsonLines = foreach ($questionId in $selectedQuestionIds) {
    $questionsById[$questionId] | ConvertTo-Json -Depth 20 -Compress
}
Write-Utf8File -Path (Join-Path $OutputDirectory "selected-questions.jsonl") `
    -Content (($selectedJsonLines -join [Environment]::NewLine) +
        [Environment]::NewLine)
Write-Utf8File -Path (Join-Path $OutputDirectory "benchmark-cases.json") `
    -Content ($selectedCases | ConvertTo-Json -Depth 20)
Write-Utf8File -Path (Join-Path $OutputDirectory "gold-document-ids.json") `
    -Content ([ordered]@{
        sourceRelease = [string]$selection.source.release
        count = $selectedGoldIds.Count
        documentIds = $selectedGoldIds
    } | ConvertTo-Json -Depth 5)

$categoryCounts = @{}
foreach ($case in $selectedCases) {
    $category = [string]$case.category
    if (-not $categoryCounts.ContainsKey($category)) {
        $categoryCounts[$category] = 0
    }
    $categoryCounts[$category]++
}
$categoryCounts["ACCESS_ISOLATION"] = @($selection.accessIsolation).Count

$manifest = [ordered]@{
    name = [string]$selection.name
    preparedAtUtc = [DateTime]::UtcNow.ToString("o")
    sourceRepository = [string]$selection.source.repository
    sourceRelease = [string]$selection.source.release
    seed = [int]$selection.seed
    samplingMethod = if ($null -ne $samplingMethodProperty) {
        [string]$selection.samplingMethod
    }
    else {
        "explicit question IDs"
    }
    questionsSha256 = (Get-FileHash -LiteralPath $QuestionsPath `
        -Algorithm SHA256).Hash.ToLowerInvariant()
    totalCases = $selectedCases.Count + @($selection.accessIsolation).Count
    categoryCounts = $categoryCounts
    corpusPrepared = $false
    distractorCount = 0
}

if ($DownloadCorpus -and [string]::IsNullOrWhiteSpace($CorpusArchive)) {
    $CorpusArchive = Join-Path $OutputDirectory "all_documents.zip"
    if (-not (Test-Path -LiteralPath $CorpusArchive -PathType Leaf)) {
        Write-Host "Downloading the official corpus (about 1.41 GB)..."
        $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
        if ($null -ne $curl) {
            & $curl.Source -L --fail --retry 3 --output $CorpusArchive $corpusUrl
            if ($LASTEXITCODE -ne 0) {
                throw "Corpus download failed with exit code $LASTEXITCODE."
            }
        }
        else {
            Invoke-WebRequest -Uri $corpusUrl -OutFile $CorpusArchive
        }
    }
}

if (-not [string]::IsNullOrWhiteSpace($CorpusArchive)) {
    $CorpusArchive = [System.IO.Path]::GetFullPath($CorpusArchive)
    if (-not (Test-Path -LiteralPath $CorpusArchive -PathType Leaf)) {
        throw "Corpus archive does not exist: $CorpusArchive"
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $targetDocumentIds = New-Object `
        "System.Collections.Generic.HashSet[string]"
    foreach ($case in $selectedCases) {
        foreach ($documentId in @($case.expectedDocumentIds)) {
            if (-not [string]::IsNullOrWhiteSpace([string]$documentId)) {
                [void]$targetDocumentIds.Add([string]$documentId)
            }
        }
    }

    $privateDocumentIds = New-Object `
        "System.Collections.Generic.HashSet[string]"
    foreach ($accessCase in @($selection.accessIsolation)) {
        $baseQuestion = $questionsById[[string]$accessCase.baseQuestionId]
        if ($null -eq $baseQuestion) {
            throw "ACL base question is missing: $($accessCase.baseQuestionId)"
        }
        foreach ($documentId in @($baseQuestion.expected_doc_ids)) {
            [void]$privateDocumentIds.Add([string]$documentId)
        }
    }

    $archive = [System.IO.Compression.ZipFile]::OpenRead($CorpusArchive)
    try {
        $goldEntries = @{}
        $distractors = New-Object System.Collections.Generic.List[object]
        $distractorCandidateCount = if ($DistractorCount -gt 0) {
            $DistractorCount + [Math]::Max(
                100, [int][Math]::Ceiling($DistractorCount * 0.02))
        }
        else {
            0
        }
        $random = New-Object System.Random([int]$selection.seed)
        $eligibleDistractors = 0

        foreach ($entry in $archive.Entries) {
            if ([string]::IsNullOrWhiteSpace($entry.Name) -or
                    -not $entry.Name.EndsWith(
                        ".txt", [StringComparison]::OrdinalIgnoreCase)) {
                continue
            }
            $match = [regex]::Match(
                $entry.Name, 'dsid_[a-fA-F0-9]{32}')
            if (-not $match.Success) {
                continue
            }
            $documentId = $match.Value.ToLowerInvariant()

            if ($targetDocumentIds.Contains($documentId)) {
                $goldEntries[$documentId] = $entry
                continue
            }

            $eligibleDistractors++
            if ($distractors.Count -lt $distractorCandidateCount) {
                $distractors.Add($entry)
            }
            elseif ($distractorCandidateCount -gt 0) {
                $slot = $random.Next($eligibleDistractors)
                if ($slot -lt $distractorCandidateCount) {
                    $distractors[$slot] = $entry
                }
            }
        }

        $missingDocumentIds = @($targetDocumentIds |
            Where-Object { -not $goldEntries.ContainsKey($_) })
        if ($missingDocumentIds.Count -gt 0) {
            throw ("The corpus archive is missing gold documents: " +
                ($missingDocumentIds -join ", "))
        }

        $corpusDirectory = Join-Path $OutputDirectory "corpus"
        New-Item -ItemType Directory -Path $corpusDirectory -Force |
            Out-Null
        $corpusItems = New-Object System.Collections.Generic.List[object]

        $entriesToExtract = New-Object System.Collections.Generic.List[object]
        foreach ($documentId in $goldEntries.Keys) {
            $entriesToExtract.Add([ordered]@{
                documentId = $documentId
                entry = $goldEntries[$documentId]
                role = "gold"
            })
        }
        foreach ($entry in $distractors) {
            $match = [regex]::Match(
                $entry.Name, 'dsid_[a-fA-F0-9]{32}')
            if (-not $match.Success) {
                throw "Distractor entry has no dataset document ID: $($entry.FullName)"
            }
            $documentId = $match.Value.ToLowerInvariant()
            $entriesToExtract.Add([ordered]@{
                documentId = $documentId
                entry = $entry
                role = "distractor"
            })
        }

        $corpusRoot = [System.IO.Path]::GetFullPath($corpusDirectory) +
            [System.IO.Path]::DirectorySeparatorChar
        $seenMd5 = New-Object "System.Collections.Generic.HashSet[string]"
        $includedDistractors = 0
        foreach ($item in $entriesToExtract) {
            if ([string]$item.role -eq "distractor" -and
                    $includedDistractors -ge $DistractorCount) {
                break
            }
            $entry = $item.entry
            $destination = [System.IO.Path]::GetFullPath(
                (Join-Path $corpusDirectory $entry.Name))
            if (-not $destination.StartsWith(
                    $corpusRoot,
                    [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "Unsafe zip entry name: $($entry.FullName)"
            }
            Expand-ZipEntry -Entry $entry -Destination $destination
            $md5 = (Get-FileHash -LiteralPath $destination `
                -Algorithm MD5).Hash.ToLowerInvariant()
            if ([string]$item.role -eq "distractor" -and
                    $seenMd5.Contains($md5)) {
                [System.IO.File]::Delete($destination)
                continue
            }
            [void]$seenMd5.Add($md5)
            if ([string]$item.role -eq "distractor") {
                $includedDistractors++
            }
            $isPrivate = $privateDocumentIds.Contains(
                [string]$item.documentId)
            $corpusItems.Add([ordered]@{
                sourceDocumentId = [string]$item.documentId
                sourceType = Get-SourceType -EntryPath $entry.FullName
                role = [string]$item.role
                fileName = $entry.Name
                relativePath = "corpus/$($entry.Name)"
                fileMd5 = $md5
                uploadAsUserId = if ($isPrivate) {
                    $OwnerUserId
                }
                else {
                    $EvaluationUserId
                }
                orgTag = if ($isPrivate) {
                    "BENCHMARK_PRIVATE"
                }
                else {
                    "BENCHMARK_PUBLIC"
                }
                isPublic = -not $isPrivate
            })
        }
        if ($includedDistractors -ne $DistractorCount) {
            throw "Unable to select $DistractorCount unique distractor documents; found $includedDistractors."
        }

        $expectedCorpusFiles = New-Object `
            "System.Collections.Generic.HashSet[string]" `
            ([System.StringComparer]::OrdinalIgnoreCase)
        foreach ($item in $corpusItems) {
            [void]$expectedCorpusFiles.Add([string]$item.fileName)
        }
        foreach ($existingFile in Get-ChildItem `
                -LiteralPath $corpusDirectory -File) {
            if (-not $expectedCorpusFiles.Contains($existingFile.Name)) {
                [System.IO.File]::Delete($existingFile.FullName)
            }
        }

        $md5ByDocumentId = @{}
        foreach ($item in $corpusItems) {
            if ([string]$item.role -eq "gold") {
                $md5ByDocumentId[[string]$item.sourceDocumentId] =
                    [string]$item.fileMd5
            }
        }

        $ragCases = New-Object System.Collections.Generic.List[object]
        foreach ($case in $selectedCases) {
            $relevantMd5s = @($case.expectedDocumentIds |
                ForEach-Object { $md5ByDocumentId[[string]$_] })
            $usesPrivateDocument = @($case.expectedDocumentIds |
                Where-Object {
                    $privateDocumentIds.Contains([string]$_)
                }).Count -gt 0
            $ragCases.Add([ordered]@{
                id = [string]$case.id
                category = [string]$case.category
                userId = if ($usesPrivateDocument) {
                    $OwnerUserId
                }
                else {
                    $EvaluationUserId
                }
                query = [string]$case.query
                relevantFileMd5s = $relevantMd5s
                expectedAnswerKeywords =
                    @($case.expectedAnswerKeywords)
                forbiddenFileMd5s = @()
            })
        }

        foreach ($accessCase in @($selection.accessIsolation)) {
            $baseQuestion = $questionsById[
                [string]$accessCase.baseQuestionId]
            $forbiddenMd5s = @($baseQuestion.expected_doc_ids |
                ForEach-Object { $md5ByDocumentId[[string]$_] })
            $ragCases.Add([ordered]@{
                id = [string]$accessCase.id
                category = "ACCESS_ISOLATION"
                userId = $RestrictedUserId
                query = [string]$baseQuestion.question
                relevantFileMd5s = @()
                expectedAnswerKeywords = @()
                forbiddenFileMd5s = $forbiddenMd5s
            })
        }

        Write-Utf8File -Path (Join-Path $OutputDirectory `
                "upload-manifest.json") `
            -Content ($corpusItems | ConvertTo-Json -Depth 20)
        Write-Utf8File -Path (Join-Path $OutputDirectory `
                "rag-evaluation-cases.json") `
            -Content ($ragCases | ConvertTo-Json -Depth 20)

        $manifest.corpusPrepared = $true
        $manifest.corpusArchiveSha256 =
            (Get-FileHash -LiteralPath $CorpusArchive `
                -Algorithm SHA256).Hash.ToLowerInvariant()
        $manifest.goldDocumentCount = $goldEntries.Count
        $manifest.distractorCount = $includedDistractors
        $manifest.corpusDocumentCount = $corpusItems.Count
        $manifest.users = [ordered]@{
            owner = $OwnerUserId
            evaluator = $EvaluationUserId
            restricted = $RestrictedUserId
        }
    }
    finally {
        $archive.Dispose()
    }
}

Write-Utf8File -Path (Join-Path $OutputDirectory "manifest.json") `
    -Content ($manifest | ConvertTo-Json -Depth 20)

Write-Host ""
Write-Host "Prepared: $OutputDirectory"
Write-Host "Cases: $($manifest.totalCases)"
if (-not $manifest.corpusPrepared) {
    Write-Host "Question selection is ready. Supply -CorpusArchive or -DownloadCorpus to build the runnable corpus and MD5-based evaluation cases."
}
