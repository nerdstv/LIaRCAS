param(
    [switch]$SkipComposeUp,
    [switch]$NoBuild,
    [int]$ServiceTimeoutSeconds = 180,
    [int]$PersistenceTimeoutSeconds = 90,
    [int]$MaxPublishAttempts = 3
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

function Wait-Http {
    param(
        [string]$Url,
        [int]$TimeoutSeconds = 120
    )

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            return Invoke-RestMethod -Uri $Url -TimeoutSec 5
        }
        catch {
            Start-Sleep -Seconds 2
        }
    }

    throw "Timed out waiting for $Url"
}

function Wait-HttpWithServiceRecovery {
    param(
        [Parameter(Mandatory = $true)][string]$Url,
        [Parameter(Mandatory = $true)][string]$ComposeServiceName,
        [int]$TimeoutSeconds = 120,
        [int]$RecoveryAttempts = 1
    )

    $attempt = 0
    while ($attempt -le $RecoveryAttempts) {
        try {
            return Wait-Http -Url $Url -TimeoutSeconds $TimeoutSeconds
        }
        catch {
            if ($attempt -ge $RecoveryAttempts) {
                throw
            }

            Write-Host "Health check timed out for $Url. Restarting compose service '$ComposeServiceName' and retrying..." -ForegroundColor Yellow
            docker compose up -d $ComposeServiceName | Out-Null
            Start-Sleep -Seconds 6
        }

        $attempt++
    }
}

function Get-TenantIndexName {
    param([Parameter(Mandatory = $true)][string]$TenantId)

    if ([string]::IsNullOrWhiteSpace($TenantId)) {
        throw "TenantId cannot be null or blank"
    }

    $normalized = $TenantId.ToLowerInvariant()
    $normalized = [regex]::Replace($normalized, "[^a-z0-9._-]", "-")
    $normalized = [regex]::Replace($normalized, "^[._-]+", "")

    if ([string]::IsNullOrWhiteSpace($normalized)) {
        $normalized = "unknown"
    }

    return "liarcas-logs-$normalized"
}

function Wait-ForTenantDocument {
    param(
        [Parameter(Mandatory = $true)][string]$IndexName,
        [Parameter(Mandatory = $true)][string]$DocumentId,
        [int]$TimeoutSeconds = 60
    )

    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $uri = "http://localhost:9200/$IndexName/_doc/$DocumentId"

    while ((Get-Date) -lt $deadline) {
        try {
            $result = Invoke-RestMethod -Method Get -Uri $uri -TimeoutSec 5
            if ($result.found) {
                return $result
            }
        }
        catch {
            # Retry while index and document are still propagating through Kafka -> ES.
        }

        Start-Sleep -Seconds 2
    }

    throw "Timed out waiting for document '$DocumentId' in index '$IndexName'"
}

function Get-HttpStatusCode {
    param([Parameter(Mandatory = $true)][scriptblock]$Request)

    try {
        & $Request | Out-Null
        return 200
    }
    catch {
        if ($null -eq $_.Exception.Response) {
            throw
        }
        return [int]$_.Exception.Response.StatusCode
    }
}

function Invoke-LogQuery {
    param(
        [Parameter(Mandatory = $true)][string]$ApiKey,
        [Parameter(Mandatory = $true)][hashtable]$Query
    )

    $queryHeaders = @{}
    $queryHeaders[$authHeaderName] = $ApiKey
    $queryString = ($Query.GetEnumerator() | ForEach-Object {
        "{0}={1}" -f $_.Key, [uri]::EscapeDataString([string]$_.Value)
    }) -join "&"

    return Invoke-RestMethod -Method Get -Uri "http://localhost:8083/logs?$queryString" -Headers $queryHeaders -TimeoutSec 10
}

$authHeaderName = if ($env:LIARCAS_AUTH_HEADER_NAME) { $env:LIARCAS_AUTH_HEADER_NAME } else { "X-API-Key" }
$apiKey = if ($env:LIARCAS_API_KEY) { $env:LIARCAS_API_KEY } else { "local-dev-api-key" }
$expectedTenantId = if ($env:LIARCAS_TENANT_ID) { $env:LIARCAS_TENANT_ID } else { "tenant-001" }
$tenantIndexName = Get-TenantIndexName -TenantId $expectedTenantId
$secondApiKey = if ($env:LIARCAS_SECOND_API_KEY) { $env:LIARCAS_SECOND_API_KEY } else { "local-dev-api-key-2" }
$secondTenantId = if ($env:LIARCAS_SECOND_TENANT_ID) { $env:LIARCAS_SECOND_TENANT_ID } else { "tenant-002" }
$secondTenantIndexName = Get-TenantIndexName -TenantId $secondTenantId
# Lower bound for the log query time-range filter; every event posted by this run is newer.
$queryFrom = (Get-Date).ToUniversalTime().AddMinutes(-5).ToString("yyyy-MM-ddTHH:mm:ssZ")

