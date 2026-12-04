[CmdletBinding()]
param(
    [string]$ApiKey = $env:PAYROUTE_API_KEY
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($ApiKey)) {
    $ApiKey = 'pr_dev_insecure_merchant_key_do_not_use_in_prod'
}

$appPort = if ([string]::IsNullOrWhiteSpace($env:PAYROUTE_PORT)) { '8080' } else { $env:PAYROUTE_PORT }
$simulatorPort = if ([string]::IsNullOrWhiteSpace($env:SIMULATOR_PORT)) { '8000' } else { $env:SIMULATOR_PORT }
$apiBaseUrl = "http://localhost:$appPort"
$simulatorBaseUrl = "http://localhost:$simulatorPort"
$headers = @{ 'X-API-Key' = $ApiKey }

$previousConfig = Invoke-RestMethod -Method Get -Uri "$simulatorBaseUrl/sim/config"
$demoConfig = $previousConfig | ConvertTo-Json -Depth 10 | ConvertFrom-Json
$demoConfig.forced_scenario = 'approve'
$demoConfig.forced_capture_scenario = 'capture_success'

try {
    Invoke-RestMethod -Method Post -Uri "$simulatorBaseUrl/sim/config" `
        -ContentType 'application/json' `
        -Body ($demoConfig | ConvertTo-Json -Depth 10) | Out-Null

    $headers['Idempotency-Key'] = "payroute-demo-$([guid]::NewGuid())"
    $intent = Invoke-RestMethod -Method Post -Uri "$apiBaseUrl/v1/payment-intents" `
        -Headers $headers `
        -ContentType 'application/json' `
        -Body (@{
            amountMinor = 1200
            currency = 'INR'
            paymentMethod = 'UPI'
        } | ConvertTo-Json)

    Write-Output 'Created payment intent:'
    Write-Output ($intent | ConvertTo-Json -Depth 10)

    $confirmed = Invoke-RestMethod -Method Post -Uri "$apiBaseUrl/v1/payment-intents/$($intent.id)/confirm" `
        -Headers @{ 'X-API-Key' = $ApiKey }
    Write-Output 'Authorized payment:'
    Write-Output ($confirmed | ConvertTo-Json -Depth 10)
    if ($confirmed.state -ne 'AUTHORISED') {
        throw "Expected AUTHORISED but received $($confirmed.state)."
    }

    $captured = Invoke-RestMethod -Method Post -Uri "$apiBaseUrl/v1/payment-intents/$($intent.id)/capture" `
        -Headers @{ 'X-API-Key' = $ApiKey }
    Write-Output 'Captured payment:'
    Write-Output ($captured | ConvertTo-Json -Depth 10)
    if ($captured.state -ne 'CAPTURED') {
        throw "Expected CAPTURED but received $($captured.state)."
    }

    $finalIntent = Invoke-RestMethod -Method Get -Uri "$apiBaseUrl/v1/payment-intents/$($intent.id)" `
        -Headers @{ 'X-API-Key' = $ApiKey }
    Write-Output 'Final payment intent:'
    Write-Output ($finalIntent | ConvertTo-Json -Depth 10)

    Write-Output 'Simulator capture statistics:'
    Write-Output ((Invoke-RestMethod -Method Get -Uri "$simulatorBaseUrl/sim/stats") | ConvertTo-Json -Depth 10)
}
finally {
    Invoke-RestMethod -Method Post -Uri "$simulatorBaseUrl/sim/config" `
        -ContentType 'application/json' `
        -Body ($previousConfig | ConvertTo-Json -Depth 10) | Out-Null
}