if (-not $SkipComposeUp) {
    Write-Host "Starting full stack with Docker Compose..." -ForegroundColor Cyan
    if ($NoBuild) {
        docker compose up -d
    }
    else {
        docker compose up -d --build
    }
}
else {
    Write-Host "Skipping Docker Compose startup (SkipComposeUp provided)." -ForegroundColor Yellow
}

Write-Host "Waiting for services..." -ForegroundColor Cyan
$processingHealth = Wait-HttpWithServiceRecovery -Url "http://localhost:8082/health" -ComposeServiceName "log-processing-service" -TimeoutSeconds $ServiceTimeoutSeconds -RecoveryAttempts 1
$ingestionHealth = Wait-HttpWithServiceRecovery -Url "http://localhost:8081/health" -ComposeServiceName "log-ingestion-service" -TimeoutSeconds $ServiceTimeoutSeconds -RecoveryAttempts 1
$rootCauseHealth = Wait-HttpWithServiceRecovery -Url "http://localhost:8083/health" -ComposeServiceName "root-cause-service" -TimeoutSeconds $ServiceTimeoutSeconds -RecoveryAttempts 1

Write-Host "Processing health:"
$processingHealth | Format-List

Write-Host "Ingestion health:"
$ingestionHealth | Format-List

Write-Host "Root cause health:"
$rootCauseHealth | Format-List

# Give Kafka consumer container a brief window to complete partition assignment.
Start-Sleep -Seconds 8

$headers = @{}
$headers[$authHeaderName] = $apiKey

if ($MaxPublishAttempts -lt 1) {
    throw "MaxPublishAttempts must be at least 1"
}

$bodyBase = @{
    serviceName    = "payment-service"
    component      = "db-client"
    environment    = "prod"
    serviceVersion = "1.4.2"
    instanceId     = "payment-pod-7"
    level          = "ERROR"
    message        = "Database timeout"
    exceptionType  = "SQLTransientConnectionException"
    stackTraceHash = "sth-9f8c2d"
}

$response = $null
$stored = $null

for ($attempt = 1; $attempt -le $MaxPublishAttempts; $attempt++) {
    $bodyObject = $bodyBase.Clone()
    $bodyObject.traceId = "trace-abc-123-attempt-$attempt"
    $body = $bodyObject | ConvertTo-Json

    Write-Host "Posting test log to ingestion service (attempt $attempt of $MaxPublishAttempts)..." -ForegroundColor Cyan
    $response = Invoke-RestMethod -Method Post -Uri "http://localhost:8081/logs" -Headers $headers -ContentType "application/json" -Body $body

    Write-Host "Response from ingestion:"
    $response | Format-List

    if (-not $response.id) {
        throw "Ingestion response did not contain an id"
    }

    if (-not $response.timestamp) {
        throw "Ingestion response did not contain a timestamp"
    }

    if ($response.tenantId -ne $expectedTenantId) {
        throw "Ingestion response did not resolve tenantId from API key. Expected '$expectedTenantId', got '$($response.tenantId)'"
    }

    Write-Host "Waiting for Elasticsearch persistence in tenant index '$tenantIndexName'..." -ForegroundColor Cyan
    try {
        $stored = Wait-ForTenantDocument -IndexName $tenantIndexName -DocumentId $response.id -TimeoutSeconds $PersistenceTimeoutSeconds
        break
    }
    catch {
        if ($attempt -eq $MaxPublishAttempts) {
            throw
        }

        Write-Host "Document was not found on attempt $attempt. Retrying with a new event..." -ForegroundColor Yellow
    }
}

$source = $stored._source

$expected = @{
    tenantId       = $expectedTenantId
    serviceName    = "payment-service"
    component      = "db-client"
    environment    = "prod"
    serviceVersion = "1.4.2"
    instanceId     = "payment-pod-7"
    traceId        = $source.traceId
    level          = "ERROR"
    message        = "Database timeout"
    exceptionType  = "SQLTransientConnectionException"
    stackTraceHash = "sth-9f8c2d"
}

foreach ($key in $expected.Keys) {
    if ($source.$key -ne $expected[$key]) {
        throw "Mismatch for $key. Expected '$($expected[$key])', got '$($source.$key)'"
    }
}

$firstTenantLogId = $response.id

# ---- Log query API (root-cause-service): tenant isolation, filters, pagination ----
Write-Host "Posting a log for second tenant '$secondTenantId' (lower-case level to verify normalization)..." -ForegroundColor Cyan
$secondHeaders = @{}
$secondHeaders[$authHeaderName] = $secondApiKey
$secondBody = $bodyBase.Clone()
$secondBody.level = "error"
$secondBody.traceId = "trace-second-tenant"
$secondResponse = Invoke-RestMethod -Method Post -Uri "http://localhost:8081/logs" -Headers $secondHeaders -ContentType "application/json" -Body ($secondBody | ConvertTo-Json)

if ($secondResponse.tenantId -ne $secondTenantId) {
    throw "Second API key did not resolve to '$secondTenantId', got '$($secondResponse.tenantId)'"
}
if ($secondResponse.level -ne "ERROR") {
    throw "Ingestion did not normalize level to upper case, got '$($secondResponse.level)'"
}

$secondTenantLogId = $secondResponse.id
Wait-ForTenantDocument -IndexName $secondTenantIndexName -DocumentId $secondTenantLogId -TimeoutSeconds $PersistenceTimeoutSeconds | Out-Null

$sharedFilters = @{ serviceName = "payment-service"; level = "error"; from = $queryFrom; size = 200 }

Write-Host "Querying logs as '$expectedTenantId' with filters and a spoofed tenantId parameter..." -ForegroundColor Cyan
$firstQuery = $sharedFilters.Clone()
$firstQuery.tenantId = $secondTenantId
$firstTenantPage = Invoke-LogQuery -ApiKey $apiKey -Query $firstQuery
$firstTenantIds = @($firstTenantPage.content | ForEach-Object { $_.id })

if ($firstTenantIds -notcontains $firstTenantLogId) {
    throw "Log query for '$expectedTenantId' did not return its own log '$firstTenantLogId'"
}
if ($firstTenantIds -contains $secondTenantLogId) {
    throw "Tenant isolation violated: '$expectedTenantId' retrieved '$secondTenantId' log '$secondTenantLogId'"
}

Write-Host "Querying logs as '$secondTenantId'..." -ForegroundColor Cyan
$secondTenantPage = Invoke-LogQuery -ApiKey $secondApiKey -Query $sharedFilters
$secondTenantIds = @($secondTenantPage.content | ForEach-Object { $_.id })

if ($secondTenantIds -notcontains $secondTenantLogId) {
    throw "Log query for '$secondTenantId' did not return its own log '$secondTenantLogId'"
}
if ($secondTenantIds -contains $firstTenantLogId) {
    throw "Tenant isolation violated: '$secondTenantId' retrieved '$expectedTenantId' log '$firstTenantLogId'"
}

Write-Host "Verifying pagination..." -ForegroundColor Cyan
$pagedQuery = $sharedFilters.Clone()
$pagedQuery.size = 1
$pagedQuery.page = 0
$singleItemPage = Invoke-LogQuery -ApiKey $apiKey -Query $pagedQuery
if (@($singleItemPage.content).Count -ne 1 -or $singleItemPage.size -ne 1 -or $singleItemPage.page -ne 0) {
    throw "Pagination not honored: expected 1 item on page 0 with size 1"
}
if ($singleItemPage.totalElements -lt 1 -or $singleItemPage.totalPages -ne $singleItemPage.totalElements) {
    throw "Pagination metadata inconsistent: totalElements=$($singleItemPage.totalElements) totalPages=$($singleItemPage.totalPages)"
}

Write-Host "Verifying query error responses..." -ForegroundColor Cyan
$unauthenticatedStatus = Get-HttpStatusCode { Invoke-RestMethod -Method Get -Uri "http://localhost:8083/logs" -TimeoutSec 10 }
if ($unauthenticatedStatus -ne 401) {
    throw "Expected 401 for log query without API key, got $unauthenticatedStatus"
}
$invalidLevelStatus = Get-HttpStatusCode { Invoke-LogQuery -ApiKey $apiKey -Query @{ level = "VERBOSE" } }
if ($invalidLevelStatus -ne 400) {
    throw "Expected 400 for invalid level filter, got $invalidLevelStatus"
}

Write-Host "Log query API verified: tenant isolation, filters, pagination, and error handling." -ForegroundColor Green

Write-Host ""
Write-Host "Manual E2E test passed." -ForegroundColor Green
Write-Host "Tenant index verified: $tenantIndexName" -ForegroundColor Green
Write-Host "Stored Elasticsearch document (_source):"
$source | ConvertTo-Json -Depth 10

Write-Host ""
Write-Host "Useful commands:" -ForegroundColor Yellow
Write-Host "  Show tenant index docs:"
Write-Host "    curl http://localhost:9200/$tenantIndexName/_search?pretty"
Write-Host "  Query logs through the tenant-scoped API:"
Write-Host "    curl -H '${authHeaderName}: <api-key>' 'http://localhost:8083/logs?level=ERROR&size=20'"
Write-Host "  Stop stack:"
Write-Host "    docker compose down"